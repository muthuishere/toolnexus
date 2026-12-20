//! Runs EVERY case of the shared fixtures in `conformance/freehand/*.json` against this
//! port, byte for byte (README of that folder). The tn_tool fixture is run by the bridge
//! module's own tests.

use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use base64::Engine;
use regex::Regex;
use serde_json::{Map, Value, json};

use super::bash::{BashParts, bash_result, bash_tool, cap_output, limit};
use super::contextblock::{
    CtxInfo, EnvFacts, context_block, environment_line, skill_lines, tools_line,
};
use super::state::{Clock, RunState};
use super::*;
use crate::BuiltinsConfig;
use crate::client::{AfterLlmEvent, BeforeLlmEvent, RejectedEvent, Usage};
use crate::harness::history::stub_text;
use crate::harness::in_run;
use crate::skills::SkillInfo;
use crate::toolkit::{ToolkitOptions, create_toolkit};

fn load(name: &str) -> Value {
    let p = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("..")
        .join("conformance")
        .join("freehand")
        .join(format!("{name}.json"));
    let b = std::fs::read(&p).unwrap_or_else(|e| panic!("{}: {e}", p.display()));
    serde_json::from_slice(&b).unwrap()
}

/// Integral floats become integers; the text of a JSON parser's own error becomes `<DETAIL>`.
fn norm(v: &Value) -> Value {
    static DETAIL: std::sync::OnceLock<Regex> = std::sync::OnceLock::new();
    let re = DETAIL.get_or_init(|| {
        Regex::new(r"(not valid JSON: |an item is not a valid object: |tn-tool: invalid JSON arguments: )[^)\n]*").unwrap()
    });
    match v {
        Value::Number(n) => match n.as_f64() {
            Some(f) if f.fract() == 0.0 && f.abs() < 9e15 => json!(f as i64),
            _ => v.clone(),
        },
        Value::String(s) => Value::String(re.replace_all(s, "$1<DETAIL>").into_owned()),
        Value::Array(a) => Value::Array(a.iter().map(norm).collect()),
        Value::Object(o) => Value::Object(o.iter().map(|(k, v)| (k.clone(), norm(v))).collect()),
        other => other.clone(),
    }
}

fn s<'a>(v: &'a Value, k: &str) -> &'a str {
    v.get(k).and_then(Value::as_str).unwrap_or("")
}
fn b(v: &Value, k: &str) -> bool {
    v.get(k).and_then(Value::as_bool).unwrap_or(false)
}
fn n(v: &Value, k: &str) -> i64 {
    v.get(k).and_then(Value::as_f64).unwrap_or(0.0) as i64
}
fn list<'a>(v: &'a Value, k: &str) -> &'a [Value] {
    v.get(k)
        .and_then(Value::as_array)
        .map(|a| a.as_slice())
        .unwrap_or(&[])
}
fn strs(v: &Value, k: &str) -> Vec<String> {
    list(v, k)
        .iter()
        .map(|x| x.as_str().unwrap_or("").to_string())
        .collect()
}

/// Runs every case with `f` and fails with the list of the cases that differ.
fn run_file(name: &str, f: impl Fn(&Value) -> Result<Value, String>) {
    let fx = load(name);
    let cases = fx["cases"].as_array().unwrap();
    let mut failed = Vec::new();
    for c in cases {
        let got = f(c);
        let want = norm(&c["expected"]);
        match got {
            Ok(g) if norm(&g) == want => {}
            Ok(g) => failed.push(format!(
                "{} [{}]\n  want {}\n  got  {}",
                s(c, "name"),
                s(c, "op"),
                want,
                norm(&g)
            )),
            Err(e) => failed.push(format!("{} [{}]: error: {e}", s(c, "name"), s(c, "op"))),
        }
    }
    let total = cases.len();
    println!(
        "conformance {name}: {}/{} passed",
        total - failed.len(),
        total
    );
    assert!(
        failed.is_empty(),
        "{name}: {} of {total} failed:\n{}",
        failed.len(),
        failed.join("\n")
    );
}

fn opts_from(o: &Value) -> FreehandHarnessOptions {
    FreehandHarnessOptions {
        keep_tools: b(o, "keepTools"),
        hide_other_builtins: b(o, "hideOtherBuiltins"),
        keep_history_tool: b(o, "keepHistoryTool"),
        prompt: s(o, "prompt").to_string(),
        prompt_mode: match s(o, "promptMode") {
            "prepend" => PromptMode::Prepend,
            "replace" => PromptMode::Replace,
            _ => PromptMode::Append,
        },
        ..Default::default()
    }
}

fn shared_of(o: FreehandHarnessOptions) -> Shared {
    Shared {
        o,
        shell: vec!["bash".into(), "-lc".into()],
    }
}

// ---------------------------------------------------------------- prompts

#[tokio::test]
async fn conformance_prompts() {
    // tool definitions are read off a toolkit (the wire adapters)
    let tk = create_toolkit(ToolkitOptions {
        builtins: Some(BuiltinsConfig::off()),
        ..Default::default()
    })
    .await
    .unwrap();
    let sh = Arc::new(shared_of(FreehandHarnessOptions::default()));
    let defs = |name: &str| -> Tool {
        match name {
            "bash" => bash_tool(BashParts {
                shared: sh.clone(),
                state: None,
                bridge: None,
                hooks: None,
            }),
            "history" => History::new(4, None).tool(),
            _ => legacy_bash_tool(None, vec!["bash".into(), "-lc".into()]),
        }
    };
    run_file("prompts", |c| {
        let i = &c["input"];
        Ok(match s(c, "op") {
            "const" => Value::String(
                match s(i, "name") {
                    "SystemPrompt" => SYSTEM_PROMPT,
                    "SystemPromptWithHistory" => SYSTEM_PROMPT_WITH_HISTORY,
                    "HistorySentence" => HISTORY_SENTENCE,
                    "KeepToolsPrompt" => PROMPT,
                    "KeepToolsAdapterPrompt" => ADAPTER_PROMPT,
                    "BashDescription" => BASH_DESCRIPTION,
                    "BashLegacyDescription" => {
                        "Run a shell command; returns combined stdout/stderr."
                    }
                    "SkillsHeader" => SKILLS_HEADER,
                    "AttachmentsHeader" => ATTACHMENTS_HEADER,
                    "TranscriptPlaceholder" => TRANSCRIPT_PLACEHOLDER,
                    "HooksNotice" => HOOKS_NOTICE,
                    other => return Err(format!("unknown const {other}")),
                }
                .to_string(),
            ),
            "tools_line" => Value::String(tools_line(n(i, "n") as usize, &strs(i, "servers"))),
            "core_text" => Value::String(shared_of(opts_from(i)).core_text()),
            "compose" => {
                let o = opts_from(&i["options"]);
                let keep = o.keep_tools;
                let h = FreehandHarness::make(o, vec!["bash".into(), "-lc".into()]);
                let mut p = h.prompt(s(i, "base"));
                let path = s(i, "transcriptPath");
                if !keep && !path.is_empty() {
                    p = p.replace(TRANSCRIPT_PLACEHOLDER, path);
                }
                Value::String(p)
            }
            "swap_core" => {
                let mode = match s(i, "mode") {
                    "prepend" => PromptMode::Prepend,
                    "replace" => PromptMode::Replace,
                    _ => PromptMode::Append,
                };
                Value::String(swap_core(s(i, "system"), s(i, "core"), s(i, "repl"), mode))
            }
            "tool_definition" => {
                let t = defs(s(i, "name"));
                let one = Toolkit::map_tools(&tk, |_| None);
                one.register([t.clone()]);
                json!({
                    "name": t.name, "description": t.description, "inputSchema": t.input_schema,
                    "openai": one.to_openai()[0], "anthropic": one.to_anthropic()[0],
                })
            }
            "history_tool" => {
                let t = History::new(4, None).tool();
                let r = futures_util::FutureExt::now_or_never((t.execute)(
                    i["args"].clone(),
                    ToolContext::default(),
                ))
                .ok_or("history tool did not finish")?;
                json!({"output": r.output, "isError": r.is_error,
                    "metadata": r.metadata.map_or(Value::Null, Value::Object)})
            }
            "history_stub" => Value::String(stub_text(s(i, "id"))),
            other => return Err(format!("unknown op {other}")),
        })
    });
}

// ---------------------------------------------------------------- context block

#[test]
fn conformance_context_block() {
    run_file("context_block", |c| {
        let i = &c["input"];
        let skills: Vec<SkillInfo> = list(i, "skills")
            .iter()
            .map(|k| SkillInfo {
                name: s(k, "name").into(),
                description: s(k, "description").into(),
                location: s(k, "location").into(),
                content: String::new(),
                origin: s(k, "origin").into(),
                resources: vec![],
                base: String::new(),
            })
            .collect();
        let info = CtxInfo {
            skills: skill_lines(&skills),
            bridged: n(i, "bridgedTools") as usize,
            servers: strs(i, "servers"),
        };
        let attached: Vec<Part> = list(i, "attachments")
            .iter()
            .map(|a| Part {
                kind: "image".into(),
                blob: s(a, "blob").into(),
                mime_type: s(a, "mimeType").into(),
                name: s(a, "name").into(),
                bytes: n(a, "bytes"),
                ..Default::default()
            })
            .collect();
        let facts = EnvFacts {
            os: s(i, "os").into(),
            date: s(i, "date").into(),
            git_root: s(i, "gitRoot").into(),
        };
        let env = environment_line(std::path::Path::new(s(i, "cwd")), s(i, "shell"), &facts);
        Ok(Value::String(context_block(
            &env,
            &info,
            std::path::Path::new(s(i, "stateDir")),
            &attached,
        )))
    });
}

// ---------------------------------------------------------------- bash result

fn text_of(i: &Value) -> String {
    if let Some(r) = i.get("outputRepeat") {
        let mut t = s(r, "text").repeat(n(r, "count") as usize);
        t.push_str(s(r, "suffix"));
        return t;
    }
    s(i, "output").to_string()
}

#[test]
fn conformance_bash_result() {
    let mask = Regex::new(r"(\[exit -?\d+, )\d+\.\ds\]").unwrap();
    run_file("bash_result", |c| {
        let i = &c["input"];
        Ok(match s(c, "op") {
            "result" => Value::String(bash_result(
                &text_of(i),
                limit(n(i, "toolOutputMaxChars")),
                s(i, "outputFile"),
                b(i, "timedOut"),
                n(i, "timeoutSeconds"),
                n(i, "exitCode") as i32,
                Duration::from_millis(n(i, "elapsedMs") as u64),
            )),
            "output_file" => {
                let dir = std::env::temp_dir()
                    .join(format!("fh-conf-out-{}", uuid::Uuid::new_v4().simple()));
                std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
                let st = RunState::new(
                    Arc::new(shared_of(FreehandHarnessOptions::default())),
                    dir.clone(),
                    Style::OpenAI,
                );
                let mut out = Vec::new();
                for t in list(i, "turns") {
                    st.set_calls(t.as_f64().unwrap_or(0.0) as usize);
                    let p = st.save_output(b"x").ok_or("save_output failed")?;
                    out.push(Value::String(
                        p.strip_prefix(&dir)
                            .map_err(|e| e.to_string())?
                            .to_string_lossy()
                            .into_owned(),
                    ));
                }
                let _ = std::fs::remove_dir_all(&dir);
                Value::Array(out)
            }
            "run" => {
                let sh = Arc::new(Shared {
                    o: FreehandHarnessOptions {
                        default_timeout_s: n(i, "defaultTimeoutS"),
                        tool_output_max_chars: n(i, "toolOutputMaxChars"),
                        ..Default::default()
                    },
                    shell: vec!["sh".into(), "-c".into()],
                });
                let t = bash_tool(BashParts {
                    shared: sh,
                    state: None,
                    bridge: None,
                    hooks: None,
                });
                let rt = tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()
                    .unwrap();
                let r = rt.block_on((t.execute)(i["args"].clone(), ToolContext::default()));
                json!({"isError": r.is_error, "output": mask.replace_all(&r.output, "$1<S>s]").into_owned()})
            }
            other => return Err(format!("unknown op {other}")),
        })
    });
    let _ = cap_output;
}

// ---------------------------------------------------------------- transcript sessions

fn conf_info(ctx: &Value) -> (CtxInfo, EnvFacts) {
    let skills: Vec<SkillInfo> = list(ctx, "skills")
        .iter()
        .map(|k| SkillInfo {
            name: s(k, "name").into(),
            description: s(k, "description").into(),
            location: s(k, "location").into(),
            content: String::new(),
            origin: s(k, "origin").into(),
            resources: vec![],
            base: String::new(),
        })
        .collect();
    (
        CtxInfo {
            skills: skill_lines(&skills),
            bridged: n(ctx, "bridgedTools") as usize,
            servers: strs(ctx, "servers"),
        },
        EnvFacts {
            os: s(ctx, "os").into(),
            date: s(ctx, "date").into(),
            git_root: s(ctx, "gitRoot").into(),
        },
    )
}

/// The parsed `items` of transcript.json, the blobs, the model messages as JSON.
async fn session(input: &Value) -> Result<Value, String> {
    let base = std::env::temp_dir().join(format!("fh-conf-{}", uuid::Uuid::new_v4().simple()));
    let (cwd, state) = (base.join("cwd"), base.join("state"));
    std::fs::create_dir_all(&cwd).map_err(|e| e.to_string())?;
    std::fs::create_dir_all(&state).map_err(|e| e.to_string())?;
    let (cwd_s, state_s) = (
        cwd.to_string_lossy().into_owned(),
        state.to_string_lossy().into_owned(),
    );
    let subst = |v: &Value| -> Value {
        let t = v
            .to_string()
            .replace("{CWD}", &cwd_s)
            .replace("{STATE}", &state_s);
        serde_json::from_str(&t).unwrap()
    };
    let unsubst = |v: &Value| -> Value {
        let t = v
            .to_string()
            .replace(&cwd_s, "{CWD}")
            .replace(&state_s, "{STATE}");
        serde_json::from_str(&t).unwrap()
    };
    let input = subst(input);
    if let Some(files) = input.get("files").and_then(Value::as_object) {
        for (name, v) in files {
            let data = base64::engine::general_purpose::STANDARD
                .decode(s(v, "base64"))
                .map_err(|e| e.to_string())?;
            std::fs::write(cwd.join(name), data).map_err(|e| e.to_string())?;
        }
    }
    let style = if s(&input, "style") == "anthropic" {
        Style::Anthropic
    } else {
        Style::OpenAI
    };
    let ov = input.get("options").cloned().unwrap_or(Value::Null);
    let cur_cost: Arc<Mutex<Option<f64>>> = Arc::new(Mutex::new(None));
    let edits: Arc<Mutex<Vec<Value>>> = Arc::new(Mutex::new(Vec::new()));
    let e2 = edits.clone();
    let cc = cur_cost.clone();
    let o = FreehandHarnessOptions {
        state_dir: Some(state.clone()),
        dir: Some(cwd.clone()),
        no_meter: b(&ov, "noMeter"),
        context_window: n(&ov, "contextWindow"),
        image_max_bytes: n(&ov, "imageMaxBytes") as u64,
        keep_history_tool: b(&ov, "keepHistoryTool"),
        on_transcript_edit: Some(Arc::new(move |e: &TranscriptEdit| {
            e2.lock().unwrap().push(
                json!({"turn": e.turn, "when": e.when, "itemsBefore": e.items_before,
                "itemsAfter": e.items_after, "result": e.result, "reason": e.reason}),
            );
        })),
        cost: if b(&ov, "cost") {
            Some(Arc::new(move |_: &MeterUsage| *cc.lock().unwrap()))
        } else {
            None
        },
        ..Default::default()
    };
    let shell = match s(&input["context"], "shell") {
        "" => "bash",
        x => x,
    };
    let h = FreehandHarness::make(o, vec![shell.to_string(), "-lc".into()]);
    let hooks = h.hooks().ok_or("no hooks")?;
    let ovr = h.client_overrides().ok_or("no overrides")?;
    let tk = create_toolkit(ToolkitOptions {
        builtins: Some(BuiltinsConfig::off()),
        ..Default::default()
    })
    .await
    .map_err(|e| e.to_string())?;
    let (info, facts) = conf_info(&input["context"]);
    let mut seq = 0;
    let mut attach = |h: &FreehandHarness| -> Result<(RunInfo, Arc<RunState>), String> {
        seq += 1;
        let run = RunInfo {
            id: format!("conf-run-{seq}"),
            conversation_id: String::new(),
            style,
            host_hooks: None,
            cancel: CancellationToken::new(),
        };
        let st = h
            .core
            .attach_run(&run, &tk, None, false)
            .ok_or("no run state")?;
        {
            let mut g = st.lock();
            g.info = info.clone();
            g.facts = Some(facts.clone());
        }
        Ok((run, st))
    };
    let (mut run, mut st) = attach(&h)?;
    let mut results = Vec::new();
    let mut lines = Vec::new();
    for step in list(&input, "steps") {
        edits.lock().unwrap().clear();
        st.lock().clock = Clock::Fixed(Duration::from_millis(n(step, "elapsedMs") as u64));
        let mut res = Map::new();
        match s(step, "do") {
            "sync" => {
                let msgs = list(step, "messages").to_vec();
                if s(step, "when") == "after-round" {
                    let f = hooks.after_round.clone().ok_or("no after_round")?;
                    in_run(
                        run.clone(),
                        f(crate::client::AfterRoundEvent {
                            turn: n(step, "turn") as usize,
                            r#final: false,
                            text: String::new(),
                            messages: msgs,
                        }),
                    )
                    .await?;
                } else {
                    let f = hooks.before_llm.clone().ok_or("no before_llm")?;
                    let o = in_run(
                        run.clone(),
                        f(BeforeLlmEvent {
                            messages: msgs,
                            tools: vec![],
                            model: "m".into(),
                            turn: n(step, "turn") as usize,
                        }),
                    )
                    .await?;
                    if let Some(send) = o.and_then(|o| o.send) {
                        res.insert("send".into(), Value::Array(send));
                    }
                }
            }
            "usage" => {
                let u = &step["usage"];
                *cur_cost.lock().unwrap() = step.get("cost").and_then(Value::as_f64);
                let f = hooks.after_llm.clone().ok_or("no after_llm")?;
                in_run(
                    run.clone(),
                    f(AfterLlmEvent {
                        response: Value::Null,
                        model: "m".into(),
                        turn: 0,
                        usage: Usage {
                            prompt_tokens: n(u, "prompt"),
                            completion_tokens: n(u, "completion"),
                            cache_read_tokens: n(u, "cacheRead"),
                            cache_write_tokens: n(u, "cacheWrite"),
                            ..Default::default()
                        },
                    }),
                )
                .await?;
                let line = st
                    .lock()
                    .pending
                    .as_ref()
                    .map(|p| p.line.clone())
                    .unwrap_or_default();
                res.insert("line".into(), Value::String(line.clone()));
                lines.push(Value::String(line));
            }
            "edit" => {
                let raw = match step.get("file") {
                    Some(Value::String(t)) => t.clone().into_bytes(),
                    Some(v) => serde_json::to_vec_pretty(v).unwrap(),
                    None => vec![],
                };
                std::fs::write(state.join("transcript.json"), raw).map_err(|e| e.to_string())?;
            }
            "rejected" => {
                let f = ovr.on_rejected.clone().ok_or("no on_rejected")?;
                let o = in_run(
                    run.clone(),
                    f(RejectedEvent {
                        turn: 0,
                        status: n(step, "status") as u16,
                        body: s(step, "body").into(),
                        messages: vec![],
                    }),
                )
                .await?;
                res.insert("retried".into(), Value::Bool(o.is_some()));
                if let Some(send) = o.and_then(|o| o.send) {
                    res.insert("send".into(), Value::Array(send));
                }
            }
            "newrun" => {
                h.end_run(&run);
                (run, st) = attach(&h)?;
            }
            other => return Err(format!("unknown step {other}")),
        }
        if let Ok(bytes) = std::fs::read(state.join("transcript.json")) {
            match serde_json::from_slice::<Value>(&bytes) {
                Ok(tf) => {
                    res.insert(
                        "items".into(),
                        tf.get("items").cloned().unwrap_or(Value::Null),
                    );
                }
                Err(_) => {
                    res.insert("items".into(), Value::String("<not JSON>".into()));
                }
            }
        }
        let mut blobs = Vec::new();
        if let Ok(rd) = std::fs::read_dir(state.join("blobs")) {
            let mut v: Vec<_> = rd.flatten().collect();
            v.sort_by_key(|e| e.file_name());
            for e in v {
                if let Ok(md) = e.metadata()
                    && md.is_file()
                {
                    blobs.push(json!({"name": e.file_name().to_string_lossy(), "bytes": md.len()}));
                }
            }
        }
        if !blobs.is_empty() {
            res.insert("blobs".into(), Value::Array(blobs));
        }
        let ed = edits.lock().unwrap().clone();
        if !ed.is_empty() {
            res.insert("edits".into(), Value::Array(ed));
        }
        results.push(unsubst(&Value::Object(res)));
    }
    h.end_run(&run);
    let _ = std::fs::remove_dir_all(&base);
    if s(&input, "project") == "lines" {
        return Ok(Value::Array(lines));
    }
    Ok(Value::Array(results))
}

fn run_sessions(name: &str, only_op: Option<&str>) {
    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    run_file(name, |c| {
        if let Some(op) = only_op
            && s(c, "op") != op
            && !s(c, "op").is_empty()
        {
            return Ok(c["expected"].clone());
        }
        rt.block_on(session(&c["input"]))
    });
}

#[test]
fn conformance_transcript() {
    run_sessions("transcript", None);
}

#[test]
fn conformance_meter() {
    let fx = load("meter");
    let cases = fx["cases"].as_array().unwrap();
    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    let mut failed = Vec::new();
    for c in cases {
        let i = &c["input"];
        let got: Result<Value, String> = match s(c, "op") {
            "session_lines" => rt.block_on(session(i)),
            "keeptools_line" => {
                let cost: Option<CostFn> = if let Some(v) = i.get("cost").and_then(Value::as_f64) {
                    Some(Arc::new(move |_: &MeterUsage| Some(v)))
                } else if b(i, "costUnknown") {
                    Some(Arc::new(|_: &MeterUsage| None))
                } else {
                    None
                };
                let m = Meter {
                    cost,
                    last: Mutex::new(None),
                };
                if let Some(ev) = i.get("event") {
                    m.observe(&MetricEvent {
                        event: "llm".into(),
                        status: "ok".into(),
                        prompt_tokens: n(ev, "prompt"),
                        completion_tokens: n(ev, "completion"),
                        cache_read_tokens: n(ev, "cacheRead"),
                        cache_write_tokens: n(ev, "cacheWrite"),
                        cache_hit_share: ev
                            .get("cacheHitShare")
                            .and_then(Value::as_f64)
                            .unwrap_or(0.0),
                        ..Default::default()
                    });
                }
                Ok(Value::String(m.line()))
            }
            other => Err(format!("unknown op {other}")),
        };
        let want = norm(&c["expected"]);
        match got {
            Ok(g) if norm(&g) == want => {}
            Ok(g) => failed.push(format!(
                "{}\n  want {want}\n  got  {}",
                s(c, "name"),
                norm(&g)
            )),
            Err(e) => failed.push(format!("{}: error: {e}", s(c, "name"))),
        }
    }
    println!(
        "conformance meter: {}/{} passed",
        cases.len() - failed.len(),
        cases.len()
    );
    assert!(
        failed.is_empty(),
        "meter: {} failed:\n{}",
        failed.len(),
        failed.join("\n")
    );
}
