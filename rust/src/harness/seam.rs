//! The harness seam (SPEC §8D.1): one interface a "harness style" (a small prompt plus
//! a particular tool surface such as freehand's `bash`) implements to compose with the
//! host's client. Mirrors `golang/harness.go`.

use std::any::Any;
use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, OnceLock, RwLock};
use std::time::{SystemTime, UNIX_EPOCH};

use tokio_util::sync::CancellationToken;

use crate::client::OnMetricFn;
use crate::client::{
    AfterLlmEvent, AfterRoundEvent, AfterToolEvent, BeforeLlmEvent, BeforeToolEvent, BoxFuture,
    ClientOptions, Hooks, LlmOverride, OnRejectedFn, RoundInjection, Style, ToolOverride,
};
use crate::toolkit::Toolkit;

use super::HarnessError;

/// The version of the [`Harness`] interface. A harness built for another value is
/// refused at registration ([`register_harness`]).
pub const HARNESS_API: u32 = 1;

/// Identifies the run a hook, tool or harness call belongs to (SPEC §8D.1). Read it with
/// [`current_run`] from a hook or a tool while a run is in progress; `tools_for_run` and
/// `end_run` receive it too. It lets a harness keep per-run state when one client serves
/// several runs at once.
#[derive(Clone)]
pub struct RunInfo {
    /// Unique per run in this process.
    pub id: String,
    /// The `ask` / `stream_with_id` id; empty for `run`.
    pub conversation_id: String,
    /// The client's provider style.
    pub style: Style,
    /// The host's own hooks on the client running this run, before any harness's hooks
    /// were chained on (`None` when it set none). A harness that runs tool calls on the
    /// model's behalf (freehand's `tn-tool`) gates them with these, so they are per run
    /// and per client, however the harness was layered.
    pub host_hooks: Option<Hooks>,
    /// Cancelled when the run returns (only with a harness set), and with the caller's
    /// token.
    pub cancel: CancellationToken,
}

impl std::fmt::Debug for RunInfo {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RunInfo")
            .field("id", &self.id)
            .field("conversation_id", &self.conversation_id)
            .field("style", &self.style)
            .finish_non_exhaustive()
    }
}

impl RunInfo {
    /// A fresh run (a new unique id).
    pub fn new(
        conversation_id: &str,
        style: Style,
        host_hooks: Option<Hooks>,
        cancel: CancellationToken,
    ) -> RunInfo {
        static SEQ: AtomicU64 = AtomicU64::new(0);
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or_default();
        RunInfo {
            id: format!("run-{nanos}-{}", SEQ.fetch_add(1, Ordering::Relaxed) + 1),
            conversation_id: conversation_id.to_owned(),
            style,
            host_hooks,
            cancel,
        }
    }
}

tokio::task_local! {
    static CURRENT_RUN: RunInfo;
}

/// The run the calling hook or tool belongs to; `None` outside a run.
pub fn current_run() -> Option<RunInfo> {
    CURRENT_RUN.try_with(|r| r.clone()).ok()
}

/// Runs `fut` with `run` as its [`current_run`].
pub async fn in_run<F: std::future::Future>(run: RunInfo, fut: F) -> F::Output {
    CURRENT_RUN.scope(run, fut).await
}

/// The seam between the tool-calling loop and a harness style. A style composes with
/// the host: it adds to the host's toolkit, appends to the host's system prompt and
/// chains after the host's hooks. It never replaces any of them. A client with no
/// harness is byte-identical to one built before this seam existed.
pub trait Harness: Send + Sync {
    /// The toolkit the loop runs for this turn: `base` plus the harness's tools (and any
    /// replaced or hidden ones). Called once per run, so it must be cheap and must not
    /// mutate `base`.
    fn tools(&self, base: &Toolkit) -> Toolkit;
    /// [`Harness::tools`] for one run: the loop calls this, with the run's [`RunInfo`],
    /// in place of `tools` (which is its default). A harness that keeps per-run state
    /// (freehand's transcript) opens it here.
    fn tools_for_run(&self, _run: &RunInfo, base: &Toolkit) -> Toolkit {
        self.tools(base)
    }
    /// Called synchronously when the run (or stream) returns, before control goes back to
    /// the caller (a run that starts right after must find this one's state released).
    fn end_run(&self, _run: &RunInfo) {}
    /// Receives the host's system prompt and returns the one to use.
    fn prompt(&self, base: &str) -> String;
    /// Hooks chained after the host's (see [`chain_hooks`]). May be `None`.
    fn hooks(&self) -> Option<Hooks>;
    /// Options the harness wants on the client; the client merges them (a host's
    /// explicit budgets always win).
    fn client_overrides(&self) -> Option<ClientOverrides> {
        None
    }
    /// Releases what the harness holds. It MUST be idempotent.
    fn close(&self) -> BoxFuture<Result<(), String>>;
}

/// What a harness may ask of the client. They never overwrite a host's budget
/// (`max_turns`, `timeout_ms`, retries) and never replace a host callback.
#[derive(Clone, Default)]
pub struct ClientOverrides {
    /// Clears `ClientOptions::compact_on_overflow` (the style manages its own context).
    pub disable_compaction: bool,
    /// Turns `ClientOptions::stop_recovery` off.
    pub disable_stop_recovery: bool,
    /// A suggested cap, used ONLY when the host left `max_turns` at 0.
    pub max_turns: usize,
    /// Chained after the host's `on_metric` (host first).
    pub on_metric: Option<OnMetricFn>,
    /// Offered a request the provider refused with a status that is not a context
    /// overflow (e.g. 400 or 422), at most once per turn, before reactive compaction. An
    /// override with `messages` and/or `send` retries the call once with it; `None`
    /// lets the error take its usual path. Layered harnesses are asked in order; the
    /// first non-`None` answer wins.
    pub on_rejected: Option<OnRejectedFn>,
}

/// A style-specific config value handed to a [`HarnessFactory`].
pub type HarnessConfig = Arc<dyn Any + Send + Sync>;

/// Builds a harness from a style-specific config value (`None` ⇒ defaults).
pub type HarnessFactory =
    Arc<dyn Fn(Option<&HarnessConfig>) -> Result<Arc<dyn Harness>, HarnessError> + Send + Sync>;

/// One registered harness, for doctor-style listings.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HarnessInfo {
    pub name: String,
    pub api: u32,
}

struct Entry {
    api: u32,
    factory: HarnessFactory,
}

fn registry() -> &'static RwLock<HashMap<String, Entry>> {
    static REG: OnceLock<RwLock<HashMap<String, Entry>>> = OnceLock::new();
    REG.get_or_init(|| {
        let mut m = HashMap::new();
        m.insert(
            "freehand".to_string(),
            Entry {
                api: HARNESS_API,
                factory: Arc::new(super::freehand_harness::factory),
            },
        );
        m.insert(
            "codemode".to_string(),
            Entry {
                api: HARNESS_API,
                factory: Arc::new(super::codemode_harness::factory),
            },
        );
        RwLock::new(m)
    })
}

/// Registers a harness style under `name` (`freehand` and `codemode` are built in).
/// `api` is the [`HARNESS_API`] the adapter was built for; any other value is refused.
/// Registering a name twice replaces the earlier factory.
pub fn register_harness(name: &str, api: u32, factory: HarnessFactory) -> Result<(), HarnessError> {
    if name.is_empty() {
        return Err(HarnessError::Invalid(
            "RegisterHarness needs a name and a factory".into(),
        ));
    }
    if api != HARNESS_API {
        return Err(HarnessError::Api {
            name: name.into(),
            got: api,
            want: HARNESS_API,
        });
    }
    registry()
        .write()
        .unwrap_or_else(|e| e.into_inner())
        .insert(name.into(), Entry { api, factory });
    Ok(())
}

/// Builds the harness registered under `name` with `config`.
pub fn lookup_harness(
    name: &str,
    config: Option<&HarnessConfig>,
) -> Result<Arc<dyn Harness>, HarnessError> {
    let factory = {
        let reg = registry().read().unwrap_or_else(|e| e.into_inner());
        reg.get(name).map(|e| e.factory.clone())
    };
    match factory {
        Some(f) => f(config),
        None => Err(HarnessError::Unknown {
            name: name.into(),
            registered: harness_names(),
        }),
    }
}

fn harness_names() -> Vec<String> {
    let mut v: Vec<String> = registry()
        .read()
        .unwrap_or_else(|e| e.into_inner())
        .keys()
        .cloned()
        .collect();
    v.sort();
    v
}

/// Lists the registered harnesses (name + harnessApi), sorted by name.
pub fn harnesses() -> Vec<HarnessInfo> {
    let reg = registry().read().unwrap_or_else(|e| e.into_inner());
    let mut v: Vec<HarnessInfo> = reg
        .iter()
        .map(|(n, e)| HarnessInfo {
            name: n.clone(),
            api: e.api,
        })
        .collect();
    v.sort_by(|a, b| a.name.cmp(&b.name));
    v
}

/// Merges `h` into `opts` without overwriting anything the host set.
pub(crate) fn apply_harness(mut opts: ClientOptions, h: &dyn Harness) -> ClientOptions {
    opts.hooks = chain_hooks([Some(opts.hooks.clone()), h.hooks()]).unwrap_or_default();
    opts.system_prompt = h.prompt(&opts.system_prompt);
    if let Some(ov) = h.client_overrides() {
        if ov.disable_compaction {
            opts.compact_on_overflow = None;
        }
        if ov.disable_stop_recovery {
            opts.stop_recovery = false;
        }
        if opts.max_turns == 0 && ov.max_turns > 0 {
            opts.max_turns = ov.max_turns;
        }
        if let Some(mine) = ov.on_rejected {
            opts.on_rejected = Some(match opts.on_rejected.take() {
                None => mine,
                Some(prev) => Arc::new(move |ev: crate::client::RejectedEvent| {
                    let (prev, mine) = (prev.clone(), mine.clone());
                    Box::pin(async move {
                        match prev(ev.clone()).await {
                            Ok(None) => mine(ev).await,
                            other => other,
                        }
                    })
                }),
            });
        }
        if let Some(mine) = ov.on_metric {
            let host = opts.on_metric.take();
            opts.on_metric = Some(Arc::new(move |ev| {
                if let Some(h) = &host {
                    h(ev);
                }
                mine(ev);
            }));
        }
    }
    opts.harness = None;
    opts
}

/// Composes hook sets in argument order (put the host first): `before_llm`,
/// `before_tool` and `after_tool` run in sequence, each seeing the previous one's
/// rewrite (a `before_tool` result short-circuits the rest); `after_llm` all run;
/// `after_round` injections are concatenated. Any error aborts, as for a single hook.
/// `None` sets and unset fields are skipped; the result is `None` when nothing is set.
pub fn chain_hooks(hs: impl IntoIterator<Item = Option<Hooks>>) -> Option<Hooks> {
    let mut live: Vec<Hooks> = hs.into_iter().flatten().collect();
    match live.len() {
        0 => return None,
        1 => return live.pop(),
        _ => {}
    }
    let bl: Vec<_> = live.iter().filter_map(|h| h.before_llm.clone()).collect();
    let al: Vec<_> = live.iter().filter_map(|h| h.after_llm.clone()).collect();
    let bt: Vec<_> = live.iter().filter_map(|h| h.before_tool.clone()).collect();
    let at: Vec<_> = live.iter().filter_map(|h| h.after_tool.clone()).collect();
    let ar: Vec<_> = live.iter().filter_map(|h| h.after_round.clone()).collect();
    let mut out = Hooks::default();
    if !bl.is_empty() {
        out.before_llm = Some(Arc::new(move |mut ev: BeforeLlmEvent| {
            let bl = bl.clone();
            Box::pin(async move {
                let mut merged: Option<LlmOverride> = None;
                for f in &bl {
                    let Some(ov) = f(ev.clone()).await? else {
                        continue;
                    };
                    let m = merged.get_or_insert_with(LlmOverride::default);
                    if let Some(x) = ov.messages {
                        ev.messages = x.clone();
                        m.messages = Some(x);
                    }
                    if let Some(x) = ov.tools {
                        ev.tools = x.clone();
                        m.tools = Some(x);
                    }
                    if let Some(x) = ov.model.filter(|m| !m.is_empty()) {
                        ev.model = x.clone();
                        m.model = Some(x);
                    }
                    if ov.send.is_some() {
                        m.send = ov.send;
                    }
                }
                Ok(merged)
            })
        }));
    }
    if !al.is_empty() {
        out.after_llm = Some(Arc::new(move |ev: AfterLlmEvent| {
            let al = al.clone();
            Box::pin(async move {
                for f in &al {
                    f(ev.clone()).await?;
                }
                Ok(())
            })
        }));
    }
    if !bt.is_empty() {
        out.before_tool = Some(Arc::new(move |mut ev: BeforeToolEvent| {
            let bt = bt.clone();
            Box::pin(async move {
                let mut merged: Option<ToolOverride> = None;
                for f in &bt {
                    let Some(ov) = f(ev.clone()).await? else {
                        continue;
                    };
                    let m = merged.get_or_insert_with(ToolOverride::default);
                    if ov.result.is_some() {
                        m.result = ov.result;
                        return Ok(merged);
                    }
                    if let Some(a) = ov.args {
                        ev.args = a.clone();
                        m.args = Some(a);
                    }
                }
                Ok(merged)
            })
        }));
    }
    if !at.is_empty() {
        out.after_tool = Some(Arc::new(move |mut ev: AfterToolEvent| {
            let at = at.clone();
            Box::pin(async move {
                let mut merged: Option<ToolOverride> = None;
                for f in &at {
                    let Some(ov) = f(ev.clone()).await? else {
                        continue;
                    };
                    let m = merged.get_or_insert_with(ToolOverride::default);
                    if let Some(r) = ov.result {
                        ev.result = r.clone();
                        m.result = Some(r);
                    }
                    if let Some(a) = ov.args {
                        ev.args = a.clone();
                        m.args = Some(a);
                    }
                }
                Ok(merged)
            })
        }));
    }
    if !ar.is_empty() {
        out.after_round = Some(Arc::new(move |ev: AfterRoundEvent| {
            let ar = ar.clone();
            Box::pin(async move {
                let mut merged: Option<RoundInjection> = None;
                for f in &ar {
                    let Some(inj) = f(ev.clone()).await? else {
                        continue;
                    };
                    merged
                        .get_or_insert_with(RoundInjection::default)
                        .inject
                        .extend(inj.inject);
                }
                Ok(merged)
            })
        }));
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::client::{BeforeLlmEvent, create_client_e};
    use crate::tool::ToolResult;
    use crate::{BuiltinsConfig, Tool, ToolSource, ToolkitOptions, create_toolkit};
    use serde_json::{Value, json};
    use std::sync::Mutex;

    struct Fake {
        hooks: Option<Hooks>,
        over: Option<ClientOverrides>,
        tag: &'static str,
        closed: Arc<Mutex<usize>>,
    }

    impl Fake {
        fn new(tag: &'static str) -> Fake {
            Fake {
                hooks: None,
                over: None,
                tag,
                closed: Default::default(),
            }
        }
    }

    impl Harness for Fake {
        fn tools(&self, b: &Toolkit) -> Toolkit {
            b.clone()
        }
        fn prompt(&self, b: &str) -> String {
            format!("{b}+{}", self.tag)
        }
        fn hooks(&self) -> Option<Hooks> {
            self.hooks.clone()
        }
        fn client_overrides(&self) -> Option<ClientOverrides> {
            self.over.clone()
        }
        fn close(&self) -> BoxFuture<Result<(), String>> {
            let c = self.closed.clone();
            Box::pin(async move {
                *c.lock().unwrap() += 1;
                Ok(())
            })
        }
    }

    type Order = Arc<Mutex<Vec<String>>>;

    fn mk(n: &'static str, order: &Order) -> Hooks {
        let (o1, o2, o3, o4) = (order.clone(), order.clone(), order.clone(), order.clone());
        Hooks {
            before_llm: Some(Arc::new(move |ev: BeforeLlmEvent| {
                o1.lock().unwrap().push(format!("{n}.beforeLLM"));
                let mut m = ev.messages;
                m.push(json!(n));
                Box::pin(async move {
                    Ok(Some(LlmOverride {
                        messages: Some(m),
                        ..Default::default()
                    }))
                })
            })),
            before_tool: Some(Arc::new(move |_| {
                o2.lock().unwrap().push(format!("{n}.beforeTool"));
                Box::pin(async { Ok(None) })
            })),
            after_tool: Some(Arc::new(move |_| {
                o3.lock().unwrap().push(format!("{n}.afterTool"));
                Box::pin(async { Ok(None) })
            })),
            after_llm: Some(Arc::new(move |_| {
                o4.lock().unwrap().push(format!("{n}.afterLLM"));
                Box::pin(async { Ok(()) })
            })),
            after_round: Some(Arc::new(move |_| {
                Box::pin(async move {
                    Ok(Some(RoundInjection {
                        inject: vec![n.to_string()],
                    }))
                })
            })),
        }
    }

    fn bt_event() -> BeforeToolEvent {
        BeforeToolEvent {
            name: String::new(),
            args: Value::Null,
            id: String::new(),
            parent_id: String::new(),
            turn: 0,
            hints: None,
        }
    }

    #[tokio::test]
    async fn chain_hooks_runs_in_order_host_first() {
        let order: Order = Default::default();
        let h = chain_hooks([Some(mk("host", &order)), None, Some(mk("harness", &order))]).unwrap();
        let ov = (h.before_llm.unwrap())(BeforeLlmEvent {
            messages: vec![json!("m")],
            tools: vec![],
            model: String::new(),
            turn: 0,
        })
        .await
        .unwrap()
        .unwrap();
        assert_eq!(
            ov.messages.unwrap(),
            vec![json!("m"), json!("host"), json!("harness")],
            "second hook must see the first's rewrite"
        );
        (h.before_tool.unwrap())(bt_event()).await.unwrap();
        (h.after_tool.unwrap())(AfterToolEvent {
            name: String::new(),
            args: Value::Null,
            result: ToolResult::ok(""),
            id: String::new(),
            parent_id: String::new(),
            turn: 0,
        })
        .await
        .unwrap();
        (h.after_llm.unwrap())(AfterLlmEvent {
            response: Value::Null,
            model: String::new(),
            turn: 0,
            usage: Default::default(),
        })
        .await
        .unwrap();
        let inj = (h.after_round.unwrap())(AfterRoundEvent {
            turn: 0,
            r#final: false,
            text: String::new(),
            messages: vec![],
        })
        .await
        .unwrap()
        .unwrap();
        assert_eq!(
            order.lock().unwrap().join(","),
            "host.beforeLLM,harness.beforeLLM,host.beforeTool,harness.beforeTool,host.afterTool,harness.afterTool,host.afterLLM,harness.afterLLM"
        );
        assert_eq!(inj.inject, vec!["host", "harness"]);
    }

    #[tokio::test]
    async fn chain_before_tool_deny_short_circuits_and_nil_cases() {
        assert!(chain_hooks([]).is_none() && chain_hooks([None, None]).is_none());
        let only = Hooks {
            before_llm: Some(Arc::new(|_| Box::pin(async { Ok(None) }))),
            ..Default::default()
        };
        let one = chain_hooks([None, Some(only)]).unwrap();
        assert!(
            one.before_llm.is_some() && one.before_tool.is_none(),
            "a single set passes through"
        );
        let ran = Arc::new(Mutex::new(false));
        let r2 = ran.clone();
        let h = chain_hooks([
            Some(Hooks {
                before_tool: Some(Arc::new(|_| {
                    Box::pin(async {
                        Ok(Some(ToolOverride {
                            result: Some(ToolResult::error("denied")),
                            ..Default::default()
                        }))
                    })
                })),
                ..Default::default()
            }),
            Some(Hooks {
                before_tool: Some(Arc::new(move |_| {
                    *r2.lock().unwrap() = true;
                    Box::pin(async { Ok(None) })
                })),
                ..Default::default()
            }),
        ])
        .unwrap();
        let ov = (h.before_tool.unwrap())(bt_event()).await.unwrap().unwrap();
        assert!(
            ov.result.unwrap().output == "denied" && !*ran.lock().unwrap(),
            "host deny must stop the chain"
        );
        let h = chain_hooks([
            Some(Hooks {
                after_llm: Some(Arc::new(|_| Box::pin(async { Err("boom".to_string()) }))),
                ..Default::default()
            }),
            Some(Hooks {
                after_llm: Some(Arc::new(|_| Box::pin(async { Ok(()) }))),
                ..Default::default()
            }),
        ])
        .unwrap();
        let e = (h.after_llm.unwrap())(AfterLlmEvent {
            response: Value::Null,
            model: String::new(),
            turn: 0,
            usage: Default::default(),
        })
        .await;
        assert_eq!(e, Err("boom".to_string()), "error must abort");
    }

    #[test]
    fn registry_unknown_api_and_listing() {
        let e = lookup_harness("nope-xyz", None).err().expect("unknown");
        assert!(matches!(&e, HarnessError::Unknown { name, .. } if name == "nope-xyz"));
        assert!(e.to_string().contains("nope-xyz"));
        let c = create_client_e(ClientOptions {
            harness_name: "nope-xyz".into(),
            ..Default::default()
        });
        assert!(c.err().is_some_and(|e| e.to_string().contains("nope-xyz")));
        let f: HarnessFactory = Arc::new(|_| Ok(Arc::new(Fake::new("x"))));
        assert!(matches!(
            register_harness("future-xyz", HARNESS_API + 1, f.clone()),
            Err(HarnessError::Api { .. })
        ));
        assert!(
            harnesses().iter().all(|h| h.name != "future-xyz"),
            "a refused harness must not be listed"
        );
        register_harness("zeta-xyz", HARNESS_API, f.clone()).unwrap();
        register_harness("alpha-xyz", HARNESS_API, f).unwrap();
        let l = harnesses();
        let names: Vec<&str> = l.iter().map(|h| h.name.as_str()).collect();
        let (a, z) = (
            names.iter().position(|n| *n == "alpha-xyz").unwrap(),
            names.iter().position(|n| *n == "zeta-xyz").unwrap(),
        );
        assert!(
            a < z && names.contains(&"freehand") && names.contains(&"codemode"),
            "{names:?}"
        );
        assert!(l.iter().all(|h| h.api == HARNESS_API));
        let c = create_client_e(ClientOptions {
            harness_name: "alpha-xyz".into(),
            base_url: "http://x.invalid".into(),
            api_key: "YOUR_KEY_HERE".into(),
            ..Default::default()
        });
        assert!(c.is_ok(), "named harness must resolve");
    }

    #[test]
    fn client_overrides_host_budgets_win() {
        let compact: crate::client::BeforeLlmHook = Arc::new(|_| Box::pin(async { Ok(None) }));
        let seen: Order = Default::default();
        let (s1, s2) = (seen.clone(), seen.clone());
        let mut h = Fake::new("h");
        h.over = Some(ClientOverrides {
            disable_compaction: true,
            disable_stop_recovery: true,
            max_turns: 7,
            on_metric: Some(Arc::new(move |_| s2.lock().unwrap().push("harness".into()))),
            on_rejected: None,
        });
        let host = ClientOptions {
            max_turns: 3,
            stop_recovery: true,
            compact_on_overflow: Some(compact),
            on_metric: Some(Arc::new(move |_| s1.lock().unwrap().push("host".into()))),
            ..Default::default()
        };
        let got = apply_harness(host, &h);
        assert_eq!(got.max_turns, 3, "host max_turns must win");
        assert!(got.compact_on_overflow.is_none() && !got.stop_recovery);
        (got.on_metric.unwrap())(&Default::default());
        assert_eq!(
            seen.lock().unwrap().join(","),
            "host,harness",
            "metrics must chain host first"
        );
        assert_eq!(apply_harness(ClientOptions::default(), &h).max_turns, 7);
    }

    #[test]
    fn prompt_layers_in_call_order_and_no_harness_is_unchanged() {
        let h = Fake::new("H");
        let c = apply_harness(
            ClientOptions {
                system_prompt: "HOST".into(),
                ..Default::default()
            },
            &h,
        );
        assert_eq!(c.system_prompt, "HOST+H");
        assert!(c.harness.is_none());
        assert_eq!(apply_harness(c, &Fake::new("G")).system_prompt, "HOST+H+G");
        assert_eq!(
            crate::client::create_client(ClientOptions {
                system_prompt: "X".into(),
                ..Default::default()
            })
            .metrics(),
            crate::client::create_client(ClientOptions::default()).metrics()
        );
    }

    #[tokio::test]
    async fn with_harness_layers_without_touching_the_receiver_and_close_reaches_all() {
        let (h1, h2) = (Fake::new("H"), Fake::new("G"));
        let (c1, c2) = (h1.closed.clone(), h2.closed.clone());
        let base = crate::client::create_client(ClientOptions {
            harness: Some(Arc::new(h1)),
            ..Default::default()
        });
        let layered = base.with_harness(Arc::new(h2));
        layered.close().await.unwrap();
        layered.close().await.unwrap();
        assert_eq!((*c1.lock().unwrap(), *c2.lock().unwrap()), (2, 2));
        base.close().await.unwrap();
        assert_eq!(
            (*c1.lock().unwrap(), *c2.lock().unwrap()),
            (3, 2),
            "the receiver was modified"
        );
    }

    #[tokio::test]
    async fn map_tools_does_not_mutate_base() {
        let tk = create_toolkit(ToolkitOptions {
            builtins: Some(BuiltinsConfig::off()),
            ..Default::default()
        })
        .await
        .unwrap();
        let t = |n: &str| Tool {
            name: n.into(),
            description: String::new(),
            input_schema: json!({"type": "object"}),
            source: ToolSource::Custom,
            execute: Arc::new(|_, _| Box::pin(async { ToolResult::ok("") })),
            hints: None,
            concurrency_safe: None,
            output_schema: None,
            annotations: None,
        };
        tk.register([t("a"), t("b")]);
        let m = tk.map_tools(|t| (t.name != "a").then_some(t));
        assert_eq!(tk.tools().len(), 2);
        assert!(
            m.tools().len() == 1 && m.tools()[0].name == "b",
            "map_tools must filter a copy"
        );
    }
}
