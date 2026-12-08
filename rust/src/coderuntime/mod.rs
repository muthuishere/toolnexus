//! Code runtime (SPEC §8D.2): executes model-written JavaScript in a long-lived child
//! (node or bun) over runtime protocol v1. A [`CodeRuntime`] opens [`Session`]s over a set
//! of [`Operation`]s (name, schema, handler); scripts reach them as `ops.<name>(args)`.
//! Sessions keep top-level declarations between runs, support detached runs collected
//! with [`Session::poll`], per-run cancellation, and a host-side watchdog (a synchronous
//! infinite loop cannot be interrupted inside the engine, so the host kills the child and
//! reports the session lost). Every child is recorded in a process ledger ([`list_procs`],
//! [`reap_stale`]). Mirrors `golang/coderuntime`.
//!
//! node and bun are NOT sandboxes: a script has the engine's full authority.

mod ledger;
mod session;

use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use serde_json::{Map, Value};
use sha2::{Digest, Sha256};
use tokio_util::sync::CancellationToken;

use crate::client::BoxFuture;

pub use ledger::{
    Entry, ProcInfo, ReapResult, list_procs, procs_dir, reap_stale, state_dir, sweep_quiet,
};
pub use session::{CodeRuntime, Session};

/// The runtime protocol version this crate speaks.
pub const PROTOCOL_VERSION: u32 = 1;

/// The oldest engines the driver is supported on. node: the driver header requires >=18.
/// bun: 1.3.14 and 1.4.3 pass the 42 conformance cases (1.3.14 is the oldest run), so
/// that is the floor until a lower one is tested.
pub const MIN_NODE: &str = "18.0.0";
pub const MIN_BUN: &str = "1.3.14";

/// The shared, dependency-free engine driver. Its canonical source is
/// `conformance/code-runtime/driver.mjs`; a test asserts the bytes are identical.
static DRIVER: &[u8] = include_bytes!("driver.mjs");

/// Hex sha256 of the embedded driver.
pub fn driver_sha256() -> String {
    Sha256::digest(DRIVER)
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

/// The embedded driver bytes.
pub fn driver_source() -> &'static [u8] {
    DRIVER
}

/// Writes the embedded driver to `<state_dir>/driver-<sha256>.mjs` (atomically, once)
/// and returns its path. The engine is run by path so stdin stays free for the protocol.
pub fn ensure_driver(state_dir_override: Option<&Path>) -> std::io::Result<PathBuf> {
    let dir = state_dir_override
        .map(Path::to_path_buf)
        .unwrap_or_else(state_dir);
    std::fs::create_dir_all(&dir)?;
    let path = dir.join(format!("driver-{}.mjs", driver_sha256()));
    if let Ok(b) = std::fs::read(&path)
        && b == DRIVER
    {
        return Ok(path);
    }
    ledger::atomic_write(&path, DRIVER)?;
    Ok(path)
}

/// One operation call, attributed to the run and session that made it.
#[derive(Debug, Clone)]
pub struct CallInfo {
    pub id: i64,
    pub run: String,
    pub session: String,
    pub name: String,
    /// The `tag` of the run that made the call ([`RunOptions::tag`]).
    pub tag: String,
}

/// An operation handler. The token is cancelled when the run ends (completion, cancel,
/// close, session lost); it never follows the turn's cancellation directly (the engine
/// is asked to stop the run first, so the script dies uncatchably).
pub type OpHandler = Arc<
    dyn Fn(CancellationToken, CallInfo, Value) -> BoxFuture<Result<Value, String>> + Send + Sync,
>;

/// One host capability scripts can call as `ops.<name>(args)`. A dotted name (`a.b`) is
/// reachable as `ops.a.b(args)`. `waiting` marks an operation that blocks on a human or
/// other slow external party: while a call to it is outstanding the run's time limit is
/// paused (host watchdog and engine alike).
#[derive(Clone)]
pub struct Operation {
    pub name: String,
    pub description: String,
    pub schema: Option<Value>,
    pub waiting: bool,
    pub handler: OpHandler,
}

/// One pre-flight finding (syntax error or unknown operation).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Diagnostic {
    pub line: i64,
    pub col: i64,
    pub message: String,
    pub hint: String,
}

impl std::fmt::Display for Diagnostic {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}:{} {}", self.line, self.col, self.message)?;
        if !self.hint.is_empty() {
            write!(f, " (did you mean {}?)", self.hint)?;
        }
        Ok(())
    }
}

/// Tunes one run.
#[derive(Debug, Clone, Default)]
pub struct RunOptions {
    /// Exposed to the script as the global `input`.
    pub input: Option<Value>,
    /// The run's time limit (`None` ⇒ [`Config::default_timeout`]). The clock pauses while
    /// a waiting operation call is outstanding.
    pub timeout: Option<Duration>,
    /// Makes `run` return a handle after `detach_after` (zero = immediately) when the run is
    /// still going; collect it with [`Session::poll`]. A detached run is no longer bound to
    /// the token passed to `run`: it ends on completion, cancel, close or its time limit.
    pub detach: bool,
    pub detach_after: Duration,
    /// Caps this run: `max_calls`, `max_events` (absent ⇒ unlimited).
    pub limits: Option<Map<String, Value>>,
    /// Opaque host data carried to every [`CallInfo`] of this run (codemode: the REPL call
    /// id, so inner hook events can name their parent).
    pub tag: String,
}

/// The outcome of a run or a poll. `status` is one of running, done, error, cancelled,
/// timeout, limit or check (pre-flight diagnostics, nothing ran).
#[derive(Debug, Clone, Default)]
pub struct RunResult {
    pub status: String,
    pub done: bool,
    pub detached: bool,
    pub handle: String,
    /// The script's value (`Value::Null` for none).
    pub value: Value,
    pub error: String,
    pub events: Vec<String>,
    pub diagnostics: Vec<Diagnostic>,
    pub limit: String,
}

/// One persisted top-level binding of a session.
#[derive(Debug, Clone)]
pub struct Var {
    pub name: String,
    pub info: Value,
}

/// Receives each `print()` line as it happens: (run, text).
pub type OnLog = Arc<dyn Fn(&str, &str) + Send + Sync>;

/// Tunes [`CodeRuntime::open`].
#[derive(Clone, Default)]
pub struct SessionOptions {
    /// Names the session (default: generated). It is the ledger key.
    pub id: Option<String>,
    /// Session-wide defaults (`max_calls`, `max_events`).
    pub limits: Option<Map<String, Value>>,
    /// Receives each `print()` line as it happens: (run, text).
    pub on_log: Option<OnLog>,
}

/// Tunes runtime creation and sessions. The default is usable.
#[derive(Clone, Default)]
pub struct Config {
    /// Holds the driver copy and the process ledger (`None` ⇒ [`state_dir`]).
    pub state_dir: Option<PathBuf>,
    /// A run's limit when [`RunOptions::timeout`] is `None` (default 120s).
    pub default_timeout: Option<Duration>,
    /// How long past a run's limit the host waits before probing the child and killing it
    /// if silent (default 3s).
    pub watchdog_grace: Option<Duration>,
    /// Bounds control requests (check, cancel, vars, ...); no reply means the child is
    /// wedged and the session is lost (default 10s).
    pub reply_timeout: Option<Duration>,
    /// How often the ledger entry's `lastSeenAt` is refreshed (default 30s).
    pub heartbeat: Option<Duration>,
    /// Overrides the engine binary (a name or path) for a "node" or "bun" runtime; the
    /// version check still applies.
    pub command: Option<String>,
    /// Runs this driver file instead of the embedded one (tests).
    pub driver_path: Option<PathBuf>,
}

impl Config {
    pub(crate) fn default_timeout(&self) -> Duration {
        self.default_timeout.unwrap_or(Duration::from_secs(120))
    }
    pub(crate) fn watchdog_grace(&self) -> Duration {
        self.watchdog_grace.unwrap_or(Duration::from_secs(3))
    }
    pub(crate) fn reply_timeout(&self) -> Duration {
        self.reply_timeout.unwrap_or(Duration::from_secs(10))
    }
    pub(crate) fn heartbeat(&self) -> Duration {
        self.heartbeat.unwrap_or(Duration::from_secs(30))
    }
}

/// Returned at creation when an engine is not usable.
#[derive(Debug, Clone)]
pub struct RuntimeUnavailableError {
    pub runtime: String,
    /// "missing", "too-old" or "broken".
    pub reason: String,
    pub version: String,
    pub min: String,
    pub detail: String,
}

impl std::fmt::Display for RuntimeUnavailableError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self.reason.as_str() {
            "too-old" => write!(
                f,
                "coderuntime: runtime {:?} version {} is below the minimum {}",
                self.runtime, self.version, self.min
            ),
            "missing" => write!(
                f,
                "coderuntime: runtime {:?} not found on PATH: {}",
                self.runtime, self.detail
            ),
            _ => write!(
                f,
                "coderuntime: runtime {:?} unusable: {}",
                self.runtime, self.detail
            ),
        }
    }
}

impl std::error::Error for RuntimeUnavailableError {}

/// Every way the code runtime fails after creation.
#[derive(Debug, Clone, thiserror::Error)]
pub enum CodeRuntimeError {
    #[error("{0}")]
    Unavailable(#[from] RuntimeUnavailableError),
    #[error("coderuntime: unknown runtime {name:?} (registered: node, bun, auto)")]
    UnknownRuntime { name: String },
    /// The engine child died or was killed by the host watchdog; the session's scope is
    /// gone and it must be reopened. `timeout` is true when the watchdog killed it.
    #[error("coderuntime: session {session} lost: {reason}")]
    SessionLost {
        session: String,
        reason: String,
        timeout: bool,
    },
    #[error("coderuntime: session is closed")]
    Closed,
    /// The token passed to `run` was cancelled (the run was stopped, the session survives).
    #[error("coderuntime: cancelled")]
    Cancelled,
    #[error("{0}")]
    Other(String),
}

// -- engine resolution -------------------------------------------------------------

#[derive(Debug, Clone)]
pub(crate) struct Engine {
    pub name: String,
    pub path: PathBuf,
    pub version: String,
}

fn parse_version(s: &str) -> Option<[u64; 3]> {
    let re = regex::Regex::new(r"(\d+)\.(\d+)(?:\.(\d+))?").ok()?;
    let c = re.captures(s)?;
    let mut v = [0u64; 3];
    for (i, slot) in v.iter_mut().enumerate() {
        if let Some(m) = c.get(i + 1) {
            *slot = m.as_str().parse().unwrap_or(0);
        }
    }
    Some(v)
}

pub(crate) fn look_path(bin: &str) -> Result<PathBuf, String> {
    let is_exec = |p: &Path| -> bool {
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            p.metadata()
                .map(|m| m.is_file() && m.permissions().mode() & 0o111 != 0)
                .unwrap_or(false)
        }
        #[cfg(not(unix))]
        {
            p.is_file()
        }
    };
    if bin.contains(std::path::MAIN_SEPARATOR) || bin.contains('/') {
        let p = PathBuf::from(bin);
        return if is_exec(&p) {
            Ok(p)
        } else {
            Err(format!("{bin}: no such executable"))
        };
    }
    let path = std::env::var_os("PATH").unwrap_or_default();
    for dir in std::env::split_paths(&path) {
        let cand = dir.join(bin);
        if is_exec(&cand) {
            return Ok(cand);
        }
    }
    Err(format!("{bin:?}: executable file not found in $PATH"))
}

fn resolve_engine(name: &str, cfg: &Config) -> Result<Engine, RuntimeUnavailableError> {
    let unavailable =
        |reason: &str, detail: String, version: String, min: String| RuntimeUnavailableError {
            runtime: name.into(),
            reason: reason.into(),
            version,
            min,
            detail,
        };
    let bin = cfg.command.clone().unwrap_or_else(|| name.to_string());
    let path =
        look_path(&bin).map_err(|e| unavailable("missing", e, String::new(), String::new()))?;
    let out = std::process::Command::new(&path)
        .arg("--version")
        .stdin(std::process::Stdio::null())
        .output()
        .map_err(|e| {
            unavailable(
                "broken",
                format!("{bin} --version: {e}"),
                String::new(),
                String::new(),
            )
        })?;
    let text = String::from_utf8_lossy(&out.stdout).trim().to_string();
    if !out.status.success() {
        return Err(unavailable(
            "broken",
            format!("{bin} --version: {}", out.status),
            String::new(),
            String::new(),
        ));
    }
    let v = parse_version(&text).ok_or_else(|| {
        unavailable(
            "broken",
            format!("{bin} --version printed {text:?}"),
            String::new(),
            String::new(),
        )
    })?;
    let min = if name == "bun" { MIN_BUN } else { MIN_NODE };
    if let Some(mv) = parse_version(min)
        && v < mv
    {
        return Err(unavailable(
            "too-old",
            String::new(),
            format!("{}.{}.{}", v[0], v[1], v[2]),
            min.into(),
        ));
    }
    Ok(Engine {
        name: name.into(),
        path,
        version: format!("{}.{}.{}", v[0], v[1], v[2]),
    })
}

/// Resolves the engine for `name` ("node", "bun", "auto"; "" is auto: node, then bun).
pub(crate) fn resolve(name: &str, cfg: &Config) -> Result<Engine, CodeRuntimeError> {
    match name {
        "node" | "bun" => Ok(resolve_engine(name, cfg)?),
        "" | "auto" => {
            let mut errs = Vec::new();
            for n in ["node", "bun"] {
                match resolve_engine(n, cfg) {
                    Ok(e) => return Ok(e),
                    Err(e) => errs.push(e.to_string()),
                }
            }
            Err(RuntimeUnavailableError {
                runtime: "auto".into(),
                reason: "missing".into(),
                version: String::new(),
                min: String::new(),
                detail: format!("no usable engine: {}", errs.join("; ")),
            }
            .into())
        }
        other => Err(CodeRuntimeError::UnknownRuntime { name: other.into() }),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn version_parse() {
        for (s, want) in [
            ("v26.7.0", [26, 7, 0]),
            ("1.4.3", [1, 4, 3]),
            ("bun 1.2 (abc)", [1, 2, 0]),
        ] {
            assert_eq!(parse_version(s), Some(want), "{s}");
        }
        assert_eq!(parse_version("garbage"), None);
    }

    #[test]
    fn driver_matches_canonical() {
        let canon =
            Path::new(env!("CARGO_MANIFEST_DIR")).join("../conformance/code-runtime/driver.mjs");
        let Ok(canon) = std::fs::read(&canon) else {
            return; // the packaged crate has no conformance tree
        };
        assert_eq!(
            canon,
            driver_source(),
            "embedded driver differs from conformance/code-runtime/driver.mjs"
        );
        assert_eq!(driver_sha256().len(), 64);
    }
}
