//! The code runtime (SPEC §8D.2) on real node and bun (each skipped when absent), plus
//! the killed-host orphan defence. Port of `golang/coderuntime/coderuntime_test.go`.

use std::future::Future;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::{Value, json};
use tokio_util::sync::CancellationToken;
use toolnexus::coderuntime::{
    CallInfo, CodeRuntime, CodeRuntimeError, Config, Operation, RunOptions, SessionOptions,
    driver_sha256, list_procs, reap_stale,
};

fn installed(name: &str) -> bool {
    std::process::Command::new(name)
        .arg("--version")
        .output()
        .map(|o| o.status.success())
        .unwrap_or(false)
}

/// Runs `f` once per engine present on this machine.
async fn engines<F, Fut>(f: F)
where
    F: Fn(&'static str) -> Fut,
    Fut: Future<Output = ()>,
{
    for name in ["node", "bun"] {
        if installed(name) {
            f(name).await;
        } else {
            eprintln!("skip: {name} not installed");
        }
    }
}

struct Tmp(PathBuf);
impl Tmp {
    fn new(tag: &str) -> Tmp {
        use std::sync::atomic::{AtomicU64, Ordering};
        static N: AtomicU64 = AtomicU64::new(0);
        let p = std::env::temp_dir().join(format!(
            "tn-cr-{tag}-{}-{}",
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

fn runtime(name: &str, dir: &Tmp, f: impl FnOnce(&mut Config)) -> CodeRuntime {
    let mut cfg = Config {
        state_dir: Some(dir.0.clone()),
        ..Default::default()
    };
    f(&mut cfg);
    match CodeRuntime::new(name, cfg) {
        Ok(rt) => rt,
        Err(e) => panic!("{e}"),
    }
}

type Log = Arc<Mutex<Vec<CallInfo>>>;

fn op<F, Fut>(log: &Log, name: &str, waiting: bool, f: F) -> Operation
where
    F: Fn(CancellationToken, Value) -> Fut + Send + Sync + 'static,
    Fut: Future<Output = Result<Value, String>> + Send + 'static,
{
    let log = log.clone();
    Operation {
        name: name.into(),
        description: String::new(),
        schema: None,
        waiting,
        handler: Arc::new(move |tok, ci, a| {
            log.lock().unwrap().push(ci);
            Box::pin(f(tok, a))
        }),
    }
}

fn std_ops(log: &Log) -> Vec<Operation> {
    vec![
        op(log, "echo", false, |_, a| async move { Ok(a) }),
        op(log, "read", false, |_, a| async move {
            Ok(json!(format!(
                "content:{}",
                a["path"].as_str().unwrap_or("")
            )))
        }),
        op(log, "slow", false, |tok, _| async move {
            tokio::select! {
                _ = tokio::time::sleep(Duration::from_millis(1200)) => Ok(json!("late")),
                _ = tok.cancelled() => Err("canceled".into()),
            }
        }),
        op(log, "ask", true, |_, _| async move {
            tokio::time::sleep(Duration::from_millis(700)).await;
            Ok(json!("answer"))
        }),
        op(log, "fail", false, |_, _| async move { Err("boom".into()) }),
    ]
}

fn fake_engine(dir: &Path, name: &str, body: &str) -> String {
    use std::os::unix::fs::PermissionsExt;
    let p = dir.join(name);
    std::fs::write(&p, format!("#!/bin/sh\n{body}\n")).unwrap();
    std::fs::set_permissions(&p, std::fs::Permissions::from_mode(0o755)).unwrap();
    p.to_string_lossy().into_owned()
}

fn pid_alive(pid: i64) -> bool {
    // SAFETY: signal 0 only checks for existence.
    unsafe { libc::kill(pid as i32, 0) == 0 }
}

#[test]
fn runtime_unavailable_is_typed_at_creation() {
    let dir = Tmp::new("unavail");
    let unavail = |r: Result<CodeRuntime, CodeRuntimeError>| match r.err().expect("must fail") {
        CodeRuntimeError::Unavailable(u) => u,
        other => panic!("want Unavailable, got {other:?}"),
    };
    let u = unavail(CodeRuntime::new(
        "bun",
        Config {
            command: Some("/nonexistent/bun-xyz".into()),
            ..Default::default()
        },
    ));
    assert!(u.runtime == "bun" && u.reason == "missing", "{u:?}");

    let old = fake_engine(&dir.0, "old-node", "echo v16.20.0");
    let u = unavail(CodeRuntime::new(
        "node",
        Config {
            command: Some(old),
            ..Default::default()
        },
    ));
    assert!(
        u.reason == "too-old" && u.version == "16.20.0" && u.min == "18.0.0",
        "{u:?}"
    );
    assert!(u.to_string().contains("below the minimum"), "{u}");

    let bun_old = fake_engine(&dir.0, "old-bun", "echo 1.3.13");
    let u = unavail(CodeRuntime::new(
        "bun",
        Config {
            command: Some(bun_old),
            ..Default::default()
        },
    ));
    assert!(u.reason == "too-old" && u.min == "1.3.14", "{u:?}");

    let broken = fake_engine(&dir.0, "broken", "exit 3");
    assert_eq!(
        unavail(CodeRuntime::new(
            "node",
            Config {
                command: Some(broken),
                ..Default::default()
            }
        ))
        .reason,
        "broken"
    );
    let garbage = fake_engine(&dir.0, "garbage", "echo hello");
    assert_eq!(
        unavail(CodeRuntime::new(
            "node",
            Config {
                command: Some(garbage),
                ..Default::default()
            }
        ))
        .reason,
        "broken"
    );

    // auto names both engines when neither works
    let e = unavail(CodeRuntime::new(
        "auto",
        Config {
            command: Some("/nonexistent/x".into()),
            ..Default::default()
        },
    ));
    let msg = e.to_string();
    assert!(
        e.runtime == "auto" && msg.contains("node") && msg.contains("bun"),
        "{msg}"
    );
    assert!(matches!(
        CodeRuntime::new("deno", Config::default()).err(),
        Some(CodeRuntimeError::UnknownRuntime { .. })
    ));
}

#[tokio::test]
async fn ledger_lifecycle_and_run() {
    engines(|name| async move {
        let dir = Tmp::new("life");
        let rt = runtime(name, &dir, |_| {});
        let log: Log = Default::default();
        let s = rt
            .open(
                std_ops(&log),
                SessionOptions {
                    id: Some("sess-1".into()),
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let procs = list_procs(Some(&dir.0)).unwrap();
        assert_eq!(procs.len(), 1);
        let p = &procs[0];
        let e = &p.entry;
        assert!(
            e.session_id == "sess-1"
                && e.host_pid == std::process::id() as i64
                && e.runtime == name
                && !e.runtime_version.is_empty()
                && !e.proc_start.is_empty()
                && !e.host_started_at.is_empty()
                && !e.started_at.is_empty()
                && !e.last_seen_at.is_empty()
                && p.child_alive
                && p.current,
            "incomplete entry: {p:?}"
        );
        assert!(
            e.started_at.ends_with('Z'),
            "startedAt not UTC RFC3339: {}",
            e.started_at
        );
        // the argv tag makes the child recognisable
        let out = std::process::Command::new("ps")
            .args(["-o", "command=", "-p", &e.pid.to_string()])
            .output()
            .unwrap();
        assert!(String::from_utf8_lossy(&out.stdout).contains("--toolnexus-proc=sess-1"));
        assert!(
            dir.0
                .join(format!("driver-{}.mjs", driver_sha256()))
                .exists()
        );

        let tok = CancellationToken::new();
        let run = |src: &'static str| {
            let (s, tok) = (s.clone(), tok.clone());
            async move { s.run(&tok, src, RunOptions::default()).await.unwrap() }
        };
        let r =
            run("const a = 1\nlet b = {x: 2}\nfunction f(n){ return n*2 }\n[a, b.x, f(3)]").await;
        assert!(r.status == "done" && r.value == json!([1, 2, 6]), "{r:?}");
        let r = run("const r = await ops.read({path:'/x'})\nprint('hi')\nr").await;
        assert!(
            r.value == json!("content:/x") && r.events == vec!["hi".to_string()],
            "{r:?}"
        );
        let ci = log.lock().unwrap()[0].clone();
        assert!(
            ci.session == "sess-1" && !ci.run.is_empty() && ci.name == "read",
            "{ci:?}"
        );
        assert_eq!(
            run("a + b.x + f(10)").await.value,
            json!(23),
            "scope not persistent"
        );
        let r = run(
            "let m = 'none'\ntry { await ops.fail({}) } catch (e) { m = 'caught ' + e.message }\nm",
        )
        .await;
        assert_eq!(
            r.value,
            json!("caught boom"),
            "op error should be catchable"
        );
        let ds = s.check("await ops.raed({path:'x'})").await.unwrap();
        assert!(
            ds.len() == 1 && ds[0].hint == "read" && ds[0].line == 1,
            "{ds:?}"
        );
        let r = run("await ops.raed({})").await;
        assert!(
            r.status == "check" && r.diagnostics.len() == 1,
            "run must refuse unknown ops: {r:?}"
        );
        let vars = s.vars().await.unwrap();
        assert!(vars.len() >= 3, "{vars:?}");
        s.reset().await.unwrap();
        assert_ne!(
            run("typeof a").await.value,
            json!("number"),
            "reset kept the scope"
        );

        // clean close removes the entry and the child, and is idempotent
        let pid = e.pid;
        s.close().await;
        assert!(
            list_procs(Some(&dir.0)).unwrap().is_empty(),
            "entry survived clean close"
        );
        assert!(!pid_alive(pid), "child still alive after close");
        s.close().await;
        rt.close().await.unwrap();
    })
    .await;
}

#[tokio::test]
async fn detach_poll_and_cancel_by_handle() {
    engines(|name| async move {
        let dir = Tmp::new("detach");
        let rt = runtime(name, &dir, |_| {});
        let s = rt
            .open(std_ops(&Default::default()), Default::default())
            .await
            .unwrap();
        let tok = CancellationToken::new();
        let go = |src: &'static str, o: RunOptions| {
            let (s, tok) = (s.clone(), tok.clone());
            async move { s.run(&tok, src, o).await.unwrap() }
        };
        go("const keep = 41", Default::default()).await;
        let r = go(
            "print('start')\nconst v = await ops.slow({})\nprint('end')\nv",
            RunOptions {
                detach: true,
                detach_after: Duration::from_millis(50),
                ..Default::default()
            },
        )
        .await;
        assert!(r.detached && !r.handle.is_empty(), "{r:?}");
        let p = s.poll(&r.handle, Duration::ZERO).await.unwrap();
        assert!(
            !p.done && p.status == "running" && p.events == vec!["start".to_string()],
            "{p:?}"
        );
        let p = s.poll(&r.handle, Duration::from_secs(4)).await.unwrap();
        assert!(
            p.done
                && p.value == json!("late")
                && p.status == "done"
                && p.events == vec!["end".to_string()],
            "{p:?}"
        );
        // a fast run is not detached
        let r = go(
            "1+1",
            RunOptions {
                detach: true,
                detach_after: Duration::from_secs(1),
                ..Default::default()
            },
        )
        .await;
        assert!(!r.detached && r.value == json!(2), "{r:?}");
        // cancel one run by handle: stops it, session and scope survive
        let r = go(
            "try { await ops.slow({}) } catch (e) { print('caught') }\nprint('after')",
            RunOptions {
                detach: true,
                ..Default::default()
            },
        )
        .await;
        tokio::time::sleep(Duration::from_millis(150)).await;
        assert!(s.cancel(&r.handle).await.unwrap());
        let p = s.poll(&r.handle, Duration::from_secs(1)).await.unwrap();
        assert!(p.status == "cancelled" && p.done, "{p:?}");
        assert!(
            !p.events.iter().any(|e| e == "caught" || e == "after"),
            "cancel is catchable/continued: {p:?}"
        );
        assert_eq!(
            go("keep + 1", Default::default()).await.value,
            json!(42),
            "session did not survive cancel"
        );
        rt.close().await.unwrap();
    })
    .await;
}

#[tokio::test]
async fn turn_cancellation_cancels_the_run_not_the_session() {
    engines(|name| async move {
        let dir = Tmp::new("turn");
        let rt = runtime(name, &dir, |_| {});
        let s = rt
            .open(std_ops(&Default::default()), Default::default())
            .await
            .unwrap();
        s.run(
            &CancellationToken::new(),
            "const keep = 1",
            Default::default(),
        )
        .await
        .unwrap();
        let tok = CancellationToken::new();
        let t2 = tok.clone();
        tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(200)).await;
            t2.cancel();
        });
        let start = Instant::now();
        let r = s
            .run(
                &tok,
                "await ops.slow({})\n'unreachable'",
                Default::default(),
            )
            .await;
        assert!(matches!(r, Err(CodeRuntimeError::Cancelled)), "{r:?}");
        assert!(start.elapsed() < Duration::from_secs(2));
        let r = s
            .run(&CancellationToken::new(), "keep", Default::default())
            .await
            .unwrap();
        assert_eq!(r.value, json!(1), "session lost after cancel");
        rt.close().await.unwrap();
    })
    .await;
}

#[tokio::test]
async fn timeout_keeps_session_and_waiting_pauses_clock() {
    engines(|name| async move {
        let dir = Tmp::new("timeout");
        let rt = runtime(name, &dir, |_| {});
        let s = rt
            .open(std_ops(&Default::default()), Default::default())
            .await
            .unwrap();
        let tok = CancellationToken::new();
        let t300 = || RunOptions {
            timeout: Some(Duration::from_millis(300)),
            ..Default::default()
        };
        s.run(&tok, "const keep = 5", Default::default())
            .await
            .unwrap();
        let r = s.run(&tok, "await ops.ask({})", t300()).await.unwrap();
        assert!(
            r.status == "done" && r.value == json!("answer"),
            "waiting op must pause the clock: {r:?}"
        );
        let r = s.run(&tok, "await ops.slow({})", t300()).await.unwrap();
        assert_eq!(r.status, "timeout", "{r:?}");
        let r = s.run(&tok, "keep", Default::default()).await.unwrap();
        assert_eq!(r.value, json!(5), "session did not survive timeout");
        rt.close().await.unwrap();
    })
    .await;
}

#[tokio::test]
async fn host_watchdog_kills_sync_loop() {
    engines(|name| async move {
        let dir = Tmp::new("watchdog");
        let rt = runtime(name, &dir, |c| {
            c.watchdog_grace = Some(Duration::from_millis(300));
            // also bounds the first start of the engine, which is slow on a cold CI runner
            c.reply_timeout = Some(Duration::from_secs(15));
        });
        let s = rt
            .open(std_ops(&Default::default()), Default::default())
            .await
            .unwrap();
        let pid = list_procs(Some(&dir.0)).unwrap()[0].entry.pid;
        let start = Instant::now();
        let r = s
            .run(
                &CancellationToken::new(),
                "while(true){}",
                RunOptions {
                    timeout: Some(Duration::from_millis(300)),
                    ..Default::default()
                },
            )
            .await;
        assert!(
            matches!(r, Err(CodeRuntimeError::SessionLost { timeout: true, .. })),
            "{r:?}"
        );
        assert!(
            start.elapsed() < Duration::from_secs(5),
            "watchdog too slow: {:?}",
            start.elapsed()
        );
        tokio::time::sleep(Duration::from_millis(300)).await;
        assert!(!pid_alive(pid), "wedged child still alive");
        assert!(
            list_procs(Some(&dir.0)).unwrap().is_empty(),
            "ledger entry left behind"
        );
        // the session is lost, typed, and stays lost
        let r = s
            .run(&CancellationToken::new(), "1", Default::default())
            .await;
        assert!(
            matches!(r, Err(CodeRuntimeError::SessionLost { .. })),
            "{r:?}"
        );
        s.close().await;
        // a fresh session on the same runtime works
        let s2 = rt.open(Vec::new(), Default::default()).await.unwrap();
        let r = s2
            .run(&CancellationToken::new(), "2+2", Default::default())
            .await
            .unwrap();
        assert_eq!(r.value, json!(4));
        rt.close().await.unwrap();
    })
    .await;
}

#[tokio::test]
async fn watchdog_pauses_while_waiting() {
    engines(|name| async move {
        // limit 200ms + grace 100ms, but a waiting call takes 700ms: must NOT be killed.
        let dir = Tmp::new("pause");
        let rt = runtime(name, &dir, |c| {
            c.watchdog_grace = Some(Duration::from_millis(100))
        });
        let s = rt
            .open(std_ops(&Default::default()), Default::default())
            .await
            .unwrap();
        let r = s
            .run(
                &CancellationToken::new(),
                "await ops.ask({})",
                RunOptions {
                    timeout: Some(Duration::from_millis(200)),
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        assert_eq!(
            r.value,
            json!("answer"),
            "watchdog ignored the paused clock: {r:?}"
        );
        rt.close().await.unwrap();
    })
    .await;
}

#[tokio::test]
async fn set_operations_keeps_scope() {
    engines(|name| async move {
        let dir = Tmp::new("setops");
        let rt = runtime(name, &dir, |_| {});
        let s = rt.open(Vec::new(), Default::default()).await.unwrap();
        let tok = CancellationToken::new();
        s.run(&tok, "const n = 7", Default::default())
            .await
            .unwrap();
        let log: Log = Default::default();
        s.set_operations(vec![op(&log, "now", false, |_, _| async { Ok(json!(3)) })])
            .await
            .unwrap();
        let r = s
            .run(&tok, "n + await ops.now({})", Default::default())
            .await
            .unwrap();
        assert_eq!(r.value, json!(10));
        rt.close().await.unwrap();
    })
    .await;
}

/// A host SIGKILLed without closing: the child exits with its stdin (primary defence) and
/// the ledger entry it leaves is swept (backstop).
#[tokio::test]
async fn killed_host_child_exits_and_entry_is_reaped() {
    let exe = std::env::current_exe().unwrap();
    let fake = exe
        .parent()
        .unwrap()
        .parent()
        .unwrap()
        .join("examples")
        .join("fake_code_host");
    if !fake.exists() {
        eprintln!("skip: {} not built", fake.display());
        return;
    }
    engines(|name| {
        let fake = fake.clone();
        async move {
            let dir = Tmp::new("killedhost");
            let mut host = std::process::Command::new(&fake)
                .env("FAKE_HOST_DIR", &dir.0)
                .env("FAKE_HOST_ENGINE", name)
                .stdout(std::process::Stdio::piped())
                .spawn()
                .unwrap();
            let mut line = String::new();
            std::io::BufRead::read_line(
                &mut std::io::BufReader::new(host.stdout.take().unwrap()),
                &mut line,
            )
            .unwrap();
            let pid: i64 = line.trim().parse().unwrap_or_else(|_| {
                let _ = host.kill();
                panic!("fake host said {line:?}")
            });
            host.kill().unwrap(); // SIGKILL: no clean close
            host.wait().unwrap();
            let end = Instant::now() + Duration::from_secs(5);
            while pid_alive(pid) && Instant::now() < end {
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
            if pid_alive(pid) {
                // SAFETY: cleanup of the child this test started.
                unsafe { libc::kill(pid as i32, libc::SIGKILL) };
                panic!("child outlived its SIGKILLed host");
            }
            let l = list_procs(Some(&dir.0)).unwrap();
            assert!(
                l.len() == 1 && !l[0].host_alive && !l[0].child_alive,
                "expected one stale entry: {l:?}"
            );
            let res = reap_stale(Some(&dir.0), Duration::ZERO, false).unwrap();
            assert!(res.len() == 1 && res[0].action == "removed", "{res:?}");
        }
    })
    .await;
}
