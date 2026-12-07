//! SPEC §8E long autonomous runs: verify-and-retry, resume after a limit stop
//! (turn-atomic stored history) and the cache-hit share. Hermetic: a loopback
//! fake provider, no network.

mod common;

use std::sync::{Arc, Mutex};
use std::time::Duration;

use common::*;
use serde_json::{Value, json};
use tokio_util::sync::CancellationToken;
use toolnexus::agents::{CompactorOptions, SummarizeFn, compactor};
use toolnexus::client::*;
use toolnexus::{Tool, create_toolkit, define_tool};

type Seen = Arc<Mutex<Vec<Req>>>;

fn echo_tool() -> Tool {
    define_tool("echo", "echo text", None, |a: Value, _| async move {
        Ok::<_, String>(a["text"].as_str().unwrap_or("").to_string())
    })
}

async fn tk_with(tools: Vec<Tool>) -> toolnexus::Toolkit {
    create_toolkit(toolnexus::ToolkitOptions {
        builtins: Some(toolnexus::BuiltinsConfig::off()),
        extra_tools: tools,
        ..Default::default()
    })
    .await
    .unwrap()
}

/// The streaming form of a scripted OpenAI reply.
fn sse_of(reply: &Value) -> Resp {
    let msg = &reply["choices"][0]["message"];
    let delta = match msg["tool_calls"].as_array() {
        Some(tcs) => json!({"tool_calls": tcs.iter().enumerate().map(|(i, t)| json!({
            "index": i, "id": t["id"], "function": t["function"]})).collect::<Vec<_>>()}),
        None => json!({"content": msg["content"]}),
    };
    Resp::sse(sse_lines(&[json!({"choices": [{"delta": delta}]})]))
}

/// A server answering with the n-th scripted OpenAI reply (the last repeats).
async fn scripted(replies: Vec<Value>) -> (Server, Seen) {
    let seen: Seen = Arc::new(Mutex::new(Vec::new()));
    let s = seen.clone();
    let srv = serve(move |r| {
        let (s, replies) = (s.clone(), replies.clone());
        let r_stream = r.body["stream"] == json!(true);
        async move {
            let n = {
                let mut g = s.lock().unwrap();
                g.push(r);
                g.len() - 1
            };
            let reply = replies[n.min(replies.len() - 1)].clone();
            if r_stream {
                return sse_of(&reply);
            }
            Resp::json(reply)
        }
    })
    .await;
    (srv, seen)
}

fn client(srv: &Server, f: impl FnOnce(&mut ClientOptions)) -> Client {
    let mut o = ClientOptions {
        base_url: srv.url.clone(),
        model: "m".into(),
        api_key: "k".into(),
        retry_base_ms: 1,
        ..Default::default()
    };
    f(&mut o);
    create_client(o)
}

fn verdicts(v: Vec<(bool, &'static str)>) -> (VerifyHook, Arc<Mutex<Vec<VerifyEvent>>>) {
    let calls = Arc::new(Mutex::new(Vec::new()));
    let (c, v) = (calls.clone(), Arc::new(v));
    let hook: VerifyHook = Arc::new(move |ev: VerifyEvent| {
        let n = {
            let mut g = c.lock().unwrap();
            g.push(ev);
            g.len() - 1
        };
        let (ok, out) = v[n.min(v.len() - 1)];
        Box::pin(async move {
            Ok(VerifyVerdict {
                ok,
                output: out.to_string(),
            })
        })
    });
    (hook, calls)
}

async fn stream_done(c: &Client, tk: &toolnexus::Toolkit, id: &str) -> RunResult {
    let mut rx = c.stream_with_id("go", tk, id).unwrap();
    let mut out = None;
    while let Some(ev) = rx.recv().await {
        if ev.kind == "done" {
            out = Some(*ev.result.unwrap());
        }
    }
    out.expect("a done event")
}

// -- verify ---------------------------------------------------------------------

#[tokio::test]
async fn verify_retry_then_pass() {
    for stream in [false, true] {
        let (srv, seen) = scripted(vec![oa_text("draft"), oa_text("final")]).await;
        let (hook, calls) = verdicts(vec![(false, "tests failed: x"), (true, "")]);
        let c = client(&srv, |o| {
            o.verify = Some(hook);
            o.max_turns = 4;
        });
        let tk = empty_toolkit().await;
        let r = if stream {
            stream_done(&c, &tk, "").await
        } else {
            c.run("go", &tk).await.unwrap()
        };
        assert_eq!(r.status, "done", "stream={stream}");
        assert_eq!(r.text, "final");
        assert_eq!(
            r.verify,
            Some(VerifyResult {
                passed: true,
                retries: 1,
                output: "".into()
            })
        );
        assert!(!r.resumable);
        let reqs = seen.lock().unwrap().clone();
        assert_eq!(reqs.len(), 2);
        let last = reqs[1].messages().last().unwrap().clone();
        assert_eq!(last, json!({"role": "user", "content": "tests failed: x"}));
        let c0 = calls.lock().unwrap();
        assert_eq!((c0[0].text.as_str(), c0[0].turn), ("draft", 0));
        assert_eq!(c0[1].turn, 1);
    }
}

#[tokio::test]
async fn verify_exhausted_is_incomplete_never_done() {
    for stream in [false, true] {
        let (srv, seen) = scripted(vec![oa_text("a")]).await;
        let (hook, _) = verdicts(vec![(false, "still bad")]);
        let c = client(&srv, |o| {
            o.verify = Some(hook);
            o.max_verify_retries = 2;
            o.max_turns = 10;
        });
        let tk = empty_toolkit().await;
        let r = if stream {
            stream_done(&c, &tk, "").await
        } else {
            c.run("go", &tk).await.unwrap()
        };
        assert_eq!(
            (r.status.as_str(), r.limit.as_str()),
            ("incomplete", "verify")
        );
        assert!(r.resumable);
        assert_eq!(
            r.verify,
            Some(VerifyResult {
                passed: false,
                retries: 2,
                output: "still bad".into()
            })
        );
        assert_eq!(seen.lock().unwrap().len(), 3, "1 + 2 retries");
    }
}

#[tokio::test]
async fn verify_works_on_the_last_allowed_turn() {
    // fails on the only turn: no turn remains -> incomplete, not done
    let (srv, seen) = scripted(vec![oa_text("a")]).await;
    let (hook, _) = verdicts(vec![(false, "nope")]);
    let c = client(&srv, |o| {
        o.verify = Some(hook);
        o.max_turns = 1;
    });
    let tk = empty_toolkit().await;
    let r = c.run("go", &tk).await.unwrap();
    assert_eq!(
        (r.status.as_str(), r.limit.as_str()),
        ("incomplete", "verify")
    );
    assert_eq!(r.verify.as_ref().unwrap().retries, 0);
    assert_eq!(seen.lock().unwrap().len(), 1);
    // passes on the last turn: a normal done
    let (srv, _) = scripted(vec![oa_text("a")]).await;
    let (hook, calls) = verdicts(vec![(true, "")]);
    let c = client(&srv, |o| {
        o.verify = Some(hook);
        o.max_turns = 1;
    });
    let r = c.run("go", &tk).await.unwrap();
    assert_eq!(r.status, "done");
    assert!(r.verify.unwrap().passed);
    assert_eq!(calls.lock().unwrap().len(), 1);
}

#[tokio::test]
async fn verify_error_counts_as_failure_with_its_text() {
    let (srv, seen) = scripted(vec![oa_text("a"), oa_text("b")]).await;
    let n = Arc::new(Mutex::new(0));
    let hook: VerifyHook = Arc::new(move |_| {
        let first = {
            let mut g = n.lock().unwrap();
            *g += 1;
            *g == 1
        };
        Box::pin(async move {
            if first {
                Err("boom".to_string())
            } else {
                Ok(VerifyVerdict {
                    ok: true,
                    output: String::new(),
                })
            }
        })
    });
    let c = client(&srv, |o| o.verify = Some(hook));
    let r = c.run("go", &empty_toolkit().await).await.unwrap();
    assert_eq!(r.status, "done");
    assert_eq!(r.verify.unwrap().retries, 1);
    let reqs = seen.lock().unwrap();
    assert_eq!(
        reqs[1].messages().last().unwrap(),
        &json!({"role": "user", "content": "boom"})
    );
}

#[tokio::test]
async fn verify_runs_after_tool_rounds_only_on_the_final_answer() {
    let (srv, _) = scripted(vec![
        oa_calls(&[("c1", "echo", r#"{"text":"hi"}"#)]),
        oa_text("done"),
    ])
    .await;
    let (hook, calls) = verdicts(vec![(true, "")]);
    let c = client(&srv, |o| o.verify = Some(hook));
    let tk = tk_with(vec![echo_tool()]).await;
    let r = c.run("go", &tk).await.unwrap();
    assert_eq!(r.status, "done");
    assert_eq!(calls.lock().unwrap().len(), 1, "not on the tool-call turn");
}

#[tokio::test]
async fn absent_options_leave_the_result_unchanged() {
    let (srv, seen) = scripted(vec![oa_text("hi")]).await;
    let c = client(&srv, |_| {});
    let r = c.run("go", &empty_toolkit().await).await.unwrap();
    assert_eq!(r.status, "done");
    assert!(r.verify.is_none() && !r.resumable && r.conversation_id.is_empty());
    let j = serde_json::to_value(&r).unwrap();
    for k in ["verify", "resumable", "conversationId"] {
        assert!(j.get(k).is_none(), "{k} must not serialize when absent");
    }
    let reqs = seen.lock().unwrap();
    assert_eq!(reqs.len(), 1);
    assert_eq!(
        reqs[0].messages(),
        vec![json!({"role": "user", "content": "go"})]
    );
    // the llm metric stays at 0 with no cache data
}

// -- resume ---------------------------------------------------------------------

#[tokio::test]
async fn limit_stop_persists_and_ask_resumes_with_the_same_id() {
    let (srv, seen) = scripted(vec![
        oa_calls(&[("c1", "echo", r#"{"text":"hi"}"#)]),
        oa_text("all done"),
    ])
    .await;
    let c = client(&srv, |o| o.max_turns = 1);
    let tk = tk_with(vec![echo_tool()]).await;
    let r = c.ask("start", &tk, "conv-1").await.unwrap();
    assert_eq!(
        (r.status.as_str(), r.limit.as_str()),
        ("incomplete", "maxTurns")
    );
    assert!(r.resumable);
    assert_eq!(r.conversation_id, "conv-1");
    let stored = c.conversation_store().get("conv-1").unwrap().unwrap();
    assert_eq!(stored, r.messages, "persisted on the incomplete stop");
    let r2 = c.ask("continue", &tk, "conv-1").await.unwrap();
    assert_eq!(r2.status, "done");
    assert!(!r2.resumable);
    assert_eq!(r2.conversation_id, "conv-1");
    let reqs = seen.lock().unwrap();
    let m = reqs[1].messages();
    assert!(
        m.iter()
            .any(|x| x["role"] == "tool" && x["tool_call_id"] == "c1"),
        "the resumed request carries the stored history"
    );
    assert_eq!(
        m.last().unwrap(),
        &json!({"role": "user", "content": "continue"})
    );
}

#[tokio::test]
async fn verify_limit_stop_streams_conversation_id_and_resumes() {
    let (srv, _) = scripted(vec![oa_text("a")]).await;
    let (hook, _) = verdicts(vec![(false, "bad"), (false, "bad"), (true, "")]);
    let c = client(&srv, |o| {
        o.verify = Some(hook);
        o.max_verify_retries = 1;
    });
    let tk = empty_toolkit().await;
    let r = stream_done(&c, &tk, "conv-v").await;
    assert_eq!(
        (r.status.as_str(), r.limit.as_str()),
        ("incomplete", "verify")
    );
    assert!(r.resumable);
    assert_eq!(r.conversation_id, "conv-v");
    assert!(c.conversation_store().get("conv-v").unwrap().is_some());
    let r2 = c.ask("again", &tk, "conv-v").await.unwrap();
    assert_eq!(r2.status, "done");
}

#[tokio::test]
async fn cancelled_turn_never_stores_a_tool_call_without_its_results() {
    let (srv, _) = scripted(vec![oa_calls(&[
        ("c1", "fast", "{}"),
        ("c2", "hang", "{}"),
    ])])
    .await;
    let fast = define_tool("fast", "fast", None, |_: Value, _| async {
        Ok::<_, String>("quick".to_string())
    });
    let hang = define_tool(
        "hang",
        "hangs until cancelled",
        None,
        |_: Value, ctx| async move {
            ctx.cancel.cancelled().await;
            Ok::<_, String>("late".to_string())
        },
    );
    let tk = tk_with(vec![fast, hang]).await;
    let c = client(&srv, |_| {});
    let cancel = CancellationToken::new();
    let k = cancel.clone();
    tokio::spawn(async move {
        tokio::time::sleep(Duration::from_millis(250)).await;
        k.cancel();
    });
    let err = c.ask_ctx(cancel, "go", &tk, "conv-c").await;
    assert!(err.is_err(), "the cancelled run is an error");
    let stored = c.conversation_store().get("conv-c").unwrap().unwrap();
    for (i, m) in stored.iter().enumerate() {
        for tc in m["tool_calls"].as_array().cloned().unwrap_or_default() {
            let id = tc["id"].as_str().unwrap();
            assert!(
                stored[i + 1..]
                    .iter()
                    .any(|t| t["role"] == "tool" && t["tool_call_id"] == id),
                "tool call {id} stored without its result"
            );
        }
    }
    let n = stored.iter().filter(|m| m["role"] == "tool").count();
    assert_eq!(n, 2, "both calls of the interrupted turn are paired");
}

// -- cache-hit share --------------------------------------------------------------

fn capture() -> (OnMetricFn, Arc<Mutex<Vec<MetricEvent>>>) {
    let v = Arc::new(Mutex::new(Vec::new()));
    let w = v.clone();
    (
        Arc::new(move |e: &MetricEvent| w.lock().unwrap().push(e.clone())),
        v,
    )
}

fn llm_share(evs: &Arc<Mutex<Vec<MetricEvent>>>) -> Vec<f64> {
    evs.lock()
        .unwrap()
        .iter()
        .filter(|e| e.event == "llm")
        .map(|e| e.cache_hit_share)
        .collect()
}

#[tokio::test]
async fn cache_hit_share_openai_anthropic_and_none() {
    // openai: cached_tokens is already inside prompt_tokens
    let (srv, _) = scripted(vec![json!({
        "choices": [{"message": {"role": "assistant", "content": "x"}}],
        "usage": {"prompt_tokens": 100, "completion_tokens": 1, "total_tokens": 101,
                  "prompt_tokens_details": {"cached_tokens": 60}}
    })])
    .await;
    let (m, evs) = capture();
    let c = client(&srv, |o| o.on_metric = Some(m));
    c.run("go", &empty_toolkit().await).await.unwrap();
    assert_eq!(llm_share(&evs), vec![0.6]);
    // anthropic: input excludes the cache tokens
    let (srv, _) = scripted(vec![json!({
        "content": [{"type": "text", "text": "x"}], "stop_reason": "end_turn",
        "usage": {"input_tokens": 20, "output_tokens": 1,
                  "cache_read_input_tokens": 60, "cache_creation_input_tokens": 20}
    })])
    .await;
    let (m, evs) = capture();
    let c = client(&srv, |o| {
        o.on_metric = Some(m);
        o.style = Style::Anthropic;
    });
    c.run("go", &empty_toolkit().await).await.unwrap();
    assert_eq!(llm_share(&evs), vec![0.6]);
    // no cache data
    let (srv, _) = scripted(vec![oa_text("x")]).await;
    let (m, evs) = capture();
    let c = client(&srv, |o| o.on_metric = Some(m));
    c.run("go", &empty_toolkit().await).await.unwrap();
    assert_eq!(llm_share(&evs), vec![0.0]);
}

#[tokio::test]
async fn compaction_keeps_the_system_and_tools_prefix_byte_identical() {
    let big = "x".repeat(2000);
    let mut replies: Vec<Value> = (0..4)
        .map(|i| oa_calls(&[(&format!("c{i}"), "echo", &json!({"text": big}).to_string())]))
        .collect();
    replies.push(oa_text("end"));
    let (srv, seen) = scripted(replies).await;
    let summarize: SummarizeFn = Arc::new(|_| Box::pin(async { Ok("sum".to_string()) }));
    let hook = compactor(CompactorOptions {
        max_tokens: 1500,
        keep_tail: 900,
        summarize: Some(summarize),
        ..Default::default()
    });
    let c = client(&srv, |o| {
        o.system_prompt = "SYSTEM PROMPT".into();
        o.max_turns = 8;
        o.hooks = Hooks {
            before_llm: Some(hook),
            ..Default::default()
        };
    });
    let tk = tk_with(vec![echo_tool()]).await;
    let r = c.run("go", &tk).await.unwrap();
    assert_eq!(r.status, "done");
    let reqs = seen.lock().unwrap().clone();
    assert!(reqs.len() >= 4);
    let compacted = reqs.iter().any(|q| {
        q.messages().iter().any(|m| {
            m["content"]
                .as_str()
                .is_some_and(|s| s.starts_with("[Summary of earlier"))
        })
    });
    assert!(compacted, "the scenario must actually compact");
    let sys0 = reqs[0].messages()[0].to_string();
    let tools0 = reqs[0].body["tools"].to_string();
    assert!(sys0.contains("SYSTEM PROMPT"));
    for q in &reqs {
        assert_eq!(q.messages()[0].to_string(), sys0, "system prefix drifted");
        assert_eq!(q.body["tools"].to_string(), tools0, "tools prefix drifted");
        // only whole turns are compacted: no orphan tool result in any request
        let m = q.messages();
        for (i, x) in m.iter().enumerate() {
            if x["role"] == "tool" {
                let id = x["tool_call_id"].as_str().unwrap();
                assert!(
                    m[..i].iter().any(|a| a["tool_calls"]
                        .as_array()
                        .is_some_and(|t| t.iter().any(|t| t["id"] == id))),
                    "orphan tool result {id}"
                );
            }
        }
    }
}
