//! FreehandClient: an OPT-IN client style modelled on Microsoft's FreeHand: a tiny
//! prompt, one shell tool, and a tool that lets the model prune its own history.
//! Pruning stubs OLD tool outputs through the `before_llm` hook (content only, so no
//! tool call is ever orphaned); the system/tools prefix and the last turn are untouched.
//! No compaction, no stop-recovery.

use std::path::PathBuf;
use std::sync::{Arc, Mutex, Once};
use std::time::Duration;

use serde_json::{Value, json};
use tokio::io::AsyncReadExt;
use tokio::process::Command;

use super::{HarnessError, to_stderr, warn_once};
use crate::client::{
    BeforeLlmEvent, Client, ClientError, ClientOptions, Hooks, LlmOverride, Prompt, RunResult,
    create_client,
};
use crate::{BuiltinsConfig, Toolkit, ToolkitOptions, create_toolkit, define_tool};

/// Describes only how the runtime works.
pub const PROMPT: &str = "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with prune=true to replace it with a stub. Work until the task is done, then answer briefly.";

pub(crate) const WARNING: &str = "toolnexus/freehand: trusted mode - automatic compaction and stop-recovery are off; the model manages its own context. Set acknowledge_trusted to silence.";

/// What a pruned tool output is replaced with.
pub const PRUNED_STUB: &str = "[pruned by model]";

static WARNED: Once = Once::new();

#[derive(Clone, Default)]
pub struct FreehandOptions {
    /// Base client options (model, endpoint, key, ...). `system_prompt` and `hooks`
    /// are owned by this style and overwritten.
    pub client: ClientOptions,
    /// The interpreter; empty ⇒ `["bash", "-lc"]`.
    pub shell: Vec<String>,
    /// Working directory for commands.
    pub dir: Option<PathBuf>,
    /// Silences the one-time trusted-mode warning on stderr.
    pub acknowledge_trusted: bool,
}

pub struct FreehandClient {
    client: Client,
    tk: Toolkit,
}

impl FreehandClient {
    pub async fn new(o: FreehandOptions) -> Result<Self, HarnessError> {
        warn_once(&WARNED, o.acknowledge_trusted, WARNING, to_stderr);
        let shell = if o.shell.is_empty() {
            vec!["bash".to_string(), "-lc".to_string()]
        } else {
            o.shell.clone()
        };
        let dir = o.dir.clone();
        let pruned = Arc::new(Mutex::new(false));
        let tk = create_toolkit(ToolkitOptions {
            builtins: Some(BuiltinsConfig::off()),
            ..Default::default()
        })
        .await?;
        let bash = define_tool(
            "bash",
            "Run a shell command; returns combined stdout/stderr.",
            Some(json!({"type":"object","required":["command"],"properties":{
                "command":{"type":"string"},"timeout_seconds":{"type":"number"}}})),
            move |a: Value, _ctx| {
                let (shell, dir) = (shell.clone(), dir.clone());
                async move {
                    let secs = a["timeout_seconds"]
                        .as_f64()
                        .filter(|v| *v > 0.0)
                        .unwrap_or(120.0);
                    let command = match &a["command"] {
                        Value::String(s) => s.clone(),
                        other => other.to_string(),
                    };
                    Ok::<_, String>(run_shell(&shell, dir.as_ref(), &command, secs).await)
                }
            },
        );
        let p = pruned.clone();
        let history = define_tool(
            "history",
            "Prune stale tool output from your own context (prune=true).",
            Some(json!({"type":"object","properties":{"prune":{"type":"boolean"}}})),
            move |_a: Value, _ctx| {
                let p = p.clone();
                async move {
                    *p.lock().unwrap() = true;
                    Ok::<_, String>("ok: older tool output will be stubbed".to_string())
                }
            },
        );
        tk.register([bash, history]);

        let mut co = o.client;
        co.system_prompt = PROMPT.to_string();
        let p = pruned;
        co.hooks = Hooks {
            before_llm: Some(Arc::new(move |ev: BeforeLlmEvent| {
                let on = *p.lock().unwrap();
                Box::pin(async move {
                    if !on {
                        return Ok(None);
                    }
                    Ok(Some(LlmOverride {
                        messages: Some(prune_messages(ev.messages)),
                        ..Default::default()
                    }))
                })
            })),
            ..Default::default()
        };
        Ok(Self {
            client: create_client(co),
            tk,
        })
    }

    pub async fn run(&self, prompt: impl Into<Prompt>) -> Result<RunResult, ClientError> {
        self.client.run(prompt, &self.tk).await
    }

    /// The names of the tools the model is offered.
    pub fn tool_names(&self) -> Vec<String> {
        self.tk.tools().into_iter().map(|t| t.name).collect()
    }
}

/// Stub the content of every tool message except the last two messages.
pub(crate) fn prune_messages(messages: Vec<Value>) -> Vec<Value> {
    let n = messages.len();
    messages
        .into_iter()
        .enumerate()
        .map(|(i, mut m)| {
            if m["role"] == "tool" && i + 2 < n {
                m["content"] = json!(PRUNED_STUB);
            }
            m
        })
        .collect()
}

async fn run_shell(shell: &[String], dir: Option<&PathBuf>, command: &str, secs: f64) -> String {
    let mut cmd = Command::new(&shell[0]);
    cmd.args(&shell[1..])
        .arg(command)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .kill_on_drop(true);
    if let Some(d) = dir {
        cmd.current_dir(d);
    }
    let mut child = match cmd.spawn() {
        Ok(c) => c,
        Err(e) => return format!("\n[exit: {e}]"),
    };
    let out = Arc::new(Mutex::new(Vec::<u8>::new()));
    let mut readers = Vec::new();
    for s in [
        child
            .stdout
            .take()
            .map(|r| Box::new(r) as Box<dyn tokio::io::AsyncRead + Send + Unpin>),
        child
            .stderr
            .take()
            .map(|r| Box::new(r) as Box<dyn tokio::io::AsyncRead + Send + Unpin>),
    ]
    .into_iter()
    .flatten()
    {
        let out = out.clone();
        readers.push(tokio::spawn(async move {
            let (mut s, mut buf) = (s, [0u8; 8192]);
            while let Ok(n) = s.read(&mut buf).await {
                if n == 0 {
                    break;
                }
                out.lock().unwrap().extend_from_slice(&buf[..n]);
            }
        }));
    }
    let waited = tokio::time::timeout(Duration::from_secs_f64(secs), child.wait()).await;
    let status = match waited {
        Ok(r) => Some(r),
        Err(_) => {
            let _ = child.kill().await;
            None
        }
    };
    for r in readers {
        let _ = r.await;
    }
    let text = String::from_utf8_lossy(&out.lock().unwrap()).into_owned();
    match status {
        Some(Ok(s)) if s.success() => text,
        Some(Ok(s)) => format!("{text}\n[exit: {s}]"),
        Some(Err(e)) => format!("{text}\n[exit: {e}]"),
        None => format!("{text}\n[exit: signal: killed]"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn prune_keeps_last_two_and_non_tool_messages() {
        let m = vec![
            json!({"role":"system","content":"s"}),
            json!({"role":"tool","tool_call_id":"a","content":"big"}),
            json!({"role":"tool","tool_call_id":"b","content":"big"}),
            json!({"role":"assistant","content":"x"}),
            json!({"role":"tool","tool_call_id":"c","content":"keep"}),
        ];
        let o = prune_messages(m);
        assert_eq!(o[0]["content"], "s");
        assert_eq!(o[1]["content"], PRUNED_STUB);
        assert_eq!(o[1]["tool_call_id"], "a");
        assert_eq!(o[2]["content"], PRUNED_STUB);
        assert_eq!(o[4]["content"], "keep");
    }

    #[test]
    fn prune_keeps_both_of_the_last_two_messages_for_parallel_calls() {
        let m = vec![
            json!({"role":"system","content":"s"}),
            json!({"role":"assistant","content":null}),
            json!({"role":"tool","tool_call_id":"a","content":"second to last"}),
            json!({"role":"tool","tool_call_id":"b","content":"last"}),
        ];
        let o = prune_messages(m);
        assert_eq!(o[2]["content"], "second to last");
        assert_eq!(o[3]["content"], "last");
    }

    #[test]
    fn warning_prints_once_and_acknowledge_silences() {
        let once = Once::new();
        let n = std::cell::Cell::new(0);
        warn_once(&once, true, WARNING, |_| n.set(n.get() + 1));
        assert_eq!(n.get(), 0);
        warn_once(&once, false, WARNING, |m| {
            assert!(m.starts_with("toolnexus/freehand: trusted mode"));
            n.set(n.get() + 1)
        });
        warn_once(&once, false, WARNING, |_| n.set(n.get() + 1));
        assert_eq!(n.get(), 1);
    }
}
