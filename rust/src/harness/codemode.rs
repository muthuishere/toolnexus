//! CodeModeClient: an OPT-IN client style where the model sees only `REPL` and
//! `Poll`. Inside REPL every tool of the wrapped toolkit is `tools.<name>(args)`, an
//! RPC (stdio JSON lines, `@@` prefix) to that toolkit's `execute`. Inner calls
//! deliberately skip client hooks and permission gating: that is the point (and the
//! reason for the trusted-mode warning). Built only on the public toolnexus API.

use std::path::Path;
use std::sync::{Arc, Mutex, Once};
use std::time::Duration;

use serde_json::{Value, json};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::process::Command;
use tokio::task::{JoinHandle, JoinSet};

use super::{HarnessError, to_stderr, warn_once};
use crate::client::{Client, ClientError, ClientOptions, Prompt, RunResult, create_client};
use crate::tool::ToolContext;
use crate::{BuiltinsConfig, Toolkit, ToolkitOptions, create_toolkit, define_tool};

/// The system prompt prefix; the wrapped toolkit's tool names are appended.
pub const PROMPT: &str = "You have two tools. REPL runs JavaScript (Node): every available capability is a function tools.<name>(args) returning a string; use await, Promise.all for parallel calls, log(...) to print. Set detach=true to run long work in the background, then call Poll to collect the output. Only what you log is returned to you. Available tools: ";

pub(crate) const WARNING: &str = "toolnexus/codemode: trusted mode - calls made inside REPL scripts do not pass BeforeTool/AfterTool or permission gating; only the outer REPL call does. Set acknowledge_trusted to silence.";

const PRELUDE: &str = "const rl=require('readline').createInterface({input:process.stdin});let id=0;const pend={};
rl.on('line',l=>{const m=JSON.parse(l);pend[m.id](m.result);delete pend[m.id]});
const tools=new Proxy({},{get:(_,n)=>a=>new Promise(r=>{const i=++id;pend[i]=r;console.log('@@'+JSON.stringify({id:i,name:n,args:a||{}}))})});
const log=(...a)=>console.log(a.map(x=>typeof x==='string'?x:JSON.stringify(x)).join(' '));";

static WARNED: Once = Once::new();

#[derive(Clone)]
pub struct CodeModeOptions {
    /// Base client options. `system_prompt` is owned by this style and overwritten.
    pub client: ClientOptions,
    /// The real toolkit exposed inside the REPL (MCP, skills, builtins, ...).
    pub tools: Arc<Toolkit>,
    /// The JS runtime binary; empty ⇒ `node`.
    pub node: String,
    /// Caps one script; zero ⇒ 120 s. On expiry the child process is killed.
    pub script_timeout: Duration,
    /// Silences the one-time trusted-mode warning on stderr.
    pub acknowledge_trusted: bool,
}

impl CodeModeOptions {
    pub fn new(tools: Arc<Toolkit>) -> Self {
        Self {
            client: ClientOptions::default(),
            tools,
            node: String::new(),
            script_timeout: Duration::ZERO,
            acknowledge_trusted: false,
        }
    }
}

pub struct CodeModeClient {
    client: Client,
    front: Toolkit,
}

#[derive(Default)]
struct State {
    next: usize,
    events: Vec<(usize, String)>,
    handles: Vec<JoinHandle<()>>,
}

impl CodeModeClient {
    pub async fn new(o: CodeModeOptions) -> Result<Self, HarnessError> {
        warn_once(&WARNED, o.acknowledge_trusted, WARNING, to_stderr);
        let node = if o.node.is_empty() {
            "node".to_string()
        } else {
            o.node.clone()
        };
        if !look_path(&node) {
            return Err(HarnessError::RuntimeNotFound(node));
        }
        let limit = if o.script_timeout.is_zero() {
            Duration::from_secs(120)
        } else {
            o.script_timeout
        };
        let state = Arc::new(Mutex::new(State::default()));
        let inner = o.tools.clone();

        let (st, tk) = (state.clone(), inner.clone());
        let repl = define_tool(
            "REPL",
            "Run JavaScript. Every capability is tools.<name>(args). detach=true runs in the background; collect with Poll.",
            Some(json!({"type":"object","required":["code"],"properties":{
                "code":{"type":"string"},"detach":{"type":"boolean"}}})),
            move |a: Value, _ctx| {
                let (st, tk, node) = (st.clone(), tk.clone(), node.clone());
                async move {
                    let code = match &a["code"] {
                        Value::String(s) => s.clone(),
                        other => other.to_string(),
                    };
                    if a["detach"].as_bool().unwrap_or(false) {
                        let id = {
                            let mut s = st.lock().unwrap();
                            s.next += 1;
                            s.next
                        };
                        let st2 = st.clone();
                        let h = tokio::spawn(async move {
                            let out = run_script(tk, node, code, limit).await;
                            st2.lock().unwrap().events.push((id, out));
                        });
                        st.lock().unwrap().handles.push(h);
                        return Ok::<_, String>(format!("script {id} detached; call Poll"));
                    }
                    Ok(run_script(tk, node, code, limit).await)
                }
            },
        );
        let st = state.clone();
        let poll = define_tool(
            "Poll",
            "Wait for detached scripts to finish and return their output.",
            Some(json!({"type":"object","properties":{}})),
            move |_a: Value, _ctx| {
                let st = st.clone();
                async move {
                    let hs: Vec<_> = std::mem::take(&mut st.lock().unwrap().handles);
                    for h in hs {
                        let _ = h.await;
                    }
                    let evs = std::mem::take(&mut st.lock().unwrap().events);
                    if evs.is_empty() {
                        return Ok::<_, String>("(no pending events)".to_string());
                    }
                    Ok(evs
                        .iter()
                        .map(|(i, o)| format!("script {i}: {o}"))
                        .collect::<Vec<_>>()
                        .join("\n"))
                }
            },
        );
        let front = create_toolkit(ToolkitOptions {
            builtins: Some(BuiltinsConfig::off()),
            extra_tools: vec![repl, poll],
            ..Default::default()
        })
        .await?;
        let names: Vec<String> = inner.tools().into_iter().map(|t| t.name).collect();
        let mut co = o.client;
        co.system_prompt = format!("{PROMPT}{}", names.join(", "));
        Ok(Self {
            client: create_client(co),
            front,
        })
    }

    pub async fn run(&self, prompt: impl Into<Prompt>) -> Result<RunResult, ClientError> {
        self.client.run(prompt, &self.front).await
    }

    /// The names of the tools the model is offered (always `REPL` and `Poll`).
    pub fn tool_names(&self) -> Vec<String> {
        self.front.tools().into_iter().map(|t| t.name).collect()
    }
}

/// Run one script in a fresh node child; serve its `tools.<name>` RPCs; kill it on timeout.
async fn run_script(tk: Arc<Toolkit>, node: String, code: String, limit: Duration) -> String {
    let src = format!(
        "{PRELUDE}(async()=>{{{code}\n}})().then(()=>process.exit(0)).catch(e=>{{console.log('error: '+(e&&e.message||e));process.exit(1)}})"
    );
    let mut child = match Command::new(&node)
        .arg("-e")
        .arg(src)
        .stdin(std::process::Stdio::piped())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .kill_on_drop(true)
        .spawn()
    {
        Ok(c) => c,
        Err(e) => return format!("error: {e}"),
    };
    let stdin = Arc::new(tokio::sync::Mutex::new(child.stdin.take().unwrap()));
    let stdout = child.stdout.take().unwrap();
    let stderr = child.stderr.take().unwrap();
    let out = Arc::new(Mutex::new(String::new()));

    let o2 = out.clone();
    let err_task = tokio::spawn(async move {
        let mut lines = BufReader::new(stderr).lines();
        while let Ok(Some(l)) = lines.next_line().await {
            let mut o = o2.lock().unwrap();
            o.push_str(&l);
            o.push('\n');
        }
    });

    let o3 = out.clone();
    let serve = async {
        let mut lines = BufReader::new(stdout).lines();
        let mut rpcs = JoinSet::new(); // dropped (aborted) if the script is cut short
        while let Ok(Some(l)) = lines.next_line().await {
            if let Some(rest) = l.strip_prefix("@@") {
                let rpc: Value = serde_json::from_str(rest).unwrap_or(Value::Null);
                let (tk, stdin) = (tk.clone(), stdin.clone());
                rpcs.spawn(async move {
                    let name = rpc["name"].as_str().unwrap_or("").to_string();
                    let args = match &rpc["args"] {
                        Value::Object(_) => rpc["args"].clone(),
                        _ => json!({}),
                    };
                    let r = tk.execute(&name, args, ToolContext::default()).await;
                    let txt = if r.is_error {
                        format!("error: {}", r.output)
                    } else {
                        r.output
                    };
                    let msg = json!({"id": rpc["id"], "result": txt}).to_string();
                    let _ = stdin
                        .lock()
                        .await
                        .write_all(format!("{msg}\n").as_bytes())
                        .await;
                });
                continue;
            }
            let mut o = o3.lock().unwrap();
            o.push_str(&l);
            o.push('\n');
        }
    };

    let timed_out = tokio::time::timeout(limit, serve).await.is_err();
    let status = if timed_out {
        let _ = child.kill().await; // kills and reaps: no orphan node
        None
    } else {
        Some(child.wait().await)
    };
    let _ = err_task.await;
    let mut text = out.lock().unwrap().clone();
    match status {
        None => text.push_str("error: script timed out\n"),
        Some(Ok(s)) if !s.success() && text.is_empty() => text.push_str(&format!("error: {s}\n")),
        Some(Err(e)) if text.is_empty() => text.push_str(&format!("error: {e}\n")),
        _ => {}
    }
    text.trim().to_string()
}

fn is_file(p: &Path) -> bool {
    p.is_file()
}

fn look_path(cmd: &str) -> bool {
    let p = Path::new(cmd);
    if p.is_absolute() || cmd.contains('/') || cmd.contains('\\') {
        return is_file(p);
    }
    let Some(paths) = std::env::var_os("PATH") else {
        return false;
    };
    std::env::split_paths(&paths).any(|dir| {
        is_file(&dir.join(cmd)) || (cfg!(windows) && is_file(&dir.join(format!("{cmd}.exe"))))
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn warning_prints_once_and_acknowledge_silences() {
        let once = Once::new();
        let n = std::cell::Cell::new(0);
        warn_once(&once, true, WARNING, |_| n.set(n.get() + 1));
        assert_eq!(n.get(), 0);
        warn_once(&once, false, WARNING, |m| {
            assert!(m.starts_with("toolnexus/codemode: trusted mode"));
            n.set(n.get() + 1)
        });
        warn_once(&once, false, WARNING, |_| n.set(n.get() + 1));
        assert_eq!(n.get(), 1);
    }

    #[test]
    fn look_path_finds_sh_not_nonsense() {
        assert!(look_path("sh") || cfg!(windows));
        assert!(!look_path("definitely-not-a-runtime-xyz"));
    }
}
