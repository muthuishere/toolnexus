//! The two opt-in harness styles (SPEC section 8D), hermetic: a tiny in-process
//! OpenAI-compatible mock stands in for the model, so this needs no key and no network.
//!
//!     cargo run --example harness_styles
//!
//! 1. FreehandClient: the model gets bash + history and works freehand.
//! 2. CodeModeClient: the model gets REPL + Poll; the real toolkit is a JS API inside
//!    the REPL (needs node on PATH).
//!
//! Both run model-written commands/code on this machine, hence acknowledge_trusted.

use std::sync::{Arc, Mutex};

use serde_json::{Value, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;
use toolnexus::client::{ClientOptions, Style};
use toolnexus::harness::{CodeModeClient, CodeModeOptions, FreehandClient, FreehandOptions};
use toolnexus::{BuiltinsConfig, ToolkitOptions, create_toolkit, define_tool};

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    // 1. Freehand: bash {"command":"echo hi"}, then answer.
    let url = mock(vec![
        call("bash", json!({"command": "echo hi"})),
        text("the shell said hi"),
    ])
    .await?;
    let fh = FreehandClient::new(FreehandOptions {
        client: opts(url),
        acknowledge_trusted: true,
        ..Default::default()
    })
    .await?;
    println!("freehand tools: {:?}", fh.tool_names());
    let r = fh.run("say hi using the shell").await?;
    println!("freehand answer: {}", r.text);
    assert_eq!(r.text, "the shell said hi");
    assert!(
        r.tool_calls
            .iter()
            .any(|c| c.name == "bash" && c.output.contains("hi")),
        "bash result did not contain hi: {:?}",
        r.tool_calls
    );

    // 2. Code mode: REPL runs JS that calls the real toolkit's add tool.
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
    let url = mock(vec![
        call("REPL", json!({"code": "log(await tools.add({a:2,b:3}))"})),
        text("2 plus 3 is 5"),
    ])
    .await?;
    let mut o = CodeModeOptions::new(Arc::new(tk));
    o.client = opts(url);
    o.acknowledge_trusted = true;
    let cm = CodeModeClient::new(o).await?;
    println!("codemode tools: {:?}", cm.tool_names());
    let r = cm.run("what is 2 + 3? use the REPL").await?;
    println!("codemode answer: {}", r.text);
    assert_eq!(r.text, "2 plus 3 is 5");
    assert!(
        r.tool_calls
            .iter()
            .any(|c| c.name == "REPL" && c.output.contains('5')),
        "REPL result did not reach the model: {:?}",
        r.tool_calls
    );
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

/// Serves the scripted responses in order, one per request; returns the base URL.
async fn mock(script: Vec<Value>) -> std::io::Result<String> {
    let l = TcpListener::bind("127.0.0.1:0").await?;
    let url = format!("http://{}", l.local_addr()?);
    let script = Arc::new(Mutex::new(script.into_iter()));
    tokio::spawn(async move {
        loop {
            let Ok((mut s, _)) = l.accept().await else {
                return;
            };
            let script = script.clone();
            tokio::spawn(async move {
                let mut buf = Vec::new();
                let mut chunk = [0u8; 8192];
                loop {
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
                            break;
                        }
                    }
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
                let _ = s.shutdown().await;
            });
        }
    });
    Ok(url)
}
