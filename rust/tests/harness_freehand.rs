//! The freehand harness adapter (SPEC §8D.1), hermetic: an in-process scripted model,
//! real `bash`. Port of `golang/harness/freehand/adapter_test.go`.

use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::{Value, json};
use tokio_util::sync::CancellationToken;
use toolnexus::client::{
    AfterToolEvent, BeforeToolEvent, Hooks, InProcessOptions, InProcessRequest, InProcessResponse,
    InProcessToolCall, InProcessUsage, ToolOverride, create_client_e, create_in_process_client,
};
use toolnexus::harness::kit::{KitCase, run_kit};
use toolnexus::harness::{
    FreehandHarness, FreehandHarnessOptions, Harness, HarnessError, MeterOptions, PromptMode,
    PruneEvent, harnesses, lookup_harness,
};
use toolnexus::{BuiltinsConfig, ToolResult, ToolSource, Toolkit, ToolkitOptions, create_toolkit};

/// An in-process model: step i returns steps[i] (the last repeats); every request it was
/// handed is kept.
struct Script {
    steps: Vec<InProcessResponse>,
    reqs: Mutex<Vec<InProcessRequest>>,
    usage: Option<InProcessUsage>,
}

impl Script {
    fn new(steps: Vec<InProcessResponse>) -> Arc<Script> {
        Arc::new(Script {
            steps,
            reqs: Mutex::default(),
            usage: None,
        })
    }
    fn with_usage(steps: Vec<InProcessResponse>, u: InProcessUsage) -> Arc<Script> {
        Arc::new(Script {
            steps,
            reqs: Mutex::default(),
            usage: Some(u),
        })
    }
    fn gen_fn(self: &Arc<Self>) -> toolnexus::client::GenerateFn {
        let s = self.clone();
        Arc::new(move |req| {
            let s = s.clone();
            Box::pin(async move {
                let mut reqs = s.reqs.lock().unwrap();
                let n = reqs.len().min(s.steps.len() - 1);
                reqs.push(req);
                let mut r = s.steps[n].clone();
                r.usage = s.usage;
                Ok(r)
            })
        })
    }
    fn req(&self, i: usize) -> InProcessRequest {
        self.reqs.lock().unwrap()[i].clone()
    }
    fn count(&self) -> usize {
        self.reqs.lock().unwrap().len()
    }
}

fn call(id: &str, name: &str, args: Value) -> InProcessResponse {
    InProcessResponse {
        tool_calls: vec![InProcessToolCall {
            id: id.into(),
            name: name.into(),
            arguments: args,
        }],
        ..Default::default()
    }
}
fn call_bash(id: &str, cmd: &str) -> InProcessResponse {
    call(id, "bash", json!({"command": cmd}))
}
fn call_history(id: &str, drop: &[&str]) -> InProcessResponse {
    call(id, "history", json!({"drop": drop}))
}
fn say(s: &str) -> InProcessResponse {
    InProcessResponse {
        content: s.into(),
        ..Default::default()
    }
}

fn harness(o: FreehandHarnessOptions) -> FreehandHarness {
    FreehandHarness::new(FreehandHarnessOptions {
        acknowledge_trusted: true,
        ..o
    })
    .unwrap()
}

fn attach(
    s: &Arc<Script>,
    hooks: Hooks,
    max_turns: usize,
    o: FreehandHarnessOptions,
) -> toolnexus::client::Client {
    let c = create_in_process_client(InProcessOptions {
        model: "m".into(),
        generate: Some(s.gen_fn()),
        system_prompt: "HOST-PROMPT".into(),
        hooks,
        max_turns,
        ..Default::default()
    });
    FreehandHarness::attach(
        &c,
        FreehandHarnessOptions {
            acknowledge_trusted: true,
            ..o
        },
    )
    .unwrap()
}

async fn empty_toolkit() -> Toolkit {
    create_toolkit(ToolkitOptions {
        builtins: Some(BuiltinsConfig::off()),
        ..Default::default()
    })
    .await
    .unwrap()
}

fn tool_msg(req: &InProcessRequest, id: &str) -> String {
    req.messages
        .iter()
        .find(|m| m["role"] == "tool" && m["tool_call_id"] == id)
        .map(|m| m["content"].as_str().unwrap_or("").to_string())
        .unwrap_or_else(|| "<absent>".into())
}

#[tokio::test]
async fn kit_hooks_chain_cancel_and_idempotent_close() {
    let r = run_kit(KitCase {
        new: Arc::new(|| {
            let h: Arc<dyn Harness> = Arc::new(
                FreehandHarness::new(FreehandHarnessOptions {
                    acknowledge_trusted: true,
                    ..Default::default()
                })
                .map_err(|e| e.to_string())?,
            );
            Ok(h)
        }),
        cancel_tool: "bash".into(),
        cancel_args: json!({"command": "sleep 30"}),
    })
    .await;
    assert_eq!(r, Ok(()));
}

#[tokio::test]
async fn bash_runs_through_the_same_loop_and_prompt_appends() {
    let s = Script::new(vec![
        call_bash("c1", "echo hi-from-shell"),
        say("the shell said hi"),
    ]);
    let c = attach(&s, Hooks::default(), 0, Default::default());
    let res = c.run("go", &empty_toolkit().await).await.unwrap();
    assert_eq!(res.text, "the shell said hi");
    assert!(tool_msg(&s.req(1), "c1").contains("hi-from-shell"));
    let sys = s.req(0).messages[0]["content"]
        .as_str()
        .unwrap()
        .to_string();
    assert!(
        sys.starts_with("HOST-PROMPT\n\n") && sys.contains("bash"),
        "{sys}"
    );
}

#[tokio::test]
async fn deny_rule_blocks_bash_and_cancel_kills_sleep() {
    let dir = std::env::temp_dir().join(format!("tn-fh-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let marker = dir.join("marker");
    let seen = Arc::new(Mutex::new(Vec::<String>::new()));
    let seen2 = seen.clone();
    let hooks = Hooks {
        before_tool: Some(Arc::new(move |ev: BeforeToolEvent| {
            seen2.lock().unwrap().push(ev.name.clone());
            let deny = ev.name == "bash"
                && ev.args["command"]
                    .as_str()
                    .is_some_and(|c| c.contains("touch"));
            Box::pin(async move {
                Ok(deny.then(|| ToolOverride {
                    result: Some(ToolResult::error("denied by policy")),
                    ..Default::default()
                }))
            })
        })),
        ..Default::default()
    };
    // builtins ON: the host toolkit already has its own bash; freehand's replaces it and
    // the same name-keyed rule gates it.
    let tk = create_toolkit(ToolkitOptions::default()).await.unwrap();
    let s = Script::new(vec![
        call_bash("d1", &format!("touch {}", marker.display())),
        say("ok"),
    ]);
    let c = attach(&s, hooks, 0, Default::default());
    c.run("go", &tk).await.unwrap();
    assert!(!marker.exists(), "deny rule did not stop the command");
    assert_eq!(tool_msg(&s.req(1), "d1"), "denied by policy");
    assert_eq!(*seen.lock().unwrap(), vec!["bash".to_string()]);

    // cancelling the turn kills a running sleep (and its process group) promptly
    let s2 = Script::new(vec![call_bash("z1", "sleep 30; echo late"), say("ok")]);
    let c2 = attach(&s2, Hooks::default(), 0, Default::default());
    let tok = CancellationToken::new();
    let t2 = tok.clone();
    tokio::spawn(async move {
        tokio::time::sleep(Duration::from_millis(500)).await;
        t2.cancel();
    });
    let start = Instant::now();
    let _ = c2
        .run_ctx(tok, "go", &empty_toolkit().await, Vec::new())
        .await;
    assert!(
        start.elapsed() < Duration::from_secs(8),
        "cancel took {:?}",
        start.elapsed()
    );
    let _ = std::fs::remove_dir_all(dir);
}

#[tokio::test]
async fn bash_replaces_builtin_and_hide_other_builtins() {
    let tk = create_toolkit(ToolkitOptions::default()).await.unwrap();
    tk.register([toolnexus::Tool {
        name: "srv_ping".into(),
        description: String::new(),
        input_schema: json!({"type": "object"}),
        source: ToolSource::Mcp,
        execute: Arc::new(|_, _| Box::pin(async { ToolResult::ok("") })),
        hints: None,
        concurrency_safe: None,
        output_schema: None,
        annotations: None,
    }]);
    let builtin_bash = tk.get("bash").expect("builtin bash");
    let n_builtin = tk
        .tools()
        .iter()
        .filter(|t| t.source == ToolSource::Builtin)
        .count();
    assert!(n_builtin >= 2);
    let count = |k: &Toolkit, n: &str| k.tools().iter().filter(|t| t.name == n).count();
    // keep_tools: the 0.32 surface (the default surface is covered by the freehand
    // default-surface tests)
    let keep = harness(FreehandHarnessOptions {
        keep_tools: true,
        ..Default::default()
    })
    .tools(&tk);
    assert_eq!(
        (
            count(&keep, "bash"),
            count(&keep, "history"),
            count(&keep, "srv_ping")
        ),
        (1, 1, 1)
    );
    assert_eq!(
        keep.tools().len(),
        tk.tools().len() + 1,
        "one-for-one replace plus history"
    );
    let got = keep.get("bash").unwrap();
    assert!(got.source != ToolSource::Builtin && got.hints == builtin_bash.hints);
    let hide = harness(FreehandHarnessOptions {
        keep_tools: true,
        hide_other_builtins: true,
        ..Default::default()
    })
    .tools(&tk);
    assert!(hide.tools().iter().all(|t| t.source != ToolSource::Builtin));
    assert_eq!((count(&hide, "bash"), count(&hide, "srv_ping")), (1, 1));
    assert_eq!(tk.tools().len(), n_builtin + 1, "base toolkit was mutated");
    assert!(tk.get("history").is_none());
}

#[tokio::test]
async fn history_drop_by_id_stubs_only_chosen_and_batches() {
    let run = |every: usize| async move {
        let evs = Arc::new(Mutex::new(Vec::<PruneEvent>::new()));
        let e2 = evs.clone();
        let s = Script::new(vec![
            call_bash("c1", "echo one"),
            call_bash("c2", "echo two"),
            call_history("h1", &["c1"]),
            call_bash("c3", "echo three"),
            call_bash("c4", "echo four"),
            say("done"),
        ]);
        let c = attach(
            &s,
            Hooks::default(),
            0,
            FreehandHarnessOptions {
                keep_tools: true,
                prune_every_turns: every,
                on_prune: Some(Arc::new(move |e| e2.lock().unwrap().push(e))),
                ..Default::default()
            },
        );
        let res = c.run("go", &empty_toolkit().await).await.unwrap();
        assert_eq!(res.status, "done");
        let evs = evs.lock().unwrap().clone();
        (s, evs)
    };
    // every=1: the request after the history call already carries the stub
    let (s, evs) = run(1).await;
    let r = s.req(3);
    assert_eq!(tool_msg(&r, "c1"), "[pruned by model: call c1]");
    assert!(tool_msg(&r, "c2").contains("two"));
    assert_eq!(evs.len(), 1);
    assert_eq!(evs[0].stubbed, vec!["c1".to_string()]);
    assert_eq!(
        tool_msg(&s.req(5), "c1"),
        "[pruned by model: call c1]",
        "stub must persist"
    );
    // every=5: call 4 is untouched, call 5 applies the queued drop
    let (s, _) = run(5).await;
    assert!(
        tool_msg(&s.req(3), "c1").contains("one"),
        "batched prune must wait"
    );
    assert_eq!(
        tool_msg(&s.req(4), "c1"),
        "[pruned by model: call c1]",
        "batch never applied"
    );
}

#[tokio::test]
async fn after_tool_sees_history_call_id_and_dropped_ids() {
    let got = Arc::new(Mutex::new(None::<AfterToolEvent>));
    let g2 = got.clone();
    let hooks = Hooks {
        after_tool: Some(Arc::new(move |ev: AfterToolEvent| {
            if ev.name == "history" {
                *g2.lock().unwrap() = Some(ev);
            }
            Box::pin(async { Ok(None) })
        })),
        ..Default::default()
    };
    let s = Script::new(vec![
        call_bash("c1", "echo one"),
        call_history("h9", &["c1", "c0"]),
        say("ok"),
    ]);
    attach(
        &s,
        hooks,
        0,
        FreehandHarnessOptions {
            keep_tools: true,
            ..Default::default()
        },
    )
    .run("go", &empty_toolkit().await)
    .await
    .unwrap();
    let ev = got.lock().unwrap().clone().expect("history after_tool");
    assert_eq!(ev.id, "h9");
    assert_eq!(
        ev.result.metadata.unwrap()["history"]["drop"],
        json!(["c1", "c0"])
    );
}

#[test]
fn prompt_modes() {
    let p = |m: PromptMode, base: &str| {
        harness(FreehandHarnessOptions {
            prompt: "FH".into(),
            prompt_mode: m,
            ..Default::default()
        })
        .prompt(base)
    };
    assert_eq!(p(PromptMode::default(), "HOST"), "HOST\n\nFH");
    assert_eq!(p(PromptMode::Append, "HOST"), "HOST\n\nFH");
    assert_eq!(p(PromptMode::Prepend, "HOST"), "FH\n\nHOST");
    assert_eq!(p(PromptMode::Replace, "HOST"), "FH");
    assert_eq!(p(PromptMode::default(), ""), "FH");
}

#[tokio::test]
async fn meter_line_n_a_when_fields_missing_and_cost_when_known() {
    let run = |m: Option<MeterOptions>| async move {
        let s = Script::with_usage(
            vec![call_bash("c1", "echo x"), say("done")],
            InProcessUsage {
                prompt_tokens: 1500,
                completion_tokens: 10,
                total_tokens: 1510,
            },
        );
        let c = attach(
            &s,
            Hooks::default(),
            0,
            FreehandHarnessOptions {
                keep_tools: true,
                meter: m,
                ..Default::default()
            },
        );
        c.run("go", &empty_toolkit().await).await.unwrap();
        assert!(
            !format!("{:?}", s.req(0).messages).contains("[meter]"),
            "no usage yet on the first call"
        );
        let r1 = s.req(1);
        r1.messages.last().unwrap()["content"]
            .as_str()
            .unwrap()
            .to_string()
    };
    assert_eq!(
        run(Some(MeterOptions::default())).await,
        "[meter] context 1.5k tokens | cache hit n/a | cost n/a"
    );
    let got = run(Some(MeterOptions {
        cost: Some(Arc::new(|u| Some(u.prompt_tokens as f64 * 1e-6))),
    }))
    .await;
    assert!(got.ends_with("cost $0.0015"), "{got}");
    // off by default: no meter line anywhere
    let s = Script::with_usage(
        vec![call_bash("c1", "echo x"), say("d")],
        InProcessUsage {
            prompt_tokens: 5,
            ..Default::default()
        },
    );
    attach(&s, Hooks::default(), 0, Default::default())
        .run("go", &empty_toolkit().await)
        .await
        .unwrap();
    assert!(!format!("{:?}", s.req(1).messages).contains("[meter]"));
}

#[tokio::test]
async fn streaming_still_emits_text_and_tool_events_with_prune_and_meter() {
    let n = Arc::new(Mutex::new(0usize));
    let stream_gen: toolnexus::client::GenerateStreamFn = Arc::new(move |_c, _req, emit| {
        let n = n.clone();
        Box::pin(async move {
            let k = {
                let mut g = n.lock().unwrap();
                *g += 1;
                *g
            };
            if k == 1 {
                return Ok(InProcessResponse {
                    usage: Some(InProcessUsage {
                        prompt_tokens: 10,
                        ..Default::default()
                    }),
                    ..call_bash("c1", "echo hi")
                });
            }
            emit(toolnexus::client::StreamEvent::text("all "));
            emit(toolnexus::client::StreamEvent::text("done"));
            Ok(InProcessResponse {
                content: "all done".into(),
                usage: Some(InProcessUsage {
                    prompt_tokens: 20,
                    ..Default::default()
                }),
                ..Default::default()
            })
        })
    });
    let c = create_in_process_client(InProcessOptions {
        model: "m".into(),
        generate_stream: Some(stream_gen),
        ..Default::default()
    });
    let c = FreehandHarness::attach(
        &c,
        FreehandHarnessOptions {
            acknowledge_trusted: true,
            meter: Some(MeterOptions::default()),
            prune_every_turns: 1,
            ..Default::default()
        },
    )
    .unwrap();
    let mut rx = c.stream("go", &empty_toolkit().await).unwrap();
    let (mut text, mut kinds) = (String::new(), std::collections::HashSet::new());
    while let Some(ev) = rx.recv().await {
        if ev.kind == "text" {
            text += &ev.delta;
        }
        kinds.insert(ev.kind.clone());
    }
    assert_eq!(text, "all done");
    assert!(
        kinds.contains("tool_call") && kinds.contains("tool_result") && !kinds.contains("error"),
        "{kinds:?}"
    );
}

#[test]
fn shell_missing_is_typed_at_creation() {
    let e = FreehandHarness::new(FreehandHarnessOptions {
        shell: vec!["definitely-not-a-shell-xyz".into(), "-c".into()],
        ..Default::default()
    })
    .err()
    .expect("must fail");
    match e {
        HarnessError::ShellMissing { shell, .. } => assert_eq!(shell, "definitely-not-a-shell-xyz"),
        other => panic!("want ShellMissing, got {other:?}"),
    }
}

#[tokio::test]
async fn registered_for_doctor_and_lookup() {
    assert!(
        harnesses()
            .iter()
            .any(|h| h.name == "freehand" && h.api == toolnexus::harness::HARNESS_API)
    );
    let cfg: toolnexus::harness::HarnessConfig = Arc::new(FreehandHarnessOptions {
        acknowledge_trusted: true,
        ..Default::default()
    });
    assert!(lookup_harness("freehand", Some(&cfg)).is_ok());
    let c = create_client_e(toolnexus::client::ClientOptions {
        harness_name: "freehand".into(),
        harness_config: Some(cfg),
        base_url: "http://x.invalid".into(),
        api_key: "YOUR_KEY_HERE".into(),
        ..Default::default()
    });
    assert!(c.is_ok());
    let bad: toolnexus::harness::HarnessConfig = Arc::new(42u32);
    assert!(
        lookup_harness("freehand", Some(&bad)).is_err(),
        "bad config type must fail"
    );
}

#[tokio::test]
async fn host_budgets_win_and_compaction_off() {
    let ov = harness(FreehandHarnessOptions {
        keep_tools: true,
        max_turns: 50,
        ..Default::default()
    })
    .client_overrides()
    .unwrap();
    assert!(ov.disable_compaction && ov.disable_stop_recovery && ov.max_turns == 50);
    // the default surface turns stop recovery off but leaves reactive compaction on
    let dflt = harness(FreehandHarnessOptions {
        max_turns: 50,
        ..Default::default()
    })
    .client_overrides()
    .unwrap();
    assert!(!dflt.disable_compaction && dflt.disable_stop_recovery && dflt.max_turns == 50);
    assert!(dflt.on_rejected.is_some());
    let keep = harness(FreehandHarnessOptions {
        keep_host_compaction: true,
        ..Default::default()
    })
    .client_overrides()
    .unwrap();
    assert!(!keep.disable_compaction && !keep.disable_stop_recovery);
    // a host max_turns of 2 stops a model that would loop forever, despite the suggested 50
    let s = Script::new(vec![call_bash("c", "echo x")]);
    let c = attach(
        &s,
        Hooks::default(),
        2,
        FreehandHarnessOptions {
            max_turns: 50,
            ..Default::default()
        },
    );
    let _ = c.run("go", &empty_toolkit().await).await;
    assert!(
        s.count() <= 3,
        "host max_turns must win, model was called {} times",
        s.count()
    );
}
