//! Replays `conformance/code-runtime/cases/*.json` (runtime protocol v1) from Rust: a port
//! of `conformance/code-runtime/run.mjs`. The Rust side plays the HOST: it spawns the
//! engine on the driver this crate embeds (`coderuntime::ensure_driver`, byte-identical to
//! the canonical file), writes protocol requests, answers `call`s from each case's stubs
//! and checks the replies. Runs on node and on bun when installed.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use serde_json::{Value, json};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::process::{ChildStdin, Command};
use tokio::sync::{Mutex as AsyncMutex, oneshot};

fn installed(name: &str) -> bool {
    std::process::Command::new(name)
        .arg("--version")
        .output()
        .map(|o| o.status.success())
        .unwrap_or(false)
}

/// run.mjs `match`: subset match with `$any`, `$absent`, `$re`, `$type`.
fn matches(exp: &Value, act: &Value, path: &str) -> Option<String> {
    match exp {
        Value::Object(o) => {
            if o.contains_key("$any") {
                return act.is_null().then(|| format!("{path}: expected a value"));
            }
            if o.contains_key("$absent") {
                return (!act.is_null()).then(|| format!("{path}: expected absent, got {act}"));
            }
            if let Some(re) = o.get("$re") {
                let re = regex::Regex::new(re.as_str().unwrap()).unwrap();
                return match act.as_str() {
                    Some(s) if re.is_match(s) => None,
                    _ => Some(format!("{path}: {act} !~ /{re}/")),
                };
            }
            if let Some(t) = o.get("$type") {
                let got = match act {
                    Value::String(_) => "string",
                    Value::Number(_) => "number",
                    Value::Bool(_) => "boolean",
                    _ => "object",
                };
                return (got != t.as_str().unwrap()).then(|| format!("{path}: type {got} != {t}"));
            }
            let Some(a) = act.as_object() else {
                return Some(format!("{path}: expected object, got {act}"));
            };
            for (k, v) in o {
                if let Some(e) =
                    matches(v, a.get(k).unwrap_or(&Value::Null), &format!("{path}.{k}"))
                {
                    return Some(e);
                }
            }
            None
        }
        Value::Array(e) => {
            let Some(a) = act.as_array().filter(|a| a.len() == e.len()) else {
                return Some(format!("{path}: expected array of {}, got {act}", e.len()));
            };
            e.iter()
                .zip(a)
                .enumerate()
                .find_map(|(i, (e, a))| matches(e, a, &format!("{path}[{i}]")))
        }
        Value::Number(e) => {
            (act.as_f64() != e.as_f64()).then(|| format!("{path}: expected {exp}, got {act}"))
        }
        _ => (exp != act).then(|| format!("{path}: expected {exp}, got {act}")),
    }
}

struct Host {
    stdin: AsyncMutex<Option<ChildStdin>>,
    id: AtomicI64,
    waits: Mutex<HashMap<i64, oneshot::Sender<Value>>>,
    calls: Mutex<Vec<Value>>,
    logs: Mutex<Vec<String>>,
    exited: AtomicBool,
    stubs: Value,
    child: Mutex<Option<tokio::process::Child>>,
}

impl Host {
    async fn write(&self, v: &Value) {
        let mut g = self.stdin.lock().await;
        if let Some(s) = g.as_mut() {
            let _ = s.write_all(format!("{v}\n").as_bytes()).await;
            let _ = s.flush().await;
        }
    }

    async fn send(self: &Arc<Self>, method: &str, params: Value, ms: u64) -> Value {
        let id = self.id.fetch_add(1, Ordering::SeqCst);
        let (tx, rx) = oneshot::channel();
        self.waits.lock().unwrap().insert(id, tx);
        self.write(&json!({"id": id, "method": method, "params": params}))
            .await;
        match tokio::time::timeout(Duration::from_millis(ms), rx).await {
            Ok(Ok(v)) => v,
            _ => {
                self.waits.lock().unwrap().remove(&id);
                json!({"noReply": true})
            }
        }
    }

    fn on_call(self: &Arc<Self>, call: Value) {
        self.calls.lock().unwrap().push(call.clone());
        let st = self
            .stubs
            .get(call["name"].as_str().unwrap_or(""))
            .cloned()
            .unwrap_or(json!({"echo": true}));
        let this = self.clone();
        tokio::spawn(async move {
            if let Some(d) = st["delay_ms"].as_u64() {
                tokio::time::sleep(Duration::from_millis(d)).await;
            }
            if this.exited.load(Ordering::SeqCst) {
                return;
            }
            let id = call["id"].clone();
            let msg = if let Some(e) = st.get("error") {
                json!({"id": id, "ok": false, "error": e})
            } else if st["echo"] == json!(true) {
                json!({"id": id, "ok": true, "result": call["args"]})
            } else if let Some(f) = st["format"].as_str() {
                let re = regex::Regex::new(r"\{(\w+)\}").unwrap();
                let s = re.replace_all(f, |c: &regex::Captures| match call["args"].get(&c[1]) {
                    Some(Value::String(s)) => s.clone(),
                    Some(v) => v.to_string(),
                    None => "undefined".into(),
                });
                json!({"id": id, "ok": true, "result": s})
            } else {
                json!({"id": id, "ok": true, "result": st.get("result").cloned().unwrap_or(Value::Null)})
            };
            this.write(&json!({"callResult": msg})).await;
        });
    }
}

fn start(engine: &str, driver: &Path, stubs: Value) -> Arc<Host> {
    let mut child = Command::new(engine)
        .arg(driver)
        .stdin(std::process::Stdio::piped())
        .stdout(std::process::Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .unwrap();
    let stdin = child.stdin.take();
    let stdout = child.stdout.take().unwrap();
    let h = Arc::new(Host {
        stdin: AsyncMutex::new(stdin),
        id: AtomicI64::new(1),
        waits: Mutex::default(),
        calls: Mutex::default(),
        logs: Mutex::default(),
        exited: AtomicBool::new(false),
        stubs,
        child: Mutex::new(Some(child)),
    });
    let h2 = h.clone();
    tokio::spawn(async move {
        let mut lines = BufReader::new(stdout).lines();
        while let Ok(Some(line)) = lines.next_line().await {
            let Ok(m) = serde_json::from_str::<Value>(&line) else {
                continue;
            };
            if let Some(c) = m.get("call") {
                h2.on_call(c.clone());
            } else if let Some(l) = m.get("log").and_then(Value::as_str) {
                h2.logs.lock().unwrap().push(l.to_string());
            } else if let Some(id) = m.get("id").and_then(Value::as_i64)
                && let Some(tx) = h2.waits.lock().unwrap().remove(&id)
            {
                let _ = tx.send(m);
            }
        }
        h2.exited.store(true, Ordering::SeqCst);
    });
    h
}

fn pid_alive(pid: i32) -> bool {
    // SAFETY: signal 0 only checks for existence.
    unsafe { libc::kill(pid, 0) == 0 }
}

async fn play_orphan(engine: &str, driver: &Path, orphan: &Path) -> Option<String> {
    let mut o = Command::new("node")
        .arg(orphan)
        .arg(engine)
        .arg(driver)
        .stdout(std::process::Stdio::piped())
        .spawn()
        .ok()?;
    let mut line = String::new();
    BufReader::new(o.stdout.take()?)
        .read_line(&mut line)
        .await
        .ok()?;
    let pid: i32 = line.trim().parse().ok()?;
    tokio::time::sleep(Duration::from_millis(400)).await;
    o.kill().await.ok()?;
    tokio::time::sleep(Duration::from_millis(1500)).await;
    if pid_alive(pid) {
        // SAFETY: cleanup of the child this test started.
        unsafe { libc::kill(pid, libc::SIGKILL) };
        return Some(format!("driver child {pid} survived its host being killed"));
    }
    None
}

async fn play(engine: &str, driver: &Path, orphan: &Path, case: &Value) -> Option<String> {
    if case["kind"] == "orphan" {
        return play_orphan(engine, driver, orphan).await;
    }
    let h = start(
        engine,
        driver,
        case.get("stubs").cloned().unwrap_or(json!({})),
    );
    let mut bg: HashMap<String, tokio::task::JoinHandle<Value>> = HashMap::new();
    let r = async {
        if case["setup"] != json!(false) {
            let mut p = json!({"operations": case.get("ops").cloned().unwrap_or(json!([]))});
            if let Some(l) = case.get("limits") {
                p["limits"] = l.clone();
            }
            h.send("create", p, 4000).await;
            let sessions = case.get("sessions").cloned().unwrap_or(json!(["s1"]));
            for s in sessions.as_array().unwrap() {
                h.send("session.open", json!({"session": s}), 4000).await;
            }
        }
        for (n, st) in case["steps"].as_array().unwrap().iter().enumerate() {
            let at = format!(
                "step {}{}: ",
                n + 1,
                st.get("label")
                    .and_then(Value::as_str)
                    .map(|l| format!(" ({l})"))
                    .unwrap_or_default()
            );
            let to = st["timeout_ms"].as_u64().unwrap_or(4000);
            if let Some(req) = st.get("req") {
                let (m, p) = (
                    req["method"].as_str().unwrap().to_string(),
                    req["params"].clone(),
                );
                if let Some(name) = st.get("async").and_then(Value::as_str) {
                    let h2 = h.clone();
                    bg.insert(
                        name.into(),
                        tokio::spawn(async move { h2.send(&m, p, to).await }),
                    );
                    continue;
                }
                let r = h.send(&m, p, to).await;
                if st["expect_no_reply"] == json!(true) {
                    if r.get("noReply").is_none() {
                        return Some(format!("{at}expected no reply, got {r}"));
                    }
                    continue;
                }
                if r.get("noReply").is_some() {
                    return Some(format!("{at}no reply within {to}ms"));
                }
                if let Some(e) = matches(&st["expect"], &r, "$") {
                    return Some(format!("{at}{e}  reply={r}"));
                }
            } else if let Some(name) = st.get("await").and_then(Value::as_str) {
                let r = bg.remove(name).unwrap().await.unwrap();
                if r.get("noReply").is_some() {
                    return Some(format!("{at}no reply"));
                }
                if let Some(e) = matches(&st["expect"], &r, "$") {
                    return Some(format!("{at}{e}  reply={r}"));
                }
            } else if let Some(ms) = st.get("sleep_ms").and_then(Value::as_u64) {
                tokio::time::sleep(Duration::from_millis(ms)).await;
            } else if let Some(want) = st.get("expect_calls_include") {
                let calls = h.calls.lock().unwrap().clone();
                for c in want.as_array().unwrap() {
                    if !calls.iter().any(|x| matches(c, x, "$").is_none()) {
                        return Some(format!(
                            "{at}no call matches {c}; calls={}",
                            Value::Array(calls)
                        ));
                    }
                }
            } else if let Some(want) = st.get("expect_calls_exclude") {
                let calls = h.calls.lock().unwrap().clone();
                for c in want.as_array().unwrap() {
                    if calls.iter().any(|x| matches(c, x, "$").is_none()) {
                        return Some(format!("{at}unexpected call {c}"));
                    }
                }
            } else if let Some(want) = st.get("expect_calls") {
                let calls = Value::Array(h.calls.lock().unwrap().clone());
                if let Some(e) = matches(want, &calls, "$") {
                    return Some(format!("{at}{e}"));
                }
            } else if let Some(want) = st.get("expect_logs") {
                let logs = json!(h.logs.lock().unwrap().clone());
                if let Some(e) = matches(want, &logs, "$") {
                    return Some(format!("{at}{e}"));
                }
            } else if let Some(want) = st.get("expect_logs_include") {
                let logs = h.logs.lock().unwrap().clone();
                for l in want.as_array().unwrap() {
                    if !logs.iter().any(|x| Some(x.as_str()) == l.as_str()) {
                        return Some(format!("{at}log {l} missing; logs={logs:?}"));
                    }
                }
            } else if let Some(want) = st.get("expect_logs_exclude") {
                let logs = h.logs.lock().unwrap().clone();
                for l in want.as_array().unwrap() {
                    if logs.iter().any(|x| Some(x.as_str()) == l.as_str()) {
                        return Some(format!("{at}unexpected log {l}"));
                    }
                }
            } else if st.get("stdin_close").is_some() {
                h.stdin.lock().await.take();
                tokio::time::sleep(Duration::from_millis(
                    st["exit_within_ms"].as_u64().unwrap_or(1500),
                ))
                .await;
                if !h.exited.load(Ordering::SeqCst) {
                    return Some(format!("{at}driver still running after stdin closed"));
                }
            } else {
                return Some(format!("{at}unknown step {st}"));
            }
        }
        None
    }
    .await;
    if let Some(mut c) = h.child.lock().unwrap().take() {
        let _ = c.start_kill();
    }
    r
}

async fn replay(engine: &str) -> (usize, Vec<String>) {
    let root: PathBuf = Path::new(env!("CARGO_MANIFEST_DIR")).join("../conformance/code-runtime");
    let state = std::env::temp_dir().join(format!("tn-conf-{engine}-{}", std::process::id()));
    let driver = toolnexus::coderuntime::ensure_driver(Some(&state)).unwrap();
    let mut files: Vec<PathBuf> = std::fs::read_dir(root.join("cases"))
        .unwrap()
        .flatten()
        .map(|e| e.path())
        .filter(|p| p.extension().is_some_and(|x| x == "json"))
        .collect();
    files.sort();
    let (mut pass, mut fails) = (0, Vec::new());
    for f in &files {
        let case: Value = serde_json::from_slice(&std::fs::read(f).unwrap()).unwrap();
        let name = f.file_stem().unwrap().to_string_lossy().to_string();
        match play(engine, &driver, &root.join("orphan.mjs"), &case).await {
            None => pass += 1,
            Some(e) => fails.push(format!(
                "{name} - {}: {e}",
                case["name"].as_str().unwrap_or("")
            )),
        }
    }
    let _ = std::fs::remove_dir_all(state);
    (pass, fails)
}

async fn run_engine(engine: &str) {
    if !Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../conformance/code-runtime/cases")
        .exists()
    {
        eprintln!("skip: conformance tree not in this checkout");
        return;
    }
    if !installed(engine) {
        eprintln!("skip: {engine} not installed");
        return;
    }
    if !installed("node") {
        eprintln!("skip: orphan.mjs needs node");
        return;
    }
    let (pass, fails) = replay(engine).await;
    eprintln!(
        "conformance {engine}: {pass} passed, {} failed",
        fails.len()
    );
    assert!(
        fails.is_empty(),
        "conformance on {engine}:\n{}",
        fails.join("\n")
    );
    assert_eq!(pass, 42, "expected the 42 shared cases");
}

#[tokio::test]
async fn shared_conformance_on_node() {
    run_engine("node").await;
}

#[tokio::test]
async fn shared_conformance_on_bun() {
    run_engine("bun").await;
}
