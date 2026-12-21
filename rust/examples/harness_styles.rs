//! The two opt-in harness styles (SPEC section 8D) on top of YOUR client, hermetic: a
//! tiny in-process OpenAI-compatible mock stands in for the model, so this needs no key
//! and no network.
//!
//!     cargo run --example harness_styles     (codemode needs node or bun on PATH)
//!
//! 1. Freehand: layered onto a host client with `Client::with_harness`; the model gets ONE
//!    tool, `bash`, and reaches every other host tool from it with `tn-tool call NAME
//!    '<json>'`. The host's system prompt is kept and the host's before_tool hook sees
//!    `bash` and each bridged call (id `<bash call id>.<n>`). The model's context is the
//!    file transcript.json in the state directory.
//! 2. Codemode: the model sees only REPL + Poll; scripts call the toolkit as
//!    `ops.<name>(args)` and print results. With `inner_hooks` the host hook also sees
//!    each inner ops call, with the REPL call as its parent.
//!
//! Both run model-written commands/code on this machine, hence acknowledge_trusted.

use std::sync::{Arc, Mutex};

use serde_json::{Value, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;
use toolnexus::client::{BeforeToolHook, ClientOptions, Hooks, Style, create_client};
use toolnexus::harness::{
    CodemodeHarness, CodemodeOptions, FreehandHarness, FreehandHarnessOptions,
};
use toolnexus::{BuiltinsConfig, ToolkitOptions, create_toolkit, define_tool};

type Bodies = Arc<Mutex<Vec<Value>>>;

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    // 1. Freehand on the host's own client, toolkit and hooks.
    let (url, bodies) = mock(vec![
        call(
            "bash",
            json!({"command": "echo hi; tn-tool call add '{\"a\":2,\"b\":3}'"}),
        ),
        text("the shell said hi"),
    ])
    .await?;
    let host_saw = Arc::new(Mutex::new(Vec::<String>::new()));
    let saw = host_saw.clone();
    let gate: BeforeToolHook = Arc::new(move |ev| {
        saw.lock().unwrap().push(ev.name);
        Box::pin(async { Ok(None) })
    });
    let host = create_client(ClientOptions {
        system_prompt: "You are the host agent.".into(),
        hooks: Hooks {
            before_tool: Some(gate),
            ..Default::default()
        },
        ..opts(url)
    });
    let fc = FreehandHarness::attach(
        &host,
        FreehandHarnessOptions {
            acknowledge_trusted: true,
            ..Default::default()
        },
    )?;
    let host_add = define_tool(
        "add",
        "Add two numbers",
        Some(
            json!({"type":"object","properties":{"a":{"type":"number"},"b":{"type":"number"}},"required":["a","b"]}),
        ),
        |a: Value, _| async move {
            Ok::<_, String>(
                (a["a"].as_f64().unwrap_or(0.0) + a["b"].as_f64().unwrap_or(0.0)).to_string(),
            )
        },
    );
    let host_tk = create_toolkit(ToolkitOptions {
        builtins: Some(BuiltinsConfig::off()),
        extra_tools: vec![host_add],
        ..Default::default()
    })
    .await?;
    let r = fc.run("say hi using the shell", &host_tk).await?;
    println!("freehand answer: {}", r.text);
    println!("host hook saw: {:?}", host_saw.lock().unwrap());
    assert_eq!(r.text, "the shell said hi");
    assert!(
        r.tool_calls
            .iter()
            .any(|c| c.name == "bash" && c.output.contains("hi") && c.output.contains('5')),
        "bash result did not contain hi: {:?}",
        r.tool_calls
    );
    assert_eq!(
        *host_saw.lock().unwrap(),
        ["bash", "add"],
        "host hook must see bash and the bridged add"
    );
    let first = bodies.lock().unwrap()[0].to_string();
    let tools = bodies.lock().unwrap()[0]["tools"].as_array().unwrap().len();
    assert_eq!(tools, 1, "the model is offered exactly one tool");
    assert!(
        first.contains("You are the host agent."),
        "the host system prompt was lost"
    );
    fc.close().await?;

    // 2. Codemode: REPL runs JS that calls the toolkit's add tool as ops.add.
    let add = define_tool(
        "add",
        "Add two numbers",
        Some(
            json!({"type":"object","properties":{"a":{"type":"number"},"b":{"type":"number"}},"required":["a","b"]}),
        ),
        |a: Value, _| async move {
            Ok::<_, String>(
                (a["a"].as_f64().unwrap_or(0.0) + a["b"].as_f64().unwrap_or(0.0)).to_string(),
            )
        },
    );
    let tk = create_toolkit(ToolkitOptions {
        builtins: Some(BuiltinsConfig::off()),
        extra_tools: vec![add],
        ..Default::default()
    })
    .await?;
    let (url, _) = mock(vec![
        call("REPL", json!({"code": "print(await ops.add({a:2,b:3}))"})),
        text("2 plus 3 is 5"),
    ])
    .await?;
    let gated = Arc::new(Mutex::new(Vec::<String>::new()));
    let g = gated.clone();
    let gate: BeforeToolHook = Arc::new(move |ev| {
        g.lock()
            .unwrap()
            .push(format!("{}(parent={:?})", ev.name, ev.parent_id));
        Box::pin(async { Ok(None) })
    });
    let host_hooks = Hooks {
        before_tool: Some(gate),
        ..Default::default()
    };
    let h = CodemodeHarness::new(CodemodeOptions {
        inner_hooks: true,
        hooks: Some(host_hooks.clone()),
        acknowledge_trusted: true,
        ..Default::default()
    })?; // HarnessError::Runtime when neither node nor bun is installed
    let cc = create_client(ClientOptions {
        hooks: host_hooks,
        ..opts(url)
    })
    .with_harness(Arc::new(h));
    let r = cc.run("what is 2 + 3? use the REPL", &tk).await?;
    println!("codemode answer: {}", r.text);
    println!("gated: {:?}", gated.lock().unwrap());
    assert_eq!(r.text, "2 plus 3 is 5");
    assert!(
        r.tool_calls
            .iter()
            .any(|c| c.name == "REPL" && c.output.contains('5')),
        "REPL result did not reach the model: {:?}",
        r.tool_calls
    );
    let g = gated.lock().unwrap().clone();
    assert!(
        g.len() == 2
            && g[0] == "REPL(parent=\"\")"
            && g[1].starts_with("add(parent=\"")
            && !g[1].contains("parent=\"\""),
        "unexpected hook trace: {g:?}"
    );
    cc.close().await?; // kills the engine child
    println!("ok: freehand and codemode both passed");
    Ok(())
}

fn opts(base_url: String) -> ClientOptions {
    ClientOptions {
        base_url,
        style: Style::OpenAI,
        model: "mock-model".into(),
        api_key: "YOUR_KEY_HERE".into(), // a local host needs api_key or api_key_env
        ..Default::default()
    }
}

fn call(name: &str, args: Value) -> Value {
    json!({"id":"mock","model":"mock-model","choices":[{"index":0,"finish_reason":"tool_calls","message":{
        "role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function",
        "function":{"name":name,"arguments":args.to_string()}}]}}],
        "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}})
}

fn text(t: &str) -> Value {
    json!({"id":"mock","model":"mock-model","choices":[{"index":0,"finish_reason":"stop",
        "message":{"role":"assistant","content":t}}],
        "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}})
}

/// Serves the scripted responses in order, one per request, and records every request
/// body; returns the base URL and the recorded bodies.
async fn mock(script: Vec<Value>) -> std::io::Result<(String, Bodies)> {
    let l = TcpListener::bind("127.0.0.1:0").await?;
    let url = format!("http://{}", l.local_addr()?);
    let script = Arc::new(Mutex::new(script.into_iter()));
    let bodies: Bodies = Arc::new(Mutex::new(Vec::new()));
    let rec = bodies.clone();
    tokio::spawn(async move {
        loop {
            let Ok((mut s, _)) = l.accept().await else {
                return;
            };
            let script = script.clone();
            let rec = rec.clone();
            tokio::spawn(async move {
                let mut buf = Vec::new();
                let mut chunk = [0u8; 8192];
                let head_end = loop {
                    let Ok(n) = s.read(&mut chunk).await else {
                        return;
                    };
                    if n == 0 {
                        return;
                    }
                    buf.extend_from_slice(&chunk[..n]);
                    let text = String::from_utf8_lossy(&buf).to_string();
                    if let Some(i) = text.find("\r\n\r\n") {
                        let len = text[..i]
                            .lines()
                            .find_map(|l| {
                                let (k, v) = l.split_once(':')?;
                                k.eq_ignore_ascii_case("content-length")
                                    .then(|| v.trim().parse::<usize>().ok())?
                            })
                            .unwrap_or(0);
                        if buf.len() >= i + 4 + len {
                            break i + 4;
                        }
                    }
                };
                if let Ok(v) = serde_json::from_slice::<Value>(&buf[head_end..]) {
                    rec.lock().unwrap().push(v);
                }
                let body = script
                    .lock()
                    .unwrap()
                    .next()
                    .unwrap_or_else(|| text("(script exhausted)"))
                    .to_string();
                let resp = format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                    body.len(),
                    body
                );
                let _ = s.write_all(resp.as_bytes()).await;
            });
        }
    });
    Ok((url, bodies))
}
