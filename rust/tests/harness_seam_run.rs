//! The client seam of SPEC §8D.1 that freehand builds on (per-call `send`, `on_rejected`,
//! usage on `after_llm`, run info, `tools_for_run`, `end_run`, `part_supported`), hermetic.

mod common;

use std::sync::{Arc, Mutex};

use common::{Resp, serve};
use serde_json::{Value, json};
use tokio_util::sync::CancellationToken;
use toolnexus::client::{
    AfterLlmEvent, BeforeLlmEvent, BoxFuture, ClientOptions, Hooks, InProcessOptions,
    InProcessResponse, InProcessUsage, LlmOverride, RejectedEvent, Style, create_client,
    create_in_process_client, part_supported,
};
use toolnexus::harness::{ClientOverrides, Harness, RunInfo, current_run};
use toolnexus::tool::ContentPart;
use toolnexus::{BuiltinsConfig, Toolkit, ToolkitOptions, create_toolkit};

async fn empty_toolkit() -> Toolkit {
    create_toolkit(ToolkitOptions {
        builtins: Some(BuiltinsConfig::off()),
        ..Default::default()
    })
    .await
    .unwrap()
}

type Seen = Arc<Mutex<Vec<Vec<Value>>>>;

fn generator(seen: Seen, usage: Option<InProcessUsage>) -> toolnexus::client::GenerateFn {
    Arc::new(move |req| {
        let seen = seen.clone();
        Box::pin(async move {
            seen.lock().unwrap().push(req.messages.clone());
            Ok(InProcessResponse {
                content: "ok".into(),
                usage,
                ..Default::default()
            })
        })
    })
}

#[tokio::test]
async fn send_reaches_the_model_once_and_is_never_stored() {
    let seen: Seen = Arc::default();
    let later: Seen = Arc::default();
    let l2 = later.clone();
    let hooks = Hooks {
        before_llm: Some(Arc::new(move |ev: BeforeLlmEvent| {
            l2.lock().unwrap().push(ev.messages.clone());
            let mut out = ev.messages;
            out.push(json!({"role": "user", "content": "SENT-ONLY"}));
            Box::pin(async move {
                Ok(Some(LlmOverride {
                    send: Some(out),
                    ..Default::default()
                }))
            })
        })),
        ..Default::default()
    };
    let c = create_in_process_client(InProcessOptions {
        model: "m".into(),
        generate: Some(generator(seen.clone(), None)),
        hooks,
        ..Default::default()
    });
    let r = c.run("go", &empty_toolkit().await).await.unwrap();
    assert!(
        seen.lock().unwrap()[0]
            .iter()
            .any(|m| m["content"] == "SENT-ONLY")
    );
    assert!(
        !Value::Array(r.messages).to_string().contains("SENT-ONLY"),
        "never stored"
    );
    assert!(
        !Value::Array(later.lock().unwrap()[0].clone())
            .to_string()
            .contains("SENT-ONLY")
    );
}

#[tokio::test]
async fn after_llm_carries_this_calls_usage() {
    let got = Arc::new(Mutex::new(Vec::<i64>::new()));
    let g2 = got.clone();
    let hooks = Hooks {
        after_llm: Some(Arc::new(move |ev: AfterLlmEvent| {
            g2.lock().unwrap().push(ev.usage.prompt_tokens);
            Box::pin(async { Ok(()) })
        })),
        ..Default::default()
    };
    let c = create_in_process_client(InProcessOptions {
        model: "m".into(),
        generate: Some(generator(
            Arc::default(),
            Some(InProcessUsage {
                prompt_tokens: 42,
                completion_tokens: 3,
                total_tokens: 45,
            }),
        )),
        hooks,
        ..Default::default()
    });
    c.run("go", &empty_toolkit().await).await.unwrap();
    assert_eq!(*got.lock().unwrap(), vec![42]);
}

/// A harness that records the run info its hooks and its `tools_for_run` / `end_run` see.
struct Probe {
    log: Arc<Mutex<Vec<String>>>,
    cancel: Arc<Mutex<Option<CancellationToken>>>,
}

impl Harness for Probe {
    fn tools(&self, base: &Toolkit) -> Toolkit {
        base.clone()
    }
    fn tools_for_run(&self, run: &RunInfo, base: &Toolkit) -> Toolkit {
        self.log
            .lock()
            .unwrap()
            .push(format!("tools_for_run {}", run.conversation_id));
        base.clone()
    }
    fn end_run(&self, run: &RunInfo) {
        self.log
            .lock()
            .unwrap()
            .push(format!("end_run {}", run.conversation_id));
        *self.cancel.lock().unwrap() = Some(run.cancel.clone());
    }
    fn prompt(&self, base: &str) -> String {
        base.to_string()
    }
    fn hooks(&self) -> Option<Hooks> {
        let log = self.log.clone();
        Some(Hooks {
            before_llm: Some(Arc::new(move |_ev: BeforeLlmEvent| {
                let r = current_run().expect("a run is in progress inside a hook");
                log.lock()
                    .unwrap()
                    .push(format!("before_llm {} {:?}", r.conversation_id, r.style));
                Box::pin(async { Ok(None) })
            })),
            ..Default::default()
        })
    }
    fn client_overrides(&self) -> Option<ClientOverrides> {
        None
    }
    fn close(&self) -> BoxFuture<Result<(), String>> {
        Box::pin(async { Ok(()) })
    }
}

#[tokio::test]
async fn run_info_tools_for_run_and_end_run() {
    let log: Arc<Mutex<Vec<String>>> = Arc::default();
    let cancel = Arc::new(Mutex::new(None));
    let c = create_in_process_client(InProcessOptions {
        model: "m".into(),
        generate: Some(generator(Arc::default(), None)),
        ..Default::default()
    })
    .with_harness(Arc::new(Probe {
        log: log.clone(),
        cancel: cancel.clone(),
    }));
    c.run("go", &empty_toolkit().await).await.unwrap();
    assert_eq!(
        *log.lock().unwrap(),
        vec!["tools_for_run ", "before_llm  OpenAI", "end_run "],
        "end_run runs before run returns"
    );
    assert!(current_run().is_none(), "no run outside");
    let tok = cancel.lock().unwrap().clone().unwrap();
    assert!(
        tok.is_cancelled(),
        "with a harness the run's cancellation ends when the run returns"
    );
}

#[tokio::test]
async fn on_rejected_is_offered_once_per_turn_and_never_for_a_context_overflow() {
    for (status, body, asked) in [
        (400u16, r#"{"error":{"message":"bad messages"}}"#, 1usize),
        (
            400,
            r#"{"error":{"code":"context_length_exceeded","message":"too long"}}"#,
            0,
        ),
    ] {
        let hits = Arc::new(Mutex::new(0usize));
        let h2 = hits.clone();
        let srv = serve(move |_req| {
            *h2.lock().unwrap() += 1;
            async move { Resp::status(status, body) }
        })
        .await;
        let offered = Arc::new(Mutex::new(Vec::<(u16, usize)>::new()));
        let o2 = offered.clone();
        struct Rej(Arc<Mutex<Vec<(u16, usize)>>>);
        impl Harness for Rej {
            fn tools(&self, base: &Toolkit) -> Toolkit {
                base.clone()
            }
            fn prompt(&self, base: &str) -> String {
                base.to_string()
            }
            fn hooks(&self) -> Option<Hooks> {
                None
            }
            fn client_overrides(&self) -> Option<ClientOverrides> {
                let seen = self.0.clone();
                Some(ClientOverrides {
                    on_rejected: Some(Arc::new(move |ev: RejectedEvent| {
                        seen.lock().unwrap().push((ev.status, ev.messages.len()));
                        Box::pin(async {
                            // retry once with a different message list
                            Ok(Some(LlmOverride {
                                send: Some(vec![json!({"role": "user", "content": "again"})]),
                                ..Default::default()
                            }))
                        })
                    })),
                    ..Default::default()
                })
            }
            fn close(&self) -> BoxFuture<Result<(), String>> {
                Box::pin(async { Ok(()) })
            }
        }
        let c = create_client(ClientOptions {
            base_url: srv.url.clone(),
            style: Style::OpenAI,
            model: "m".into(),
            api_key: "YOUR_KEY_HERE".into(),
            max_turns: 3,
            ..Default::default()
        })
        .with_harness(Arc::new(Rej(o2)));
        let r = c.run("go", &empty_toolkit().await).await;
        assert!(
            r.is_err(),
            "the retry is refused too, and the error surfaces"
        );
        assert_eq!(offered.lock().unwrap().len(), asked, "{status} {body}");
        if asked == 1 {
            assert_eq!(*hits.lock().unwrap(), 2, "one retry, no more");
        }
    }
}

#[test]
fn part_supported_names_what_a_style_can_carry() {
    let img = ContentPart {
        kind: "image".into(),
        mime_type: "image/png".into(),
        data: "AAAA".into(),
        ..Default::default()
    };
    let aud = ContentPart {
        kind: "audio".into(),
        mime_type: "audio/wav".into(),
        data: "AAAA".into(),
        ..Default::default()
    };
    assert!(part_supported(Style::OpenAI, &img) && part_supported(Style::Anthropic, &img));
    assert!(!part_supported(Style::Anthropic, &aud));
}
