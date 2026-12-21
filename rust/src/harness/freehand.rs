//! FreehandClient: the old stand-alone freehand client.
//!
//! Deprecated: use [`FreehandHarness`](super::FreehandHarness) with
//! [`Client::with_harness`](crate::Client::with_harness), which runs over the host's own
//! client and toolkit. Kept as a thin wrapper over the adapter (mirrors
//! `golang/harness/freehand/legacy.go`): history pruning takes effect on the next call
//! (`prune_every_turns = 1`), the history tool is offered (`keep_history_tool`), and the
//! toolkit is empty with builtins off, so the model sees `bash` and `history`.

use std::path::PathBuf;
use std::sync::Arc;

use super::{FreehandHarness, FreehandHarnessOptions, HarnessError};
use crate::client::{Client, ClientError, ClientOptions, Prompt, RunResult, create_client};
use crate::{BuiltinsConfig, Toolkit, ToolkitOptions, create_toolkit};

/// What the old client's options carry; the adapter's own options are
/// [`FreehandHarnessOptions`].
#[derive(Clone, Default)]
pub struct FreehandOptions {
    /// Base client options (model, endpoint, key, ...).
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
        let h = FreehandHarness::new(FreehandHarnessOptions {
            shell: o.shell,
            dir: o.dir,
            acknowledge_trusted: o.acknowledge_trusted,
            prune_every_turns: 1, // the old prune took effect on the next call
            keep_history_tool: true, // the old client offered history
            ..Default::default()
        })?;
        let tk = create_toolkit(ToolkitOptions {
            builtins: Some(BuiltinsConfig::off()),
            ..Default::default()
        })
        .await?;
        Ok(Self {
            client: create_client(o.client).with_harness(Arc::new(h)),
            tk,
        })
    }

    pub async fn run(&self, prompt: impl Into<Prompt>) -> Result<RunResult, ClientError> {
        self.client.run(prompt, &self.tk).await
    }

    /// The names of the tools the model is offered.
    pub fn tool_names(&self) -> Vec<String> {
        // the toolkit is empty; the adapter adds exactly these two to each run's
        vec!["bash".to_string(), "history".to_string()]
    }

    /// Releases the harness (the tn-tool bridge and private state).
    pub async fn close(&self) -> Result<(), String> {
        self.client.close().await
    }
}
