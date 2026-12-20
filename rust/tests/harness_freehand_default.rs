//! The default freehand surface (SPEC §8D, §8D.1), hermetic: a scripted OpenAI-shaped mock on
//! loopback, real `bash`, real `tn-tool` named pipes. Port of the default-surface tests of
//! `golang/harness/freehand` (e2e, review, hosthooks, resume, transcript).

mod common;

use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use common::{Resp, oa_calls, oa_text, serve};
use serde_json::{Value, json};
use toolnexus::client::{BeforeToolEvent, ClientOptions, Hooks, Style, create_client};
use toolnexus::harness::{FreehandHarness, FreehandHarnessOptions, Harness};
use toolnexus::{BuiltinsConfig, Toolkit, ToolkitOptions, create_toolkit, define_tool};

type Bodies = Arc<Mutex<Vec<Value>>>;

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

async fn empty_toolkit() -> Toolkit {
    create_toolkit(ToolkitOptions {
        builtins: Some(BuiltinsConfig::off()),
        ..Default::default()
    })
    .await
    .unwrap()
}

fn tool_names(body: &Value) -> Vec<String> {
    body["tools"]
        .as_array()
        .map(|a| {
            a.iter()
                .map(|t| t["function"]["name"].as_str().unwrap().to_string())
                .collect()
        })
        .unwrap_or_default()
}

fn tool_content(body: &Value, id: &str) -> String {
    body["messages"]
        .as_array()
        .unwrap()
        .iter()
        .find(|m| m["role"] == "tool" && m["tool_call_id"] == id)
        .map(|m| m["content"].as_str().unwrap_or("").to_string())
        .unwrap_or_else(|| "<absent>".into())
}

fn temp(tag: &str) -> PathBuf {
    let p = std::env::temp_dir().join(format!("tn-fh-{tag}-{}", uuid_like()));
    std::fs::create_dir_all(&p).unwrap();
    p
}

fn uuid_like() -> String {
    use std::sync::atomic::{AtomicU64, Ordering};
    static N: AtomicU64 = AtomicU64::new(0);
    format!(
        "{}-{}-{}",
        std::process::id(),
        N.fetch_add(1, Ordering::SeqCst),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    )
}

fn opts(state: &std::path::Path) -> FreehandHarnessOptions {
    FreehandHarnessOptions {
        acknowledge_trusted: true,
        state_dir: Some(state.to_path_buf()),
        ..Default::default()
    }
}

async fn ping_toolkit() -> Toolkit {
    let tk = empty_toolkit().await;
    tk.register([define_tool(
        "ping",
        "Answer pong with the number sent.",
        Some(json!({"type":"object","properties":{"x":{"type":"integer"}}})),
        |a: Value, _ctx| async move { Ok::<_, String>(format!("pong:{}", a["x"])) },
    )]);
    tk
}

#[tokio::test]
async fn one_model_tool_and_the_rest_reachable_through_tn_tool_with_host_hooks() {
    let state = temp("a");
    let seen = Arc::new(Mutex::new(Vec::<(String, String, String)>::new()));
    let s2 = seen.clone();
    let hooks = Hooks {
        before_tool: Some(Arc::new(move |ev: BeforeToolEvent| {
            s2.lock()
                .unwrap()
                .push((ev.name.clone(), ev.id.clone(), ev.parent_id.clone()));
            Box::pin(async { Ok(None) })
        })),
        ..Default::default()
    };
    let (url, bodies) = mock(vec![
        oa_calls(&[("c1", "bash", r#"{"command":"tn-tool list"}"#)]),
        oa_calls(&[(
            "c2",
            "bash",
            r#"{"command":"tn-tool call ping '{\"x\":7}'"}"#,
        )]),
        oa_text("done"),
    ])
    .await;
    let mut co = copts(&url);
    co.hooks = hooks;
    let h = Arc::new(FreehandHarness::new(opts(&state)).unwrap());
    let c = create_client(co).with_harness(h.clone());
    let r = c.run("go", &ping_toolkit().await).await.unwrap();
    assert_eq!(r.status, "done");
    let b = bodies.lock().unwrap().clone();
    assert_eq!(tool_names(&b[0]), vec!["bash"], "one model tool");
    assert!(
        tool_content(&b[1], "c1").contains("ping"),
        "{}",
        tool_content(&b[1], "c1")
    );
    assert!(
        tool_content(&b[2], "c2").starts_with("pong:7\n"),
        "{}",
        tool_content(&b[2], "c2")
    );
    let got = seen.lock().unwrap().clone();
    assert!(
        got.contains(&("ping".to_string(), "c2.1".to_string(), "c2".to_string())),
        "bridged call passes the host hooks with id <bash id>.<n>: {got:?}"
    );
    // the system prompt names the transcript file, whose first item is the context block
    let sys = b[0]["messages"][0]["content"].as_str().unwrap();
    let path = state.join("transcript.json");
    assert!(sys.contains(&path.to_string_lossy().to_string()), "{sys}");
    let tf: Value = serde_json::from_slice(&std::fs::read(&path).unwrap()).unwrap();
    assert_eq!(tf["items"][0]["id"], "c0");
    assert!(
        tf["items"][0]["parts"][0]["text"]
            .as_str()
            .unwrap()
            .contains("1 more tools are reachable from bash"),
        "{tf}"
    );
    h.close().await.unwrap();
    assert!(path.exists(), "a host StateDir is kept on close");
    let _ = std::fs::remove_dir_all(&state);
}

#[tokio::test]
async fn bash_tail_exit_code_and_full_output_file() {
    let state = temp("b");
    let (url, bodies) = mock(vec![
        oa_calls(&[("c1", "bash", r#"{"command":"seq 1 5"}"#)]),
        oa_calls(&[("c2", "bash", r#"{"command":"echo bad >&2; exit 3"}"#)]),
        oa_text("done"),
    ])
    .await;
    let c = create_client(copts(&url))
        .with_harness(Arc::new(FreehandHarness::new(opts(&state)).unwrap()));
    c.run("go", &empty_toolkit().await).await.unwrap();
    let b = bodies.lock().unwrap().clone();
    let one = tool_content(&b[1], "c1");
    assert!(
        one.starts_with("1\n2\n3\n4\n5\n\n[exit 0, ") && one.ends_with("s]"),
        "{one:?}"
    );
    let two = tool_content(&b[2], "c2");
    assert!(two.starts_with("bad\n\n[exit 3, "), "{two:?}");
    assert_eq!(
        std::fs::read_to_string(state.join("outputs/t001_c1.txt")).unwrap(),
        "1\n2\n3\n4\n5\n"
    );
    assert_eq!(
        std::fs::read_to_string(state.join("outputs/t002_c1.txt")).unwrap(),
        "bad\n"
    );
    let _ = std::fs::remove_dir_all(&state);
}

#[tokio::test]
async fn model_edit_of_transcript_is_adopted_and_noted() {
    let state = temp("c");
    let edit = format!(
        r#"printf '%s' '{{"items":[{{"id":"c0","role":"user","parts":[{{"type":"text","text":"EDITED CONTEXT"}}]}}]}}' > {}/transcript.json"#,
        state.display()
    );
    let (url, bodies) = mock(vec![
        oa_calls(&[("c1", "bash", &json!({"command": edit}).to_string())]),
        oa_text("done"),
    ])
    .await;
    let c = create_client(copts(&url))
        .with_harness(Arc::new(FreehandHarness::new(opts(&state)).unwrap()));
    c.run("go", &empty_toolkit().await).await.unwrap();
    let b = bodies.lock().unwrap().clone();
    let msgs = b[1]["messages"].as_array().unwrap();
    assert_eq!(msgs[0]["role"], "system");
    assert_eq!(
        msgs[1]["content"], "EDITED CONTEXT",
        "the edited file is what is sent next: {msgs:?}"
    );
    let all = Value::Array(msgs.clone()).to_string();
    assert!(
        all.contains("[harness] loaded your edited transcript.json (2 -> 1 items"),
        "{all}"
    );
    let _ = std::fs::remove_dir_all(&state);
}

#[tokio::test]
async fn provider_400_after_an_edit_rolls_the_transcript_back_once() {
    let state = temp("d");
    let edit = format!(
        r#"printf '%s' '{{"items":[{{"id":"c0","role":"user","parts":[{{"type":"text","text":"POI''SON"}}]}}]}}' > {}/transcript.json"#,
        state.display()
    );
    let bodies: Bodies = Arc::default();
    let b2 = bodies.clone();
    let steps = Arc::new(vec![
        oa_calls(&[("c1", "bash", &json!({"command": edit}).to_string())]),
        oa_text("done"),
    ]);
    let srv = serve(move |req| {
        let (b, steps) = (b2.clone(), steps.clone());
        async move {
            let mut g = b.lock().unwrap();
            let poisoned = req.body.to_string().contains("POISON");
            g.push(req.body.clone());
            if poisoned {
                return Resp::status(400, r#"{"error":{"message":"invalid messages"}}"#);
            }
            let ok = g
                .iter()
                .filter(|x| !x.to_string().contains("POISON"))
                .count()
                - 1;
            Resp::json(steps[ok.min(steps.len() - 1)].clone())
        }
    })
    .await;
    let c = create_client(copts(&srv.url))
        .with_harness(Arc::new(FreehandHarness::new(opts(&state)).unwrap()));
    let r = c.run("go", &empty_toolkit().await).await.unwrap();
    assert_eq!(r.status, "done");
    // (the first request's tool call spells the word split, so only the adopted file has it)
    let b = bodies.lock().unwrap().clone();
    assert_eq!(b.len(), 3, "call, refused call, retry");
    assert!(b[1].to_string().contains("POISON"));
    let retry = b[2].to_string();
    assert!(
        !retry.contains("POISON"),
        "the retry carries the restored transcript"
    );
    assert!(
        retry.contains("[harness] the provider rejected your edited transcript.json; restored the last accepted version."),
        "{retry}"
    );
    let _ = std::fs::remove_dir_all(&state);
}

#[tokio::test]
async fn exclude_env_hides_variables_from_bash() {
    let state = temp("e");
    let (url, bodies) = mock(vec![
        oa_calls(&[("c1", "bash", r#"{"command":"echo \"[$HOME]\""}"#)]),
        oa_text("done"),
    ])
    .await;
    let h = FreehandHarness::new(FreehandHarnessOptions {
        exclude_env: vec!["HO*".into()],
        ..opts(&state)
    })
    .unwrap();
    create_client(copts(&url))
        .with_harness(Arc::new(h))
        .run("go", &empty_toolkit().await)
        .await
        .unwrap();
    let b = bodies.lock().unwrap().clone();
    // (a login shell may complain about its profile on stderr first)
    let out = tool_content(&b[1], "c1");
    assert!(out.contains("[]\n") && !out.contains("[/"), "{out}");
    let _ = std::fs::remove_dir_all(&state);
}

#[tokio::test]
async fn history_tool_and_model_tools_options() {
    let state = temp("f");
    let (url, bodies) = mock(vec![oa_text("hi")]).await;
    let h = FreehandHarness::new(FreehandHarnessOptions {
        keep_history_tool: true,
        model_tools: vec!["ping".into()],
        ..opts(&state)
    })
    .unwrap();
    create_client(copts(&url))
        .with_harness(Arc::new(h))
        .run("go", &ping_toolkit().await)
        .await
        .unwrap();
    let b = bodies.lock().unwrap().clone();
    let mut names = tool_names(&b[0]);
    names.sort();
    assert_eq!(names, vec!["bash", "history", "ping"]);
    assert!(
        b[0]["messages"][0]["content"]
            .as_str()
            .unwrap()
            .contains("history drop=[call ids]")
    );
    let _ = std::fs::remove_dir_all(&state);
}

#[tokio::test]
async fn private_state_is_removed_on_close() {
    let (url, bodies) = mock(vec![oa_text("hi")]).await;
    let h = Arc::new(
        FreehandHarness::new(FreehandHarnessOptions {
            acknowledge_trusted: true,
            ..Default::default()
        })
        .unwrap(),
    );
    create_client(copts(&url))
        .with_harness(h.clone())
        .run("go", &ping_toolkit().await)
        .await
        .unwrap();
    let sys = bodies.lock().unwrap()[0]["messages"][0]["content"]
        .as_str()
        .unwrap()
        .to_string();
    let path = sys
        .split_whitespace()
        .find(|w| w.ends_with("transcript.json,") || w.ends_with("transcript.json"))
        .map(|w| w.trim_end_matches(',').to_string())
        .expect("the prompt names the transcript path");
    let dir = PathBuf::from(&path).parent().unwrap().to_path_buf();
    assert!(dir.exists());
    let bridge = h.bridge_dir().expect("a bridged tool starts the bridge");
    assert!(bridge.exists());
    h.close().await.unwrap();
    assert!(!dir.exists(), "private state removed");
    assert!(!bridge.exists(), "bridge dir removed");
    h.close().await.unwrap(); // idempotent
}

fn deny_guarded(why: &'static str) -> Hooks {
    Hooks {
        before_tool: Some(Arc::new(move |ev: BeforeToolEvent| {
            Box::pin(async move {
                Ok(if ev.name == "guarded" {
                    Some(toolnexus::client::ToolOverride {
                        args: None,
                        result: Some(toolnexus::ToolResult::error(why)),
                    })
                } else {
                    None
                })
            })
        })),
        ..Default::default()
    }
}

async fn guarded_toolkit(ran: Arc<std::sync::atomic::AtomicUsize>) -> Toolkit {
    let tk = empty_toolkit().await;
    tk.register([define_tool(
        "guarded",
        "denied by the host",
        Some(json!({"type":"object"})),
        move |_a: Value, _ctx| {
            let ran = ran.clone();
            async move {
                ran.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                Ok::<_, String>("ran".to_string())
            }
        },
    )]);
    tk
}

const GUARDED_CMD: &str = r#"{"command":"tn-tool call guarded 2>&1; echo \"rc=$?\""}"#;

#[tokio::test]
async fn host_hooks_reach_tn_tool_through_client_options_harness_and_with_harness() {
    use std::sync::atomic::{AtomicUsize, Ordering};
    for how in ["ClientOptions.harness", "with_harness"] {
        let ran = Arc::new(AtomicUsize::new(0));
        let (url, bodies) = mock(vec![
            oa_calls(&[("c1", "bash", GUARDED_CMD)]),
            oa_text("done"),
        ])
        .await;
        let h: Arc<dyn Harness> = Arc::new(
            FreehandHarness::new(FreehandHarnessOptions {
                acknowledge_trusted: true,
                ..Default::default()
            })
            .unwrap(),
        );
        let mut co = copts(&url);
        co.hooks = deny_guarded("denied by host policy");
        let c = if how == "with_harness" {
            create_client(co).with_harness(h.clone())
        } else {
            co.harness = Some(h.clone());
            create_client(co)
        };
        let r = c
            .run("go", &guarded_toolkit(ran.clone()).await)
            .await
            .unwrap();
        assert_eq!(r.status, "done", "{how}");
        let b = bodies.lock().unwrap().clone();
        let out = tool_content(b.last().unwrap(), "c1");
        assert!(
            out.contains("denied by host policy") && out.contains("rc=1"),
            "{how}: the host before_tool must gate the bridged call: {out:?}"
        );
        assert_eq!(ran.load(Ordering::SeqCst), 0, "{how}: a denied tool ran");
        h.close().await.unwrap();
    }
}

#[tokio::test]
async fn host_hooks_are_per_client_for_one_adapter() {
    use std::sync::atomic::{AtomicUsize, Ordering};
    let ran = Arc::new(AtomicUsize::new(0));
    let tk = guarded_toolkit(ran.clone()).await;
    let steps = || vec![oa_calls(&[("c1", "bash", GUARDED_CMD)]), oa_text("done")];
    let (url_a, bodies_a) = mock(steps()).await;
    let (url_b, bodies_b) = mock(steps()).await;
    let h: Arc<dyn Harness> = Arc::new(
        FreehandHarness::new(FreehandHarnessOptions {
            acknowledge_trusted: true,
            ..Default::default()
        })
        .unwrap(),
    );
    let mut co_a = copts(&url_a);
    co_a.hooks = deny_guarded("client A denies");
    let ca = create_client(co_a).with_harness(h.clone());
    let cb = create_client(copts(&url_b)).with_harness(h.clone()); // layered last, no hooks
    assert_eq!(ca.run("go", &tk).await.unwrap().status, "done");
    assert_eq!(cb.run("go", &tk).await.unwrap().status, "done");
    let out_a = tool_content(bodies_a.lock().unwrap().last().unwrap(), "c1");
    let out_b = tool_content(bodies_b.lock().unwrap().last().unwrap(), "c1");
    assert!(
        out_a.contains("client A denies") && out_a.contains("rc=1"),
        "client A's run must pass client A's hooks: {out_a:?}"
    );
    assert!(
        out_b.starts_with("ranrc=0\n"),
        "client B's run must not pass client A's hooks: {out_b:?}"
    );
    assert_eq!(
        ran.load(Ordering::SeqCst),
        1,
        "guarded ran once (client B only)"
    );
    h.close().await.unwrap();
}

#[tokio::test]
async fn model_tools_stay_model_tools_beside_bash_and_bash_history_are_ignored() {
    let tk = empty_toolkit().await;
    for n in ["write_plan", "other_a", "other_b"] {
        tk.register([define_tool(
            n,
            n,
            Some(json!({"type":"object"})),
            move |_a: Value, _ctx| async move { Ok::<_, String>(format!("{n} ran")) },
        )]);
    }
    let (url, bodies) = mock(vec![
        oa_calls(&[("c1", "write_plan", "{}")]),
        oa_calls(&[("c2", "bash", r#"{"command":"tn-tool list"}"#)]),
        oa_text("done"),
    ])
    .await;
    let h: Arc<dyn Harness> = Arc::new(
        FreehandHarness::new(FreehandHarnessOptions {
            acknowledge_trusted: true,
            model_tools: ["write_plan", "bash", "history", "missing"]
                .map(String::from)
                .to_vec(),
            ..Default::default()
        })
        .unwrap(),
    );
    let r = create_client(copts(&url))
        .with_harness(h.clone())
        .run("go", &tk)
        .await
        .unwrap();
    assert_eq!(r.status, "done");
    let b = bodies.lock().unwrap().clone();
    let mut names = tool_names(&b[0]);
    names.sort();
    assert_eq!(names, vec!["bash", "write_plan"]);
    assert!(
        b[0]["messages"]
            .to_string()
            .contains("2 more tools are reachable from bash"),
        "the tools line counts only the bridged tools"
    );
    let last = b.last().unwrap();
    assert_eq!(tool_content(last, "c1"), "write_plan ran");
    let listed = tool_content(last, "c2");
    assert!(
        !listed.contains("write_plan") && listed.contains("other_a"),
        "tn-tool list must not list a model tool: {listed:?}"
    );
    h.close().await.unwrap();
}
