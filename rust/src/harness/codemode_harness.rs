//! The codemode harness adapter (SPEC §8D.2): the model sees only `REPL` and `Poll`.
//! Inside `REPL` every tool of the host's toolkit is an async function `ops.<name>(args)`;
//! scripts keep their top-level declarations between calls, can fan out with
//! `Promise.all` and can be detached and collected with `Poll`.
//!
//! It is a [`Harness`] over a [`CodeRuntime`] (node or bun, one shared protocol-v1
//! driver), registered as `"codemode"`. It never replaces the host's hooks or system
//! prompt. Scripts run with the engine's full authority (node and bun are not sandboxes).
//! Mirrors `golang/harness/codemode`.
//!
//! ```ignore
//! let h = CodemodeHarness::new(CodemodeOptions { inner_hooks: true, hooks: Some(host_hooks),
//!     acknowledge_trusted: true, ..Default::default() })?;
//! let client = client.with_harness(Arc::new(h));
//! // ... client.close().await kills the engine children
//! ```

use std::any::Any;
use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, Once};
use std::time::Duration;

use serde_json::{Value, json};
use tokio::sync::Mutex as AsyncMutex;
use tokio_util::sync::CancellationToken;

use super::{ClientOverrides, Harness, HarnessConfig, HarnessError};
use crate::client::{AfterToolEvent, BeforeToolEvent, BoxFuture, Hooks};
use crate::coderuntime::{
    CallInfo, CodeRuntime, CodeRuntimeError, Config, Operation, RunOptions, RunResult, Session,
    SessionOptions, sweep_quiet,
};
use crate::tool::{Tool, ToolContext, ToolResult};
use crate::toolkit::Toolkit;

static WARNED: Once = Once::new();

/// Configures [`CodemodeHarness`].
#[derive(Clone, Default)]
pub struct CodemodeOptions {
    /// Selects the engine: "node", "bun" or "auto" (node, then bun; default).
    pub runtime: String,
    /// Caps one script (default 120s). The clock pauses while a waiting operation is
    /// outstanding; a host watchdog enforces it even on a synchronous infinite loop by
    /// killing the engine child.
    pub script_timeout: Option<Duration>,
    /// Silences the one-time trusted-mode warning.
    pub acknowledge_trusted: bool,
    /// Routes every inner `ops` call through `hooks.before_tool`/`after_tool` (and so the
    /// host's permission gate), with the REPL call as `parent_id`. Off by default: inner
    /// calls then run the toolkit directly with no hook overhead.
    pub inner_hooks: bool,
    /// The host's hooks, used for inner calls when `inner_hooks` is on. (A harness is not
    /// handed the host's hooks, so pass the same set you gave the client.)
    pub hooks: Option<Hooks>,
    /// When set, lets the system prompt list the available operations; without it the list
    /// is carried by the REPL tool description, built per run from the toolkit the loop
    /// hands over.
    pub tools: Option<Toolkit>,
    /// A suggested turn cap, used only when the host left `max_turns` at 0.
    pub max_turns: usize,
    /// Overrides the toolnexus state directory (driver copy, process ledger).
    pub state_dir: Option<PathBuf>,
    /// Overrides the engine binary (a name or path) for the selected engine; the version
    /// check still applies.
    pub command: Option<String>,
    /// Injects a ready runtime instead of resolving one (`runtime` is then ignored).
    pub code_runtime: Option<CodeRuntime>,
}

#[derive(Default)]
struct State {
    base: Option<Toolkit>,
    tools: HashMap<String, Tool>,
    op_key: String,
    sess: Option<Session>,
    pending: Vec<String>,
    /// The output of a detach=true script that completed before the engine could hand
    /// back a handle; Poll delivers it like any other.
    finished: HashMap<String, String>,
    inner: i64,
    closed: bool,
}

struct Inner {
    o: CodemodeOptions,
    rt: CodeRuntime,
    own_rt: bool,
    st: Mutex<State>,
    open: AsyncMutex<()>,
}

/// The codemode [`Harness`]. Cheap to clone (shared state).
#[derive(Clone)]
pub struct CodemodeHarness {
    inner: Arc<Inner>,
}

pub(crate) fn factory(cfg: Option<&HarnessConfig>) -> Result<Arc<dyn Harness>, HarnessError> {
    let o = match cfg {
        None => CodemodeOptions::default(),
        Some(c) => {
            let any: &(dyn Any + Send + Sync) = c.as_ref();
            any.downcast_ref::<CodemodeOptions>()
                .cloned()
                .ok_or_else(|| {
                    HarnessError::Invalid("codemode: config must be CodemodeOptions".into())
                })?
        }
    };
    Ok(Arc::new(CodemodeHarness::new(o)?))
}

fn lock(m: &Mutex<State>) -> std::sync::MutexGuard<'_, State> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

impl CodemodeHarness {
    /// Builds the adapter. The engine is resolved and version-checked here, so a missing
    /// or too-old node/bun fails now with [`HarnessError::Runtime`], not on the model's
    /// first call. The child itself is spawned on the first REPL call. A quiet sweep kills
    /// children left by dead hosts.
    pub fn new(o: CodemodeOptions) -> Result<CodemodeHarness, HarnessError> {
        if !o.acknowledge_trusted {
            WARNED.call_once(|| {
                let mut msg = String::from(
                    "toolnexus/codemode: trusted mode - scripts run in node/bun with full authority",
                );
                if o.inner_hooks {
                    msg += "; inner ops calls pass before_tool/after_tool (inner_hooks)";
                } else {
                    msg += "; calls made inside REPL scripts do not pass before_tool/after_tool or permission gating, only the outer REPL call does (set inner_hooks to route them)";
                }
                eprintln!("{msg}. Set acknowledge_trusted to silence.");
            });
        }
        let (rt, own_rt) = match &o.code_runtime {
            Some(rt) => (rt.clone(), false),
            None => {
                let cfg = Config {
                    state_dir: o.state_dir.clone(),
                    default_timeout: o.script_timeout,
                    command: o.command.clone(),
                    ..Default::default()
                };
                let rt = CodeRuntime::new(&o.runtime, cfg).map_err(|e| match e {
                    CodeRuntimeError::Unavailable(u) => HarnessError::Runtime(u),
                    other => HarnessError::Invalid(other.to_string()),
                })?;
                sweep_quiet(o.state_dir.as_deref());
                (rt, true)
            }
        };
        let h = CodemodeHarness {
            inner: Arc::new(Inner {
                rt,
                own_rt,
                st: Mutex::new(State::default()),
                open: AsyncMutex::new(()),
                o,
            }),
        };
        if let Some(tk) = h.inner.o.tools.clone() {
            h.inner.set_base(&tk);
        }
        Ok(h)
    }

    /// The resolved engine, for diagnostics.
    pub fn runtime(&self) -> &CodeRuntime {
        &self.inner.rt
    }
}

/// Renders one operation as `name({a, b?}) - first line of the description`.
fn signature(t: &Tool) -> String {
    let props = t.input_schema["properties"].as_object();
    let req: Vec<&str> = t.input_schema["required"]
        .as_array()
        .map(|a| a.iter().filter_map(Value::as_str).collect())
        .unwrap_or_default();
    let mut keys: Vec<&String> = props.map(|p| p.keys().collect()).unwrap_or_default();
    keys.sort();
    let mut parts: Vec<String> = keys
        .iter()
        .filter(|k| req.contains(&k.as_str()))
        .map(|k| k.to_string())
        .collect();
    parts.extend(
        keys.iter()
            .filter(|k| !req.contains(&k.as_str()))
            .map(|k| format!("{k}?")),
    );
    let mut s = format!("{}({{{}}})", t.name, parts.join(", "));
    let d = first_line(&t.description);
    if !d.is_empty() {
        s += " - ";
        s += &d;
    }
    s
}

fn first_line(s: &str) -> String {
    let s = s.trim();
    let s = s.split('\n').next().unwrap_or("");
    if s.len() > 100 {
        let mut cut = 100;
        while !s.is_char_boundary(cut) {
            cut -= 1;
        }
        format!("{}...", &s[..cut])
    } else {
        s.to_string()
    }
}

const PROMPT_TEXT: &str = "You have two tools: REPL and Poll. REPL runs JavaScript (node or bun). Every capability is an async function ops.<name>(args) that returns a string; use await, and Promise.all to run calls in parallel. Top-level const, let and function declarations persist between REPL calls. print(...) prints a line; the value of the last expression is returned too. Set detach=true to run long work in the background, then call Poll to collect its output. A run that throws returns \"error: <message>\".";

impl Inner {
    fn set_base(&self, tk: &Toolkit) {
        let m: HashMap<String, Tool> = tk
            .tools()
            .into_iter()
            .filter(|t| t.name != "REPL" && t.name != "Poll")
            .map(|t| (t.name.clone(), t))
            .collect();
        let mut st = lock(&self.st);
        st.base = Some(tk.clone());
        st.tools = m;
    }

    fn op_list(&self) -> String {
        let st = lock(&self.st);
        let mut ts: Vec<&Tool> = st.tools.values().collect();
        ts.sort_by(|a, b| a.name.cmp(&b.name));
        ts.iter()
            .map(|t| format!("- ops.{}", signature(t)))
            .collect::<Vec<_>>()
            .join("\n")
    }

    fn names(st: &State) -> Vec<String> {
        let mut n: Vec<String> = st.tools.keys().cloned().collect();
        n.sort();
        n
    }

    fn ops(self: &Arc<Self>, st: &State) -> Vec<Operation> {
        Self::names(st)
            .into_iter()
            .map(|n| {
                let t = &st.tools[&n];
                let this = self.clone();
                let name = n.clone();
                Operation {
                    name: n,
                    description: t.description.clone(),
                    schema: Some(t.input_schema.clone()),
                    waiting: false,
                    handler: Arc::new(move |cancel, info, args| {
                        let (this, name) = (this.clone(), name.clone());
                        Box::pin(async move { this.run_op(cancel, info, &name, args).await })
                    }),
                }
            })
            .collect()
    }

    /// The live session, opening it (or reopening after a lost one) and teaching it the
    /// current operation set.
    async fn session(self: &Arc<Self>) -> Result<Session, String> {
        let _g = self.open.lock().await;
        let (key, ops, existing, known_key) = {
            let st = lock(&self.st);
            if st.closed {
                return Err("codemode: harness is closed".into());
            }
            (
                Self::names(&st).join("\0"),
                self.ops(&st),
                st.sess.clone(),
                st.op_key.clone(),
            )
        };
        match existing {
            None => {
                let s = self
                    .rt
                    .open(ops, SessionOptions::default())
                    .await
                    .map_err(|e| e.to_string())?;
                let mut st = lock(&self.st);
                st.sess = Some(s.clone());
                st.op_key = key;
                Ok(s)
            }
            Some(s) => {
                if key != known_key {
                    s.set_operations(ops).await.map_err(|e| e.to_string())?;
                    lock(&self.st).op_key = key;
                }
                Ok(s)
            }
        }
    }

    async fn drop_session(&self, lost: &Session) {
        {
            let mut st = lock(&self.st);
            if st.sess.as_ref().is_some_and(|s| s.id() == lost.id()) {
                st.sess = None;
                st.pending.clear();
            }
        }
        lost.close().await;
    }

    /// Runs one operation: through the host's hooks when `inner_hooks` is on, directly on
    /// the toolkit otherwise.
    async fn run_op(
        self: &Arc<Self>,
        cancel: CancellationToken,
        info: CallInfo,
        name: &str,
        args: Value,
    ) -> Result<Value, String> {
        let (base, tool) = {
            let st = lock(&self.st);
            (st.base.clone(), st.tools.get(name).cloned())
        };
        let Some(base) = base else {
            return Err(format!("operation {name:?}: no toolkit"));
        };
        let res = match (&self.o.hooks, self.o.inner_hooks) {
            (Some(h), true) => {
                self.via_hooks(h, &base, &cancel, tool.as_ref(), name, args, &info.tag)
                    .await?
            }
            _ => {
                let ctx = ToolContext {
                    cancel,
                    ..Default::default()
                };
                base.execute(name, args, ctx).await
            }
        };
        if res.is_error {
            return Err(res.output);
        }
        Ok(Value::String(res.output))
    }

    #[allow(clippy::too_many_arguments)]
    async fn via_hooks(
        &self,
        h: &Hooks,
        base: &Toolkit,
        cancel: &CancellationToken,
        tool: Option<&Tool>,
        name: &str,
        mut args: Value,
        parent: &str,
    ) -> Result<ToolResult, String> {
        let parent = if parent.is_empty() { "repl" } else { parent };
        let id = {
            let mut st = lock(&self.st);
            st.inner += 1;
            format!("{parent}.{}", st.inner)
        };
        if let Some(bt) = &h.before_tool {
            let ov = bt(BeforeToolEvent {
                name: name.into(),
                args: args.clone(),
                id: id.clone(),
                parent_id: parent.into(),
                turn: 0,
                hints: tool.and_then(|t| t.hints),
            })
            .await?;
            if let Some(ov) = ov {
                if let Some(r) = ov.result {
                    return Ok(r); // denied or answered by the gate; after_tool does not run
                }
                if let Some(a) = ov.args {
                    args = a;
                }
            }
        }
        let ctx = ToolContext {
            cancel: cancel.clone(),
            call_id: Some(id.clone()),
            ..Default::default()
        };
        let mut res = base.execute(name, args.clone(), ctx).await;
        if let Some(at) = &h.after_tool {
            let ov = at(AfterToolEvent {
                name: name.into(),
                args,
                result: res.clone(),
                id,
                parent_id: parent.into(),
                turn: 0,
            })
            .await?;
            if let Some(r) = ov.and_then(|o| o.result) {
                res = r;
            }
        }
        Ok(res)
    }

    fn repl_tool(self: &Arc<Self>) -> Tool {
        let mut desc = String::from(
            "Run JavaScript. Every capability is ops.<name>(args); declarations persist between calls. detach=true runs in the background; collect with Poll.",
        );
        if self.o.tools.is_none() && !lock(&self.st).tools.is_empty() {
            desc += " Operations:\n";
            desc += &self.op_list();
        }
        let this = self.clone();
        super::custom_tool(
            "REPL",
            &desc,
            json!({"type": "object", "required": ["code"], "properties": {
                "code": {"type": "string"}, "detach": {"type": "boolean"}}}),
            move |a, ctx| {
                let this = this.clone();
                async move { this.exec_repl(a, ctx).await }
            },
        )
    }

    async fn exec_repl(self: &Arc<Self>, args: Value, tc: ToolContext) -> ToolResult {
        let code = match &args["code"] {
            Value::String(s) => s.clone(),
            Value::Null => "<nil>".into(),
            other => other.to_string(),
        };
        let detach = args["detach"].as_bool().unwrap_or(false);
        let s = match self.session().await {
            Ok(s) => s,
            Err(e) => return ToolResult::error(format!("error: {e}")),
        };
        let opts = RunOptions {
            timeout: self.o.script_timeout,
            detach,
            tag: tc.call_id.clone().unwrap_or_default(),
            ..Default::default()
        };
        let res = match s.run(&tc.cancel, &code, opts).await {
            Ok(r) => r,
            Err(CodeRuntimeError::SessionLost {
                reason, timeout, ..
            }) => {
                self.drop_session(&s).await;
                let msg = if timeout {
                    format!("error: script timed out ({reason})")
                } else {
                    format!("error: {reason}")
                };
                return ToolResult::error(format!("{msg}; the session state was lost"));
            }
            Err(CodeRuntimeError::Cancelled) => return ToolResult::error("[cancelled]"),
            Err(_) if tc.cancel.is_cancelled() => return ToolResult::error("[cancelled]"),
            Err(e) => return ToolResult::error(format!("error: {e}")),
        };
        if detach {
            let mut st = lock(&self.st);
            st.pending.push(res.handle.clone());
            if !res.detached {
                st.finished.insert(res.handle.clone(), format(&res));
            }
            return ToolResult::ok(format!("script {} detached; call Poll", res.handle));
        }
        let out = format(&res);
        if res.status != "done" {
            ToolResult::error(out)
        } else {
            ToolResult::ok(out)
        }
    }

    fn poll_tool(self: &Arc<Self>) -> Tool {
        let this = self.clone();
        super::custom_tool(
            "Poll",
            "Wait for detached scripts to finish and return their output.",
            json!({"type": "object", "properties": {
                "handle": {"type": "string", "description": "one script (default: all detached scripts)"},
                "wait": {"type": "boolean", "description": "wait for completion (default true); false returns what is available now"}}}),
            move |a, ctx| {
                let this = this.clone();
                async move { this.exec_poll(a, ctx).await }
            },
        )
    }

    fn forget(&self, h: &str) {
        lock(&self.st).pending.retain(|x| x != h);
    }

    async fn exec_poll(self: &Arc<Self>, args: Value, tc: ToolContext) -> ToolResult {
        let (s, mut handles) = {
            let st = lock(&self.st);
            (st.sess.clone(), st.pending.clone())
        };
        if let Some(h) = args["handle"].as_str().filter(|h| !h.is_empty()) {
            handles = vec![h.to_string()];
        }
        let wait = args["wait"].as_bool().unwrap_or(true);
        if handles.is_empty() {
            return ToolResult::ok("(no pending events)");
        }
        let mut lines: Vec<String> = Vec::new();
        for h in handles {
            let fin = lock(&self.st).finished.remove(&h);
            if let Some(out) = fin {
                self.forget(&h);
                lines.push(format!("script {h}: {out}"));
                continue;
            }
            let Some(s) = s.as_ref() else {
                self.forget(&h);
                continue;
            };
            let r: Option<RunResult> = loop {
                let w = if wait {
                    Duration::from_secs(5)
                } else {
                    Duration::ZERO
                };
                match s.poll(&h, w).await {
                    Ok(r) => {
                        if r.done || !wait {
                            break Some(r);
                        }
                    }
                    Err(CodeRuntimeError::SessionLost { reason, .. }) => {
                        self.drop_session(s).await;
                        return ToolResult::error(format!(
                            "error: {reason}; the session state was lost"
                        ));
                    }
                    Err(e) => {
                        if tc.cancel.is_cancelled() {
                            return ToolResult::error("[cancelled]");
                        }
                        lines.push(format!("script {h}: error: {e}"));
                        self.forget(&h);
                        break None;
                    }
                }
            };
            let Some(r) = r else { continue };
            if !r.done {
                // wait=false peek at a script still running
                if !r.events.is_empty() {
                    lines.push(format!("script {h} (running): {}", r.events.join("\n")));
                }
                continue;
            }
            self.forget(&h);
            lines.push(format!("script {h}: {}", format_poll(r)));
        }
        if lines.is_empty() {
            return ToolResult::ok("(no pending events)");
        }
        ToolResult::ok(lines.join("\n"))
    }
}

fn format(r: &RunResult) -> String {
    let mut b = String::new();
    for e in &r.events {
        b += e;
        b.push('\n');
    }
    match r.status.as_str() {
        "done" => match &r.value {
            Value::Null => {}
            Value::String(s) => {
                b += s;
                b.push('\n');
            }
            v => {
                b += &v.to_string();
                b.push('\n');
            }
        },
        "check" => {
            b += "error: check failed\n";
            for d in &r.diagnostics {
                b += &d.to_string();
                b.push('\n');
            }
        }
        "timeout" => b += "error: script timed out\n",
        "cancelled" => b += "error: cancelled\n",
        _ => {
            let msg = if r.error.is_empty() {
                &r.status
            } else {
                &r.error
            };
            b += &format!("error: {msg}\n");
        }
    }
    let out = b.trim();
    if out.is_empty() {
        "(no output)".into()
    } else {
        out.to_string()
    }
}

fn format_poll(mut r: RunResult) -> String {
    r.done = true;
    if r.status != "done" && r.error.is_empty() {
        r.error = r.status.clone();
    }
    format(&r)
}

impl Harness for CodemodeHarness {
    /// The model sees `REPL` and `Poll` only; `base`'s tools become operations inside
    /// scripts. `base` is not modified.
    fn tools(&self, base: &Toolkit) -> Toolkit {
        self.inner.set_base(base);
        let out = base.map_tools(|_| None);
        out.register([self.inner.repl_tool(), self.inner.poll_tool()]);
        out
    }

    /// Appended to the host's prompt, never replacing it.
    fn prompt(&self, base: &str) -> String {
        let mut p = PROMPT_TEXT.to_string();
        if self.inner.o.tools.is_some() {
            p += "\n\nOperations:\n";
            p += &self.inner.op_list();
        }
        if base.is_empty() {
            p
        } else {
            format!("{base}\n\n{p}")
        }
    }

    /// Codemode adds none (inner hooks use `CodemodeOptions::hooks`).
    fn hooks(&self) -> Option<Hooks> {
        None
    }

    fn client_overrides(&self) -> Option<ClientOverrides> {
        Some(ClientOverrides {
            max_turns: self.inner.o.max_turns,
            ..Default::default()
        })
    }

    /// Kills the engine children and releases the runtime. Idempotent.
    fn close(&self) -> BoxFuture<Result<(), String>> {
        let inner = self.inner.clone();
        Box::pin(async move {
            let sess = {
                let mut st = lock(&inner.st);
                if st.closed {
                    return Ok(());
                }
                st.closed = true;
                st.sess.take()
            };
            if let Some(s) = sess {
                s.close().await;
            }
            if inner.own_rt {
                inner.rt.close().await.map_err(|e| e.to_string())?;
            }
            Ok(())
        })
    }
}
