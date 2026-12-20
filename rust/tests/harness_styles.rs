//! Opt-in client styles (FreehandClient, CodeModeClient), hermetic: a scripted
//! OpenAI-shaped mock on loopback, no network, no key. Code-mode tests need `node`
//! on PATH and skip with a message when it is absent.

mod common;

use std::sync::{Arc, Mutex};
use std::time::Duration;

use common::{Resp, oa_calls, oa_text, serve};
use serde_json::{Value, json};
use toolnexus::client::{ClientOptions, Style, create_client};
use toolnexus::harness::freehand_harness::SYSTEM_PROMPT_WITH_HISTORY;
use toolnexus::harness::{
    CodeModeClient, CodeModeOptions, FreehandClient, FreehandOptions, HarnessError,
};
use toolnexus::{BuiltinsConfig, Toolkit, ToolkitOptions, create_toolkit, define_tool};

type Bodies = Arc<Mutex<Vec<Value>>>;

/// Serve `steps` in order (the last repeats); every request body is recorded.
async fn mock(steps: Vec<Value>) -> (String, Bodies) {
    let bodies: Bodies = Arc::default();
    let (b, steps) = (bodies.clone(), Arc::new(steps));
    let srv = serve(move |req| {
        let (b, steps) = (b.clone(), steps.clone());
        async move {
            let mut g = b.lock().unwrap();
            let i = g.len();
            g.push(req.body.clone());
            Resp::json(steps[i.min(steps.len() - 1)].clone())
        }
    })
    .await;
    (srv.url, bodies)
}

fn copts(url: &str) -> ClientOptions {
    ClientOptions {
        base_url: url.to_string(),
        style: Style::OpenAI,
        model: "mock".into(),
        api_key: "YOUR_KEY_HERE".into(),
        max_turns: 10,
        ..Default::default()
    }
}

fn have(cmd: &str) -> bool {
    std::process::Command::new(cmd)
        .arg("--version")
        .output()
        .is_ok()
}

fn tool_names(body: &Value) -> Vec<String> {
    body["tools"]
        .as_array()
        .unwrap()
        .iter()
        .map(|t| t["function"]["name"].as_str().unwrap().to_string())
        .collect()
}

/// Every assistant tool_call has exactly one tool message answering it.
fn assert_no_orphans(body: &Value) {
    let msgs = body["messages"].as_array().unwrap();
    let mut calls = vec![];
    let mut answers = vec![];
    for m in msgs {
        if let Some(tcs) = m["tool_calls"].as_array() {
            calls.extend(tcs.iter().map(|c| c["id"].as_str().unwrap().to_string()));
        }
        if m["role"] == "tool" {
            answers.push(m["tool_call_id"].as_str().unwrap().to_string());
        }
    }
    assert_eq!(calls, answers, "tool calls and results must pair up");
}

async fn add_toolkit() -> Arc<Toolkit> {
    let add = define_tool(
        "add",
        "add two numbers",
        Some(json!({"type":"object","properties":{"a":{"type":"number"},"b":{"type":"number"}}})),
        |a: Value, _| async move {
            Ok::<_, String>((a["a"].as_f64().unwrap() + a["b"].as_f64().unwrap()).to_string())
        },
    );
    Arc::new(
        create_toolkit(ToolkitOptions {
            builtins: Some(BuiltinsConfig::off()),
            extra_tools: vec![add],
            ..Default::default()
        })
        .await
        .unwrap(),
    )
}

async fn codemode(url: &str, tk: Arc<Toolkit>, timeout: Duration) -> CodeModeClient {
    let mut o = CodeModeOptions::new(tk);
    o.client = copts(url);
    o.script_timeout = timeout;
    o.acknowledge_trusted = true;
    CodeModeClient::new(o).await.unwrap()
}

/// Run one REPL call through the client; returns the tool result text the model saw.
async fn repl_result(args: Value, timeout: Duration) -> String {
    let tk = add_toolkit().await;
    let (url, bodies) = mock(vec![
        oa_calls(&[("c1", "REPL", &args.to_string())]),
        oa_text("done"),
    ])
    .await;
    let c = codemode(&url, tk, timeout).await;
    let r = c.run("go").await.unwrap();
    assert_eq!(r.status, "done");
    let b = bodies.lock().unwrap();
    let last = b[1]["messages"].as_array().unwrap().last().unwrap().clone();
    assert_eq!(last["role"], "tool");
    last["content"].as_str().unwrap().to_string()
}

// ---------------------------------------------------------------- freehand

fn freehand_steps() -> Vec<Value> {
    vec![
        oa_calls(&[("c1", "bash", r#"{"command":"seq 1 2000"}"#)]),
        oa_calls(&[("c2", "bash", r#"{"command":"seq 3000 5000"}"#)]),
        oa_calls(&[("c3", "history", r#"{"prune":true}"#)]),
        oa_calls(&[("c4", "bash", r#"{"command":"echo ok"}"#)]),
        oa_text("done"),
    ]
}

async fn freehand(url: &str) -> FreehandClient {
    FreehandClient::new(FreehandOptions {
        client: copts(url),
        acknowledge_trusted: true,
        ..Default::default()
    })
    .await
    .unwrap()
}

#[tokio::test]
async fn freehand_exposes_exactly_bash_and_history() {
    let (url, bodies) = mock(vec![oa_text("hi")]).await;
    let c = freehand(&url).await;
    assert_eq!(c.tool_names(), vec!["bash", "history"]);
    c.run("go").await.unwrap();
    let b = bodies.lock().unwrap()[0].clone();
    assert_eq!(tool_names(&b), vec!["bash", "history"]);
    let bash = &b["tools"][0]["function"];
    assert_eq!(bash["parameters"]["required"], json!(["command"]));
    assert_eq!(b["messages"][0]["role"], "system");
    // the pinned 0.33 prompt with the history sentence; the transcript path is filled in
    let sys = b["messages"][0]["content"].as_str().unwrap();
    assert!(!sys.contains("{transcript_path}"), "{sys}");
    let (head, tail) = SYSTEM_PROMPT_WITH_HISTORY
        .split_once("{transcript_path}")
        .unwrap();
    assert!(sys.starts_with(head) && sys.ends_with(tail), "{sys}");
    assert!(
        sys[head.len()..sys.len() - tail.len()].ends_with("transcript.json"),
        "{sys}"
    );
}

#[tokio::test]
async fn freehand_prune_shrinks_keeps_prefix_and_never_orphans() {
    // Baseline: the same conversation on a plain client (no prune) for comparison.
    let (purl, plain_bodies) = mock(freehand_steps()).await;
    let plain = FreehandClient::new(FreehandOptions {
        client: copts(&purl),
        acknowledge_trusted: true,
        ..Default::default()
    })
    .await
    .unwrap();
    // A model that never calls history: sizes grow with every turn.
    let mut no_prune = freehand_steps();
    no_prune.remove(2);
    let (nurl, no_bodies) = mock(no_prune).await;
    let nc = freehand(&nurl).await;
    nc.run("go").await.unwrap();
    let grown = no_bodies
        .lock()
        .unwrap()
        .iter()
        .map(|b| b.to_string().len())
        .collect::<Vec<_>>();
    assert!(
        grown.windows(2).all(|w| w[1] > w[0]),
        "unpruned requests grow: {grown:?}"
    );

    let r = plain.run("go").await.unwrap();
    assert_eq!(r.status, "done");
    let bs = plain_bodies.lock().unwrap().clone();
    assert_eq!(bs.len(), 5);
    // Before the model calls history nothing is touched.
    assert!(bs[2].to_string().contains("1999\\n2000"));
    // Request 4 is the first after history: old outputs are stubs, last turn is not.
    let after = &bs[3];
    let msgs = after["messages"].as_array().unwrap();
    let tools: Vec<&Value> = msgs.iter().filter(|m| m["role"] == "tool").collect();
    assert_eq!(tools.len(), 3);
    // 0.33: the stub names the call it replaced, and history answers with the count
    assert_eq!(tools[0]["content"], "[pruned by model: call c1]");
    assert_eq!(tools[1]["content"], "[pruned by model: call c2]");
    assert!(
        tools[2]["content"].as_str().unwrap().starts_with("ok: "),
        "{}",
        tools[2]["content"]
    );
    assert!(
        after.to_string().len() < bs[2].to_string().len(),
        "pruned request is smaller"
    );
    // The next request (after c4) keeps stubbing and keeps its own last result.
    assert_eq!(
        // (the meter note, a user message, follows the last tool result)
        bs[4]["messages"]
            .as_array()
            .unwrap()
            .iter()
            .rfind(|m| m["role"] == "tool")
            .unwrap()["content"]
            .as_str()
            .unwrap()
            .lines()
            .next()
            .unwrap(),
        "ok"
    );
    // Prefix byte-identical: system message and the tools array never change.
    for b in &bs {
        assert_eq!(b["messages"][0], bs[0]["messages"][0]);
        assert_eq!(b["tools"].to_string(), bs[0]["tools"].to_string());
        assert_no_orphans(b);
    }
    // The tool_call_ids of stubbed results are preserved.
    assert_eq!(tools[0]["tool_call_id"], "c1");
    assert_eq!(tools[1]["tool_call_id"], "c2");
}

#[tokio::test]
async fn freehand_bash_runs_and_reports_exit() {
    let (url, bodies) = mock(vec![
        oa_calls(&[(
            "c1",
            "bash",
            r#"{"command":"echo hi; echo err 1>&2; exit 3"}"#,
        )]),
        oa_text("done"),
    ])
    .await;
    freehand(&url).await.run("go").await.unwrap();
    let b = bodies.lock().unwrap()[1].clone();
    let out = b["messages"]
        .as_array()
        .unwrap()
        .iter()
        .rfind(|m| m["role"] == "tool")
        .unwrap()["content"]
        .as_str()
        .unwrap()
        .to_string();
    // 0.33: one newline, then the tail line [exit RC, S.Ss]
    assert!(
        out.contains("hi") && out.contains("err") && out.contains("\n[exit 3, "),
        "{out}"
    );
}

#[tokio::test]
async fn default_client_is_unchanged() {
    // Core defaults carry no hook and no style prompt; a plain client over the same
    // tools never stubs anything and keeps its own system prompt.
    assert!(ClientOptions::default().hooks.before_llm.is_none());
    let tk = add_toolkit().await;
    let (url, bodies) = mock(vec![
        oa_calls(&[("c1", "add", r#"{"a":1,"b":2}"#)]),
        oa_text("done"),
    ])
    .await;
    let mut o = copts(&url);
    o.system_prompt = "plain".into();
    create_client(o).run("go", &tk).await.unwrap();
    let b = bodies.lock().unwrap().clone();
    assert_eq!(tool_names(&b[0]), vec!["add"]);
    assert_eq!(b[0]["messages"][0]["content"], "plain");
    assert!(!b[1].to_string().contains("pruned by model"));
}

// ---------------------------------------------------------------- code mode

#[tokio::test]
async fn codemode_exposes_only_repl_and_poll() {
    if !have("node") {
        eprintln!("skip: node not installed");
        return;
    }
    let (url, bodies) = mock(vec![oa_text("hi")]).await;
    let c = codemode(&url, add_toolkit().await, Duration::ZERO).await;
    assert_eq!(c.tool_names(), vec!["REPL", "Poll"]);
    c.run("go").await.unwrap();
    let b = bodies.lock().unwrap()[0].clone();
    assert_eq!(tool_names(&b), vec!["REPL", "Poll"]);
    let sys = b["messages"][0]["content"].as_str().unwrap();
    assert!(sys.starts_with("You have two tools. REPL runs JavaScript"));
    assert!(sys.ends_with("Available tools: add"), "{sys}");
    let repl = &b["tools"][0]["function"]["parameters"];
    assert_eq!(repl["required"], json!(["code"]));
    assert!(repl["properties"]["detach"].is_object());
}

#[tokio::test]
async fn codemode_promise_all_fan_out() {
    if !have("node") {
        return;
    }
    let js = "const xs=await Promise.all([tools.add({a:1,b:2}),tools.add({a:10,b:20})]);log('sum',xs.join(','))";
    let out = repl_result(json!({"code": js}), Duration::ZERO).await;
    assert_eq!(out, "sum 3,30");
}

#[tokio::test]
async fn codemode_detach_then_poll() {
    if !have("node") {
        return;
    }
    let js = "log('bg', await tools.add({a:2,b:3}))";
    let tk = add_toolkit().await;
    let (url, bodies) = mock(vec![
        oa_calls(&[(
            "c1",
            "REPL",
            &json!({"code": js, "detach": true}).to_string(),
        )]),
        oa_calls(&[("c2", "Poll", "{}")]),
        oa_calls(&[("c3", "Poll", "{}")]),
        oa_text("done"),
    ])
    .await;
    let c = codemode(&url, tk, Duration::ZERO).await;
    assert_eq!(c.run("go").await.unwrap().status, "done");
    let b = bodies.lock().unwrap();
    let last = |i: usize| {
        b[i]["messages"].as_array().unwrap().last().unwrap()["content"]
            .as_str()
            .unwrap()
            .to_string()
    };
    assert_eq!(last(1), "script 1 detached; call Poll");
    assert_eq!(last(2), "script 1: bg 5");
    assert_eq!(last(3), "(no pending events)");
}

#[tokio::test]
async fn codemode_throwing_script_reports_error() {
    if !have("node") {
        return;
    }
    assert_eq!(
        repl_result(json!({"code": "throw new Error('boom')"}), Duration::ZERO).await,
        "error: boom"
    );
    // An RPC to an unknown tool surfaces as an error string, not a crash.
    let out = repl_result(json!({"code": "log(await tools.nope({}))"}), Duration::ZERO).await;
    assert_eq!(out, "error: Unknown tool: nope");
}

#[cfg(unix)]
fn alive(pid: &str) -> bool {
    std::process::Command::new("kill")
        .args(["-0", pid])
        .output()
        .map(|o| o.status.success())
        .unwrap_or(false)
}

#[cfg(unix)]
#[tokio::test]
async fn codemode_hanging_script_times_out_and_child_is_killed() {
    if !have("node") {
        return;
    }
    let js = "console.log('pid '+process.pid); setInterval(()=>{},1000); await new Promise(()=>{})";
    let t0 = std::time::Instant::now();
    let out = repl_result(json!({"code": js}), Duration::from_millis(800)).await;
    assert!(t0.elapsed() < Duration::from_secs(20));
    assert!(out.contains("error: script timed out"), "{out}");
    let pid = out
        .lines()
        .next()
        .unwrap()
        .trim_start_matches("pid ")
        .trim()
        .to_string();
    assert!(pid.parse::<u32>().is_ok(), "{out}");
    tokio::time::sleep(Duration::from_millis(200)).await;
    assert!(
        !alive(&pid),
        "node child {pid} must not outlive the timeout"
    );
}

#[tokio::test]
async fn codemode_missing_runtime_is_a_clear_error() {
    let mut o = CodeModeOptions::new(add_toolkit().await);
    o.node = "no-such-js-runtime-xyz".into();
    o.acknowledge_trusted = true;
    match CodeModeClient::new(o).await {
        Err(HarnessError::RuntimeNotFound(n)) => {
            assert_eq!(n, "no-such-js-runtime-xyz");
            assert!(
                HarnessError::RuntimeNotFound(n)
                    .to_string()
                    .contains("not found")
            );
        }
        _ => panic!("expected RuntimeNotFound"),
    }
}
