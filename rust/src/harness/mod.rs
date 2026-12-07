//! OPT-IN client styles, built only on the public toolnexus API. Nothing here is
//! reachable from the default client: a program that never names
//! `toolnexus::harness` runs byte-identical to before.
//!
//! - [`freehand::FreehandClient`]: tiny prompt, `bash` + `history` only; the model
//!   prunes its own old tool output.
//! - [`codemode::CodeModeClient`]: the model sees only `REPL` + `Poll`; every tool of
//!   the wrapped toolkit is `tools.<name>(args)` inside a Node script.

pub mod codemode;
pub mod freehand;

pub use codemode::{CodeModeClient, CodeModeOptions};
pub use freehand::{FreehandClient, FreehandOptions};

use std::sync::Once;

/// Every way building one of the styles can fail.
#[derive(Debug, thiserror::Error)]
pub enum HarnessError {
    #[error("{0}")]
    Toolkit(#[from] crate::ToolkitError),
    /// The JS runtime for code mode is not on PATH.
    #[error("codemode: runtime {0:?} not found")]
    RuntimeNotFound(String),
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
