//! Id-based history pruning (SPEC §8D.1): the `history` tool and its prune hook. The
//! exported building blocks of the freehand adapter. Mirrors `golang/harness/freehand/history.go`.

use std::collections::HashSet;
use std::sync::{Arc, Mutex};

use serde_json::{Map, Value, json};

use crate::client::{BeforeLlmEvent, Hooks, LlmOverride};
use crate::tool::{Tool, ToolContext, ToolResult};

/// One batched prune: the call ids whose results were actually replaced by stubs this
/// turn, and the turn counter it happened on.
#[derive(Debug, Clone, PartialEq)]
pub struct PruneEvent {
    pub turn: usize,
    pub stubbed: Vec<String>,
}

type OnPrune = Arc<dyn Fn(PruneEvent) + Send + Sync>;

#[derive(Default)]
struct State {
    pending: Vec<String>,
    prune_all: bool,
    applied: HashSet<String>,
    turn: usize,
    last_apply: usize,
}

struct Inner {
    every: usize,
    on_prune: Option<OnPrune>,
    st: Mutex<State>,
}

/// The shared state of the history tool and its prune hook: the call ids the model asked
/// to drop, queued until the next batch boundary, and the ids already stubbed (re-applied
/// every turn so the prompt prefix stays stable). Cheap to clone (shared state).
#[derive(Clone)]
pub struct History {
    inner: Arc<Inner>,
}

pub(crate) fn stub_text(id: &str) -> String {
    format!("[pruned by model: call {id}]")
}

impl History {
    /// `every` is the batch size: queued drops are applied at most once per that many
    /// model calls (counted from the first call); <= 1 applies on the next call.
    pub fn new(every: usize, on_prune: Option<OnPrune>) -> History {
        History {
            inner: Arc::new(Inner {
                every: every.max(1),
                on_prune,
                st: Mutex::new(State::default()),
            }),
        }
    }

    /// The model-facing history tool. `{"drop":["call_1",...]}` queues those tool results
    /// to be replaced by stubs; the deprecated `{"prune":true}` queues every tool result
    /// outside the last two messages. The result's `metadata["history"]` carries the queued
    /// ids so a host's `after_tool` hook (which also sees the call's own id) can audit what
    /// the model dropped.
    pub fn tool(&self) -> Tool {
        let h = self.clone();
        super::custom_tool(
            "history",
            "Drop stale tool output from your own context. Pass drop=[call ids] to replace those tool results with short stubs (applied in batches, not immediately).",
            json!({"type": "object", "properties": {
                "drop": {"type": "array", "items": {"type": "string"}, "description": "tool call ids whose results to stub"},
                "prune": {"type": "boolean", "description": "deprecated: stub every tool result except the last two messages"}}}),
            move |a: Value, _ctx: ToolContext| {
                let h = h.clone();
                async move {
                    let ids: Vec<String> = a["drop"]
                        .as_array()
                        .map(|raw| {
                            raw.iter()
                                .map(|v| match v {
                                    Value::String(s) => s.trim().to_string(),
                                    other => other.to_string().trim().to_string(),
                                })
                                .filter(|s| !s.is_empty())
                                .collect()
                        })
                        .unwrap_or_default();
                    let prune = a["prune"].as_bool().unwrap_or(false);
                    if ids.is_empty() && !prune {
                        return ToolResult::error("nothing to drop: pass drop=[call ids]");
                    }
                    {
                        let mut st = h.lock();
                        st.pending.extend(ids.iter().cloned());
                        if prune {
                            st.prune_all = true;
                        }
                    }
                    let mut md = Map::new();
                    md.insert("history".into(), json!({"drop": if ids.is_empty() { Value::Null } else { json!(ids) }, "pruneAll": prune}));
                    ToolResult::ok(format!(
                        "ok: {} tool result(s) queued to be stubbed",
                        ids.len()
                    ))
                    .with_metadata(md)
                }
            },
        )
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, State> {
        self.inner.st.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// The prune hook: it rewrites the outgoing messages so applied ids carry stubs.
    /// Queued ids are applied only when at least `every` model calls have passed since the
    /// last batch, so the prefix changes rarely. Stubbing never removes a message, so no
    /// tool result is orphaned.
    pub fn hook(&self) -> Hooks {
        let h = self.clone();
        Hooks {
            before_llm: Some(Arc::new(move |ev: BeforeLlmEvent| {
                let h = h.clone();
                Box::pin(async move { Ok(h.apply(&ev.messages)) })
            })),
            ..Default::default()
        }
    }

    fn apply(&self, msgs: &[Value]) -> Option<LlmOverride> {
        let (out, n, event) = {
            let mut st = self.lock();
            st.turn += 1;
            let mut stubbed: Vec<String> = Vec::new();
            if (!st.pending.is_empty() || st.prune_all)
                && st.turn - st.last_apply >= self.inner.every
            {
                let present = tool_result_ids(msgs);
                let mut want: HashSet<String> = st.pending.iter().cloned().collect();
                if st.prune_all {
                    let upto = msgs.len().saturating_sub(2);
                    want.extend(tool_result_ids(&msgs[..upto]));
                }
                for id in present {
                    if want.contains(&id) && !st.applied.contains(&id) {
                        st.applied.insert(id.clone());
                        stubbed.push(id);
                    }
                }
                st.pending.clear();
                st.prune_all = false;
                st.last_apply = st.turn;
                stubbed.sort();
            }
            if st.applied.is_empty() {
                return None;
            }
            let (out, n) = stub_messages(msgs, &st.applied);
            let event = (!stubbed.is_empty()).then(|| PruneEvent {
                turn: st.turn,
                stubbed,
            });
            (out, n, event)
        };
        if let (Some(f), Some(e)) = (&self.inner.on_prune, event) {
            f(e);
        }
        (n > 0).then(|| LlmOverride {
            messages: Some(out),
            ..Default::default()
        })
    }
}

/// The exported building block: a prune hook over `h`, for hosts that compose their own
/// harness.
pub fn history_hook(h: &History) -> Hooks {
    h.hook()
}

fn blocks(content: &Value) -> &[Value] {
    content.as_array().map(Vec::as_slice).unwrap_or(&[])
}

/// Lists the call ids of tool results in transcript order, for both the OpenAI (role
/// `tool`) and Anthropic (`tool_result` blocks) transcript shapes.
fn tool_result_ids(msgs: &[Value]) -> Vec<String> {
    let mut ids = Vec::new();
    for m in msgs {
        if m["role"] == "tool" {
            if let Some(id) = m["tool_call_id"].as_str().filter(|s| !s.is_empty()) {
                ids.push(id.to_string());
            }
            continue;
        }
        for b in blocks(&m["content"]) {
            if b["type"] == "tool_result"
                && let Some(id) = b["tool_use_id"].as_str().filter(|s| !s.is_empty())
            {
                ids.push(id.to_string());
            }
        }
    }
    ids
}

/// A copy of `msgs` with the given ids' results replaced by stubs, and how many it
/// replaced. The input is not mutated.
fn stub_messages(msgs: &[Value], ids: &HashSet<String>) -> (Vec<Value>, usize) {
    let mut n = 0;
    let out = msgs
        .iter()
        .map(|m| {
            if m["role"] == "tool" {
                if let Some(id) = m["tool_call_id"].as_str().filter(|id| ids.contains(*id)) {
                    let mut cp = m.clone();
                    cp["content"] = json!(stub_text(id));
                    n += 1;
                    return cp;
                }
                return m.clone();
            }
            let bs = blocks(&m["content"]);
            let mut changed = false;
            let nb: Vec<Value> = bs
                .iter()
                .map(|b| {
                    if b["type"] == "tool_result"
                        && let Some(id) = b["tool_use_id"].as_str().filter(|id| ids.contains(*id))
                    {
                        let mut cp = b.clone();
                        cp["content"] = json!(stub_text(id));
                        changed = true;
                        n += 1;
                        return cp;
                    }
                    b.clone()
                })
                .collect();
            if changed {
                let mut cp = m.clone();
                cp["content"] = Value::Array(nb);
                return cp;
            }
            m.clone()
        })
        .collect();
    (out, n)
}
