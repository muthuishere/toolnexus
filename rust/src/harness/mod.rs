//! Harness styles and the harness seam (SPEC §8D).
//!
//! The seam ([`Harness`], [`chain_hooks`], the registry) lets a style compose with the
//! host's client: [`FreehandHarness`] (a `bash` tool, history pruning) and
//! [`CodemodeHarness`] (the model sees only `REPL` + `Poll`; every tool is
//! `ops.<name>(args)` in a persistent node or bun session) are the embedded adapters.
//! Nothing here is reachable from the default client: a program that never names a
//! harness runs byte-identical to before.
//!
//! The older stand-alone wrappers are kept as they were (doc-deprecated, see each):
//!
//! - [`freehand::FreehandClient`]: tiny prompt, `bash` + `history` only.
//! - [`codemode::CodeModeClient`]: the model sees only `REPL` + `Poll`; every tool of
//!   the wrapped toolkit is `tools.<name>(args)` inside a Node script.

pub mod codemode;
pub mod codemode_harness;
pub mod freehand;
pub mod freehand_harness;
pub mod history;
pub mod kit;
mod seam;

pub use codemode::{CodeModeClient, CodeModeOptions};
pub use codemode_harness::{CodemodeHarness, CodemodeOptions};
pub use freehand::{FreehandClient, FreehandOptions};
pub use freehand_harness::{
    CostFn, FreehandHarness, FreehandHarnessOptions, MeterOptions, MeterUsage, PromptMode,
    TranscriptEdit,
};
pub use history::{History, PruneEvent, history_hook};
pub(crate) use seam::apply_harness;
pub use seam::{
    ClientOverrides, HARNESS_API, Harness, HarnessConfig, HarnessFactory, HarnessInfo, RunInfo,
    chain_hooks, current_run, harnesses, in_run, lookup_harness, register_harness,
};

use std::sync::Once;

use crate::coderuntime::RuntimeUnavailableError;

/// Every way building a harness (or one of the legacy styles) can fail.
#[derive(Debug, thiserror::Error)]
pub enum HarnessError {
    #[error("{0}")]
    Toolkit(#[from] crate::ToolkitError),
    /// The JS runtime for the legacy code mode is not on PATH.
    #[error("codemode: runtime {0:?} not found")]
    RuntimeNotFound(String),
    /// A harness name that is not registered.
    #[error("toolnexus: unknown harness {name:?} (registered: {registered:?})")]
    Unknown {
        name: String,
        registered: Vec<String>,
    },
    /// A harness built for another `HARNESS_API`.
    #[error("toolnexus: harness {name:?} targets harnessApi {got}, this build is {want}")]
    Api { name: String, got: u32, want: u32 },
    /// A bad config value or registration.
    #[error("toolnexus: {0}")]
    Invalid(String),
    /// The configured shell is not installed (freehand), found at creation.
    #[error("toolnexus/freehand: shell {shell:?} not found: {detail}")]
    ShellMissing { shell: String, detail: String },
    /// The code runtime (node or bun) is missing or too old (codemode), found at creation.
    #[error("{0}")]
    Runtime(#[from] RuntimeUnavailableError),
}

/// Print `msg` through `sink` the first time only (per `once`), unless acknowledged.
pub(crate) fn warn_once(once: &Once, acknowledged: bool, msg: &str, sink: impl FnOnce(&str)) {
    if !acknowledged {
        once.call_once(|| sink(msg));
    }
}

pub(crate) fn to_stderr(msg: &str) {
    eprintln!("{msg}");
}

/// A `custom`-source tool whose execute returns a full [`ToolResult`] (so it can carry
/// metadata and `isError`), for the adapters' own tools.
pub(crate) fn custom_tool<F, Fut>(
    name: &str,
    description: &str,
    schema: serde_json::Value,
    f: F,
) -> crate::Tool
where
    F: Fn(serde_json::Value, crate::ToolContext) -> Fut + Send + Sync + 'static,
    Fut: std::future::Future<Output = crate::ToolResult> + Send + 'static,
{
    crate::Tool {
        name: name.into(),
        description: description.into(),
        input_schema: schema,
        source: crate::ToolSource::Custom,
        execute: std::sync::Arc::new(move |a, c| Box::pin(f(a, c))),
        hints: None,
        concurrency_safe: None,
        output_schema: None,
        annotations: None,
    }
}
