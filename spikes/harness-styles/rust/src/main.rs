// Spike: three opt-in harness styles on the PUBLIC toolnexus Rust API only.
//   cargo run -- freehand | codemode | verify
use std::sync::{Arc, Mutex, OnceLock};

use serde_json::{Value, json};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::TcpListener;
use tokio::process::Command;
use toolnexus::client::{
    BeforeLlmEvent, Client, ClientOptions, Hooks, LlmOverride, RoundInjection, RunResult, Style,
    create_client,
};
use toolnexus::{BuiltinsConfig, Tool, Toolkit, ToolkitOptions, create_toolkit, define_tool};
use toolnexus::tool::ToolContext;

type Step = Box<dyn Fn(&Value) -> Value + Send + Sync>;

fn call(id: &str, name: &str, args: Value) -> Value {
    json!({"role":"assistant","content":null,"tool_calls":[{"id":id,"type":"function",
        "function":{"name":name,"arguments":args.to_string()}}]})
}
fn say(t: &str) -> Value {
    json!({"role":"assistant","content":t})
}
fn step(f: impl Fn(&Value) -> Value + Send + Sync + 'static) -> Step {
    Box::new(f)
}

/// Scripted OpenAI-shaped chat-completions server on loopback. Returns its base URL.
async fn mock(steps: Vec<Step>, sizes: Option<Arc<Mutex<Vec<usize>>>>) -> String {
    let l = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}", l.local_addr().unwrap());
    let steps = Arc::new(steps);
    let idx = Arc::new(Mutex::new(0usize));
    tokio::spawn(async move {
        loop {
            let Ok((mut s, _)) = l.accept().await else { return };
            let (steps, idx, sizes) = (steps.clone(), idx.clone(), sizes.clone());
            tokio::spawn(async move {
                let mut buf = Vec::new();
                let mut tmp = [0u8; 8192];
                let (hend, clen) = loop {
                    let n = s.read(&mut tmp).await.unwrap_or(0);
                    if n == 0 {
                        return;
                    }
                    buf.extend_from_slice(&tmp[..n]);
                    if let Some(p) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                        let head = String::from_utf8_lossy(&buf[..p]).to_ascii_lowercase();
                        let cl = head
                            .lines()
                            .find_map(|l| l.strip_prefix("content-length:").map(|v| v.trim().parse::<usize>().unwrap_or(0)))
                            .unwrap_or(0);
                        break (p + 4, cl);
                    }
                };
                while buf.len() < hend + clen {
                    let n = s.read(&mut tmp).await.unwrap_or(0);
                    if n == 0 {
                        break;
                    }
                    buf.extend_from_slice(&tmp[..n]);
                }
                let body = &buf[hend..];
                let req: Value = serde_json::from_slice(body).unwrap_or(Value::Null);
                let n = {
                    let mut i = idx.lock().unwrap();
                    let n = *i;
                    *i += 1;
                    n
                };
                if let Some(sz) = &sizes {
                    sz.lock().unwrap().push(body.len());
                }
                let msg = steps[n.min(steps.len() - 1)](&req);
                let fin = if msg.get("tool_calls").is_some() { "tool_calls" } else { "stop" };
                let bl = body.len() as i64;
                let out = json!({"choices":[{"message":msg,"finish_reason":fin}],
                    "usage":{"prompt_tokens":bl/4,"completion_tokens":10,"total_tokens":bl/4+10,
                    "prompt_tokens_details":{"cached_tokens":bl/8}}})
                .to_string();
                let resp = format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                    out.len(),
                    out
                );
                let _ = s.write_all(resp.as_bytes()).await;
                let _ = s.shutdown().await;
            });
        }
    });
    url
}

fn client(url: &str, mut o: ClientOptions) -> Client {
    o.base_url = url.to_string();
    o.style = Style::OpenAI;
    o.model = "mock".into();
    o.api_key = "YOUR_KEY_HERE".into();
    create_client(o)
}

async fn new_tk(tools: Vec<Tool>) -> Toolkit {
    create_toolkit(ToolkitOptions {
        builtins: Some(BuiltinsConfig::off()),
        extra_tools: tools,
        ..Default::default()
    })
    .await
    .unwrap()
}

fn tool<F>(name: &str, desc: &str, props: Value, f: F) -> Tool
where
    F: Fn(Value) -> std::pin::Pin<Box<dyn std::future::Future<Output = Result<String, String>> + Send>>
        + Send
        + Sync
        + 'static,
{
    define_tool(
        name,
        desc,
        Some(json!({"type":"object","properties":props})),
        move |a: Value, _ctx: ToolContext| f(a),
    )
}

#[tokio::main]
async fn main() {
    match std::env::args().nth(1).as_deref() {
        Some("freehand") => freehand().await,
        Some("codemode") => codemode().await,
        Some("verify") => verify().await,
        _ => eprintln!("usage: freehand | codemode | verify"),
    }
}

// spike 1: FreeHand style = one bash tool + model-triggered history prune.
async fn freehand() {
    let big = "noisy-build-log-line\n".repeat(400);
    let run = |prune: bool| {
        let big = big.clone();
        async move {
            let mut s: Vec<Step> = vec![
                step(|_| call("c1", "bash", json!({"command":"make build"}))),
                step(|_| call("c2", "bash", json!({"command":"make test"}))),
            ];
            if prune {
                s.push(step(|_| call("c3", "history", json!({"prune":true}))));
            }
            s.push(step(|_| call("c4", "bash", json!({"command":"echo ok"}))));
            s.push(step(|_| say("done")));
            let sizes = Arc::new(Mutex::new(Vec::new()));
            let url = mock(s, Some(sizes.clone())).await;
            let pruned = Arc::new(Mutex::new(false));
            let bash = tool("bash", "Run a shell command.", json!({"command":{"type":"string"}}), move |_| {
                let b = big.clone();
                Box::pin(async move { Ok(b) })
            });
            let p2 = pruned.clone();
            let hist = tool("history", "Prune stale tool output from your own context.", json!({"prune":{"type":"boolean"}}), move |_| {
                let p = p2.clone();
                Box::pin(async move {
                    *p.lock().unwrap() = true;
                    Ok("pruned".to_string())
                })
            });
            let mut tools = vec![bash];
            if prune {
                tools.push(hist);
            }
            let p3 = pruned.clone();
            let c = client(
                &url,
                ClientOptions {
                    system_prompt: "You have a shell. Context is yours to manage.".into(),
                    max_turns: 10,
                    hooks: Hooks {
                        before_llm: Some(Arc::new(move |ev: BeforeLlmEvent| {
                            let p = p3.clone();
                            Box::pin(async move {
                                if !*p.lock().unwrap() {
                                    return Ok(None);
                                }
                                let n = ev.messages.len();
                                let out: Vec<Value> = ev
                                    .messages
                                    .iter()
                                    .enumerate()
                                    .map(|(i, m)| {
                                        if m["role"] == "tool" && i + 2 < n {
                                            let mut cp = m.clone();
                                            cp["content"] = json!("[pruned by model]");
                                            cp
                                        } else {
                                            m.clone()
                                        }
                                    })
                                    .collect();
                                Ok(Some(LlmOverride { messages: Some(out), ..Default::default() }))
                            })
                        })),
                        ..Default::default()
                    },
                    ..Default::default()
                },
            );
            let tk = new_tk(tools).await;
            let res = c.run("build and test", &tk).await.unwrap();
            let v = sizes.lock().unwrap().clone();
            (v, res)
        }
    };
    let (a, ra) = run(false).await;
    let (b, rb) = run(true).await;
    println!("default  request bytes per turn: {:?} status {}", a, ra.status);
    println!("freehand request bytes per turn: {:?} status {}", b, rb.status);
}

// spike 2: code mode = REPL (node subprocess, tools as globals) + Poll.
const PRELUDE: &str = r#"const rl=require('readline').createInterface({input:process.stdin});let id=0;const pend={};
rl.on('line',l=>{const m=JSON.parse(l);pend[m.id](m.result);delete pend[m.id]});
const tools=new Proxy({},{get:(_,n)=>a=>new Promise(r=>{const i=++id;pend[i]=r;console.log('@@'+JSON.stringify({id:i,name:n,args:a}))})});
const log=(...a)=>console.log(a.join(' '));"#;

async fn run_script(tk: Arc<OnceLock<Arc<Toolkit>>>, code: String) -> String {
    let mut child = Command::new("node")
        .arg("-e")
        .arg(format!("{PRELUDE}(async()=>{{{code}\n}})().then(()=>process.exit(0))"))
        .stdin(std::process::Stdio::piped())
        .stdout(std::process::Stdio::piped())
        .spawn()
        .expect("node");
    let mut stdin = child.stdin.take().unwrap();
    let mut lines = BufReader::new(child.stdout.take().unwrap()).lines();
    let mut out = String::new();
    while let Ok(Some(l)) = lines.next_line().await {
        if let Some(rest) = l.strip_prefix("@@") {
            let rpc: Value = serde_json::from_str(rest).unwrap();
            let r = tk
                .get()
                .unwrap()
                .execute(rpc["name"].as_str().unwrap(), rpc["args"].clone(), ToolContext::default())
                .await;
            let txt = if r.is_error { format!("error: {}", r.output) } else { r.output };
            let _ = stdin.write_all(format!("{}\n", json!({"id":rpc["id"],"result":txt})).as_bytes()).await;
            continue;
        }
        out.push_str(&l);
        out.push('\n');
    }
    let _ = child.wait().await;
    out
}

async fn codemode() {
    let tkcell: Arc<OnceLock<Arc<Toolkit>>> = Arc::new(OnceLock::new());
    let events: Arc<Mutex<Vec<(usize, String)>>> = Arc::new(Mutex::new(Vec::new()));
    let handles: Arc<Mutex<Vec<tokio::task::JoinHandle<()>>>> = Arc::new(Mutex::new(Vec::new()));
    let next = Arc::new(Mutex::new(0usize));

    let (tkc, ev, hs, nx) = (tkcell.clone(), events.clone(), handles.clone(), next.clone());
    let repl = tool(
        "REPL",
        "Run JavaScript. Every toolkit tool is tools.<name>(args). detach:true runs in background; read with Poll.",
        json!({"code":{"type":"string"},"detach":{"type":"boolean"}}),
        move |a| {
            let (tkc, ev, hs, nx) = (tkc.clone(), ev.clone(), hs.clone(), nx.clone());
            Box::pin(async move {
                let sid = {
                    let mut n = nx.lock().unwrap();
                    *n += 1;
                    *n
                };
                let code = a["code"].as_str().unwrap_or("").to_string();
                if a["detach"].as_bool().unwrap_or(false) {
                    let h = tokio::spawn(async move {
                        let o = run_script(tkc, code).await;
                        ev.lock().unwrap().push((sid, o));
                    });
                    hs.lock().unwrap().push(h);
                    return Ok(format!("script {sid} detached"));
                }
                Ok(run_script(tkc, code).await)
            })
        },
    );
    let (ev2, hs2) = (events.clone(), handles.clone());
    let poll = tool("Poll", "Wait for detached scripts; returns their output.", json!({}), move |_| {
        let (ev, hs) = (ev2.clone(), hs2.clone());
        Box::pin(async move {
            let hv: Vec<_> = hs.lock().unwrap().drain(..).collect();
            for h in hv {
                let _ = h.await;
            }
            let es: Vec<_> = ev.lock().unwrap().drain(..).collect();
            Ok(es.iter().map(|(i, o)| format!("script {i}: {}", o.trim())).collect::<Vec<_>>().join("\n"))
        })
    });
    let add = tool(
        "add",
        "add two numbers",
        json!({"a":{"type":"number"},"b":{"type":"number"}}),
        |a| Box::pin(async move { Ok((a["a"].as_f64().unwrap() + a["b"].as_f64().unwrap()).to_string()) }),
    );
    let tk = Arc::new(new_tk(vec![repl, poll, add]).await);
    tkcell.set(tk.clone()).ok();

    let js = "const xs=await Promise.all([tools.add({a:1,b:2}),tools.add({a:10,b:20})]);log('sum',xs.join(','))";
    let url = mock(
        vec![
            step(move |_| call("c1", "REPL", json!({"code": js}))),
            step(move |_| call("c2", "REPL", json!({"code": js, "detach": true}))),
            step(|_| call("c3", "Poll", json!({}))),
            step(|_| say("done")),
        ],
        None,
    )
    .await;
    let seen_tools: Arc<Mutex<Vec<String>>> = Arc::new(Mutex::new(Vec::new()));
    let st = seen_tools.clone();
    let c = client(
        &url,
        ClientOptions {
            max_turns: 8,
            hooks: Hooks {
                before_llm: Some(Arc::new(move |ev: BeforeLlmEvent| {
                    let st = st.clone();
                    Box::pin(async move {
                        let keep: Vec<Value> =
                            ev.tools.iter().filter(|t| !t.to_string().contains("\"name\":\"add\"")).cloned().collect();
                        *st.lock().unwrap() =
                            keep.iter().map(|t| t["function"]["name"].as_str().unwrap_or("?").to_string()).collect();
                        Ok(Some(LlmOverride { messages: Some(ev.messages), tools: Some(keep), ..Default::default() }))
                    })
                })),
                ..Default::default()
            },
            ..Default::default()
        },
    );
    let res: RunResult = c.run("add things", &tk).await.unwrap();
    for m in &res.messages {
        if m["role"] == "tool" {
            println!("tool result: {}", m["content"].as_str().unwrap_or("").trim());
        }
    }
    println!("tools visible to model: {:?}", seen_tools.lock().unwrap());
    println!("status {} turns {}", res.status, res.turns);
}

// spike 3: verify-retry via after_round; resume via ask(id).
async fn verify() {
    let url = mock(
        vec![
            step(|_| say("first attempt")),
            step(|_| say("second attempt")),
            step(|_| say("third attempt")),
        ],
        None,
    )
    .await;
    let state = Arc::new(Mutex::new((2usize, 0usize))); // (fails, retries)
    let s2 = state.clone();
    let c = client(
        &url,
        ClientOptions {
            max_turns: 10,
            hooks: Hooks {
                after_round: Some(Arc::new(move |ev| {
                    let s = s2.clone();
                    Box::pin(async move {
                        let mut g = s.lock().unwrap();
                        if !ev.r#final || g.0 == 0 || g.1 >= 3 {
                            return Ok(None);
                        }
                        g.0 -= 1;
                        g.1 += 1;
                        Ok(Some(RoundInjection {
                            inject: vec![format!("verify failed (#{}): tests red, fix and finish", g.1)],
                        }))
                    })
                })),
                ..Default::default()
            },
            ..Default::default()
        },
    );
    let tk0 = new_tk(vec![]).await;
    let r = c.run("do it", &tk0).await;
    match r {
        Ok(r) => println!(
            "verify-retry: status {} turns {} retries {} err None text {}",
            r.status, r.turns, state.lock().unwrap().1, r.text
        ),
        Err(e) => println!("verify-retry: err {e}"),
    }

    let mut lp: Vec<Step> = (0..6).map(|i| step(move |_| call(&format!("t{i}"), "noop", json!({})))).collect();
    lp.push(step(|_| say("finished")));
    let url2 = mock(lp, None).await;
    let noop = tool("noop", "noop", json!({}), |_| Box::pin(async { Ok("ok".to_string()) }));
    let c2 = client(&url2, ClientOptions { max_turns: 3, ..Default::default() });
    let tk = new_tk(vec![noop]).await;
    let r1 = c2.ask("long job", &tk, "job-1").await.unwrap();
    println!("resume run1: status {} limit {} turns {}", r1.status, r1.limit, r1.turns);
    let stored = c2.conversation_store().get("job-1").unwrap().unwrap_or_default();
    let ids: std::collections::HashSet<String> = stored
        .iter()
        .filter(|m| m["role"] == "tool")
        .map(|m| m["tool_call_id"].as_str().unwrap_or("").to_string())
        .collect();
    let dangling = stored
        .iter()
        .filter_map(|m| m["tool_calls"].as_array())
        .flatten()
        .filter(|t| !ids.contains(t["id"].as_str().unwrap_or("")))
        .count();
    println!("stored msgs {} dangling tool calls {}", stored.len(), dangling);
    for i in 2..=3 {
        match c2.ask("continue", &tk, "job-1").await {
            Ok(r) => println!("resume run {i} : status {} turns {} err None text {}", r.status, r.turns, r.text),
            Err(e) => println!("resume run {i} : err {e}"),
        }
    }
}
