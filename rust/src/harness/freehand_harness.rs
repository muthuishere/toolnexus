//! The freehand harness adapter (SPEC §8D.1): an OPT-IN style modelled on Microsoft's
//! FreeHand: the model gets a shell, its own context and a meter, and decides everything
//! else. It is a [`Harness`]: it runs over the HOST's client (HTTP or in-process) and the
//! HOST's toolkit, appends to the host's system prompt, chains after the host's hooks, and
//! registers `bash` as a normal toolkit tool so permission rules, `before_tool`/`after_tool`
//! and turn cancellation apply to it. Mirrors `golang/harness/freehand`.
//!
//! By default the model sees exactly one tool, `bash` (plus any relay tools). Every other
//! host tool (MCP, custom, native, HTTP, A2A, media, skill) stays callable from bash
//! through the `tn-tool` command (`tn-tool list [PREFIX] | help NAME | call NAME '<json>'`),
//! gated by the host's hooks like a model call. The model's context is the file
//! `<state dir>/transcript.json`: the harness writes it after every turn, and when the model
//! edits it with bash, the edited version is what is sent next. The host's conversation
//! store keeps the unedited messages. [`FreehandHarnessOptions::keep_tools`] restores the
//! 0.32 surface.
//!
//! ```ignore
//! let h = FreehandHarness::new(FreehandHarnessOptions { acknowledge_trusted: true, ..Default::default() })?;
//! let client = client.with_harness(Arc::new(h)); // host client, hooks and prompt intact
//! client.run("...", &host_toolkit).await?;       // MCP tools and skills reachable via tn-tool
//! ```

mod bash;
mod bridge;
mod contextblock;
mod state;

#[cfg(test)]
mod conformance;

use std::any::Any;
use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::atomic::AtomicI64;
use std::sync::{Arc, Mutex, Once, Weak};
use std::time::Duration;

use serde_json::{Value, json};
use tokio::io::AsyncReadExt;
use tokio::process::Command;
use tokio_util::sync::CancellationToken;

pub use self::bash::BASH_DESCRIPTION;
use self::bash::{BashParts, bash_tool};
use self::bridge::{Bridge, ToolSet};
pub use self::contextblock::{ATTACHMENTS_HEADER, SKILLS_HEADER, tools_line};
use self::contextblock::{CtxInfo, skill_lines};
pub use self::state::{Call, Item, Part};
use self::state::{RunState, mkdir_private, safe_dir_name};
use super::history::{History, PruneEvent};
use super::{ClientOverrides, Harness, HarnessConfig, HarnessError, RunInfo, current_run};
use crate::client::{
    BeforeLlmEvent, BoxFuture, Client, Hooks, LlmOverride, MetricEvent, RejectedEvent, Style,
};
use crate::tool::{Tool, ToolContext, ToolResult, ToolSource};
use crate::toolkit::Toolkit;

/// The only placeholder of the system prompt.
pub const TRANSCRIPT_PLACEHOLDER: &str = "{transcript_path}";

/// The pinned freehand system prompt (SPEC §8D, byte-pinned). It never varies with the
/// toolkit; `{transcript_path}` is replaced per run.
pub const SYSTEM_PROMPT: &str = "You are a coding agent running inside a minimal framework: one loop sends this conversation to you, runs the tool you call, and appends its result. Nothing else is decided for you. How you approach the task, how you use your context and when you stop are yours to manage; do the task as efficiently and accurately as you can.\n\nTool: bash. Set timeout_s for a slow command; for a long job, start it detached and log to a file (nohup CMD > LOG 2>&1 &), then read the log later.\n\nYour context is the file {transcript_path}, written by the framework after every turn. You can edit it with bash to remove, shorten or reorganize anything; if the file changed, your version is what is sent next. Keep it small and relevant. To look at an image, add {\"type\":\"image\",\"url\":\"file:///path/to/image.png\"} as a part of an item in that file; you will see it on the next turn.\n\nAfter every turn the framework appends one line with the turn number, the context size, tokens and cost so far, and elapsed time. When the task is done, reply without calling a tool: that reply ends the task, so say what was produced and where.";

/// Added after the third paragraph with `keep_history_tool`.
pub const HISTORY_SENTENCE: &str = "Your context is also yours to prune with the history tool: history drop=[call ids] stubs those tool results.";

/// [`SYSTEM_PROMPT`] with [`HISTORY_SENTENCE`] (`keep_history_tool`).
pub const SYSTEM_PROMPT_WITH_HISTORY: &str = "You are a coding agent running inside a minimal framework: one loop sends this conversation to you, runs the tool you call, and appends its result. Nothing else is decided for you. How you approach the task, how you use your context and when you stop are yours to manage; do the task as efficiently and accurately as you can.\n\nTool: bash. Set timeout_s for a slow command; for a long job, start it detached and log to a file (nohup CMD > LOG 2>&1 &), then read the log later.\n\nYour context is the file {transcript_path}, written by the framework after every turn. You can edit it with bash to remove, shorten or reorganize anything; if the file changed, your version is what is sent next. Keep it small and relevant. To look at an image, add {\"type\":\"image\",\"url\":\"file:///path/to/image.png\"} as a part of an item in that file; you will see it on the next turn.\n\nYour context is also yours to prune with the history tool: history drop=[call ids] stubs those tool results.\n\nAfter every turn the framework appends one line with the turn number, the context size, tokens and cost so far, and elapsed time. When the task is done, reply without calling a tool: that reply ends the task, so say what was produced and where.";

/// The `keep_tools` prompt when `hide_other_builtins` makes bash the model's only built-in
/// tool (the 0.32 text, unchanged).
pub const PROMPT: &str = "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, then answer briefly.";

/// The `keep_tools` prompt: it adds bash and history to whatever else the host provides, so
/// it does not claim bash is the only tool (the 0.32 text).
pub const ADAPTER_PROMPT: &str = "You also have bash, for running shell commands, writing scripts and inspecting files (set timeout_seconds for slow commands). Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with short stubs. Work until the task is done, then answer briefly.";

/// Printed to stderr once per process by [`FreehandHarness::new`] when
/// [`FreehandHarnessOptions::hooks`] is `None` (`attach` does not print it), whatever
/// `acknowledge_trusted` says. The hooks of the client running each run still apply
/// ([`RunInfo::host_hooks`]).
pub const HOOKS_NOTICE: &str = "toolnexus/freehand: calls made through tn-tool pass Options.Hooks or the hooks of the client the adapter is layered on; with neither they run ungated";

const WARNING: &str = "toolnexus/freehand: trusted mode - the model runs shell commands and manages its own context (host permission rules and hooks still apply). Set acknowledge_trusted to silence.";

/// bash's timeout in seconds when the model sets none.
pub const DEFAULT_TIMEOUT_S: i64 = 120;
/// The default cut of long bash output (code points).
pub const DEFAULT_TOOL_OUTPUT_MAX_CHARS: i64 = 40000;
/// The default cap of an image the model adds by path.
pub const DEFAULT_IMAGE_MAX_BYTES: u64 = 20 << 20;

static WARNED: Once = Once::new();
static HOOKS_WARNED: Once = Once::new();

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

/// One model call's usage as the meter sees it. `turn` and `line` are set on the value
/// `on_meter` receives.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct MeterUsage {
    pub model: String,
    pub context_tokens: i64,
    pub prompt_tokens: i64,
    pub completion_tokens: i64,
    pub cache_read_tokens: i64,
    pub cache_write_tokens: i64,
    pub cache_hit_share: f64,
    /// The model call's number in the conversation (from 1).
    pub turn: usize,
    /// The meter note appended after the turn (empty with `no_meter`).
    pub line: String,
}

/// Prices one model call; `None` means unknown (the cost segment is then omitted, never
/// shown as zero).
pub type CostFn = Arc<dyn Fn(&MeterUsage) -> Option<f64> + Send + Sync>;

/// Receives each model call's usage and meter line.
pub type OnMeterFn = Arc<dyn Fn(&MeterUsage) + Send + Sync>;

/// Told of every adopted, refused or rolled-back edit of transcript.json.
pub type OnTranscriptEditFn = Arc<dyn Fn(&TranscriptEdit) + Send + Sync>;

/// Configures the `keep_tools` (0.32) meter line.
///
/// Deprecated: the default surface always meters; use [`FreehandHarnessOptions::cost`].
#[derive(Clone, Default)]
pub struct MeterOptions {
    /// Prices one call. Return `None` when the price is unknown.
    pub cost: Option<CostFn>,
}

/// What happened to a model edit of transcript.json.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct TranscriptEdit {
    /// The number of model calls made so far in the conversation.
    pub turn: usize,
    /// `"before-call"` (checked before a model call), `"after-round"` (checked when a
    /// round's tool results are in) or `"rejected"`.
    pub when: String,
    /// The transcript the harness last wrote.
    pub items_before: usize,
    /// The edited file (refused: the number of items of the file as found).
    pub items_after: usize,
    pub bytes_before: usize,
    pub bytes_after: usize,
    /// `"adopted"`, `"refused"` or `"rolled back"`.
    pub result: String,
    /// Why a file was refused.
    pub reason: String,
}

/// Configures [`FreehandHarness`].
#[derive(Clone, Default)]
pub struct FreehandHarnessOptions {
    /// The working directory of bash (`None` = the process's).
    pub dir: Option<PathBuf>,
    /// The command prefix the bash tool runs ("-c"-style); default `["bash","-lc"]`. It may
    /// run commands elsewhere (`["docker","exec","-i","c","bash","-lc"]`); then set
    /// `transcript_path_in_shell`. Windows is unverified: set e.g. `["cmd","/C"]` yourself.
    pub shell: Vec<String>,
    /// Silences the one-time trusted-mode warning. It does NOT bypass any gate: bash is a
    /// normal tool and every host rule still applies. It does not silence the separate
    /// notice [`FreehandHarness::new`] prints when no `hooks` is set.
    pub acknowledge_trusted: bool,
    /// Replaces the pinned [`SYSTEM_PROMPT`] (it may use `{transcript_path}`); `prompt_mode`
    /// places it (default append).
    pub prompt: String,
    pub prompt_mode: PromptMode,
    /// Restores the 0.32 surface: every host tool stays a model tool, bash replaces the
    /// builtin bash, history is added, no tn-tool bridge, no transcript file, and the core
    /// skills catalog is sent as without a harness.
    pub keep_tools: bool,
    /// Adds the history tool (`drop=[call ids]` stubs results) to the one-tool surface, and
    /// its sentence to the prompt. For weaker models and hosts built on 0.32.
    pub keep_history_tool: bool,
    /// Names host tools (builtin or not) that stay model tools beside bash on the default
    /// surface: offered to the model as they are, not bridged, not counted in the tools
    /// line. A name the toolkit lacks is ignored; `"bash"` and `"history"` are ignored.
    /// `keep_tools` ignores it (every tool stays).
    pub model_tools: Vec<String>,
    /// Drops the toolkit's other built-in tools under `keep_tools`.
    ///
    /// Deprecated: the default surface already drops them; only `keep_tools` reads it.
    pub hide_other_builtins: bool,
    /// Gates calls made through tn-tool (`before_tool`, then the tool, then `after_tool`;
    /// ids `<bash call id>.<n>`, `parent_id` the bash call id). By default a run's tn-tool
    /// calls pass the host hooks of the client running it ([`RunInfo::host_hooks`]),
    /// however the adapter was layered; a `Some` overrides them. With neither, tn-tool
    /// calls run directly.
    pub hooks: Option<Hooks>,
    /// Batches history drops (`keep_tools`, `keep_history_tool`): applied at most once per
    /// this many model calls (0 = 4; 1 = next call).
    pub prune_every_turns: usize,
    /// Told which ids were actually stubbed when a batch applies.
    pub on_prune: Option<Arc<dyn Fn(PruneEvent) + Send + Sync>>,
    /// Configures the `keep_tools` (0.32) meter line.
    ///
    /// Deprecated: use `cost`; the default surface always meters (`no_meter` turns it off).
    pub meter: Option<MeterOptions>,
    /// Leaves stop recovery on (and, under `keep_tools`, the host's `compact_on_overflow`).
    /// By default freehand turns stop recovery off; the host's reactive overflow compaction
    /// stays as the last resort.
    pub keep_host_compaction: bool,
    /// Suggested when the host set none; a host `max_turns` always wins.
    pub max_turns: usize,
    /// Holds transcript.json, blobs/ and outputs/. `None`: a private directory under the
    /// OS temp dir per run (per conversation id when known), removed on close. Set: used
    /// as given (a subdirectory per conversation id when known), kept on close, and a
    /// resumed conversation continues from it.
    pub state_dir: Option<PathBuf>,
    /// bash's timeout when the model sets none (0 = 120).
    pub default_timeout_s: i64,
    /// Cuts longer bash output in the middle (0 = 40000; a negative value = no cap). The
    /// full output is always kept under outputs/.
    pub tool_output_max_chars: i64,
    /// Caps an image the model adds by path (0 = 20 MiB).
    pub image_max_bytes: u64,
    /// Turns the meter note off.
    pub no_meter: bool,
    /// Prices one model call; `None` = unknown (the cost segment is then omitted).
    pub cost: Option<CostFn>,
    /// The model's window in tokens, for the meter (0 = unknown).
    pub context_window: i64,
    /// Receives each model call's usage and meter line.
    pub on_meter: Option<OnMeterFn>,
    /// Told of every adopted, refused or rolled-back edit.
    pub on_transcript_edit: Option<OnTranscriptEditFn>,
    /// Removes environment variables matching these glob patterns (`*KEY*`) from bash's
    /// environment.
    pub exclude_env: Vec<String>,
    /// The transcript path the prompt names, when `shell` runs somewhere that sees the state
    /// directory under another path.
    pub transcript_path_in_shell: String,
}

/// What the adapter, its run states and its bash tools share.
pub(crate) struct Shared {
    pub o: FreehandHarnessOptions,
    pub shell: Vec<String>,
}

impl Shared {
    /// bash's working directory, absolute.
    pub fn work_dir(&self) -> PathBuf {
        let d = self
            .o
            .dir
            .clone()
            .filter(|d| !d.as_os_str().is_empty())
            .or_else(|| std::env::current_dir().ok())
            .unwrap_or_default();
        std::path::absolute(&d).unwrap_or(d)
    }

    /// The prompt text [`Harness::prompt`] places: `prompt`, else [`SYSTEM_PROMPT`] (with the
    /// history sentence under `keep_history_tool`; `keep_tools`: the 0.32 [`ADAPTER_PROMPT`],
    /// or [`PROMPT`] with `hide_other_builtins`).
    pub fn core_text(&self) -> String {
        let o = &self.o;
        if !o.prompt.is_empty() {
            return o.prompt.clone();
        }
        if !o.keep_tools {
            return if o.keep_history_tool {
                SYSTEM_PROMPT_WITH_HISTORY.to_string()
            } else {
                SYSTEM_PROMPT.to_string()
            };
        }
        if o.hide_other_builtins {
            PROMPT.to_string()
        } else {
            ADAPTER_PROMPT.to_string()
        }
    }
}

/// The 0.32 meter (`keep_tools`): the previous llm call's usage as a trailing line of the
/// outgoing request.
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
            ..Default::default()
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

/// The adapter's state, shared with the hook closures it hands out (they hold it weakly).
struct Core {
    shared: Arc<Shared>,
    history: History,
    hooks: Option<Hooks>,
    meter: Option<Arc<Meter>>, // keep_tools only
    me: Weak<Core>,

    runs: Mutex<HashMap<String, Arc<RunState>>>,
    busy: Mutex<HashMap<PathBuf, usize>>, // state dirs in use by live runs
    temp_root: Mutex<Option<PathBuf>>,
    bridge: Mutex<Option<Arc<Bridge>>>,
    bridge_err: Mutex<Option<String>>, // set once the bridge failed to start
    seq: Arc<AtomicI64>,               // numbers bridged calls (<parent>.<n>), per adapter
    fallback_warned: Once,
    state_warned: Once,
}

/// The freehand [`Harness`].
pub struct FreehandHarness {
    core: Arc<Core>,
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

fn default_shell(s: &[String]) -> Vec<String> {
    if s.is_empty() {
        vec!["bash".into(), "-lc".into()]
    } else {
        s.to_vec()
    }
}

impl FreehandHarness {
    /// Builds the adapter. It fails with [`HarnessError::ShellMissing`] when the shell is
    /// absent. Calls made through tn-tool pass `o.hooks`; use [`attach`](Self::attach) to
    /// gate them with the host client's hooks.
    pub fn new(o: FreehandHarnessOptions) -> Result<FreehandHarness, HarnessError> {
        let keep = o.keep_tools;
        let no_hooks = o.hooks.is_none();
        let ack = o.acknowledge_trusted;
        let h = Self::build(o)?;
        super::warn_once(&WARNED, ack, WARNING, super::to_stderr);
        if !keep && no_hooks {
            HOOKS_WARNED.call_once(|| eprintln!("{HOOKS_NOTICE}"));
        }
        Ok(h)
    }

    fn build(o: FreehandHarnessOptions) -> Result<FreehandHarness, HarnessError> {
        let shell = default_shell(&o.shell);
        if let Err(detail) = crate::coderuntime::look_path(&shell[0]) {
            return Err(HarnessError::ShellMissing {
                shell: shell[0].clone(),
                detail,
            });
        }
        Ok(Self::make(o, shell))
    }

    /// The adapter over ‵shell‵ as given (no lookup: tests pin the shell name).
    fn make(o: FreehandHarnessOptions, shell: Vec<String>) -> FreehandHarness {
        let every = if o.prune_every_turns == 0 {
            4
        } else {
            o.prune_every_turns
        };
        let history = History::new(every, o.on_prune.clone());
        let shared = Arc::new(Shared { o, shell });
        let core = Arc::new_cyclic(|w: &Weak<Core>| {
            let (hooks, meter) = if shared.o.keep_tools {
                let mut hs = vec![Some(history.hook())];
                let meter = shared.o.meter.as_ref().map(|m| {
                    Arc::new(Meter {
                        cost: m.cost.clone(),
                        last: Mutex::new(None),
                    })
                });
                if let Some(m) = &meter {
                    hs.push(Some(m.hook()));
                }
                (super::chain_hooks(hs), meter)
            } else {
                (Some(transcript_hooks(w.clone())), None)
            };
            Core {
                shared: shared.clone(),
                history: history.clone(),
                hooks,
                meter,
                me: w.clone(),
                runs: Mutex::new(HashMap::new()),
                busy: Mutex::new(HashMap::new()),
                temp_root: Mutex::new(None),
                bridge: Mutex::new(None),
                bridge_err: Mutex::new(None),
                seq: Arc::new(AtomicI64::new(0)),
                fallback_warned: Once::new(),
                state_warned: Once::new(),
            }
        });
        FreehandHarness { core }
    }

    /// `new` + [`Client::with_harness`]: the host's client with freehand layered on. Calls
    /// made through tn-tool pass the client's hooks (`o.hooks` overrides).
    pub fn attach(c: &Client, o: FreehandHarnessOptions) -> Result<Client, HarnessError> {
        let ack = o.acknowledge_trusted;
        let h = Self::build(o)?;
        super::warn_once(&WARNED, ack, WARNING, super::to_stderr);
        Ok(c.with_harness(Arc::new(h)))
    }

    /// The 0.32 building blocks without an adapter: the 0.32 bash tool for `o` and the history
    /// tool of `h` (`h` may be shared with [`history_hook`](super::history_hook)).
    pub fn build_tools(o: &FreehandHarnessOptions, h: &History) -> Vec<Tool> {
        vec![
            legacy_bash_tool(o.dir.clone(), default_shell(&o.shell)),
            h.tool(),
        ]
    }

    /// The history state shared by the tool and the prune hook.
    pub fn history(&self) -> &History {
        &self.core.history
    }

    /// The tn-tool directory; `None` before the first run with bridged tools and after
    /// `close`.
    pub fn bridge_dir(&self) -> Option<PathBuf> {
        self.core
            .bridge
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
            .map(|b| b.dir().to_path_buf())
    }
}

fn run_id() -> String {
    current_run().map(|r| r.id).unwrap_or_default()
}

impl Core {
    fn run_for(&self) -> Option<Arc<RunState>> {
        self.runs
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(&run_id())
            .cloned()
    }

    /// Picks (and creates) the run's state directory.
    fn state_dir(&self, run: &RunInfo) -> std::io::Result<PathBuf> {
        let configured = self
            .shared
            .o
            .state_dir
            .clone()
            .filter(|d| !d.as_os_str().is_empty());
        let (base, private) = match configured {
            Some(d) => (d, false),
            None => {
                let mut root = self.temp_root.lock().unwrap_or_else(|e| e.into_inner());
                if root.is_none() {
                    let p = std::env::temp_dir().join(format!(
                        "toolnexus-freehand-state-{}",
                        uuid::Uuid::new_v4().simple()
                    ));
                    mkdir_private(&p)?;
                    *root = Some(std::path::absolute(&p).unwrap_or(p));
                }
                (root.clone().unwrap_or_default(), true)
            }
        };
        let busy = self
            .busy
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(&base)
            .copied()
            .unwrap_or(0)
            > 0;
        let dir = if !run.conversation_id.is_empty() {
            base.join(safe_dir_name(&run.conversation_id))
        } else if private || busy {
            let id = if run.id.is_empty() {
                format!(
                    "run-{}",
                    std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .map(|d| d.as_nanos())
                        .unwrap_or_default()
                )
            } else {
                run.id.clone()
            };
            base.join(safe_dir_name(&id))
        } else {
            base
        };
        mkdir_private(&dir)?;
        Ok(dir)
    }

    /// Opens the run's state: its directory, the stored transcript of a resumed
    /// conversation, and the facts for the first-message context block.
    fn attach_run(
        &self,
        run: &RunInfo,
        base: &Toolkit,
        set: Option<&ToolSet>,
        fell_back: bool,
    ) -> Option<Arc<RunState>> {
        if let Some(st) = self
            .runs
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(&run.id)
        {
            return Some(st.clone());
        }
        let dir = match self.state_dir(run) {
            Ok(d) => d,
            Err(e) => {
                self.state_warned.call_once(|| {
                    eprintln!(
                        "toolnexus/freehand: cannot create the state directory ({e}); this run has no transcript.json"
                    );
                });
                return None;
            }
        };
        let st = Arc::new(RunState::new(self.shared.clone(), dir.clone(), run.style));
        st.lock().info = context_info(base, set, fell_back);
        *self
            .busy
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .entry(dir)
            .or_insert(0) += 1;
        self.runs
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(run.id.clone(), st.clone());
        if !run.id.is_empty() {
            // the run's context ending (a cancelled or dropped caller) releases its state too
            let (w, id, cancel) = (self.me.clone(), run.id.clone(), run.cancel.clone());
            if let Ok(rt) = tokio::runtime::Handle::try_current() {
                rt.spawn(async move {
                    cancel.cancelled().await;
                    if let Some(c) = w.upgrade() {
                        c.finish_run(&id);
                    }
                });
            }
        }
        Some(st)
    }

    /// Runs when the run ends: the transcript is flushed and the run forgotten (a
    /// conversation's next run reloads it from disk). Calling it twice is harmless.
    fn finish_run(&self, id: &str) {
        let st = self
            .runs
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(id);
        let Some(st) = st else { return };
        st.lock().flush();
        let mut busy = self.busy.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(n) = busy.get_mut(&st.dir) {
            *n -= 1;
            if *n == 0 {
                busy.remove(&st.dir);
            }
        }
    }

    fn ensure_bridge(&self) -> Result<Arc<Bridge>, String> {
        let mut slot = self.bridge.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(b) = slot.as_ref() {
            return Ok(b.clone());
        }
        if let Some(e) = self
            .bridge_err
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
        {
            return Err(e);
        }
        match Bridge::start(self.seq.clone()) {
            Ok(b) => {
                *slot = Some(b.clone());
                Ok(b)
            }
            Err(e) => {
                let msg = e.to_string();
                *self.bridge_err.lock().unwrap_or_else(|e| e.into_inner()) = Some(msg.clone());
                Err(msg)
            }
        }
    }

    fn keep_model_tool(&self, name: &str) -> bool {
        name != "bash" && name != "history" && self.shared.o.model_tools.iter().any(|n| n == name)
    }

    /// The 0.32 mapping: `base` with bash replacing the builtin bash in place (keeping its
    /// hints) or added when absent, plus history.
    fn keep_tools(&self, base: &Toolkit) -> Toolkit {
        let mut mine = FreehandHarness::build_tools(&self.shared.o, &self.history);
        let hist = mine.pop().expect("history tool");
        let bash = mine.pop().expect("bash tool");
        let mut replaced = false;
        let hide = self.shared.o.hide_other_builtins;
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

    /// The `keep_tools` surface for a run whose bridge could not start, with the keep_tools
    /// prompt (and the core skills catalog, as keep_tools sends it) in place of the freehand
    /// text `prompt` placed.
    fn fallback_tools(&self, base: &Toolkit) -> Toolkit {
        let out = self.keep_tools(base);
        let core = self.shared.core_text();
        let mut keep = self.shared.o.prompt.clone();
        if keep.is_empty() {
            keep = if self.shared.o.hide_other_builtins {
                PROMPT.to_string()
            } else {
                ADAPTER_PROMPT.to_string()
            };
        }
        let catalog = base.skills_prompt();
        let mode = self.shared.o.prompt_mode;
        out.with_system_prompt(move |system| {
            let system = swap_core(system, &core, &keep, mode);
            if catalog.is_empty() {
                return system;
            }
            if system.is_empty() {
                return catalog.clone();
            }
            format!("{system}\n\n{catalog}")
        })
    }

    fn tools_for_run(&self, run: &RunInfo, base: &Toolkit) -> Toolkit {
        if self.shared.o.keep_tools {
            return self.keep_tools(base);
        }
        let mut bash_hints = None;
        let (mut relays, mut bridged, mut kept) = (Vec::new(), Vec::new(), Vec::new());
        for t in base.tools() {
            if self.keep_model_tool(&t.name) {
                kept.push(t);
            } else if t.name == "bash" {
                bash_hints = t.hints; // replaced in place, keeping its hints
            } else if t.source == ToolSource::Relay {
                relays.push(t);
            } else if t.source == ToolSource::Builtin {
            } else {
                bridged.push(t);
            }
        }
        let mut bridge: Option<(Arc<Bridge>, Arc<ToolSet>)> = None;
        let mut fell_back = false;
        if !bridged.is_empty() {
            match self.ensure_bridge() {
                Err(e) => {
                    self.fallback_warned.call_once(|| {
                        eprintln!(
                            "toolnexus/freehand: {e}; offering the host tools as model tools (keep_tools) instead"
                        );
                    });
                    fell_back = true;
                }
                Ok(br) => bridge = Some((br, Arc::new(ToolSet::new(base, bridged)))),
            }
        }
        let st = self.attach_run(
            run,
            base,
            bridge.as_ref().map(|(_, s)| s.as_ref()),
            fell_back,
        );
        if fell_back {
            return self.fallback_tools(base);
        }
        let hooks = self
            .shared
            .o
            .hooks
            .clone()
            .or_else(|| run.host_hooks.clone());
        let mut bash = bash_tool(BashParts {
            shared: self.shared.clone(),
            state: st.clone(),
            bridge,
            hooks,
        });
        bash.hints = bash_hints;
        let out = base.map_tools(|_| None);
        out.register([bash]);
        if self.shared.o.keep_history_tool {
            out.register([self.history.tool()]);
        }
        out.register(kept);
        out.register(relays);
        let path = if self.shared.o.transcript_path_in_shell.is_empty() {
            st.as_ref()
                .map(|s| s.transcript_path().to_string_lossy().into_owned())
                .unwrap_or_default()
        } else {
            self.shared.o.transcript_path_in_shell.clone()
        };
        out.with_system_prompt(move |system| {
            if path.is_empty() {
                return system.to_string();
            }
            system.replace(TRANSCRIPT_PLACEHOLDER, &path)
        })
    }
}

/// `Options.prompt`'s core text placed in `system` replaced by `repl`.
fn swap_core(system: &str, core: &str, repl: &str, mode: PromptMode) -> String {
    if core == repl {
        return system.to_string();
    }
    if system == core {
        return repl.to_string();
    }
    if mode == PromptMode::Prepend {
        if let Some(rest) = system.strip_prefix(&format!("{core}\n\n")) {
            return format!("{repl}\n\n{rest}");
        }
    } else if let Some(head) = system.strip_suffix(&format!("\n\n{core}")) {
        return format!("{head}\n\n{repl}");
    }
    if let Some(i) = system.rfind(core) {
        return format!("{}{repl}{}", &system[..i], &system[i + core.len()..]);
    }
    system.to_string()
}

fn context_info(base: &Toolkit, set: Option<&ToolSet>, fell_back: bool) -> CtxInfo {
    let mut ci = CtxInfo::default();
    let Some(set) = set else { return ci };
    if fell_back {
        return ci;
    }
    ci.bridged = set.len();
    ci.servers = base.mcp_status().keys().cloned().collect();
    if let Some(t) = set.get("skill")
        && t.source == ToolSource::Skill
    {
        ci.skills = skill_lines(&base.skills());
    }
    ci
}

/// The default surface's hooks: sync and render before every model call, the meter after
/// it, sync at every round boundary.
fn transcript_hooks(w: Weak<Core>) -> Hooks {
    let w1 = w.clone();
    let w2 = w.clone();
    let w3 = w;
    Hooks {
        before_llm: Some(Arc::new(move |ev: BeforeLlmEvent| {
            let core = w1.upgrade();
            Box::pin(async move {
                let Some(core) = core else { return Ok(None) };
                let Some(st) = core.run_for() else {
                    return Ok(None);
                };
                let mut send = st.lock().before_call(&ev.messages);
                if core.shared.o.keep_history_tool
                    && let Some(f) = core.history.hook().before_llm
                    && let Ok(Some(ov)) = f(BeforeLlmEvent {
                        messages: send.clone(),
                        tools: Vec::new(),
                        model: ev.model.clone(),
                        turn: ev.turn,
                    })
                    .await
                    && let Some(m) = ov.messages
                {
                    send = m;
                }
                Ok(Some(LlmOverride {
                    send: Some(send),
                    ..Default::default()
                }))
            })
        })),
        after_llm: Some(Arc::new(move |ev| {
            let core = w2.upgrade();
            Box::pin(async move {
                if let Some(st) = core.and_then(|c| c.run_for()) {
                    st.lock().observe(&ev);
                }
                Ok(())
            })
        })),
        after_round: Some(Arc::new(move |ev| {
            let core = w3.upgrade();
            Box::pin(async move {
                if let Some(st) = core.and_then(|c| c.run_for()) {
                    st.lock().after_round(&ev.messages);
                }
                Ok(None)
            })
        })),
        ..Default::default()
    }
}

impl Harness for FreehandHarness {
    /// For a caller without a run context; the loop uses `tools_for_run`.
    fn tools(&self, base: &Toolkit) -> Toolkit {
        let run = RunInfo {
            id: String::new(),
            conversation_id: String::new(),
            style: Style::OpenAI,
            host_hooks: None,
            cancel: CancellationToken::new(),
        };
        self.core.tools_for_run(&run, base)
    }

    /// By default the result offers exactly bash (then history with `keep_history_tool`),
    /// plus `base`'s relay tools (the host executes those, so they cannot run in a shell).
    /// Builtins other than bash are dropped; every other tool of `base` is bridged:
    /// reachable from bash through tn-tool, not offered to the model. It also opens the run's
    /// state (transcript.json) and carries the run's system prompt (the transcript path
    /// filled in) in place of the core skills catalog. With `keep_tools` it is the 0.32
    /// mapping. `base` is not modified.
    fn tools_for_run(&self, run: &RunInfo, base: &Toolkit) -> Toolkit {
        self.core.tools_for_run(run, base)
    }

    /// Flushes and releases the run's state, so its directory is free for the next run.
    fn end_run(&self, run: &RunInfo) {
        self.core.finish_run(&run.id);
    }

    /// Places the core text; the run's toolkit fills in the transcript path.
    fn prompt(&self, base: &str) -> String {
        let p = self.core.shared.core_text();
        let mode = self.core.shared.o.prompt_mode;
        if mode == PromptMode::Replace || base.is_empty() {
            return p;
        }
        match mode {
            PromptMode::Prepend => format!("{p}\n\n{base}"),
            _ => format!("{base}\n\n{p}"),
        }
    }

    /// The transcript hooks (`keep_tools`: the prune hook, then the 0.32 meter).
    fn hooks(&self) -> Option<Hooks> {
        self.core.hooks.clone()
    }

    fn client_overrides(&self) -> Option<ClientOverrides> {
        let o = &self.core.shared.o;
        let keep = o.keep_host_compaction;
        if o.keep_tools {
            let mut ov = ClientOverrides {
                disable_compaction: !keep,
                disable_stop_recovery: !keep,
                max_turns: o.max_turns,
                on_metric: None,
                on_rejected: None,
            };
            if let Some(m) = &self.core.meter {
                let m = m.clone();
                ov.on_metric = Some(Arc::new(move |ev: &MetricEvent| m.observe(ev)));
            }
            return Some(ov);
        }
        let w = self.core.me.clone();
        Some(ClientOverrides {
            disable_compaction: false,
            disable_stop_recovery: !keep,
            max_turns: o.max_turns,
            on_metric: None,
            on_rejected: Some(Arc::new(move |ev: RejectedEvent| {
                let core = w.upgrade();
                Box::pin(async move {
                    let Some(core) = core else { return Ok(None) };
                    let Some(st) = core.run_for() else {
                        return Ok(None);
                    };
                    let send = st.lock().on_rejected(&ev);
                    Ok(send.map(|s| LlmOverride {
                        send: Some(s),
                        ..Default::default()
                    }))
                })
            })),
        })
    }

    /// Stops the tn-tool bridge (cancelling in-flight calls), removes its directory and the
    /// private state directories. A host-supplied `state_dir` is kept. Idempotent.
    fn close(&self) -> BoxFuture<Result<(), String>> {
        let core = self.core.clone();
        Box::pin(async move {
            let br = core.bridge.lock().unwrap_or_else(|e| e.into_inner()).take();
            let root = core
                .temp_root
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .take();
            core.runs.lock().unwrap_or_else(|e| e.into_inner()).clear();
            core.busy.lock().unwrap_or_else(|e| e.into_inner()).clear();
            let mut err: Option<String> = None;
            if let Some(b) = br
                && let Err(e) = b.close().await
            {
                err = Some(e.to_string());
            }
            if let Some(r) = root
                && let Err(e) = std::fs::remove_dir_all(&r)
                && e.kind() != std::io::ErrorKind::NotFound
                && err.is_none()
            {
                err = Some(e.to_string());
            }
            match err {
                Some(e) => Err(e),
                None => Ok(()),
            }
        })
    }
}

/// The 0.32 shell tool (`keep_tools` and the building blocks), unchanged.
fn legacy_bash_tool(dir: Option<PathBuf>, shell: Vec<String>) -> Tool {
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
        bash::kill_group(pid);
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
