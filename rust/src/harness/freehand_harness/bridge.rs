//! The tn-tool bridge of the freehand harness (SPEC §8D "Other host tools: tn-tool" and
//! "Bridge transport and gating"). Mirrors golang/harness/freehand/bridge.go and
//! bridge_unix.go.
//!
//! The model's bash finds a small POSIX sh script, tn-tool, on its PATH. The script talks
//! to the host over named pipes inside a private directory: it writes one request line to
//! the request FIFO (req), then reads its own reply FIFO (status line, then output). The
//! host side is a reader thread that blocks on the request FIFO and spawns one async
//! handler per request on the tokio runtime that started the bridge. A bridged call runs
//! through the host's BeforeTool and AfterTool hooks exactly like a model tool call.
//!
//! Unix only: elsewhere [Bridge::start] returns an error, and the caller falls back to
//! the KeepTools surface.
#![allow(dead_code)]

use std::collections::HashMap;
use std::panic::AssertUnwindSafe;
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use futures_util::FutureExt;
use serde_json::{Map, Value};
use tokio_util::sync::CancellationToken;

use crate::client::{AfterToolEvent, BeforeToolEvent, Hooks};
use crate::tool::{ContentPart, Tool, ToolContext, ToolResult, pending_of};
use crate::toolkit::Toolkit;

/// The tn-tool script bash finds on PATH: POSIX sh, needs only mkfifo, cat, rm and
/// base64. It writes ONE line "REPLY_FIFO TAB base64(request json)" (or
/// "REPLY_FIFO TAB @FILE" for a request whose line would exceed 512 bytes) to
/// $TOOLNEXUS_BRIDGE/req, then reads the reply FIFO: a status line ("ok", "err" or
/// "exit N"), then the output bytes. Byte-identical to the Go script (conformance
/// tn_tool.json, case "script").
pub(crate) const TN_TOOL_SCRIPT: &str = r#"#!/bin/sh
# tn-tool: call a host tool from the shell. Written by toolnexus freehand; do not edit.
LC_ALL=C
export LC_ALL
usage() {
	printf '%s\n' 'tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]' >&2
	exit 2
}
dir=${TOOLNEXUS_BRIDGE:-}
if [ -z "$dir" ] || [ ! -p "$dir/req" ]; then
	printf '%s\n' 'tn-tool: no tool bridge in this shell' >&2
	exit 2
fi
parent=${TOOLNEXUS_CALL_ID:-}
case $parent in *[\"\\]*) parent= ;; esac
run=${TOOLNEXUS_RUN:-}
case $run in *[!0-9a-f]*) run= ;; esac
op=${1:-}
name=
case $op in
list) [ $# -le 2 ] || usage; name=${2:-} ;;
help) [ $# -eq 2 ] || usage; name=$2 ;;
call) { [ $# -eq 2 ] || [ $# -eq 3 ]; } || usage; name=$2 ;;
*) usage ;;
esac
if [ "$op" != list ] || [ -n "$name" ]; then
	case $name in
	'' | *[!A-Za-z0-9_.:-]*)
		printf 'tn-tool: unknown tool %s\n' "$name" >&2
		exit 2
		;;
	esac
fi
req='{"op":"'$op'","parent":"'$parent'","run":"'$run'"'
req=$req',"name":"'$name'"'
if [ "$op" = call ]; then
	args=${3:-}
	[ -n "$args" ] || args='{}'
	req=$req',"args":'$args
fi
req=$req'}'
r=$dir/r.$$.1
q=
trap 'rm -f "$r" ${q:+"$q"}' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
rm -f "$r"
mkfifo -m 600 "$r" || exit 2
b=$(printf '%s' "$req" | base64) || exit 2
nl='
'
oifs=$IFS
IFS=$nl
set -f
set -- $b
IFS=
b="$*"
IFS=$oifs
set +f
line="$r	$b"
# lengths are bytes (LC_ALL=C); a line of at most 512 bytes, newline included,
# is one atomic write on every PIPE_BUF (macOS 512, Linux 4096)
if [ ${#line} -gt 511 ]; then
	q=$dir/q.$$.1
	(umask 077 && printf '%s' "$req" >"$q") || exit 2
	line="$r	@$q"
fi
printf '%s\n' "$line" >"$dir/req" || exit 2
exec 3<"$r"
st=
IFS= read -r st <&3
case $st in
ok) cat <&3; code=0 ;;
err) cat <&3; code=1 ;;
'exit '*) cat <&3 >&2; code=${st#exit } ;;
*) printf '%s\n' 'tn-tool: no reply from the host' >&2; code=2 ;;
esac
exec 3<&-
exit "$code"
"#;

/// The usage line (also the reply to a request nobody can parse).
pub(crate) const USAGE_LINE: &str =
    "tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]";

/// How long close keeps reading request lines that were already written (they are
/// answered "bridge closed") before it stops the reader.
const DRAIN_WINDOW: Duration = Duration::from_millis(150);

/// How long, after close, a handler still tries to hand tn-tool its reply (so a live
/// tn-tool exits instead of waiting on its reply FIFO).
const CLOSE_GRACE: Duration = Duration::from_secs(2);

/// How long a request that names no live bash command may wait for tn-tool to open its
/// reply FIFO.
const ORPHAN_REPLY_WAIT: Duration = Duration::from_secs(5);

/// Where the script puts the raw text of the model's arguments (always last).
const ARGS_KEY: &str = ",\"args\":";

/// The answer to a request after close began.
const CLOSED_REPLY: &str = "tn-tool: bridge closed\n";

/// Stores a bridged tool's non-text parts and returns one announcement line per part.
pub(crate) type SaveFn = Arc<dyn Fn(Vec<ContentPart>) -> Vec<String> + Send + Sync>;

/// The bridged tools of one run: the run's toolkit (what actually executes them) and the
/// tools offered through tn-tool, by name.
pub(crate) struct ToolSet {
    base: Toolkit,
    by_name: HashMap<String, Tool>,
    names: Vec<String>,
}

impl ToolSet {
    /// The first of a duplicate name wins; names are sorted by code point (byte order).
    pub(crate) fn new(base: &Toolkit, tools: Vec<Tool>) -> ToolSet {
        let mut by_name = HashMap::new();
        let mut names = Vec::new();
        for t in tools {
            if by_name.contains_key(&t.name) {
                continue;
            }
            names.push(t.name.clone());
            by_name.insert(t.name.clone(), t);
        }
        names.sort();
        ToolSet {
            base: base.clone(),
            by_name,
            names,
        }
    }

    pub(crate) fn names(&self) -> &[String] {
        &self.names
    }

    pub(crate) fn get(&self, name: &str) -> Option<&Tool> {
        self.by_name.get(name)
    }

    pub(crate) fn len(&self) -> usize {
        self.names.len()
    }

    pub(crate) fn is_empty(&self) -> bool {
        self.names.is_empty()
    }
}

/// What one bash command may reach: its run's bridged tools, its cancellation, its call
/// id (the parent of every bridged call it makes) and the hooks its calls pass.
struct BridgeRun {
    cancel: CancellationToken,
    set: Arc<ToolSet>,
    parent: String,
    hooks: Option<Hooks>,
    save: Option<SaveFn>,
}

type Runs = Arc<Mutex<HashMap<String, Arc<BridgeRun>>>>;

fn lock<T>(m: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// Registration of one bash command; dropping it deregisters the command's run token.
pub(crate) struct Leave {
    runs: Runs,
    token: String,
}

impl Drop for Leave {
    fn drop(&mut self) {
        lock(&self.runs).remove(&self.token);
    }
}

/// The state the reader thread, the handlers and the Bridge handle share.
struct Core {
    dir: PathBuf,
    runs: Runs,
    seq: Arc<AtomicI64>,
    /// Cancelled when close begins.
    closed: CancellationToken,
}

/// Why a bridged call did not produce a result tn-tool prints verbatim.
enum Stop {
    /// The result suspended (SPEC §10): not supported through the bridge.
    Pending,
    /// A hook failed: non-fatal, reported by tn-tool.
    Hook(String),
}

/// What the host sends back for one request: the status line and the output.
type Reply = (Option<Arc<BridgeRun>>, String, String);

impl Core {
    /// Whether p names a direct child of the bridge dir whose name starts with prefix.
    fn in_dir(&self, p: &str, prefix: &str) -> bool {
        let path = Path::new(p);
        let (Some(parent), Some(base)) = (path.parent(), path.file_name()) else {
            return false;
        };
        // components() folds "//" and "/./"; ".." never equals the clean absolute dir
        parent.components().collect::<PathBuf>() == self.dir
            && base.to_string_lossy().starts_with(prefix)
    }

    /// Serves one request line: "REPLY_FIFO TAB PAYLOAD".
    async fn handle(&self, line: String) {
        let Some((reply_path, payload)) = line.split_once('\t') else {
            return; // no reply path we may write to
        };
        if !self.in_dir(reply_path, "r.") {
            return;
        }
        let body: Result<Vec<u8>, ()> = match payload.strip_prefix('@') {
            Some(qp) => self.read_request_file(qp),
            None => {
                use base64::Engine;
                base64::engine::general_purpose::STANDARD
                    .decode(payload)
                    .map_err(|_| ())
            }
        };
        let (run, status, out) = match body {
            Ok(body) => match AssertUnwindSafe(self.dispatch(&body)).catch_unwind().await {
                Ok(r) => r,
                Err(_) => (None, "err".into(), "tn-tool: internal error\n".into()),
            },
            Err(()) => (None, "exit 2".into(), "tn-tool: bad request\n".into()),
        };
        let mut data = status.into_bytes();
        data.push(b'\n');
        data.extend_from_slice(out.as_bytes());
        // bound how long we wait for tn-tool to open its reply FIFO: the bash command's
        // own cancellation (a killed tn-tool never opens it), and CLOSE_GRACE after close
        let own_end = async {
            match &run {
                Some(r) => r.cancel.cancelled().await,
                None => tokio::time::sleep(ORPHAN_REPLY_WAIT).await,
            }
        };
        let closed_end = async {
            self.closed.cancelled().await;
            tokio::time::sleep(CLOSE_GRACE).await;
        };
        tokio::select! {
            biased;
            _ = sys::write_reply(Path::new(reply_path), &data) => {}
            _ = own_end => {}
            _ = closed_end => {}
        }
    }

    /// A request file (the line was over 512 bytes): a regular file in the bridge dir.
    fn read_request_file(&self, qp: &str) -> Result<Vec<u8>, ()> {
        if !self.in_dir(qp, "q.") {
            return Err(());
        }
        let regular = std::fs::symlink_metadata(qp).is_ok_and(|m| m.file_type().is_file());
        if !regular {
            return Err(());
        }
        let body = std::fs::read(qp).map_err(|_| ());
        let _ = std::fs::remove_file(qp);
        body
    }

    /// Runs one request and returns the run it named (if any), the reply status line and
    /// the output.
    async fn dispatch(&self, body: &[u8]) -> Reply {
        // The script puts "args" last and its value raw (the model's text); split it
        // off so a malformed value is reported as such and not as a bad request.
        let mut s = String::from_utf8_lossy(body).into_owned();
        let mut raw_args: Option<String> = None;
        if let Some(i) = s.find(ARGS_KEY) {
            if s.ends_with('}') {
                raw_args = Some(s[i + ARGS_KEY.len()..s.len() - 1].to_string());
                s.truncate(i);
                s.push('}');
            }
        }
        let Some(env) = Envelope::parse(&s) else {
            return (None, "exit 2".into(), format!("{USAGE_LINE}\n"));
        };
        if self.closed.is_cancelled() {
            return (None, "err".into(), CLOSED_REPLY.into());
        }
        let run = lock(&self.runs).get(&env.run).cloned();
        let Some(run) = run else {
            return (
                None,
                "exit 2".into(),
                "tn-tool: no tool bridge in this shell\n".into(),
            );
        };
        let reply = |status: &str, out: String| (Some(run.clone()), status.to_string(), out);
        let unknown = || reply("exit 2", format!("tn-tool: unknown tool {}\n", env.name));
        match env.op.as_str() {
            "list" => {
                let mut out = String::new();
                for n in run.set.names().iter().filter(|n| n.starts_with(&env.name)) {
                    let desc = run.set.get(n).map(|t| t.description.as_str()).unwrap_or("");
                    out.push_str(&format!("{n} - {}\n", list_desc(desc)));
                }
                reply("ok", out)
            }
            "help" => match run.set.get(&env.name) {
                None => unknown(),
                Some(t) => reply(
                    "ok",
                    format!(
                        "{}\n{}\n{}\n",
                        t.name,
                        t.description,
                        compact_json(&t.input_schema)
                    ),
                ),
            },
            "call" => {
                let Some(tool) = run.set.get(&env.name) else {
                    return unknown();
                };
                let args = match raw_args {
                    None => Value::Object(Map::new()),
                    Some(raw) => match serde_json::from_str::<Value>(&raw) {
                        Err(e) => {
                            return reply(
                                "exit 2",
                                format!("tn-tool: invalid JSON arguments: {e}\n"),
                            );
                        }
                        Ok(v @ Value::Object(_)) => v,
                        Ok(_) => {
                            return reply(
                                "exit 2",
                                "tn-tool: invalid JSON arguments: not a JSON object\n".into(),
                            );
                        }
                    },
                };
                let res = self.call(&run, tool, args).await;
                if self.closed.is_cancelled() {
                    return reply("err", CLOSED_REPLY.into());
                }
                match res {
                    Err(Stop::Pending) => reply(
                        "exit 1",
                        format!(
                            "tn-tool: {} needs host input and cannot run from bash\n",
                            tool.name
                        ),
                    ),
                    Err(Stop::Hook(msg)) => {
                        reply("exit 1", format!("tn-tool: hook error: {msg}\n"))
                    }
                    Ok(res) => {
                        let is_error = res.is_error;
                        let out = with_part_lines(res.output, &run, res.parts);
                        reply(if is_error { "err" } else { "ok" }, out)
                    }
                }
            }
            _ => reply("exit 2", format!("{USAGE_LINE}\n")),
        }
    }

    /// Runs one bridged call the way the client loop runs a model tool call: BeforeTool
    /// (the host's permission gate: it may deny, answer or rewrite args), execute
    /// (ToolContext.call_id = the bridged id), AfterTool. Its id is PARENT.N and parent_id
    /// is the bash call id. It is cancelled with the bash command and by close. No tool
    /// metric is emitted.
    async fn call(
        &self,
        run: &BridgeRun,
        tool: &Tool,
        mut args: Value,
    ) -> Result<ToolResult, Stop> {
        let id = format!(
            "{}.{}",
            run.parent,
            self.seq.fetch_add(1, Ordering::SeqCst) + 1
        );
        let hooks = run.hooks.as_ref();
        if let Some(bt) = hooks.and_then(|h| h.before_tool.as_ref()) {
            let ov = bt(BeforeToolEvent {
                name: tool.name.clone(),
                args: args.clone(),
                id: id.clone(),
                parent_id: run.parent.clone(),
                turn: 0,
                hints: tool.hints,
            })
            .await
            .map_err(Stop::Hook)?;
            if let Some(ov) = ov {
                if let Some(r) = ov.result {
                    return Ok(r); // denied or answered by the gate; the tool does not run
                }
                if let Some(a) = ov.args {
                    args = a;
                }
            }
        }
        let ctx = run.cancel.child_token();
        let tctx = ToolContext {
            cancel: ctx.clone(),
            call_id: Some(id.clone()),
            ..Default::default()
        };
        let exec =
            AssertUnwindSafe(run.set.base.execute(&tool.name, args.clone(), tctx)).catch_unwind();
        tokio::pin!(exec);
        let first = tokio::select! {
            r = &mut exec => Some(r),
            _ = self.closed.cancelled() => None,
        };
        let outcome = match first {
            Some(r) => r,
            None => {
                // close cancels the in-flight call, then waits for the tool to return
                ctx.cancel();
                exec.await
            }
        };
        let res = outcome.unwrap_or_else(|p| {
            ToolResult::error(format!(
                "tool {} panicked: {}",
                tool.name,
                panic_text(p.as_ref())
            ))
        });
        if pending_of(&res).is_some() {
            return Err(Stop::Pending);
        }
        let mut res = res;
        if let Some(at) = hooks.and_then(|h| h.after_tool.as_ref()) {
            let ov = at(AfterToolEvent {
                name: tool.name.clone(),
                args,
                result: res.clone(),
                id,
                parent_id: run.parent.clone(),
                turn: 0,
            })
            .await
            .map_err(Stop::Hook)?;
            if let Some(r) = ov.and_then(|o| o.result) {
                res = r;
            }
        }
        Ok(res)
    }
}

fn panic_text(p: &(dyn std::any::Any + Send)) -> String {
    if let Some(s) = p.downcast_ref::<&str>() {
        (*s).to_string()
    } else if let Some(s) = p.downcast_ref::<String>() {
        s.clone()
    } else {
        "unknown panic".to_string()
    }
}

/// The fields of a request body the host reads.
struct Envelope {
    op: String,
    name: String,
    run: String,
}

impl Envelope {
    /// Like Go's json.Unmarshal into a struct of four strings: null is accepted (all
    /// empty), a non-string field value or a non-object is not.
    fn parse(s: &str) -> Option<Envelope> {
        let m = match serde_json::from_str::<Value>(s).ok()? {
            Value::Null => Map::new(),
            Value::Object(m) => m,
            _ => return None,
        };
        let field = |k: &str| -> Option<String> {
            match m.get(k) {
                None | Some(Value::Null) => Some(String::new()),
                Some(Value::String(s)) => Some(s.clone()),
                Some(_) => None,
            }
        };
        field("parent")?;
        Some(Envelope {
            op: field("op")?,
            name: field("name")?,
            run: field("run")?,
        })
    }
}

/// The first description line, trimmed, capped at 120 code points with "…" appended only
/// when cut.
pub(crate) fn list_desc(d: &str) -> String {
    let first = d.split('\n').next().unwrap_or("").trim();
    match first.char_indices().nth(120) {
        Some((i, _)) => format!("{}…", &first[..i]),
        None => first.to_string(),
    }
}

/// v as compact JSON with sorted keys and no HTML escaping; null (no schema) is {}.
pub(crate) fn compact_json(v: &Value) -> String {
    if v.is_null() {
        return "{}".into();
    }
    let mut out = String::new();
    write_json(v, &mut out);
    out
}

fn write_json(v: &Value, out: &mut String) {
    match v {
        Value::Object(m) => {
            let mut keys: Vec<&String> = m.keys().collect();
            keys.sort();
            out.push('{');
            for (i, k) in keys.into_iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                write_json_str(k, out);
                out.push(':');
                write_json(&m[k], out);
            }
            out.push('}');
        }
        Value::Array(a) => {
            out.push('[');
            for (i, x) in a.iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                write_json(x, out);
            }
            out.push(']');
        }
        Value::String(s) => write_json_str(s, out),
        Value::Number(n) => match n.as_f64() {
            // Go prints an integral float without ".0"
            Some(f) if n.is_f64() && f.fract() == 0.0 && f.abs() < 1e21 => {
                out.push_str(&format!("{f:.0}"))
            }
            _ => out.push_str(&n.to_string()),
        },
        other => out.push_str(&other.to_string()),
    }
}

/// serde_json's string escaping plus Go's: U+2028 and U+2029 are always escaped.
fn write_json_str(s: &str, out: &mut String) {
    let enc = serde_json::to_string(s).unwrap_or_else(|_| "\"\"".into());
    out.push_str(
        &enc.replace('\u{2028}', "\\u2028")
            .replace('\u{2029}', "\\u2029"),
    );
}

/// Appends one announcement line per saved non-text part after a bridged tool's text
/// output.
fn with_part_lines(mut out: String, run: &BridgeRun, parts: Vec<ContentPart>) -> String {
    let Some(save) = run.save.as_ref().filter(|_| !parts.is_empty()) else {
        return out;
    };
    let lines = save(parts);
    if lines.is_empty() {
        return out;
    }
    if !out.is_empty() && !out.ends_with('\n') {
        out.push('\n');
    }
    out.push_str(&lines.join("\n"));
    out.push('\n');
    out
}

/// The path made absolute and lexically clean ("//", "." and ".." folded), so a TMPDIR
/// like /tmp//x or a relative one cannot make every reply path fail the in_dir check.
fn absolute_clean(p: &Path) -> std::io::Result<PathBuf> {
    let abs = std::path::absolute(p)?;
    let mut out = PathBuf::new();
    for c in abs.components() {
        match c {
            Component::ParentDir => {
                out.pop();
            }
            Component::CurDir => {}
            other => out.push(other.as_os_str()),
        }
    }
    Ok(out)
}

/// The host end of tn-tool: a private directory holding the script and the request FIFO,
/// and a reader thread that serves requests until close.
pub(crate) struct Bridge {
    core: Arc<Core>,
    state: tokio::sync::Mutex<CloseState>,
}

struct CloseState {
    done: bool,
    /// Yields None once the reader thread and every handler have finished.
    inflight: Option<tokio::sync::mpsc::Receiver<()>>,
}

impl Bridge {
    /// Creates the private directory (0700, absolute, clean, under the OS temp dir) with
    /// the script (0700, named tn-tool) and the request FIFO (req, 0600), and starts the
    /// reader. Must be called inside a tokio runtime: handlers run on it.
    pub(crate) fn start(seq: Arc<AtomicI64>) -> std::io::Result<Arc<Bridge>> {
        let handle = tokio::runtime::Handle::try_current().map_err(|e| {
            std::io::Error::other(format!("tn-tool bridge needs a tokio runtime: {e}"))
        })?;
        let dir = sys::make_private_dir()?;
        let core = Arc::new(Core {
            dir: dir.clone(),
            runs: Arc::new(Mutex::new(HashMap::new())),
            seq,
            closed: CancellationToken::new(),
        });
        let started = (|| {
            sys::write_script(&dir.join("tn-tool"), TN_TOOL_SCRIPT)?;
            let fifo = sys::open_request_fifo(&dir.join("req"))?;
            let (tx, rx) = tokio::sync::mpsc::channel::<()>(1);
            let c = core.clone();
            std::thread::Builder::new()
                .name("toolnexus-bridge-reader".into())
                .spawn(move || {
                    sys::read_requests(fifo, &c.closed, DRAIN_WINDOW, |line| {
                        // the guard is dropped when the handler is done: close waits on it
                        let guard = tx.clone();
                        let c = c.clone();
                        handle.spawn(async move {
                            let _guard = guard;
                            c.handle(line).await;
                        });
                    });
                    drop(tx);
                })?;
            Ok::<_, std::io::Error>(rx)
        })();
        match started {
            Ok(rx) => Ok(Arc::new(Bridge {
                core,
                state: tokio::sync::Mutex::new(CloseState {
                    done: false,
                    inflight: Some(rx),
                }),
            })),
            Err(e) => {
                let _ = std::fs::remove_dir_all(&dir);
                Err(e)
            }
        }
    }

    /// The bridge directory (prepended to bash's PATH; TOOLNEXUS_BRIDGE).
    pub(crate) fn dir(&self) -> &Path {
        &self.core.dir
    }

    /// Registers one bash command and returns its run token (32 lowercase hex chars,
    /// TOOLNEXUS_RUN) and a guard that deregisters it when dropped. hooks are the
    /// caller's already-resolved hooks (None: bridged calls run ungated); cancel is the
    /// command's cancellation.
    pub(crate) fn enter(
        &self,
        cancel: CancellationToken,
        set: Arc<ToolSet>,
        parent: String,
        hooks: Option<Hooks>,
        save: Option<SaveFn>,
    ) -> (String, Leave) {
        let token = uuid::Uuid::new_v4().simple().to_string();
        let run = Arc::new(BridgeRun {
            cancel,
            set,
            parent,
            hooks,
            save,
        });
        lock(&self.core.runs).insert(token.clone(), run);
        let leave = Leave {
            runs: self.core.runs.clone(),
            token: token.clone(),
        };
        (token, leave)
    }

    /// Cancels in-flight calls, then atomically replaces the request FIFO with a symlink
    /// that cannot be opened (tn-tool/closed: a path through a regular file), so a
    /// tn-tool that has not opened req yet fails at once. Merely unlinking req is not
    /// enough: the script's redirection would create a regular file there, its write
    /// would succeed and it would wait forever on its reply FIFO. Lines already written
    /// are read for a short drain window and answered "bridge closed"; a writer that
    /// opened req earlier but writes after the host's end is closed gets EPIPE. Then every
    /// handler is waited for and the directory removed. Idempotent.
    pub(crate) async fn close(&self) -> std::io::Result<()> {
        let mut st = self.state.lock().await;
        if st.done {
            return Ok(());
        }
        st.done = true;
        self.core.closed.cancel();
        let req = self.core.dir.join("req");
        let tomb = self.core.dir.join("req.closed");
        let swapped =
            sys::symlink("tn-tool/closed", &tomb).and_then(|_| std::fs::rename(&tomb, &req));
        if swapped.is_err() {
            let _ = std::fs::remove_file(&req);
        }
        if let Some(rx) = st.inflight.as_mut() {
            while rx.recv().await.is_some() {}
        }
        st.inflight = None;
        let mut err = None;
        for _ in 0..3 {
            // a dying tn-tool may still be removing its reply FIFO
            match std::fs::remove_dir_all(&self.core.dir) {
                Ok(()) => return Ok(()),
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(()),
                Err(e) => err = Some(e),
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        Err(err.unwrap_or_else(|| std::io::Error::other("bridge dir not removed")))
    }

    /// The host side of one request without any pipe: (a registered run was named, status
    /// line, output).
    #[cfg(test)]
    pub(crate) async fn dispatch(&self, body: &[u8]) -> (bool, String, String) {
        let (run, status, out) = self.core.dispatch(body).await;
        (run.is_some(), status, out)
    }
}

impl Drop for Bridge {
    fn drop(&mut self) {
        // dropped without close: stop the reader and remove the directory, best effort
        if let Ok(st) = self.state.try_lock() {
            if !st.done {
                self.core.closed.cancel();
                let _ = std::fs::remove_dir_all(&self.core.dir);
            }
        }
    }
}

/// The platform layer: FIFOs, the reader loop and the reply write. Unix only.
#[cfg(unix)]
mod sys {
    use std::ffi::CString;
    use std::io;
    use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
    use std::os::unix::ffi::{OsStrExt, OsStringExt};
    use std::os::unix::fs::{FileTypeExt, OpenOptionsExt, PermissionsExt};
    use std::path::{Path, PathBuf};
    use std::time::{Duration, Instant};

    use tokio_util::sync::CancellationToken;

    /// The host's read end of the request FIFO.
    pub(super) type Fifo = OwnedFd;

    /// How often the reader looks up from poll to see whether close began.
    const POLL_SLICE_MS: libc::c_int = 25;

    /// A request line has no business being this long; a writer that never ends its
    /// line cannot make the reader grow without bound.
    const MAX_LINE: usize = 1 << 20;

    fn cstr(p: &Path) -> io::Result<CString> {
        CString::new(p.as_os_str().as_bytes())
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidInput, e))
    }

    fn errno() -> i32 {
        io::Error::last_os_error().raw_os_error().unwrap_or(0)
    }

    pub(super) fn symlink(target: &str, link: &Path) -> io::Result<()> {
        std::os::unix::fs::symlink(target, link)
    }

    /// A new private (0700) directory under the OS temp dir, absolute and clean.
    pub(super) fn make_private_dir() -> io::Result<PathBuf> {
        let tmp = super::absolute_clean(&std::env::temp_dir())?;
        let mut template = cstr(&tmp.join("toolnexus-freehand-XXXXXX"))?.into_bytes_with_nul();
        // SAFETY: template is a writable NUL-terminated buffer ending in XXXXXX.
        let p = unsafe { libc::mkdtemp(template.as_mut_ptr().cast()) };
        if p.is_null() {
            return Err(io::Error::last_os_error());
        }
        template.pop();
        let dir = PathBuf::from(std::ffi::OsString::from_vec(template));
        if let Err(e) = std::fs::set_permissions(&dir, std::fs::Permissions::from_mode(0o700)) {
            let _ = std::fs::remove_dir_all(&dir);
            return Err(e);
        }
        Ok(dir)
    }

    pub(super) fn write_script(path: &Path, script: &str) -> io::Result<()> {
        use std::io::Write;
        let mut f = std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o700)
            .open(path)?;
        f.write_all(script.as_bytes())?;
        drop(f);
        std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o700))
    }

    /// Makes the request FIFO and opens it read-write, so the reader never sees EOF
    /// between writers; non-blocking, so the reader polls it and never gets stuck in a
    /// read (a plain blocking open of a FIFO is what made close hang on macOS).
    pub(super) fn open_request_fifo(path: &Path) -> io::Result<Fifo> {
        let c = cstr(path)?;
        // SAFETY: c is a valid NUL-terminated path.
        if unsafe { libc::mkfifo(c.as_ptr(), 0o600) } != 0 {
            return Err(io::Error::last_os_error());
        }
        std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600))?;
        // SAFETY: as above; the returned fd is owned by us from here on.
        let fd = unsafe {
            libc::open(
                c.as_ptr(),
                libc::O_RDWR | libc::O_NONBLOCK | libc::O_CLOEXEC,
            )
        };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: fd is a fresh, open descriptor.
        Ok(unsafe { OwnedFd::from_raw_fd(fd) })
    }

    /// Reads request lines from the FIFO and hands each to on_line until close began and
    /// drain has passed (lines written before that are still served, so they get their
    /// "bridge closed"). Takes ownership of the FIFO and closes it on return.
    pub(super) fn read_requests(
        fifo: Fifo,
        closed: &CancellationToken,
        drain: Duration,
        mut on_line: impl FnMut(String),
    ) {
        let mut buf: Vec<u8> = Vec::new();
        let mut chunk = [0u8; 4096];
        let mut stop_at: Option<Instant> = None;
        loop {
            if stop_at.is_none() && closed.is_cancelled() {
                stop_at = Some(Instant::now() + drain);
            }
            if stop_at.is_some_and(|t| Instant::now() >= t) {
                return;
            }
            let mut pfd = libc::pollfd {
                fd: fifo.as_raw_fd(),
                events: libc::POLLIN,
                revents: 0,
            };
            // SAFETY: one valid pollfd.
            let rc = unsafe { libc::poll(&mut pfd, 1, POLL_SLICE_MS) };
            if rc < 0 {
                if errno() == libc::EINTR {
                    continue;
                }
                return;
            }
            if rc == 0 {
                continue;
            }
            loop {
                // SAFETY: chunk is a valid writable buffer of its length.
                let n =
                    unsafe { libc::read(fifo.as_raw_fd(), chunk.as_mut_ptr().cast(), chunk.len()) };
                if n > 0 {
                    buf.extend_from_slice(&chunk[..n as usize]);
                    while let Some(i) = buf.iter().position(|&b| b == b'\n') {
                        let line: Vec<u8> = buf.drain(..=i).take(i).collect();
                        on_line(String::from_utf8_lossy(&line).into_owned());
                    }
                    if buf.len() > MAX_LINE {
                        buf.clear();
                    }
                } else if n == 0 {
                    return;
                } else {
                    match errno() {
                        libc::EINTR => continue,
                        libc::EAGAIN => break,
                        _ => return,
                    }
                }
            }
        }
    }

    /// Removes the path when dropped, so a cancelled or killed tn-tool leaves nothing
    /// behind.
    struct RemoveOnDrop<'a>(&'a Path);

    impl Drop for RemoveOnDrop<'_> {
        fn drop(&mut self) {
            let _ = std::fs::remove_file(self.0);
        }
    }

    /// Opens tn-tool's reply FIFO without blocking (retrying until the script has opened
    /// its end: a killed tn-tool never does, so the caller bounds the wait by dropping
    /// this future) and writes the reply. The path is removed afterwards.
    pub(super) async fn write_reply(path: &Path, data: &[u8]) {
        let _remove = RemoveOnDrop(path);
        if !std::fs::symlink_metadata(path).is_ok_and(|m| m.file_type().is_fifo()) {
            return;
        }
        let Ok(c) = cstr(path) else { return };
        let mut delay = Duration::from_millis(1);
        let fd = loop {
            // SAFETY: c is a valid NUL-terminated path.
            let fd = unsafe {
                libc::open(
                    c.as_ptr(),
                    libc::O_WRONLY | libc::O_NONBLOCK | libc::O_CLOEXEC | libc::O_NOFOLLOW,
                )
            };
            if fd >= 0 {
                // SAFETY: fd is a fresh, open descriptor.
                break unsafe { OwnedFd::from_raw_fd(fd) };
            }
            let e = errno();
            if e != libc::ENXIO && e != libc::EINTR {
                return;
            }
            tokio::time::sleep(delay).await;
            if delay < Duration::from_millis(50) {
                delay *= 2;
            }
        };
        let (mut off, mut wait) = (0, Duration::from_millis(1));
        while off < data.len() {
            // SAFETY: the pointer and length describe the unwritten tail of data.
            let n = unsafe {
                libc::write(
                    fd.as_raw_fd(),
                    data[off..].as_ptr().cast(),
                    data.len() - off,
                )
            };
            if n >= 0 {
                off += n as usize;
                wait = Duration::from_millis(1);
                continue;
            }
            match errno() {
                libc::EINTR => {}
                libc::EAGAIN => {
                    // the pipe is full: tn-tool is still draining it
                    tokio::time::sleep(wait).await;
                    wait = (wait * 2).min(Duration::from_millis(10));
                }
                _ => return, // EPIPE: tn-tool is gone
            }
        }
    }
}

/// Windows and others: no named pipes here, so the bridge cannot start and the caller
/// falls back to the KeepTools surface. Unverified (not compiled on the dev machines).
#[cfg(not(unix))]
mod sys {
    use std::io;
    use std::path::{Path, PathBuf};
    use std::time::Duration;

    use tokio_util::sync::CancellationToken;

    pub(super) struct Fifo;

    fn unsupported<T>() -> io::Result<T> {
        Err(io::Error::new(
            io::ErrorKind::Unsupported,
            "the tn-tool bridge needs named pipes (unix only)",
        ))
    }

    pub(super) fn symlink(_target: &str, _link: &Path) -> io::Result<()> {
        unsupported()
    }
    pub(super) fn make_private_dir() -> io::Result<PathBuf> {
        unsupported()
    }
    pub(super) fn write_script(_path: &Path, _script: &str) -> io::Result<()> {
        unsupported()
    }
    pub(super) fn open_request_fifo(_path: &Path) -> io::Result<Fifo> {
        unsupported()
    }
    pub(super) fn read_requests(
        _fifo: Fifo,
        _closed: &CancellationToken,
        _drain: Duration,
        _on_line: impl FnMut(String),
    ) {
    }
    pub(super) async fn write_reply(_path: &Path, _data: &[u8]) {}
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::AtomicBool;
    use std::time::Instant;

    use serde_json::json;
    use sha2::{Digest, Sha256};

    use super::*;
    use crate::BuiltinsConfig;
    use crate::client::ToolOverride;
    use crate::harness::custom_tool;
    use crate::tool::{Request, ToolHints, ToolSource, pending};
    use crate::toolkit::{ToolkitOptions, create_toolkit};

    const FIXTURE: &str = concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../conformance/freehand/tn_tool.json"
    );
    const RUN_TOKEN: &str = "abcdef01";

    // ---------------------------------------------------------------- helpers

    fn scratch_dir(tag: &str) -> PathBuf {
        let p = absolute_clean(&std::env::temp_dir()).unwrap().join(format!(
            "fh-bridge-test-{tag}-{}",
            uuid::Uuid::new_v4().simple()
        ));
        std::fs::create_dir_all(&p).unwrap();
        p
    }

    async fn empty_toolkit() -> Toolkit {
        create_toolkit(ToolkitOptions {
            builtins: Some(BuiltinsConfig::off()),
            ..Default::default()
        })
        .await
        .unwrap()
    }

    /// A toolkit holding tools, and the bridged ToolSet over them.
    async fn kit(tools: Vec<Tool>) -> (Toolkit, Arc<ToolSet>) {
        let tk = empty_toolkit().await;
        tk.register(tools.clone());
        let set = Arc::new(ToolSet::new(&tk, tools));
        (tk, set)
    }

    async fn within<T>(secs: u64, what: &str, f: impl std::future::Future<Output = T>) -> T {
        tokio::time::timeout(Duration::from_secs(secs), f)
            .await
            .unwrap_or_else(|_| panic!("timed out ({secs}s): {what}"))
    }

    async fn until(what: &str, f: impl Fn() -> bool) {
        within(10, what, async {
            while !f() {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await
    }

    struct Out {
        code: i32,
        stdout: String,
        stderr: String,
    }

    /// Runs a shell command the way freehand's bash does: the bridge dir first on PATH,
    /// TOOLNEXUS_BRIDGE / TOOLNEXUS_CALL_ID / TOOLNEXUS_RUN set. tokio's process, never
    /// std's: a blocking wait would starve the handler on the current-thread runtime.
    async fn run_sh(b: &Bridge, token: &str, parent: &str, cmd: &str) -> Out {
        let path = format!(
            "{}:{}",
            b.dir().display(),
            std::env::var("PATH").unwrap_or_default()
        );
        let out = within(
            30,
            cmd,
            tokio::process::Command::new("sh")
                .arg("-c")
                .arg(cmd)
                .env("PATH", path)
                .env("TOOLNEXUS_BRIDGE", b.dir())
                .env("TOOLNEXUS_CALL_ID", parent)
                .env("TOOLNEXUS_RUN", token)
                .stdin(std::process::Stdio::null())
                .kill_on_drop(true)
                .output(),
        )
        .await
        .unwrap();
        Out {
            code: out.status.code().unwrap_or(-1),
            stdout: String::from_utf8_lossy(&out.stdout).into_owned(),
            stderr: String::from_utf8_lossy(&out.stderr).into_owned(),
        }
    }

    #[derive(Clone, Default)]
    struct Probe {
        started: Arc<AtomicBool>,
        cancelled: Arc<AtomicBool>,
        ran: Arc<Mutex<Vec<String>>>,
        call_ids: Arc<Mutex<Vec<String>>>,
    }

    impl Probe {
        fn did(&self, n: &str) -> bool {
            lock(&self.ran).iter().any(|r| r == n)
        }
    }

    fn tool(
        name: &str,
        desc: &str,
        schema: Value,
        f: impl Fn(Value, ToolContext) -> ToolResult + Send + Sync + 'static,
    ) -> Tool {
        let f = Arc::new(f);
        custom_tool(name, desc, schema, move |a, c| {
            let f = f.clone();
            async move { f(a, c) }
        })
    }

    /// The tools the end-to-end tests bridge.
    fn sample_tools(p: &Probe) -> Vec<Tool> {
        let mut v = Vec::new();
        let pr = p.clone();
        let mut read = tool(
            "files_read_file",
            "Read a file from the project.\nPaths are relative.",
            json!({"type": "object", "required": ["path"], "properties": {"path": {"type": "string", "description": "a <path> & more"}}}),
            move |a, _| {
                lock(&pr.ran).push("files_read_file".into());
                ToolResult::ok(format!("contents of {}", a["path"].as_str().unwrap_or("")))
            },
        );
        read.source = ToolSource::Mcp;
        read.hints = Some(ToolHints {
            read_only: true,
            ..Default::default()
        });
        v.push(read);
        let pr = p.clone();
        v.push(tool(
            "files_write_file",
            &"w".repeat(130),
            json!({"type": "object"}),
            move |_, _| {
                lock(&pr.ran).push("files_write_file".into());
                ToolResult::ok("written")
            },
        ));
        v.push(tool("files_fail", "Always fails.", Value::Null, |_, _| {
            ToolResult::error("boom: no such file")
        }));
        v.push(tool("files_len", "Length of data.", Value::Null, |a, _| {
            ToolResult::ok(a["data"].as_str().unwrap_or("").len().to_string())
        }));
        v.push(tool(
            "files_bin",
            "Binary-ish output.",
            Value::Null,
            |_, _| ToolResult::ok("a\u{0}b\u{1}\nno-newline"),
        ));
        v.push(tool("files_big", "Big output.", Value::Null, |_, _| {
            ToolResult::ok("0123456789".repeat(30_000))
        }));
        v.push(tool("files_boom", "Panics.", Value::Null, |_, _| {
            panic!("boom")
        }));
        v.push(tool("needs_login", "suspends", Value::Null, |_, _| {
            pending(Request {
                id: "r1".into(),
                kind: "authorization".into(),
                prompt: "log in".into(),
                ..Default::default()
            })
        }));
        let pr = p.clone();
        v.push(tool(
            "who",
            "records its call id",
            Value::Null,
            move |_, c| {
                lock(&pr.call_ids).push(c.call_id.clone().unwrap_or_default());
                ToolResult::ok("me")
            },
        ));
        v.push(tool(
            "hooked",
            "its BeforeTool fails",
            Value::Null,
            |_, _| ToolResult::ok("ran"),
        ));
        let pr = p.clone();
        v.push(custom_tool(
            "files_wait",
            "Blocks until cancelled.",
            Value::Null,
            move |_, c| {
                let pr = pr.clone();
                async move {
                    pr.started.store(true, Ordering::SeqCst);
                    tokio::select! {
                        _ = c.cancel.cancelled() => {
                            pr.cancelled.store(true, Ordering::SeqCst);
                            ToolResult::error("cancelled")
                        }
                        _ = tokio::time::sleep(Duration::from_secs(30)) => ToolResult::ok("late"),
                    }
                }
            },
        ));
        v
    }

    fn hook_before(
        f: impl Fn(BeforeToolEvent) -> Result<Option<ToolOverride>, String> + Send + Sync + 'static,
    ) -> crate::client::BeforeToolHook {
        Arc::new(move |ev| {
            let r = f(ev);
            Box::pin(async move { r })
        })
    }

    fn hook_after(
        f: impl Fn(AfterToolEvent) -> Result<Option<ToolOverride>, String> + Send + Sync + 'static,
    ) -> crate::client::AfterToolHook {
        Arc::new(move |ev| {
            let r = f(ev);
            Box::pin(async move { r })
        })
    }

    struct Rig {
        bridge: Arc<Bridge>,
        token: String,
        _leave: Leave,
        cancel: CancellationToken,
        probe: Probe,
    }

    async fn rig(hooks: Option<Hooks>) -> Rig {
        let probe = Probe::default();
        let (_tk, set) = kit(sample_tools(&probe)).await;
        let bridge = Bridge::start(Arc::new(AtomicI64::new(0))).unwrap();
        let cancel = CancellationToken::new();
        let (token, leave) = bridge.enter(cancel.clone(), set, "c1".into(), hooks, None);
        Rig {
            bridge,
            token,
            _leave: leave,
            cancel,
            probe,
        }
    }

    impl Rig {
        async fn sh(&self, cmd: &str) -> Out {
            run_sh(&self.bridge, &self.token, "c1", cmd).await
        }
    }

    // ------------------------------------------------------- fixture driver

    fn conf_tool(m: &Value) -> Tool {
        let res = m["result"].clone();
        let mut t = custom_tool(
            m["name"].as_str().unwrap_or(""),
            m["description"].as_str().unwrap_or(""),
            m.get("inputSchema").cloned().unwrap_or(Value::Null),
            move |args, ctx| {
                let res = res.clone();
                async move {
                    let flag = |k: &str| res[k].as_bool().unwrap_or(false);
                    if flag("panic") {
                        panic!("boom");
                    }
                    if flag("pending") {
                        return pending(Request {
                            id: "req-1".into(),
                            kind: "approval".into(),
                            prompt: "Need approval".into(),
                            ..Default::default()
                        });
                    }
                    let mut out = ToolResult {
                        output: res["output"].as_str().unwrap_or("").to_string(),
                        is_error: flag("isError"),
                        ..Default::default()
                    };
                    if flag("echoArgs") {
                        out.output = compact_json(&args);
                    }
                    if flag("echoCallId") {
                        out.output = ctx.call_id.clone().unwrap_or_default();
                    }
                    for p in res["parts"].as_array().into_iter().flatten() {
                        out.parts.push(ContentPart {
                            kind: p["type"].as_str().unwrap_or("").into(),
                            mime_type: p["mimeType"].as_str().unwrap_or("").into(),
                            data: p["dataBase64"].as_str().unwrap_or("").into(),
                            name: p["name"].as_str().unwrap_or("").into(),
                            ..Default::default()
                        });
                    }
                    out
                }
            },
        );
        if m["source"] == "mcp" {
            t.source = ToolSource::Mcp;
        }
        t
    }

    fn conf_hooks(h: &Value) -> Option<Hooks> {
        if !h.is_object() {
            return None;
        }
        let mut hooks = Hooks::default();
        if let Some(bt) = h.get("beforeTool").filter(|v| v.is_object()).cloned() {
            hooks.before_tool = Some(hook_before(move |ev| {
                if let Some(e) = bt["error"].as_str().filter(|e| !e.is_empty()) {
                    return Err(e.to_string());
                }
                if bt["describe"].as_bool().unwrap_or(false) {
                    return Ok(Some(ToolOverride {
                        result: Some(ToolResult::ok(format!(
                            "BeforeTool name={} id={} parent={} args={}",
                            ev.name,
                            ev.id,
                            ev.parent_id,
                            compact_json(&ev.args)
                        ))),
                        ..Default::default()
                    }));
                }
                if let Some(r) = bt.get("result").filter(|v| v.is_object()) {
                    return Ok(Some(ToolOverride {
                        result: Some(ToolResult {
                            output: r["output"].as_str().unwrap_or("").into(),
                            is_error: r["isError"].as_bool().unwrap_or(false),
                            ..Default::default()
                        }),
                        ..Default::default()
                    }));
                }
                if let Some(a) = bt.get("args").filter(|v| v.is_object()) {
                    return Ok(Some(ToolOverride {
                        args: Some(a.clone()),
                        ..Default::default()
                    }));
                }
                Ok(None)
            }));
        }
        if let Some(at) = h.get("afterTool").filter(|v| v.is_object()).cloned() {
            hooks.after_tool = Some(hook_after(move |_| {
                if let Some(e) = at["error"].as_str().filter(|e| !e.is_empty()) {
                    return Err(e.to_string());
                }
                match at["output"].as_str().filter(|o| !o.is_empty()) {
                    Some(o) => Ok(Some(ToolOverride {
                        result: Some(ToolResult::ok(o)),
                        ..Default::default()
                    })),
                    None => Ok(None),
                }
            }));
        }
        Some(hooks)
    }

    /// The fixture's part saver: blob name = sha256 hex of the bytes + the mime subtype.
    fn conf_save(state: PathBuf) -> SaveFn {
        Arc::new(move |parts| {
            use base64::Engine;
            let mut lines = Vec::new();
            for p in parts {
                if p.kind.is_empty() || p.kind == "text" {
                    continue;
                }
                let bytes = base64::engine::general_purpose::STANDARD
                    .decode(&p.data)
                    .unwrap();
                let hex: String = Sha256::digest(&bytes)
                    .iter()
                    .map(|b| format!("{b:02x}"))
                    .collect();
                let ext = p.mime_type.rsplit('/').next().unwrap_or("bin");
                let blobs = state.join("blobs");
                std::fs::create_dir_all(&blobs).unwrap();
                std::fs::write(blobs.join(format!("{hex}.{ext}")), &bytes).unwrap();
                lines.push(format!(
                    "[{} saved: {}/blobs/{hex}.{ext} {} {} bytes; add it to transcript.json to view it]",
                    p.kind,
                    state.display(),
                    p.mime_type,
                    bytes.len()
                ));
            }
            lines
        })
    }

    /// Hides the JSON parser's own error text, which no other runtime reproduces.
    fn norm_detail(s: &str) -> String {
        let re = regex::Regex::new(
            r"(not valid JSON: |an item is not a valid object: |invalid JSON arguments: )[^\n)]*",
        )
        .unwrap();
        re.replace_all(s, |c: &regex::Captures| {
            if c[0].ends_with("not a JSON object") {
                c[0].to_string()
            } else {
                format!("{}<DETAIL>", &c[1])
            }
        })
        .into_owned()
    }

    async fn conf_dispatch(input: &Value) -> Value {
        let tools: Vec<Tool> = input["tools"]
            .as_array()
            .into_iter()
            .flatten()
            .map(conf_tool)
            .collect();
        let tk = empty_toolkit().await;
        tk.register(tools.clone());
        let state = scratch_dir("state");
        // a detached bridge: the host side of a request, no pipe, no reader
        let bridge = Bridge {
            core: Arc::new(Core {
                dir: state.clone(),
                runs: Arc::new(Mutex::new(HashMap::new())),
                seq: Arc::new(AtomicI64::new(0)),
                closed: CancellationToken::new(),
            }),
            state: tokio::sync::Mutex::new(CloseState {
                done: false,
                inflight: None,
            }),
        };
        let parent = input["parent"].as_str().unwrap_or("").to_string();
        lock(&bridge.core.runs).insert(
            RUN_TOKEN.into(),
            Arc::new(BridgeRun {
                cancel: CancellationToken::new(),
                set: Arc::new(ToolSet::new(&tk, tools)),
                parent: parent.clone(),
                hooks: conf_hooks(&input["hooks"]),
                save: Some(conf_save(state.clone())),
            }),
        );
        if input["bridgeClosed"].as_bool().unwrap_or(false) {
            bridge.core.closed.cancel();
        }
        let body = match input["bodyRaw"].as_str().filter(|b| !b.is_empty()) {
            Some(b) => b.to_string(),
            None => {
                let req = &input["request"];
                let run = req["run"]
                    .as_str()
                    .filter(|r| !r.is_empty())
                    .unwrap_or(RUN_TOKEN);
                let mut b = format!(
                    r#"{{"op":"{}","parent":"{parent}","run":"{run}""#,
                    req["op"].as_str().unwrap_or("")
                );
                b.push_str(&format!(
                    r#","name":"{}""#,
                    req["name"].as_str().unwrap_or("")
                ));
                if let Some(a) = req["args"].as_str() {
                    b.push_str(&format!(r#","args":{a}"#));
                }
                b.push('}');
                b
            }
        };
        let (_, status, out) = bridge.dispatch(body.as_bytes()).await;
        let (code, stream) = match status.as_str() {
            "ok" => (0, "stdout"),
            "err" => (1, "stdout"),
            s => (
                s.strip_prefix("exit ")
                    .and_then(|n| n.parse().ok())
                    .unwrap_or(0),
                "stderr",
            ),
        };
        let out = norm_detail(&out.replace(state.to_str().unwrap(), "{STATE}"));
        let _ = std::fs::remove_dir_all(&state);
        json!({"status": status, "exitCode": code, "stream": stream, "output": out})
    }

    async fn conf_script_run(input: &Value) -> Value {
        let dir = scratch_dir("sh");
        let script = dir.join("tn-tool");
        sys::write_script(&script, TN_TOOL_SCRIPT).unwrap();
        let bridge_dir = dir.join("bridge");
        std::fs::create_dir(&bridge_dir).unwrap();
        let mut cmd = tokio::process::Command::new("sh");
        cmd.env_clear()
            .env("PATH", std::env::var("PATH").unwrap_or_default());
        match input["bridge"].as_str().unwrap_or("") {
            "fifo" => {
                let c = std::ffi::CString::new(bridge_dir.join("req").to_str().unwrap()).unwrap();
                assert_eq!(unsafe { libc::mkfifo(c.as_ptr(), 0o600) }, 0, "mkfifo");
                cmd.env("TOOLNEXUS_BRIDGE", &bridge_dir);
            }
            "nofifo" => {
                cmd.env("TOOLNEXUS_BRIDGE", &bridge_dir);
            }
            _ => {}
        }
        cmd.arg(&script);
        for a in input["args"].as_array().into_iter().flatten() {
            cmd.arg(a.as_str().unwrap());
        }
        let out = within(
            20,
            "script_run",
            cmd.stdin(std::process::Stdio::null())
                .kill_on_drop(true)
                .output(),
        )
        .await
        .unwrap();
        let _ = std::fs::remove_dir_all(&dir);
        json!({
            "exitCode": out.status.code().unwrap_or(-1),
            "stdout": String::from_utf8_lossy(&out.stdout),
            "stderr": String::from_utf8_lossy(&out.stderr),
        })
    }

    #[tokio::test]
    async fn conformance_tn_tool_fixture() {
        let doc: Value = serde_json::from_str(&std::fs::read_to_string(FIXTURE).unwrap()).unwrap();
        let mut stats: std::collections::BTreeMap<String, (usize, usize)> = Default::default();
        let mut failures = Vec::new();
        for case in doc["cases"].as_array().unwrap() {
            let (name, op) = (case["name"].as_str().unwrap(), case["op"].as_str().unwrap());
            let (input, expected) = (&case["input"], &case["expected"]);
            let ok = match op {
                "script" => expected.as_str() == Some(TN_TOOL_SCRIPT),
                "usage" => expected.as_str() == Some(USAGE_LINE),
                "list_desc" => {
                    expected.as_str()
                        == Some(list_desc(input["description"].as_str().unwrap_or("")).as_str())
                }
                "dispatch" => {
                    let got = conf_dispatch(input).await;
                    let mut want = expected.clone();
                    want["output"] = json!(norm_detail(expected["output"].as_str().unwrap_or("")));
                    if got != want {
                        failures.push(format!("{name}: got {got} want {want}"));
                    }
                    got == want
                }
                "script_run" => {
                    let got = conf_script_run(input).await;
                    if got != *expected {
                        failures.push(format!("{name}: got {got} want {expected}"));
                    }
                    got == *expected
                }
                other => panic!("unknown fixture op {other:?} (case {name:?})"),
            };
            if !ok && !failures.iter().any(|f| f.starts_with(name)) {
                failures.push(format!("{name} ({op}) failed"));
            }
            let e = stats.entry(op.to_string()).or_default();
            e.1 += 1;
            e.0 += usize::from(ok);
        }
        for (op, (pass, total)) in &stats {
            println!("tn_tool fixture op {op}: {pass}/{total}");
        }
        assert!(
            failures.is_empty(),
            "fixture failures:\n{}",
            failures.join("\n")
        );
    }

    // -------------------------------------------------------- unit pieces

    #[test]
    fn script_is_posix_sh_and_usage_line_is_pinned() {
        assert!(TN_TOOL_SCRIPT.starts_with("#!/bin/sh\n"));
        assert_eq!(
            USAGE_LINE,
            "tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]"
        );
    }

    #[test]
    fn compact_json_sorts_keys_without_html_escaping() {
        let v = json!({"b": [1, 2.0, {"z": null, "a": "<&>\u{2028}"}], "a": true});
        assert_eq!(
            compact_json(&v),
            "{\"a\":true,\"b\":[1,2,{\"a\":\"<&>\\u2028\",\"z\":null}]}"
        );
        assert_eq!(compact_json(&Value::Null), "{}");
    }

    #[test]
    fn absolute_clean_folds_dots_and_double_slashes() {
        assert_eq!(
            absolute_clean(Path::new("/a//b/./c/../d/")).unwrap(),
            PathBuf::from("/a/b/d")
        );
        assert!(absolute_clean(Path::new("rel/x")).unwrap().is_absolute());
    }

    #[tokio::test]
    async fn tool_set_first_duplicate_wins_and_names_sort_by_byte_order() {
        let tk = empty_toolkit().await;
        let t = |n: &str, d: &str| tool(n, d, Value::Null, |_, _| ToolResult::ok(""));
        let set = ToolSet::new(
            &tk,
            vec![t("b", "first"), t("a", "x"), t("B", "y"), t("b", "second")],
        );
        assert_eq!(set.names(), ["B", "a", "b"]);
        assert_eq!(set.len(), 3);
        assert_eq!(set.get("b").unwrap().description, "first");
    }

    // ------------------------------------------- end to end, real script

    #[tokio::test]
    async fn bridge_layout_is_private_and_close_removes_it() {
        use std::os::unix::fs::{FileTypeExt, PermissionsExt};
        let r = rig(None).await;
        let dir = r.bridge.dir().to_path_buf();
        assert!(dir.is_absolute() && absolute_clean(&dir).unwrap() == dir);
        assert!(
            dir.file_name()
                .unwrap()
                .to_string_lossy()
                .starts_with("toolnexus-freehand-")
        );
        let mode = |p: &Path| std::fs::metadata(p).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode(&dir), 0o700);
        assert_eq!(mode(&dir.join("tn-tool")), 0o700);
        assert_eq!(
            std::fs::read_to_string(dir.join("tn-tool")).unwrap(),
            TN_TOOL_SCRIPT
        );
        assert!(
            std::fs::symlink_metadata(dir.join("req"))
                .unwrap()
                .file_type()
                .is_fifo()
        );
        assert_eq!(mode(&dir.join("req")), 0o600);
        assert_eq!(r.token.len(), 32);
        assert!(
            r.token
                .chars()
                .all(|c| c.is_ascii_digit() || ('a'..='f').contains(&c))
        );
        let out = r.sh(r#"tn-tool call files_read_file '{"path":"x"}'"#).await;
        assert_eq!((out.code, out.stdout.as_str()), (0, "contents of x"));
        for _ in 0..3 {
            within(10, "close", r.bridge.close()).await.unwrap();
        }
        assert!(!dir.exists(), "dir left behind");
    }

    #[tokio::test]
    async fn list_help_call_and_exit_codes() {
        let r = rig(None).await;
        let want_list = format!(
            "files_big - Big output.\nfiles_bin - Binary-ish output.\nfiles_boom - Panics.\nfiles_fail - Always fails.\nfiles_len - Length of data.\n\
             files_read_file - Read a file from the project.\nfiles_wait - Blocks until cancelled.\nfiles_write_file - {}…\nhooked - its BeforeTool fails\n\
             needs_login - suspends\nwho - records its call id\n",
            "w".repeat(120)
        );
        assert_eq!(r.sh("tn-tool list").await.stdout, want_list);
        assert_eq!(
            r.sh("tn-tool list files_w").await.stdout,
            format!(
                "files_wait - Blocks until cancelled.\nfiles_write_file - {}…\n",
                "w".repeat(120)
            )
        );
        let help = r.sh("tn-tool help files_read_file").await;
        assert_eq!(
            help.stdout,
            "files_read_file\nRead a file from the project.\nPaths are relative.\n{\"properties\":{\"path\":{\"description\":\"a <path> & more\",\"type\":\"string\"}},\"required\":[\"path\"],\"type\":\"object\"}\n"
        );
        assert_eq!(
            r.sh("tn-tool help files_fail").await.stdout,
            "files_fail\nAlways fails.\n{}\n"
        );
        let bin = r.sh("tn-tool call files_bin | od -An -c | tr -s ' '").await;
        assert!(
            bin.stdout.contains("\\0") && bin.stdout.contains("n o - n e w l i n e"),
            "{}",
            bin.stdout
        );
        let cases = [
            (
                r#"tn-tool call nope 2>&1 >/dev/null; echo "rc=$?""#,
                "tn-tool: unknown tool nope\nrc=2\n",
            ),
            (
                r#"tn-tool call files_fail; echo " rc=$?""#,
                "boom: no such file rc=1\n",
            ),
            (
                r#"tn-tool 2>&1; echo "rc=$?""#,
                "tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]\nrc=2\n",
            ),
            (
                r#"tn-tool help nope 2>&1; echo "rc=$?""#,
                "tn-tool: unknown tool nope\nrc=2\n",
            ),
            (
                r#"tn-tool call files_read_file '[1]' 2>&1; echo "rc=$?""#,
                "tn-tool: invalid JSON arguments: not a JSON object\nrc=2\n",
            ),
            (
                r#"tn-tool call 'a"b' 2>&1; echo "rc=$?""#,
                "tn-tool: unknown tool a\"b\nrc=2\n",
            ),
            (
                r#"tn-tool call files_boom 2>&1; echo " rc=$?""#,
                "tool files_boom panicked: boom rc=1\n",
            ),
            (
                r#"tn-tool call files_read_file '{"path":' 2>&1; echo "rc=$?""#,
                "<json>",
            ),
        ];
        for (cmd, want) in cases {
            let got = r.sh(cmd).await.stdout;
            if want == "<json>" {
                assert!(
                    got.starts_with("tn-tool: invalid JSON arguments: ")
                        && got.ends_with("\nrc=2\n"),
                    "{got:?}"
                );
            } else {
                assert_eq!(got, want, "{cmd}");
            }
        }
    }

    #[tokio::test]
    async fn unregistered_run_token_and_deregistration() {
        let r = rig(None).await;
        let out = run_sh(&r.bridge, "deadbeef", "c1", "tn-tool list 2>&1; echo rc=$?").await;
        assert_eq!(out.stdout, "tn-tool: no tool bridge in this shell\nrc=2\n");
        let b = r.bridge.clone();
        let tok = r.token.clone();
        drop(r._leave);
        let out = run_sh(&b, &tok, "c1", "tn-tool list 2>&1; echo rc=$?").await;
        assert_eq!(out.stdout, "tn-tool: no tool bridge in this shell\nrc=2\n");
        within(10, "close", b.close()).await.unwrap();
    }

    #[tokio::test]
    async fn large_request_goes_through_a_file_and_leaves_nothing() {
        let r = rig(None).await;
        let big = "x".repeat(10_000);
        let out = r
            .sh(&format!(r#"tn-tool call files_len '{{"data":"{big}"}}'"#))
            .await;
        assert_eq!(out.stdout, "10000");
        assert_eq!(
            r.sh(r#"ls "$TOOLNEXUS_BRIDGE""#).await.stdout,
            "req\ntn-tool\n"
        );
    }

    #[tokio::test]
    async fn large_reply_arrives_whole() {
        let r = rig(None).await;
        let out = r.sh("tn-tool call files_big | wc -c").await;
        assert_eq!(out.stdout.trim(), "300000");
        let out = r.sh("tn-tool call files_big | cksum").await;
        let want = r.sh("printf '%s' \"$(i=0; while [ $i -lt 30000 ]; do printf 0123456789; i=$((i+1)); done)\" | cksum").await;
        assert_eq!(out.stdout, want.stdout);
    }

    #[tokio::test]
    async fn concurrent_calls_each_get_their_own_reply() {
        let r = rig(None).await;
        let futs = (0..12).map(|i| {
            let r = &r;
            async move {
                let out = r
                    .sh(&format!(
                        r#"tn-tool call files_read_file '{{"path":"p{i}"}}'"#
                    ))
                    .await;
                (i, out.stdout)
            }
        });
        for (i, got) in futures_util::future::join_all(futs).await {
            assert_eq!(got, format!("contents of p{i}"));
        }
    }

    #[tokio::test]
    async fn concurrent_runs_see_their_own_toolkit() {
        let bridge = Bridge::start(Arc::new(AtomicI64::new(0))).unwrap();
        let mut runs = Vec::new();
        for name in ["alpha", "beta"] {
            let n = name.to_string();
            let t = tool(name, name, Value::Null, move |_, _| {
                ToolResult::ok(format!("I am {n}"))
            });
            let (_tk, set) = kit(vec![t]).await;
            let (tok, leave) = bridge.enter(
                CancellationToken::new(),
                set,
                format!("call-{name}"),
                None,
                None,
            );
            runs.push((name, tok, leave));
        }
        let futs = (0..4).flat_map(|_| {
            runs.iter().map(|(name, tok, _)| {
                let b = bridge.clone();
                async move {
                    let out = run_sh(
                        &b,
                        tok,
                        &format!("call-{name}"),
                        &format!("tn-tool list; tn-tool call {name}"),
                    )
                    .await;
                    (*name, out.stdout)
                }
            })
        });
        for (name, got) in futures_util::future::join_all(futs).await {
            assert_eq!(got, format!("{name} - {name}\nI am {name}"));
        }
        within(10, "close", bridge.close()).await.unwrap();
    }

    #[tokio::test]
    async fn hooks_see_parent_ids_and_hints_and_can_deny_rewrite_and_fail() {
        let before_seen = Arc::new(Mutex::new(Vec::<BeforeToolEvent>::new()));
        let after_seen = Arc::new(Mutex::new(Vec::<AfterToolEvent>::new()));
        let (bs, as_) = (before_seen.clone(), after_seen.clone());
        let hooks = Hooks {
            before_tool: Some(hook_before(move |ev| {
                lock(&bs).push(ev.clone());
                match ev.name.as_str() {
                    "files_read_file" => Ok(Some(ToolOverride {
                        result: Some(ToolResult::error("denied by policy")),
                        ..Default::default()
                    })),
                    "files_len" => Ok(Some(ToolOverride {
                        args: Some(json!({"data": "four"})),
                        ..Default::default()
                    })),
                    "hooked" => Err("policy store down".into()),
                    _ => Ok(None),
                }
            })),
            after_tool: Some(hook_after(move |ev| {
                lock(&as_).push(ev.clone());
                if ev.name == "files_write_file" {
                    return Ok(Some(ToolOverride {
                        result: Some(ToolResult::ok("rewritten by AfterTool")),
                        ..Default::default()
                    }));
                }
                if ev.name == "files_bin" {
                    return Err("audit log down".into());
                }
                Ok(None)
            })),
            ..Default::default()
        };
        let r = rig(Some(hooks)).await;
        let got = r
            .sh(r#"tn-tool call files_read_file '{"path":"todo.md"}'; echo " rc=$?""#)
            .await
            .stdout;
        assert_eq!(got, "denied by policy rc=1\n");
        assert!(
            !r.probe.did("files_read_file"),
            "a denied tool must not run"
        );
        assert_eq!(
            r.sh(r#"tn-tool call files_write_file; echo " rc=$?""#)
                .await
                .stdout,
            "rewritten by AfterTool rc=0\n"
        );
        assert_eq!(
            r.sh(r#"tn-tool call files_len '{"data":"x"}'"#)
                .await
                .stdout,
            "4"
        );
        assert_eq!(
            r.sh(r#"tn-tool call hooked 2>&1; echo "rc=$?""#)
                .await
                .stdout,
            "tn-tool: hook error: policy store down\nrc=1\n"
        );
        assert_eq!(
            r.sh(r#"tn-tool call files_bin 2>&1; echo "rc=$?""#)
                .await
                .stdout,
            "tn-tool: hook error: audit log down\nrc=1\n"
        );
        let b = lock(&before_seen);
        let ids: Vec<_> = b.iter().map(|e| (e.name.as_str(), e.id.as_str())).collect();
        assert_eq!(
            ids,
            [
                ("files_read_file", "c1.1"),
                ("files_write_file", "c1.2"),
                ("files_len", "c1.3"),
                ("hooked", "c1.4"),
                ("files_bin", "c1.5")
            ]
        );
        assert!(b.iter().all(|e| e.parent_id == "c1" && e.turn == 0));
        assert!(
            b[0].hints.is_some_and(|h| h.read_only),
            "the gate must see the bridged tool's hints"
        );
        assert_eq!(b[0].args, json!({"path": "todo.md"}));
        let a = lock(&after_seen);
        let names: Vec<_> = a.iter().map(|e| e.name.as_str()).collect();
        assert_eq!(
            names,
            ["files_write_file", "files_len", "files_bin"],
            "no AfterTool after a deny or a BeforeTool error"
        );
        assert_eq!(
            a[1].args,
            json!({"data": "four"}),
            "AfterTool sees the rewritten args"
        );
        assert!(a.iter().all(|e| e.parent_id == "c1"));
    }

    #[tokio::test]
    async fn pending_result_skips_after_tool_and_call_ids_number_per_bridge() {
        let after = Arc::new(Mutex::new(Vec::<String>::new()));
        let a2 = after.clone();
        let hooks = Hooks {
            after_tool: Some(hook_after(move |ev| {
                lock(&a2).push(ev.name);
                Ok(None)
            })),
            ..Default::default()
        };
        let r = rig(Some(hooks)).await;
        let got = r
            .sh(r#"tn-tool call needs_login 2>&1; echo "rc=$?""#)
            .await
            .stdout;
        assert_eq!(
            got,
            "tn-tool: needs_login needs host input and cannot run from bash\nrc=1\n"
        );
        assert_eq!(r.sh("tn-tool call who").await.stdout, "me");
        assert_eq!(
            *lock(&r.probe.call_ids),
            ["c1.2"],
            "the tool sees the bridged id"
        );
        assert_eq!(*lock(&after), ["who"]);
    }

    #[tokio::test]
    async fn ungated_without_hooks_and_a_panicking_tool_is_an_error_result() {
        let r = rig(None).await;
        let out = r.sh("tn-tool call files_boom").await;
        assert_eq!(
            (out.code, out.stdout.as_str()),
            (1, "tool files_boom panicked: boom")
        );
        assert_eq!(r.sh("tn-tool call files_fail").await.code, 1);
        // the bridge is still serving
        assert_eq!(r.sh("tn-tool call who").await.stdout, "me");
    }

    #[tokio::test]
    async fn cancelling_the_command_cancels_the_in_flight_call() {
        let r = rig(None).await;
        let probe = r.probe.clone();
        let cancel = r.cancel.clone();
        let canceller = async move {
            until("the call to start", || probe.started.load(Ordering::SeqCst)).await;
            cancel.cancel();
        };
        let (out, ()) = tokio::join!(r.sh(r#"tn-tool call files_wait; echo " rc=$?""#), canceller);
        assert!(r.probe.cancelled.load(Ordering::SeqCst));
        assert_eq!(out.stdout, "cancelled rc=1\n");
    }

    #[tokio::test]
    async fn close_with_a_tn_tool_blocked_is_prompt_and_tells_it_so() {
        let r = rig(None).await;
        let (probe, bridge) = (r.probe.clone(), r.bridge.clone());
        let closer = async move {
            until("the call to start", || probe.started.load(Ordering::SeqCst)).await;
            let t = Instant::now();
            within(10, "close", bridge.close()).await.unwrap();
            assert!(
                t.elapsed() < Duration::from_secs(3),
                "close took {:?}",
                t.elapsed()
            );
        };
        let (out, ()) = tokio::join!(r.sh(r#"tn-tool call files_wait; echo " rc=$?""#), closer);
        assert!(
            r.probe.cancelled.load(Ordering::SeqCst),
            "close must cancel the call"
        );
        assert_eq!(out.stdout, "tn-tool: bridge closed\n rc=1\n");
        assert!(!r.bridge.dir().exists());
        // later commands fail at once, never hang or succeed
        let out = r.sh(r#"tn-tool list 2>&1; echo "rc=$?""#).await;
        assert!(
            out.stdout.contains("rc=") && !out.stdout.ends_with("rc=0\n"),
            "{}",
            out.stdout
        );
    }

    #[tokio::test]
    async fn tn_tool_racing_close_exits_promptly() {
        // close swept across the whole life of one tn-tool call (bash start, sleep, the
        // script's mkfifo/base64/write/read): a fixed set of delays once missed a window
        let mut delays = vec![0u64, 300];
        delays.extend((80..=180).step_by(5));
        for delay in delays {
            let r = rig(None).await;
            let t = Instant::now();
            let closer = async {
                tokio::time::sleep(Duration::from_millis(delay)).await;
                within(10, "close", r.bridge.close()).await.unwrap();
            };
            let (out, ()) = tokio::join!(
                r.sh(r#"sleep 0.1; tn-tool list >/dev/null 2>&1; echo "rc=$?""#),
                closer
            );
            // generous: macOS can stall every process start for seconds; a lost request hangs for good
            assert!(
                t.elapsed() < Duration::from_secs(20),
                "delay {delay}: took {:?}",
                t.elapsed()
            );
            assert!(
                out.stdout.starts_with("rc=") || out.stdout.contains("Killed") || out.code != 0,
                "delay {delay}: {:?} / {:?}",
                out.stdout,
                out.stderr
            );
        }
    }

    #[tokio::test]
    async fn garbage_request_lines_never_wedge_the_reader() {
        let r = rig(None).await;
        // lines that name no reply path we may write to are dropped without an answer
        let junk = r#"
            req=$TOOLNEXUS_BRIDGE/req
            printf 'garbage with no tab\n' > $req
            printf '\n' > $req
            printf '/etc/passwd\tAAAA\n' > $req
            printf '%s/../r.x.1\tAAAA\n' "$TOOLNEXUS_BRIDGE" > $req
            printf '%s/sub/r.x.1\tAAAA\n' "$TOOLNEXUS_BRIDGE" > $req
            printf '\377\376\tbinary\n' > $req
        "#;
        assert_eq!(r.sh(junk).await.code, 0);
        // bad payloads from a valid reply path are answered "bad request"
        for payload in ["!!!not-base64!!!", "@/etc/passwd", "@/nonexistent/q.1"] {
            let cmd = format!(
                r#"r=$TOOLNEXUS_BRIDGE/r.t.1; mkfifo $r; printf '%s\t%s\n' "$r" '{payload}' > $TOOLNEXUS_BRIDGE/req; cat $r"#
            );
            assert_eq!(
                r.sh(&cmd).await.stdout,
                "exit 2\ntn-tool: bad request\n",
                "{payload}"
            );
        }
        // a base64 body that is not a request answers usage
        let cmd = r#"r=$TOOLNEXUS_BRIDGE/r.t.2; mkfifo $r; b=$(printf '%s' 'not json' | base64); printf '%s\t%s\n' "$r" "$b" > $TOOLNEXUS_BRIDGE/req; cat $r"#;
        assert_eq!(r.sh(cmd).await.stdout, format!("exit 2\n{USAGE_LINE}\n"));
        // and a request file that is a symlink is refused
        let cmd = r#"r=$TOOLNEXUS_BRIDGE/r.t.3; q=$TOOLNEXUS_BRIDGE/q.t.3; mkfifo $r; ln -s /etc/passwd $q; printf '%s\t@%s\n' "$r" "$q" > $TOOLNEXUS_BRIDGE/req; cat $r"#;
        assert_eq!(r.sh(cmd).await.stdout, "exit 2\ntn-tool: bad request\n");
        // the bridge still serves
        assert_eq!(r.sh("tn-tool call who").await.stdout, "me");
        within(10, "close", r.bridge.close()).await.unwrap();
    }

    #[tokio::test]
    async fn dispatch_after_close_answers_bridge_closed() {
        let r = rig(None).await;
        within(10, "close", r.bridge.close()).await.unwrap();
        let body = format!(
            r#"{{"op":"call","parent":"c1","run":"{}","name":"who","args":{{}}}}"#,
            r.token
        );
        let (named, status, out) = r.bridge.dispatch(body.as_bytes()).await;
        assert!(
            (named, status.as_str(), out.as_str()) == (false, "err", "tn-tool: bridge closed\n")
        );
    }

    #[tokio::test]
    async fn start_outside_a_runtime_is_an_error() {
        let seq = Arc::new(AtomicI64::new(0));
        let res = std::thread::spawn(move || Bridge::start(seq).map(|_| ()))
            .join()
            .unwrap();
        assert!(res.is_err());
    }
}
