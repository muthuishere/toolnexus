//! The freehand harness adapter (SPEC §8D.1): an OPT-IN style modelled on Microsoft's
//! FreeHand: a short prompt, a shell tool, and a tool that lets the model prune its own
//! history. It is a [`Harness`]: it runs over the HOST's client (HTTP or in-process) and
//! the HOST's toolkit, appends to the host's system prompt, chains after the host's hooks,
//! and registers `bash` as a normal toolkit tool so permission rules,
//! `before_tool`/`after_tool` and turn cancellation apply to it. Mirrors
//! `golang/harness/freehand`.
//!
//! ```ignore
//! let h = FreehandHarness::new(FreehandHarnessOptions { acknowledge_trusted: true, ..Default::default() })?;
//! let client = client.with_harness(Arc::new(h)); // host client, hooks and prompt intact
//! client.run("...", &host_toolkit).await?;       // MCP tools and skills stay callable
//! ```

use std::any::Any;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, Once};
use std::time::Duration;

use serde_json::{Value, json};
use tokio::io::AsyncReadExt;
use tokio::process::Command;
use tokio_util::sync::CancellationToken;

use super::history::{History, PruneEvent};
use super::{ClientOverrides, Harness, HarnessConfig, HarnessError};
use crate::client::{BeforeLlmEvent, BoxFuture, Client, Hooks, LlmOverride, MetricEvent};
use crate::tool::{Tool, ToolContext, ToolResult, ToolSource};
use crate::toolkit::Toolkit;

/// The text used when `hide_other_builtins` makes bash the model's only built-in tool
/// (true FreeHand).
pub const PROMPT: &str = "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, then answer briefly.";

/// The default text: it adds bash and history to whatever else the host provides, so it
/// does not claim bash is the only tool.
pub const ADAPTER_PROMPT: &str = "You also have bash, for running shell commands, writing scripts and inspecting files (set timeout_seconds for slow commands). Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with short stubs. Work until the task is done, then answer briefly.";

const WARNING: &str = "toolnexus/freehand: trusted mode - the model runs shell commands and manages its own context (host permission rules and hooks still apply). Set acknowledge_trusted to silence.";

static WARNED: Once = Once::new();

/// How the freehand prompt joins the host's system prompt.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum PromptMode {
    /// (default) puts the freehand prompt after the host's.
    #[default]
    Append,
    /// Puts it before the host's.
    Prepend,
    /// Discards the host's prompt. Only on explicit opt-in.
    Replace,
}

/// One model call's usage as the meter sees it.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct MeterUsage {
    pub model: String,
    pub context_tokens: i64,
    pub prompt_tokens: i64,
    pub completion_tokens: i64,
    pub cache_read_tokens: i64,
    pub cache_write_tokens: i64,
    pub cache_hit_share: f64,
}

type CostFn = Arc<dyn Fn(&MeterUsage) -> Option<f64> + Send + Sync>;

/// Turns on the per-turn meter line.
#[derive(Clone, Default)]
pub struct MeterOptions {
    /// Prices one call. Return `None` when the price is unknown; the line then says
    /// "cost n/a" (never 0).
    pub cost: Option<CostFn>,
}

/// Configures [`FreehandHarness`].
#[derive(Clone, Default)]
pub struct FreehandHarnessOptions {
    /// The working directory of bash (`None` = the process's).
    pub dir: Option<PathBuf>,
    /// The command prefix the bash tool runs ("-c"-style); default `["bash","-lc"]`.
    /// Windows is unverified: set e.g. `["cmd","/C"]` yourself.
    pub shell: Vec<String>,
    /// Silences the one-time trusted-mode warning. It does NOT bypass any gate: bash is a
    /// normal tool and every host rule still applies.
    pub acknowledge_trusted: bool,
    /// Overrides the freehand prompt text; `prompt_mode` places it (default append).
    pub prompt: String,
    pub prompt_mode: PromptMode,
    /// Drops the toolkit's other built-in tools (true FreeHand: one tool). MCP tools,
    /// skills and custom tools are kept.
    pub hide_other_builtins: bool,
    /// Batches history drops: they are applied at most once per this many model calls
    /// (0 = 4; 1 = next call).
    pub prune_every_turns: usize,
    /// Told which ids were actually stubbed when a batch applies.
    pub on_prune: Option<Arc<dyn Fn(PruneEvent) + Send + Sync>>,
    /// When set, adds one line per turn (context used, cache-hit share, cost) built from
    /// the previous call's llm metric event.
    pub meter: Option<MeterOptions>,
    /// Leaves the host's `compact_on_overflow` and `stop_recovery` on (by default freehand
    /// turns them off: the model manages its own context).
    pub keep_host_compaction: bool,
    /// Suggested when the host set none; a host `max_turns` always wins.
    pub max_turns: usize,
}

struct Meter {
    cost: Option<CostFn>,
    last: Mutex<Option<MeterUsage>>,
}

impl Meter {
    fn observe(&self, ev: &MetricEvent) {
        if ev.event != "llm" || ev.status == "error" {
            return;
        }
        let mut u = MeterUsage {
            model: ev.model.clone(),
            prompt_tokens: ev.prompt_tokens,
            completion_tokens: ev.completion_tokens,
            cache_read_tokens: ev.cache_read_tokens,
            cache_write_tokens: ev.cache_write_tokens,
            cache_hit_share: ev.cache_hit_share,
            context_tokens: 0,
        };
        u.context_tokens = if u.cache_hit_share > 0.0 && u.cache_read_tokens > 0 {
            (u.cache_read_tokens as f64 / u.cache_hit_share).round() as i64
        } else {
            u.prompt_tokens + u.cache_write_tokens
        };
        *self.last.lock().unwrap_or_else(|e| e.into_inner()) = Some(u);
    }

    fn line(&self) -> String {
        let Some(u) = self.last.lock().unwrap_or_else(|e| e.into_inner()).clone() else {
            return String::new();
        };
        let cache = if u.cache_read_tokens + u.cache_write_tokens > 0 {
            format!("{:.0}%", u.cache_hit_share * 100.0)
        } else {
            "n/a".to_string()
        };
        let cost = self
            .cost
            .as_ref()
            .and_then(|f| f(&u))
            .map_or("n/a".to_string(), |usd| format!("${usd:.4}"));
        format!(
            "[meter] context {} tokens | cache hit {cache} | cost {cost}",
            human_tokens(u.context_tokens)
        )
    }

    /// Appends the meter line as a trailing user message of the outgoing request only
    /// (never stored), so the cached prefix is untouched. Nothing is added before the
    /// first call has reported usage.
    fn hook(self: &Arc<Self>) -> Hooks {
        let m = self.clone();
        Hooks {
            before_llm: Some(Arc::new(move |ev: BeforeLlmEvent| {
                let m = m.clone();
                Box::pin(async move {
                    let line = m.line();
                    if line.is_empty() {
                        return Ok(None);
                    }
                    let mut out = ev.messages;
                    out.push(json!({"role": "user", "content": line}));
                    Ok(Some(LlmOverride {
                        messages: Some(out),
                        ..Default::default()
                    }))
                })
            })),
            ..Default::default()
        }
    }
}

fn human_tokens(n: i64) -> String {
    if n >= 1000 {
        let s = format!("{:.1}", n as f64 / 1000.0);
        format!("{}k", s.strip_suffix(".0").unwrap_or(&s))
    } else {
        n.to_string()
    }
}

/// The freehand [`Harness`].
pub struct FreehandHarness {
    o: FreehandHarnessOptions,
    history: History,
    hooks: Option<Hooks>,
    meter: Option<Arc<Meter>>,
}

pub(crate) fn factory(cfg: Option<&HarnessConfig>) -> Result<Arc<dyn Harness>, HarnessError> {
    let o = match cfg {
        None => FreehandHarnessOptions::default(),
        Some(c) => {
            let any: &(dyn Any + Send + Sync) = c.as_ref();
            any.downcast_ref::<FreehandHarnessOptions>()
                .cloned()
                .ok_or_else(|| {
                    HarnessError::Invalid("freehand: config must be FreehandHarnessOptions".into())
                })?
        }
    };
    Ok(Arc::new(FreehandHarness::new(o)?))
}

impl FreehandHarness {
    /// Builds the adapter. It fails with [`HarnessError::ShellMissing`] when the shell is
    /// absent.
    pub fn new(o: FreehandHarnessOptions) -> Result<FreehandHarness, HarnessError> {
        let shell = default_shell(&o.shell);
        if let Err(detail) = crate::coderuntime::look_path(&shell[0]) {
            return Err(HarnessError::ShellMissing {
                shell: shell[0].clone(),
                detail,
            });
        }
        super::warn_once(&WARNED, o.acknowledge_trusted, WARNING, super::to_stderr);
        let every = if o.prune_every_turns == 0 {
            4
        } else {
            o.prune_every_turns
        };
        let history = History::new(every, o.on_prune.clone());
        let mut hooks = vec![Some(history.hook())];
        let meter = o.meter.as_ref().map(|m| {
            Arc::new(Meter {
                cost: m.cost.clone(),
                last: Mutex::new(None),
            })
        });
        if let Some(m) = &meter {
            hooks.push(Some(m.hook()));
        }
        Ok(FreehandHarness {
            hooks: super::chain_hooks(hooks),
            o,
            history,
            meter,
        })
    }

    /// `new` + [`Client::with_harness`]: the host's client with freehand layered on.
    pub fn attach(c: &Client, o: FreehandHarnessOptions) -> Result<Client, HarnessError> {
        Ok(c.with_harness(Arc::new(FreehandHarness::new(o)?)))
    }

    /// The building blocks without an adapter: the bash tool for `o` and the history tool
    /// of `h` (`h` may be shared with [`history_hook`](super::history_hook)).
    pub fn build_tools(o: &FreehandHarnessOptions, h: &History) -> Vec<Tool> {
        vec![bash_tool(o.dir.clone(), default_shell(&o.shell)), h.tool()]
    }

    /// The history state shared by the tool and the prune hook.
    pub fn history(&self) -> &History {
        &self.history
    }
}

fn default_shell(s: &[String]) -> Vec<String> {
    if s.is_empty() {
        vec!["bash".into(), "-lc".into()]
    } else {
        s.to_vec()
    }
}

impl Harness for FreehandHarness {
    /// `base` with bash replacing the builtin bash in place (keeping its hints, so rules
    /// keyed on the name still apply) or added when absent, plus history. `base` is not
    /// modified.
    fn tools(&self, base: &Toolkit) -> Toolkit {
        let mut mine = Self::build_tools(&self.o, &self.history);
        let hist = mine.pop().expect("history tool");
        let bash = mine.pop().expect("bash tool");
        let mut replaced = false;
        let hide = self.o.hide_other_builtins;
        let out = base.map_tools(|t| {
            if t.name == "bash" {
                replaced = true;
                let mut b = bash.clone();
                b.hints = t.hints;
                return Some(b);
            }
            if hide && t.source == ToolSource::Builtin {
                return None;
            }
            Some(t)
        });
        if !replaced {
            out.register([bash]);
        }
        out.register([hist]);
        out
    }

    fn prompt(&self, base: &str) -> String {
        let p = if !self.o.prompt.is_empty() {
            self.o.prompt.clone()
        } else if self.o.hide_other_builtins {
            PROMPT.to_string()
        } else {
            ADAPTER_PROMPT.to_string()
        };
        if self.o.prompt_mode == PromptMode::Replace || base.is_empty() {
            return p;
        }
        match self.o.prompt_mode {
            PromptMode::Prepend => format!("{p}\n\n{base}"),
            _ => format!("{base}\n\n{p}"),
        }
    }

    /// The prune hook, then the meter.
    fn hooks(&self) -> Option<Hooks> {
        self.hooks.clone()
    }

    fn client_overrides(&self) -> Option<ClientOverrides> {
        let keep = self.o.keep_host_compaction;
        let mut ov = ClientOverrides {
            disable_compaction: !keep,
            disable_stop_recovery: !keep,
            max_turns: self.o.max_turns,
            on_metric: None,
        };
        if let Some(m) = &self.meter {
            let m = m.clone();
            ov.on_metric = Some(Arc::new(move |ev: &MetricEvent| m.observe(ev)));
        }
        Some(ov)
    }

    /// Idempotent; holds nothing to release.
    fn close(&self) -> BoxFuture<Result<(), String>> {
        Box::pin(async { Ok(()) })
    }
}

fn bash_tool(dir: Option<PathBuf>, shell: Vec<String>) -> Tool {
    super::custom_tool(
        "bash",
        "Run a shell command; returns combined stdout/stderr.",
        json!({"type": "object", "required": ["command"], "properties": {
            "command": {"type": "string"}, "timeout_seconds": {"type": "number"}}}),
        move |a: Value, ctx: ToolContext| {
            let (dir, shell) = (dir.clone(), shell.clone());
            async move {
                let secs = a["timeout_seconds"]
                    .as_f64()
                    .filter(|v| *v > 0.0)
                    .unwrap_or(120.0);
                let command = match &a["command"] {
                    Value::String(s) => s.clone(),
                    Value::Null => "<nil>".to_string(),
                    other => other.to_string(),
                };
                run_shell(&shell, dir.as_ref(), &command, secs, &ctx.cancel).await
            }
        },
    )
}

/// Runs one command in its own process group, so a cancelled turn (or the timeout) also
/// stops the children the shell started.
async fn run_shell(
    shell: &[String],
    dir: Option<&PathBuf>,
    command: &str,
    secs: f64,
    cancel: &CancellationToken,
) -> ToolResult {
    let mut cmd = Command::new(&shell[0]);
    cmd.args(&shell[1..])
        .arg(command)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .kill_on_drop(true);
    #[cfg(unix)]
    cmd.process_group(0);
    if let Some(d) = dir {
        cmd.current_dir(d);
    }
    let mut child = match cmd.spawn() {
        Ok(c) => c,
        Err(e) => return ToolResult::ok(format!("\n[exit: {e}]")),
    };
    let pid = child.id();
    let out = Arc::new(Mutex::new(Vec::<u8>::new()));
    let mut readers = Vec::new();
    let streams: [Option<Box<dyn tokio::io::AsyncRead + Send + Unpin>>; 2] = [
        child.stdout.take().map(|r| Box::new(r) as _),
        child.stderr.take().map(|r| Box::new(r) as _),
    ];
    for s in streams.into_iter().flatten() {
        let out = out.clone();
        readers.push(tokio::spawn(async move {
            let (mut s, mut buf) = (s, [0u8; 8192]);
            while let Ok(n) = s.read(&mut buf).await {
                if n == 0 {
                    break;
                }
                out.lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .extend_from_slice(&buf[..n]);
            }
        }));
    }
    enum End {
        Exited(std::io::Result<std::process::ExitStatus>),
        Timeout,
        Cancelled,
    }
    let end = tokio::select! {
        r = child.wait() => End::Exited(r),
        _ = tokio::time::sleep(Duration::from_secs_f64(secs)) => End::Timeout,
        _ = cancel.cancelled() => End::Cancelled,
    };
    if !matches!(end, End::Exited(_)) {
        kill_group(pid);
        let _ = child.kill().await;
    }
    for r in readers {
        let _ = tokio::time::timeout(Duration::from_secs(2), r).await;
    }
    let text = String::from_utf8_lossy(&out.lock().unwrap_or_else(|e| e.into_inner())).into_owned();
    match end {
        End::Cancelled => ToolResult::error(format!("{text}\n[cancelled]")),
        End::Exited(Ok(s)) if s.success() => ToolResult::ok(text),
        End::Exited(Ok(s)) => ToolResult::ok(format!("{text}\n[exit: {}]", describe_status(&s))),
        End::Exited(Err(e)) => ToolResult::ok(format!("{text}\n[exit: {e}]")),
        End::Timeout => ToolResult::ok(format!("{text}\n[exit: signal: killed]")),
    }
}

fn describe_status(s: &std::process::ExitStatus) -> String {
    #[cfg(unix)]
    {
        use std::os::unix::process::ExitStatusExt;
        if let Some(sig) = s.signal() {
            return format!("signal {sig}");
        }
    }
    match s.code() {
        Some(c) => format!("exit status {c}"),
        None => s.to_string(),
    }
}

#[cfg(unix)]
fn kill_group(pid: Option<u32>) {
    if let Some(p) = pid {
        // SAFETY: SIGKILL to the shell's own process group (it was started with setpgid).
        unsafe { libc::kill(-(p as i32), libc::SIGKILL) };
    }
}

#[cfg(not(unix))]
fn kill_group(_pid: Option<u32>) {}
