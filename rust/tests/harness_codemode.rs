//! The codemode harness adapter (SPEC §8D.2) on real node (and bun when present).
//! Port of `golang/harness/codemode/codemode_test.go`.

use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::{Value, json};
use tokio_util::sync::CancellationToken;
use toolnexus::client::{AfterToolEvent, BeforeToolEvent, Hooks, ToolOverride, create_client_e};
use toolnexus::coderuntime::list_procs;
use toolnexus::harness::kit::{KitCase, run_kit};
use toolnexus::harness::{CodemodeHarness, CodemodeOptions, Harness, HarnessError, lookup_harness};
use toolnexus::{
    BuiltinsConfig, Tool, ToolContext, ToolHints, ToolResult, ToolSource, Toolkit, ToolkitOptions,
    create_toolkit,
};

fn installed(name: &str) -> bool {
    std::process::Command::new(name)
        .arg("--version")
        .output()
        .map(|o| o.status.success())
        .unwrap_or(false)
}

struct Tmp(std::path::PathBuf);
impl Tmp {
    fn new() -> Tmp {
        use std::sync::atomic::{AtomicU64, Ordering};
        static N: AtomicU64 = AtomicU64::new(0);
        let p = std::env::temp_dir().join(format!(
            "tn-cm-{}-{}",
            std::process::id(),
            N.fetch_add(1, Ordering::Relaxed)
        ));
        std::fs::create_dir_all(&p).unwrap();
        Tmp(p)
    }
}
impl Drop for Tmp {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

fn tool(
    name: &str,
    desc: &str,
    schema: Value,
    hints: Option<ToolHints>,
    f: fn(&Value) -> ToolResult,
) -> Tool {
    Tool {
        name: name.into(),
        description: desc.into(),
        input_schema: schema,
        source: ToolSource::Custom,
        execute: Arc::new(move |a, _| Box::pin(async move { f(&a) })),
        hints,
        concurrency_safe: None,
        output_schema: None,
        annotations: None,
    }
}

async fn host_toolkit() -> Toolkit {
    let tk = create_toolkit(ToolkitOptions {
        builtins: Some(BuiltinsConfig::off()),
        ..Default::default()
    })
    .await
    .unwrap();
    tk.register([
        tool(
            "read",
            "read a file\nsecond line",
            json!({"type": "object", "required": ["path"], "properties": {"path": {"type": "string"}, "limit": {"type": "number"}}}),
            Some(ToolHints { read_only: true, ..Default::default() }),
            |a| ToolResult::ok(format!("content:{}", a["path"].as_str().unwrap_or(""))),
        ),
        tool("host_echo", "echo", json!({"type": "object"}), None, |_| ToolResult::ok("echoed")),
        tool("boom", "fails", json!({"type": "object"}), None, |_| ToolResult::error("it broke")),
    ]);
    tk
}

fn opts(dir: &Tmp, o: CodemodeOptions) -> CodemodeOptions {
    CodemodeOptions {
        runtime: if o.runtime.is_empty() {
            "node".into()
        } else {
            o.runtime.clone()
        },
        state_dir: Some(dir.0.clone()),
        acknowledge_trusted: true,
        ..o
    }
}

async fn adapter(o: CodemodeOptions) -> Option<(Tmp, CodemodeHarness, Toolkit)> {
    if !installed("node") {
        eprintln!("skip: node not installed");
        return None;
    }
    let dir = Tmp::new();
    let h = CodemodeHarness::new(opts(&dir, o)).unwrap();
    let tk = h.tools(&host_toolkit().await);
    Some((dir, h, tk))
}

async fn call(
    tk: &Toolkit,
    name: &str,
    args: Value,
    call_id: &str,
    cancel: CancellationToken,
) -> ToolResult {
    tk.execute(
        name,
        args,
        ToolContext {
            cancel,
            call_id: Some(call_id.into()),
            ..Default::default()
        },
    )
    .await
}

async fn repl(tk: &Toolkit, id: &str, code: &str) -> ToolResult {
    call(
        tk,
        "REPL",
        json!({"code": code}),
        id,
        CancellationToken::new(),
    )
    .await
}

fn names(tk: &Toolkit) -> Vec<String> {
    tk.tools().into_iter().map(|t| t.name).collect()
}

#[tokio::test]
async fn kit_hooks_chain_cancel_and_idempotent_close() {
    if !installed("node") {
        return;
    }
    let dir = Arc::new(Tmp::new());
    let r = run_kit(KitCase {
        new: Arc::new(move || {
            let h: Arc<dyn Harness> = Arc::new(
                CodemodeHarness::new(opts(&dir, CodemodeOptions::default()))
                    .map_err(|e| e.to_string())?,
            );
            Ok(h)
        }),
        cancel_tool: "REPL".into(),
        cancel_args: json!({"code": "await new Promise(() => {})"}),
    })
    .await;
    assert_eq!(r, Ok(()));
}

#[tokio::test]
async fn model_sees_only_repl_and_poll() {
    let Some((_d, _h, tk)) = adapter(Default::default()).await else {
        return;
    };
    assert_eq!(names(&tk), vec!["REPL", "Poll"]);
    let d = tk.get("REPL").unwrap().description;
    assert!(
        d.contains("ops.read({path, limit?}) - read a file") && !d.contains("second line"),
        "{d}"
    );
}

#[tokio::test]
async fn prompt_lists_ops_and_appends() {
    if !installed("node") {
        return;
    }
    let dir = Tmp::new();
    let h = CodemodeHarness::new(opts(
        &dir,
        CodemodeOptions {
            tools: Some(host_toolkit().await),
            ..Default::default()
        },
    ))
    .unwrap();
    let p = h.prompt("HOST");
    assert!(
        p.starts_with("HOST\n\n")
            && p.contains("ops.read({path, limit?})")
            && p.contains("ops.host_echo("),
        "{p}"
    );
    assert!(!h.prompt("").is_empty() && h.hooks().is_none() && h.client_overrides().is_some());
    h.close().await.unwrap();
}

#[tokio::test]
async fn scope_persists_and_ops_work() {
    let Some((_d, h, tk)) = adapter(Default::default()).await else {
        return;
    };
    let r = repl(
        &tk,
        "c1",
        "const a = await ops.read({path:'/x'})\nprint('got', a)",
    )
    .await;
    assert!(r.output == "got content:/x" && !r.is_error, "{r:?}");
    assert_eq!(
        repl(&tk, "c2", "a.toUpperCase()").await.output,
        "CONTENT:/X",
        "scope"
    );
    let r = repl(
        &tk,
        "c3",
        "try { await ops.boom({}) } catch (e) { print('caught', e.message) }",
    )
    .await;
    assert_eq!(
        r.output, "caught it broke",
        "tool error should surface as a catchable exception"
    );
    let r = repl(&tk, "c4", "await ops.raed({path:'x'})").await;
    assert!(
        r.is_error && r.output.contains("check failed") && r.output.contains("did you mean read"),
        "{r:?}"
    );
    let r = repl(&tk, "c5", "throw new Error('nope')").await;
    assert!(r.output == "error: nope" && r.is_error, "{r:?}");
    h.close().await.unwrap();
}

#[tokio::test]
async fn detach_and_poll() {
    let Some((_d, h, tk)) = adapter(Default::default()).await else {
        return;
    };
    let r = call(
        &tk,
        "REPL",
        json!({"code": "await new Promise(r => setTimeout(r, 300))\nprint('later')\n42", "detach": true}),
        "c1",
        CancellationToken::new(),
    )
    .await;
    assert!(r.output.contains("detached; call Poll"), "{r:?}");
    let p = call(&tk, "Poll", json!({}), "p1", CancellationToken::new()).await;
    assert!(
        p.output.ends_with("later\n42") && p.output.starts_with("script "),
        "poll: {:?}",
        p.output
    );
    let p = call(&tk, "Poll", json!({}), "p2", CancellationToken::new()).await;
    assert_eq!(p.output, "(no pending events)");
    h.close().await.unwrap();
}

type Before = Arc<Mutex<Vec<BeforeToolEvent>>>;
type After = Arc<Mutex<Vec<AfterToolEvent>>>;

fn hook_log(deny: &'static str) -> (Hooks, Before, After) {
    let (before, after): (Before, After) = Default::default();
    let (b2, a2) = (before.clone(), after.clone());
    let hooks = Hooks {
        before_tool: Some(Arc::new(move |ev: BeforeToolEvent| {
            let denied = ev.name == deny;
            b2.lock().unwrap().push(ev);
            Box::pin(async move {
                Ok(denied.then(|| ToolOverride {
                    result: Some(ToolResult::error("denied by policy")),
                    ..Default::default()
                }))
            })
        })),
        after_tool: Some(Arc::new(move |ev: AfterToolEvent| {
            let out = ev.result.output.clone();
            a2.lock().unwrap().push(ev);
            Box::pin(async move {
                Ok(Some(ToolOverride {
                    result: Some(ToolResult::ok(format!("{out}+after"))),
                    ..Default::default()
                }))
            })
        })),
        ..Default::default()
    };
    (hooks, before, after)
}

#[tokio::test]
async fn inner_hooks_on() {
    let (hooks, before, after) = hook_log("boom");
    let Some((_d, h, tk)) = adapter(CodemodeOptions {
        inner_hooks: true,
        hooks: Some(hooks),
        ..Default::default()
    })
    .await
    else {
        return;
    };
    let r = repl(
        &tk,
        "call_7",
        "const a = await ops.read({path:'/p'})\nlet d = 'none'\ntry { await ops.boom({}) } catch (e) { d = e.message }\nprint(a, '|', d)",
    )
    .await;
    assert_eq!(
        r.output, "content:/p+after | denied by policy",
        "hooks must rewrite results and gate"
    );
    {
        let (b, a) = (before.lock().unwrap(), after.lock().unwrap());
        assert!(
            b.len() == 2
                && b[0].name == "read"
                && b[0].parent_id == "call_7"
                && b[0].id.starts_with("call_7.")
                && b[0].hints.is_some_and(|h| h.read_only),
            "before_tool events: {b:?}"
        );
        assert!(
            a.len() == 1 && a[0].name == "read" && a[0].parent_id == "call_7" && a[0].id == b[0].id,
            "after_tool events (a denied call skips after_tool): {a:?}"
        );
    }
    h.close().await.unwrap();
}

#[tokio::test]
async fn inner_hooks_off_by_default() {
    let (hooks, before, after) = hook_log("");
    let Some((_d, h, tk)) = adapter(CodemodeOptions {
        hooks: Some(hooks),
        ..Default::default()
    })
    .await
    else {
        return;
    };
    let r = repl(&tk, "call_1", "print(await ops.read({path:'/p'}))").await;
    assert_eq!(r.output, "content:/p");
    assert_eq!(
        before.lock().unwrap().len() + after.lock().unwrap().len(),
        0,
        "hooks fired with inner_hooks off"
    );
    h.close().await.unwrap();
}

#[tokio::test]
async fn inner_hooks_args_rewrite() {
    let hooks = Hooks {
        before_tool: Some(Arc::new(|_ev: BeforeToolEvent| {
            Box::pin(async {
                Ok(Some(ToolOverride {
                    args: Some(json!({"path": "/rewritten"})),
                    ..Default::default()
                }))
            })
        })),
        ..Default::default()
    };
    let Some((_d, h, tk)) = adapter(CodemodeOptions {
        inner_hooks: true,
        hooks: Some(hooks),
        ..Default::default()
    })
    .await
    else {
        return;
    };
    assert_eq!(
        repl(&tk, "c", "await ops.read({path:'/orig'})")
            .await
            .output,
        "content:/rewritten"
    );
    h.close().await.unwrap();
}

#[tokio::test]
async fn turn_cancel_and_session_recovery() {
    let Some((_d, h, tk)) = adapter(CodemodeOptions {
        script_timeout: Some(Duration::from_millis(400)),
        ..Default::default()
    })
    .await
    else {
        return;
    };
    let tok = CancellationToken::new();
    let t2 = tok.clone();
    tokio::spawn(async move {
        tokio::time::sleep(Duration::from_millis(150)).await;
        t2.cancel();
    });
    let r = call(
        &tk,
        "REPL",
        json!({"code": "const keep = 3\nawait new Promise(() => {})"}),
        "c1",
        tok,
    )
    .await;
    assert!(
        r.output == "[cancelled]" && r.is_error,
        "turn cancel: {r:?}"
    );
    // a synchronous infinite loop: the host watchdog kills the child, the next call gets a fresh session
    let start = Instant::now();
    let r = repl(&tk, "c2", "while(true){}").await;
    assert!(
        r.output.contains("timed out") && r.is_error && r.output.contains("state was lost"),
        "watchdog: {r:?}"
    );
    assert!(
        start.elapsed() < Duration::from_secs(10),
        "watchdog too slow: {:?}",
        start.elapsed()
    );
    assert_eq!(
        repl(&tk, "c3", "1 + 1").await.output,
        "2",
        "session did not come back"
    );
    h.close().await.unwrap();
}

#[tokio::test]
async fn close_kills_children_and_is_idempotent() {
    let Some((dir, h, tk)) = adapter(Default::default()).await else {
        return;
    };
    repl(&tk, "c", "1").await;
    let l = list_procs(Some(&dir.0)).unwrap();
    assert!(
        l.len() == 1 && l[0].child_alive,
        "expected one live child: {l:?}"
    );
    h.close().await.unwrap();
    assert!(
        list_procs(Some(&dir.0)).unwrap().is_empty(),
        "ledger not cleaned"
    );
    h.close().await.unwrap();
    let r = repl(&tk, "c", "1").await;
    assert!(
        r.is_error && r.output.contains("closed"),
        "use after close: {r:?}"
    );
}

#[test]
fn creation_time_runtime_check() {
    for rt in ["node", "bun", "auto", ""] {
        let dir = Tmp::new();
        let e = CodemodeHarness::new(CodemodeOptions {
            runtime: rt.into(),
            state_dir: Some(dir.0.clone()),
            command: Some("/nonexistent/engine".into()),
            acknowledge_trusted: true,
            ..Default::default()
        })
        .err()
        .unwrap_or_else(|| panic!("runtime {rt:?}: must fail at creation"));
        assert!(
            matches!(e, HarnessError::Runtime(_)),
            "runtime {rt:?}: {e:?}"
        );
    }
    // and through the registry, so client creation fails before any script runs
    let dir = Tmp::new();
    let cfg: toolnexus::harness::HarnessConfig = Arc::new(CodemodeOptions {
        runtime: "bun".into(),
        state_dir: Some(dir.0.clone()),
        command: Some("/nonexistent/bun".into()),
        ..Default::default()
    });
    let e = create_client_e(toolnexus::client::ClientOptions {
        harness_name: "codemode".into(),
        harness_config: Some(cfg),
        ..Default::default()
    })
    .expect_err("registry path must fail");
    match e {
        HarnessError::Runtime(u) => assert_eq!(u.runtime, "bun"),
        other => panic!("{other:?}"),
    }
}

#[tokio::test]
async fn registered_as_codemode() {
    if !installed("node") {
        return;
    }
    let dir = Tmp::new();
    let cfg: toolnexus::harness::HarnessConfig = Arc::new(opts(&dir, CodemodeOptions::default()));
    let h = lookup_harness("codemode", Some(&cfg)).unwrap();
    h.close().await.unwrap();
    let bad: toolnexus::harness::HarnessConfig = Arc::new(42u32);
    assert!(
        lookup_harness("codemode", Some(&bad)).is_err(),
        "bad config accepted"
    );
    assert!(
        toolnexus::harness::harnesses()
            .iter()
            .any(|h| h.name == "codemode")
    );
}

#[tokio::test]
async fn bun_when_present() {
    if !installed("bun") {
        eprintln!("skip: bun not installed");
        return;
    }
    let dir = Tmp::new();
    let h = match CodemodeHarness::new(opts(
        &dir,
        CodemodeOptions {
            runtime: "bun".into(),
            ..Default::default()
        },
    )) {
        Ok(h) => h,
        Err(e) => {
            eprintln!("skip: bun unusable here: {e}");
            return;
        }
    };
    let tk = h.tools(&host_toolkit().await);
    assert_eq!(
        repl(&tk, "c", "const x = await ops.read({path:'/b'})\nx")
            .await
            .output,
        "content:/b"
    );
    assert_eq!(h.runtime().name(), "bun");
    h.close().await.unwrap();
}
