//! The engine runtime: one long-lived node or bun child per session, protocol v1 over
//! its stdin/stdout. Mirrors `golang/coderuntime/engine.go` and `run.go`.

use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::{Map, Value, json};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::process::{ChildStdin, Command};
use tokio::sync::{Mutex as AsyncMutex, Notify, oneshot, watch};
use tokio_util::sync::CancellationToken;

use super::ledger::{
    Entry, host_started_at, now_rfc3339, proc_start_time, remove_entry, write_entry,
    write_entry_if_present,
};
use super::{
    CallInfo, CodeRuntimeError, Config, Diagnostic, Engine, Operation, PROTOCOL_VERSION,
    RunOptions, RunResult, SessionOptions, Var, ensure_driver, resolve,
};

type Result<T> = std::result::Result<T, CodeRuntimeError>;

/// A resolved engine ready to open sessions.
#[derive(Clone)]
pub struct CodeRuntime {
    inner: Arc<RtInner>,
}

struct RtInner {
    engine: Engine,
    cfg: Config,
    st: Mutex<RtState>,
}

#[derive(Default)]
struct RtState {
    sessions: HashMap<String, Arc<SessionInner>>,
    n: u64,
    shut: bool,
}

impl CodeRuntime {
    /// Resolves the engine registered under `name` ("node", "bun", "auto"; "" is auto:
    /// node, then bun) and checks its version NOW: a missing or too-old engine is a typed
    /// [`RuntimeUnavailableError`](super::RuntimeUnavailableError), not a failure on the
    /// first script.
    pub fn new(name: &str, cfg: Config) -> Result<CodeRuntime> {
        let engine = resolve(name, &cfg)?;
        Ok(CodeRuntime {
            inner: Arc::new(RtInner {
                engine,
                cfg,
                st: Mutex::new(RtState::default()),
            }),
        })
    }

    /// The resolved engine name ("node" or "bun").
    pub fn name(&self) -> &str {
        &self.inner.engine.name
    }

    /// The resolved engine version (major.minor.patch).
    pub fn version(&self) -> &str {
        &self.inner.engine.version
    }

    /// Ends every session this runtime opened. Idempotent.
    pub async fn close(&self) -> Result<()> {
        let all: Vec<Arc<SessionInner>> = {
            let mut st = lock(&self.inner.st);
            st.shut = true;
            st.sessions.values().cloned().collect()
        };
        for s in all {
            s.close().await;
        }
        Ok(())
    }

    /// Spawns one engine child for the session, completes the protocol handshake
    /// (version, create, session.open) and records the child in the process ledger before
    /// any script runs.
    pub async fn open(&self, ops: Vec<Operation>, o: SessionOptions) -> Result<Session> {
        let rt = &self.inner;
        let n = {
            let mut st = lock(&rt.st);
            if st.shut {
                return Err(CodeRuntimeError::Other(
                    "coderuntime: runtime is closed".into(),
                ));
            }
            st.n += 1;
            st.n
        };
        let id = o.id.clone().unwrap_or_else(|| {
            let ms = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_millis())
                .unwrap_or(0);
            format!("s{}-{ms}-{n}", std::process::id())
        });
        let driver = match &rt.cfg.driver_path {
            Some(p) => p.clone(),
            None => ensure_driver(rt.cfg.state_dir.as_deref()).map_err(|e| {
                CodeRuntimeError::Other(format!("coderuntime: writing driver: {e}"))
            })?,
        };
        let mut cmd = Command::new(&rt.engine.path);
        cmd.arg(&driver)
            .arg(format!("--toolnexus-proc={id}"))
            .env("TOOLNEXUS_PROC", &id)
            .stdin(std::process::Stdio::piped())
            .stdout(std::process::Stdio::piped())
            .stderr(std::process::Stdio::piped())
            .kill_on_drop(true);
        let started = now_rfc3339();
        let mut child = cmd.spawn().map_err(|e| {
            CodeRuntimeError::Other(format!("coderuntime: starting {}: {e}", rt.engine.name))
        })?;
        let pid = child.id().unwrap_or(0) as i64;
        let stdin = child.stdin.take();
        let stdout = child.stdout.take();
        let stderr = child.stderr.take();
        let tail = Arc::new(Mutex::new(Vec::<u8>::new()));
        let (exited_tx, _) = watch::channel(false);
        let s = Arc::new(SessionInner {
            rt: rt.clone(),
            id: id.clone(),
            stdin: AsyncMutex::new(stdin),
            tail: tail.clone(),
            on_log: o.on_log.clone(),
            limits: o.limits.clone(),
            entry: Mutex::new(Entry::default()),
            st: Mutex::new(Sess {
                ops: ops.iter().map(|o| (o.name.clone(), o.clone())).collect(),
                ..Default::default()
            }),
            exited: exited_tx,
            stop: CancellationToken::new(),
            kill: Notify::new(),
        });
        if let Some(mut e) = stderr {
            tokio::spawn(async move {
                let mut buf = [0u8; 4096];
                while let Ok(n) = e.read(&mut buf).await {
                    if n == 0 {
                        break;
                    }
                    let mut t = lock(&tail);
                    t.extend_from_slice(&buf[..n]);
                    if t.len() > 4096 {
                        let cut = t.len() - 4096;
                        t.drain(..cut);
                    }
                }
            });
        }
        if let Some(out) = stdout {
            let s2 = s.clone();
            tokio::spawn(async move { s2.read_loop(out).await });
        }
        {
            let s2 = s.clone();
            tokio::spawn(async move {
                tokio::select! {
                    _ = child.wait() => {}
                    _ = s2.kill.notified() => {
                        let _ = child.kill().await;
                    }
                }
                s2.exited.send_replace(true);
                s2.lose("engine process exited", false);
                remove_entry(s2.rt.cfg.state_dir.as_deref(), &s2.id);
            });
        }
        match tokio::time::timeout(Duration::from_secs(15), s.handshake(&ops)).await {
            Ok(Ok(())) => {}
            Ok(Err(e)) => {
                s.kill_and_wait().await;
                return Err(e);
            }
            Err(_) => {
                s.kill_and_wait().await;
                return Err(CodeRuntimeError::Other(
                    "coderuntime: engine handshake timed out".into(),
                ));
            }
        }
        let pstart = proc_start_time(pid).unwrap_or_default();
        let entry = Entry {
            pid,
            started_at: started.clone(),
            proc_start: pstart,
            host_pid: std::process::id() as i64,
            host_started_at: host_started_at(),
            runtime: rt.engine.name.clone(),
            runtime_version: rt.engine.version.clone(),
            session_id: id.clone(),
            last_seen_at: started,
        };
        if let Err(e) = write_entry(rt.cfg.state_dir.as_deref(), &entry) {
            s.kill_and_wait().await;
            return Err(CodeRuntimeError::Other(format!(
                "coderuntime: writing ledger entry: {e}"
            )));
        }
        *lock(&s.entry) = entry;
        lock(&rt.st).sessions.insert(id, s.clone());
        tokio::spawn(s.clone().heartbeat());
        Ok(Session { inner: s })
    }
}

fn lock<T>(m: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

struct RunSt {
    cancel: CancellationToken,
    limit: Duration,
    tag: String,
    /// Outstanding waiting calls.
    waiting: usize,
    detached: bool,
    done: bool,
}

#[derive(Default)]
struct Sess {
    next_id: i64,
    next_run: u64,
    waits: HashMap<i64, oneshot::Sender<Value>>,
    ops: HashMap<String, Operation>,
    runs: HashMap<String, RunSt>,
    lost: Option<(String, bool)>,
    closed: bool,
}

struct SessionInner {
    rt: Arc<RtInner>,
    id: String,
    stdin: AsyncMutex<Option<ChildStdin>>,
    tail: Arc<Mutex<Vec<u8>>>,
    on_log: Option<super::OnLog>,
    limits: Option<Map<String, Value>>,
    entry: Mutex<Entry>,
    st: Mutex<Sess>,
    exited: watch::Sender<bool>,
    stop: CancellationToken,
    kill: Notify,
}

/// One persistent script scope backed by one engine child.
#[derive(Clone)]
pub struct Session {
    inner: Arc<SessionInner>,
}

fn ops_wire(ops: &[Operation]) -> Value {
    Value::Array(
        ops.iter()
            .map(|o| {
                let mut w = json!({"name": o.name});
                if !o.description.is_empty() {
                    w["description"] = json!(o.description);
                }
                if let Some(s) = &o.schema {
                    w["schema"] = s.clone();
                }
                if o.waiting {
                    w["waiting"] = json!(true);
                }
                w
            })
            .collect(),
    )
}

impl SessionInner {
    fn stderr_tail(&self) -> String {
        String::from_utf8_lossy(&lock(&self.tail))
            .trim()
            .to_string()
    }

    fn with_tail(&self, msg: String) -> CodeRuntimeError {
        let t = self.stderr_tail();
        if t.is_empty() {
            CodeRuntimeError::Other(msg)
        } else {
            CodeRuntimeError::Other(format!("{msg} (engine stderr: {t})"))
        }
    }

    async fn handshake(self: &Arc<Self>, ops: &[Operation]) -> Result<()> {
        let r = self.request("version", None, None).await?;
        let proto = r["result"]["protocol"].as_u64();
        if proto != Some(PROTOCOL_VERSION as u64) {
            return Err(CodeRuntimeError::Other(format!(
                "coderuntime: engine driver speaks protocol {}, host speaks {PROTOCOL_VERSION}",
                r["result"]
            )));
        }
        let mut p = json!({"operations": ops_wire(ops)});
        if let Some(l) = &self.limits {
            p["limits"] = Value::Object(l.clone());
        }
        self.must_ok("create", Some(p))
            .await
            .map_err(|e| self.tail_err(e))?;
        self.must_ok("session.open", Some(json!({"session": self.id})))
            .await
            .map_err(|e| self.tail_err(e))?;
        Ok(())
    }

    fn tail_err(&self, e: CodeRuntimeError) -> CodeRuntimeError {
        self.with_tail(e.to_string())
    }

    /// Sends a control request and requires `ok: true`, returning its result.
    async fn must_ok(self: &Arc<Self>, method: &str, params: Option<Value>) -> Result<Value> {
        let m = self.request(method, params, None).await?;
        if m["ok"] != json!(true) {
            return Err(CodeRuntimeError::Other(format!(
                "coderuntime: {method}: {}",
                m["error"]
                    .as_str()
                    .map(str::to_string)
                    .unwrap_or_else(|| m["error"].to_string())
            )));
        }
        Ok(m["result"].clone())
    }

    /// Sends one protocol request and waits for its reply. A silent child (no reply
    /// within the reply timeout) is wedged: the session is lost.
    async fn request(
        self: &Arc<Self>,
        method: &str,
        params: Option<Value>,
        reply_timeout: Option<Duration>,
    ) -> Result<Value> {
        let (rx, id) = self.send(method, params).await?;
        self.await_reply(rx, id, method, reply_timeout).await
    }

    async fn send(
        &self,
        method: &str,
        params: Option<Value>,
    ) -> Result<(oneshot::Receiver<Value>, i64)> {
        let (id, rx) = {
            let mut st = lock(&self.st);
            if let Some((reason, timeout)) = &st.lost {
                return Err(CodeRuntimeError::SessionLost {
                    session: self.id.clone(),
                    reason: reason.clone(),
                    timeout: *timeout,
                });
            }
            if st.closed {
                return Err(CodeRuntimeError::Closed);
            }
            st.next_id += 1;
            let id = st.next_id;
            let (tx, rx) = oneshot::channel();
            st.waits.insert(id, tx);
            (id, rx)
        };
        let mut msg = json!({"id": id, "method": method});
        if let Some(p) = params {
            msg["params"] = p;
        }
        if let Err(e) = self.write(&msg).await {
            lock(&self.st).waits.remove(&id);
            return Err(e);
        }
        Ok((rx, id))
    }

    async fn await_reply(
        self: &Arc<Self>,
        rx: oneshot::Receiver<Value>,
        id: i64,
        method: &str,
        reply_timeout: Option<Duration>,
    ) -> Result<Value> {
        let t = reply_timeout.unwrap_or_else(|| self.rt.cfg.reply_timeout());
        match tokio::time::timeout(t, rx).await {
            Ok(Ok(m)) => Ok(m),
            Ok(Err(_)) => Err(self.lost_err()),
            Err(_) => {
                lock(&self.st).waits.remove(&id);
                Err(self.lose(
                    &format!("no reply to {method:?} within {t:?} (engine wedged)"),
                    true,
                ))
            }
        }
    }

    fn lost_err(&self) -> CodeRuntimeError {
        match &lock(&self.st).lost {
            Some((reason, timeout)) => CodeRuntimeError::SessionLost {
                session: self.id.clone(),
                reason: reason.clone(),
                timeout: *timeout,
            },
            None => CodeRuntimeError::Closed,
        }
    }

    async fn write(&self, msg: &Value) -> Result<()> {
        let mut b = serde_json::to_vec(msg).map_err(|e| CodeRuntimeError::Other(e.to_string()))?;
        b.push(b'\n');
        let mut g = self.stdin.lock().await;
        let Some(stdin) = g.as_mut() else {
            return Err(CodeRuntimeError::Closed);
        };
        match stdin.write_all(&b).await {
            Ok(()) => stdin
                .flush()
                .await
                .map_err(|e| self.with_tail(format!("coderuntime: writing to engine: {e}"))),
            Err(e) => Err(self.with_tail(format!("coderuntime: writing to engine: {e}"))),
        }
    }

    async fn read_loop(self: Arc<Self>, out: tokio::process::ChildStdout) {
        let mut r = BufReader::with_capacity(64 * 1024, out);
        let mut line = String::new();
        loop {
            line.clear();
            match r.read_line(&mut line).await {
                Ok(0) | Err(_) => return,
                Ok(_) => {
                    if let Ok(m) = serde_json::from_str::<Value>(line.trim_end()) {
                        self.dispatch(m);
                    }
                }
            }
        }
    }

    fn dispatch(self: &Arc<Self>, m: Value) {
        if let Some(c) = m.get("call").filter(|c| c.is_object()) {
            self.on_call(c.clone());
            return;
        }
        if let Some(txt) = m.get("log").and_then(Value::as_str) {
            if let Some(f) = &self.on_log {
                f(m.get("run").and_then(Value::as_str).unwrap_or(""), txt);
            }
            return;
        }
        if let Some(id) = m.get("id").and_then(Value::as_i64) {
            let tx = lock(&self.st).waits.remove(&id);
            if let Some(tx) = tx {
                let _ = tx.send(m);
            }
        }
    }

    fn on_call(self: &Arc<Self>, c: Value) {
        let call_id = c["id"].as_i64().unwrap_or(0);
        let run = c["run"].as_str().unwrap_or("").to_string();
        let name = c["name"].as_str().unwrap_or("").to_string();
        let args = match c.get("args") {
            Some(a) if a.is_object() => a.clone(),
            _ => json!({}),
        };
        let mut waiting = c["waiting"].as_bool().unwrap_or(false);
        let (cancel, op, tag) = {
            let mut st = lock(&self.st);
            let op = st.ops.get(&name).cloned();
            if op.as_ref().is_some_and(|o| o.waiting) {
                waiting = true;
            }
            let mut tag = String::new();
            let cancel = match st.runs.get_mut(&run) {
                Some(r) if !r.done => {
                    if waiting {
                        r.waiting += 1;
                    }
                    tag = r.tag.clone();
                    Some(r.cancel.clone())
                }
                _ => None,
            };
            (cancel, op, tag)
        };
        let this = self.clone();
        tokio::spawn(async move {
            let counted = cancel.is_some() && waiting;
            let reply = |res: std::result::Result<Value, String>| {
                let this = this.clone();
                let run = run.clone();
                async move {
                    if counted && let Some(r) = lock(&this.st).runs.get_mut(&run) {
                        r.waiting = r.waiting.saturating_sub(1);
                    }
                    let msg = match res {
                        Ok(v) => json!({"id": call_id, "ok": true, "result": v}),
                        Err(e) => json!({"id": call_id, "ok": false, "error": e}),
                    };
                    let _ = this.write(&json!({"callResult": msg})).await;
                }
            };
            let (Some(cancel), Some(op)) = (cancel, op) else {
                reply(Err(format!(
                    "operation {name:?} unavailable (run {run:?} finished or unknown)"
                )))
                .await;
                return;
            };
            let info = CallInfo {
                id: call_id,
                run: run.clone(),
                session: this.id.clone(),
                name: name.clone(),
                tag,
            };
            let fut = (op.handler)(cancel, info, args);
            let res = match tokio::spawn(fut).await {
                Ok(r) => r,
                Err(e) => Err(format!("operation {name:?} panicked: {e}")),
            };
            reply(res).await;
        });
    }

    /// Marks the session lost, kills the child and fails everything in flight. Returns the
    /// typed error (the first reason wins).
    fn lose(&self, reason: &str, timeout: bool) -> CodeRuntimeError {
        let (lost, waits, cancels) = {
            let mut st = lock(&self.st);
            if st.lost.is_none() && !st.closed {
                st.lost = Some((reason.to_string(), timeout));
            }
            let waits = std::mem::take(&mut st.waits);
            let cancels: Vec<_> = st.runs.values().map(|r| r.cancel.clone()).collect();
            (st.lost.clone(), waits, cancels)
        };
        if lost.is_some() {
            self.kill.notify_one();
        }
        drop(waits);
        for c in cancels {
            c.cancel();
        }
        self.stop.cancel();
        match lost {
            Some((reason, timeout)) => CodeRuntimeError::SessionLost {
                session: self.id.clone(),
                reason,
                timeout,
            },
            None => CodeRuntimeError::Closed,
        }
    }

    async fn wait_exited(&self) {
        let mut rx = self.exited.subscribe();
        let _ = rx.wait_for(|v| *v).await;
    }

    async fn kill_and_wait(&self) {
        self.kill.notify_one();
        self.wait_exited().await;
    }

    async fn heartbeat(self: Arc<Self>) {
        let mut t = tokio::time::interval(self.rt.cfg.heartbeat());
        t.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        t.tick().await;
        let mut exit = self.exited.subscribe();
        loop {
            tokio::select! {
                _ = self.stop.cancelled() => return,
                _ = exit.wait_for(|v| *v) => return,
                _ = t.tick() => {}
            }
            let mut e = lock(&self.entry).clone();
            e.last_seen_at = now_rfc3339();
            if write_entry_if_present(self.rt.cfg.state_dir.as_deref(), &e).is_err() {
                return;
            }
        }
    }

    /// Ends the child cleanly: stdin EOF (the driver exits on it), a short wait, then
    /// kill; the ledger entry is removed. Idempotent.
    async fn close(self: &Arc<Self>) {
        let first = {
            let mut st = lock(&self.st);
            if st.closed {
                None
            } else {
                st.closed = true;
                Some((
                    std::mem::take(&mut st.waits),
                    st.runs
                        .values()
                        .map(|r| r.cancel.clone())
                        .collect::<Vec<_>>(),
                ))
            }
        };
        let Some((waits, cancels)) = first else {
            self.wait_exited().await;
            return;
        };
        drop(waits);
        for c in cancels {
            c.cancel();
        }
        self.stop.cancel();
        self.stdin.lock().await.take();
        if tokio::time::timeout(Duration::from_secs(2), self.wait_exited())
            .await
            .is_err()
        {
            self.kill_and_wait().await;
        }
        remove_entry(self.rt.cfg.state_dir.as_deref(), &self.id);
        lock(&self.rt.st).sessions.remove(&self.id);
    }

    // -- runs ------------------------------------------------------------------------

    fn new_run(&self, o: &RunOptions) -> (String, Duration) {
        let limit = o
            .timeout
            .filter(|t| !t.is_zero())
            .unwrap_or_else(|| self.rt.cfg.default_timeout());
        let mut st = lock(&self.st);
        st.next_run += 1;
        let id = st.next_run.to_string();
        st.runs.insert(
            id.clone(),
            RunSt {
                cancel: CancellationToken::new(),
                limit,
                tag: o.tag.clone(),
                waiting: 0,
                detached: false,
                done: false,
            },
        );
        (id, limit)
    }

    fn finish_run(&self, id: &str) {
        let mut st = lock(&self.st);
        if let Some(r) = st.runs.get_mut(id) {
            r.done = true;
            r.cancel.cancel();
        }
    }

    async fn run(
        self: &Arc<Self>,
        cancel: &CancellationToken,
        src: &str,
        o: RunOptions,
    ) -> Result<RunResult> {
        let (run_id, limit) = self.new_run(&o);
        let mut params = json!({"session": self.id, "run": run_id, "src": src,
            "timeout_ms": limit.as_millis() as u64});
        if let Some(i) = &o.input {
            params["input"] = i.clone();
        }
        if let Some(l) = o.limits.as_ref().filter(|l| !l.is_empty()) {
            params["limits"] = Value::Object(l.clone());
        }
        if o.detach {
            params["detach_ms"] = json!(o.detach_after.as_millis() as u64);
        }
        let (mut rx, id) = match self.send("run", Some(params)).await {
            Ok(x) => x,
            Err(e) => {
                self.finish_run(&run_id);
                return Err(e);
            }
        };
        tokio::spawn(self.clone().watch(run_id.clone()));
        let mut cancelled = false;
        let m: Option<Value> = tokio::select! {
            r = &mut rx => r.ok(),
            _ = cancel.cancelled() => {
                // The turn was cancelled: stop this run (not the session), then collect
                // its final reply.
                cancelled = true;
                let _ = self.request("cancel", Some(json!({"run": run_id})),
                    Some(Duration::from_secs(3))).await;
                match tokio::time::timeout(Duration::from_secs(3), &mut rx).await {
                    Ok(r) => r.ok(),
                    Err(_) => {
                        lock(&self.st).waits.remove(&id);
                        self.finish_run(&run_id);
                        return Err(self.lose("no reply to \"run\" within 3s (engine wedged)", true));
                    }
                }
            }
        };
        let Some(m) = m else {
            self.finish_run(&run_id);
            return Err(self.lost_err());
        };
        let mut res = parse_run(&m);
        res.handle = run_id.clone();
        if res.detached {
            if let Some(r) = lock(&self.st).runs.get_mut(&run_id) {
                r.detached = true;
            }
            return Ok(res);
        }
        self.finish_run(&run_id);
        if cancelled {
            return Err(CodeRuntimeError::Cancelled);
        }
        Ok(res)
    }

    /// The host-side watchdog for one run. A synchronous infinite loop cannot be
    /// interrupted inside the engine and silences the driver entirely, so the host
    /// enforces the limit too: limit plus a grace period (the engine's own timer fires
    /// first on a healthy child), the clock paused while a waiting call is outstanding.
    /// On expiry it probes the run with a poll: no reply means the child is wedged, so it
    /// is killed and the session marked lost; a reply means the engine is alive and its own
    /// timer is authoritative.
    async fn watch(self: Arc<Self>, run: String) {
        let grace = self.rt.cfg.watchdog_grace();
        let limit = lock(&self.st)
            .runs
            .get(&run)
            .map(|r| r.limit)
            .unwrap_or_default();
        let deadline = limit + grace;
        let mut elapsed = Duration::ZERO;
        let mut last = Instant::now();
        let mut ticker = tokio::time::interval(Duration::from_millis(25));
        ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        loop {
            tokio::select! {
                _ = self.stop.cancelled() => return,
                _ = ticker.tick() => {}
            }
            let now = Instant::now();
            let (done, paused) = lock(&self.st)
                .runs
                .get(&run)
                .map(|r| (r.done, r.waiting > 0))
                .unwrap_or((true, false));
            if done {
                return;
            }
            if !paused {
                elapsed += now - last;
            }
            last = now;
            if elapsed < deadline {
                continue;
            }
            let Ok(m) = self
                .request(
                    "poll",
                    Some(json!({"handle": run})),
                    Some(Duration::from_secs(2)),
                )
                .await
            else {
                return; // the session was lost (killed) or is closed
            };
            if let Some(res) = m.get("result").filter(|r| r.is_object()) {
                if res["done"] == json!(true) {
                    return;
                }
            } else if m["ok"] != json!(true) {
                return; // the engine no longer knows the run
            }
            elapsed = limit; // alive and not finished: give the engine another grace
        }
    }
}

fn str_vec(v: &Value) -> Vec<String> {
    v.as_array()
        .map(|a| {
            a.iter()
                .filter_map(|x| x.as_str().map(String::from))
                .collect()
        })
        .unwrap_or_default()
}

fn diags(v: &Value) -> Vec<Diagnostic> {
    v.as_array()
        .map(|a| {
            a.iter()
                .map(|d| Diagnostic {
                    line: d["line"].as_f64().unwrap_or(0.0) as i64,
                    col: d["col"].as_f64().unwrap_or(0.0) as i64,
                    message: d["message"].as_str().unwrap_or("").into(),
                    hint: d["hint"].as_str().unwrap_or("").into(),
                })
                .collect()
        })
        .unwrap_or_default()
}

fn parse_run(m: &Value) -> RunResult {
    let mut r = RunResult::default();
    if m["detached"] == json!(true) {
        r.detached = true;
        r.status = "running".into();
        return r;
    }
    r.status = m["status"].as_str().unwrap_or("").into();
    r.error = m["error"].as_str().unwrap_or("").into();
    r.limit = m["limit"].as_str().unwrap_or("").into();
    r.events = str_vec(&m["events"]);
    if m.get("diagnostics").is_some_and(Value::is_array) {
        r.status = "check".into();
        r.diagnostics = diags(&m["diagnostics"]);
    }
    if m["ok"] == json!(true) {
        r.status = "done".into();
        r.done = true;
        r.value = m["result"].clone();
        return r;
    }
    if r.status.is_empty() {
        r.status = "error".into();
    }
    r.done = true;
    r
}

impl Session {
    /// The session id (the ledger key).
    pub fn id(&self) -> &str {
        &self.inner.id
    }

    /// Executes `src`. Cancelling `cancel` stops the run (not the session) and returns
    /// [`CodeRuntimeError::Cancelled`].
    pub async fn run(
        &self,
        cancel: &CancellationToken,
        src: &str,
        o: RunOptions,
    ) -> Result<RunResult> {
        self.inner.run(cancel, src, o).await
    }

    /// Reports syntax errors and unknown operation names; it runs nothing.
    pub async fn check(&self, src: &str) -> Result<Vec<Diagnostic>> {
        let res = self
            .inner
            .must_ok("check", Some(json!({"src": src})))
            .await?;
        Ok(diags(&res["diagnostics"]))
    }

    /// Returns the events since the last poll and, when done, the outcome of a detached
    /// run, waiting up to `wait` for it to finish.
    pub async fn poll(&self, handle: &str, wait: Duration) -> Result<RunResult> {
        let s = &self.inner;
        let mut p = json!({"handle": handle});
        if !wait.is_zero() {
            p["wait_ms"] = json!(wait.as_millis() as u64);
        }
        let m = s
            .request("poll", Some(p), Some(wait + s.rt.cfg.reply_timeout()))
            .await?;
        if m["ok"] != json!(true) {
            return Err(CodeRuntimeError::Other(format!(
                "coderuntime: poll {handle}: {}",
                m["error"].as_str().unwrap_or("")
            )));
        }
        let v = &m["result"];
        let r = RunResult {
            handle: handle.into(),
            status: v["status"].as_str().unwrap_or("").into(),
            done: v["done"] == json!(true),
            error: v["error"].as_str().unwrap_or("").into(),
            value: v["value"].clone(),
            events: str_vec(&v["events"]),
            ..Default::default()
        };
        if r.done {
            s.finish_run(handle);
        }
        Ok(r)
    }

    /// Stops a run by handle; the session keeps its scope.
    pub async fn cancel(&self, handle: &str) -> Result<bool> {
        let res = self
            .inner
            .must_ok("cancel", Some(json!({"run": handle})))
            .await;
        if let Some(r) = lock(&self.inner.st).runs.get(handle) {
            r.cancel.cancel();
        }
        Ok(res?["cancelled"] == json!(true))
    }

    /// The persisted top-level bindings, sorted by name.
    pub async fn vars(&self) -> Result<Vec<Var>> {
        let res = self
            .inner
            .must_ok("session.vars", Some(json!({"session": self.inner.id})))
            .await?;
        let mut out: Vec<Var> = res["vars"]
            .as_array()
            .map(|a| {
                a.iter()
                    .map(|m| Var {
                        name: m["name"].as_str().unwrap_or("").into(),
                        info: m.clone(),
                    })
                    .collect()
            })
            .unwrap_or_default();
        out.sort_by(|a, b| a.name.cmp(&b.name));
        Ok(out)
    }

    /// Clears the session scope (running runs are cancelled).
    pub async fn reset(&self) -> Result<()> {
        self.inner
            .must_ok("session.reset", Some(json!({"session": self.inner.id})))
            .await
            .map(|_| ())
    }

    /// Replaces the operation set; the scope is kept.
    pub async fn set_operations(&self, ops: Vec<Operation>) -> Result<()> {
        let s = &self.inner;
        lock(&s.st).ops = ops.iter().map(|o| (o.name.clone(), o.clone())).collect();
        let mut p = json!({"operations": ops_wire(&ops)});
        if let Some(l) = &s.limits {
            p["limits"] = Value::Object(l.clone());
        }
        s.must_ok("create", Some(p)).await.map(|_| ())
    }

    /// Ends the session and its child. Idempotent.
    pub async fn close(&self) {
        self.inner.close().await;
    }

    /// The engine child's pid and ledger entry (diagnostics).
    pub fn ledger_entry(&self) -> Entry {
        lock(&self.inner.entry).clone()
    }
}
