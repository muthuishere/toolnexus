//! The reusable conformance kit for [`Harness`] adapters (SPEC §8D.1). An adapter's own
//! test calls [`run_kit`] with a factory; it passes only when the three seam properties
//! hold: hooks chain without overwriting the host's, cancellation reaches the harness's
//! tools, and `close` is idempotent. Mirrors `golang/harnesstest`.

use std::sync::{Arc, Mutex};
use std::time::Duration;

use serde_json::{Value, json};
use tokio_util::sync::CancellationToken;

use super::Harness;
use crate::BuiltinsConfig;
use crate::client::{
    AfterToolEvent, BeforeLlmEvent, BeforeToolEvent, Hooks, InProcessOptions, InProcessRequest,
    InProcessResponse, InProcessToolCall, create_in_process_client,
};
use crate::tool::define_tool;
use crate::toolkit::{Toolkit, ToolkitOptions, create_toolkit};

type NewFn = Arc<dyn Fn() -> Result<Arc<dyn Harness>, String> + Send + Sync>;

/// Describes the adapter under test.
#[derive(Clone)]
pub struct KitCase {
    /// Builds a fresh harness (called once per property).
    pub new: NewFn,
    /// Names one of the harness's tools that blocks until its context is cancelled (or for
    /// a long time), and its arguments. Empty skips the cancellation property.
    pub cancel_tool: String,
    pub cancel_args: Value,
}

struct FakeModel {
    tool: String,
    args: Value,
    state: Mutex<(usize, Vec<String>)>,
}

impl FakeModel {
    fn generate(&self, req: InProcessRequest) -> Result<InProcessResponse, String> {
        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(sys) = req.messages.iter().find(|m| m["role"] == "system") {
            st.1.push(sys["content"].as_str().unwrap_or("").to_string());
        }
        st.0 += 1;
        if !self.tool.is_empty() && st.0 == 1 {
            return Ok(InProcessResponse {
                tool_calls: vec![InProcessToolCall {
                    id: "call_1".into(),
                    name: self.tool.clone(),
                    arguments: self.args.clone(),
                }],
                ..Default::default()
            });
        }
        Ok(InProcessResponse {
            content: "done".into(),
            ..Default::default()
        })
    }
}

fn generate_fn(m: Arc<FakeModel>) -> crate::client::GenerateFn {
    Arc::new(move |req| {
        let m = m.clone();
        Box::pin(async move { m.generate(req) })
    })
}

async fn empty_toolkit() -> Result<Toolkit, String> {
    create_toolkit(ToolkitOptions {
        builtins: Some(BuiltinsConfig::off()),
        ..Default::default()
    })
    .await
    .map_err(|e| e.to_string())
}

/// Runs the kit against `c`; `Err` names the first property that failed.
pub async fn run_kit(c: KitCase) -> Result<(), String> {
    hooks_chain(&c).await?;
    cancellation(&c).await?;
    close_idempotent(&c).await
}

async fn hooks_chain(c: &KitCase) -> Result<(), String> {
    let h = (c.new)()?;
    let model = Arc::new(FakeModel {
        tool: "host_echo".into(),
        args: json!({}),
        state: Mutex::default(),
    });
    let events = Arc::new(Mutex::new(Vec::<String>::new()));
    let push = |events: &Arc<Mutex<Vec<String>>>, s: String| {
        events.lock().unwrap_or_else(|e| e.into_inner()).push(s)
    };
    let (e1, e2, e3) = (events.clone(), events.clone(), events.clone());
    let hooks = Hooks {
        before_llm: Some(Arc::new(move |_: BeforeLlmEvent| {
            push(&e1, "host.beforeLLM".into());
            Box::pin(async { Ok(None) })
        })),
        before_tool: Some(Arc::new(move |ev: BeforeToolEvent| {
            push(&e2, format!("host.beforeTool:{}", ev.name));
            Box::pin(async { Ok(None) })
        })),
        after_tool: Some(Arc::new(move |ev: AfterToolEvent| {
            push(&e3, format!("host.afterTool:{}", ev.name));
            Box::pin(async { Ok(None) })
        })),
        ..Default::default()
    };
    let client = create_in_process_client(InProcessOptions {
        model: "m".into(),
        generate: Some(generate_fn(model.clone())),
        system_prompt: "HOST-PROMPT".into(),
        hooks,
        harness: Some(h.clone()),
        ..Default::default()
    });
    let tk = empty_toolkit().await?;
    tk.register([define_tool("host_echo", "echo", None, |_a, _c| async {
        Ok::<_, String>("echoed".to_string())
    })]);
    let res = client.run("go", &tk).await.map_err(|e| e.to_string());
    let _ = h.close().await;
    let res = res?;
    if res.status != "done" {
        return Err(format!("hooks chain: run status {:?}", res.status));
    }
    let got = events.lock().unwrap_or_else(|e| e.into_inner()).join(",");
    for want in [
        "host.beforeLLM",
        "host.beforeTool:host_echo",
        "host.afterTool:host_echo",
    ] {
        if !got.contains(want) {
            return Err(format!("host hook {want:?} was dropped; saw {got}"));
        }
    }
    let sys = model
        .state
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .1
        .clone();
    if sys.is_empty() || !sys[0].contains("HOST-PROMPT") {
        return Err(format!("host system prompt was overwritten: {sys:?}"));
    }
    Ok(())
}

async fn cancellation(c: &KitCase) -> Result<(), String> {
    if c.cancel_tool.is_empty() {
        return Ok(());
    }
    let h = (c.new)()?;
    let model = Arc::new(FakeModel {
        tool: c.cancel_tool.clone(),
        args: c.cancel_args.clone(),
        state: Mutex::default(),
    });
    let client = create_in_process_client(InProcessOptions {
        model: "m".into(),
        generate: Some(generate_fn(model)),
        harness: Some(h.clone()),
        ..Default::default()
    });
    let tk = empty_toolkit().await?;
    let token = CancellationToken::new();
    let t2 = token.clone();
    tokio::spawn(async move {
        tokio::time::sleep(Duration::from_millis(400)).await;
        t2.cancel();
    });
    let r = tokio::time::timeout(
        Duration::from_secs(10),
        client.run_ctx(token, "go", &tk, Vec::new()),
    )
    .await;
    let _ = h.close().await;
    if r.is_err() {
        return Err("cancelling the turn did not stop the harness tool".into());
    }
    Ok(())
}

async fn close_idempotent(c: &KitCase) -> Result<(), String> {
    let h = (c.new)()?;
    for i in 1..=3 {
        h.close().await.map_err(|e| format!("Close #{i}: {e}"))?;
    }
    Ok(())
}
