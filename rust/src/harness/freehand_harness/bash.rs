//! The default surface's `bash` tool (SPEC §8D "bash"). Mirrors
//! `golang/harness/freehand/bash.go` and `shell_unix.go`.

use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::{Value, json};
use tokio::process::Command;

use super::bridge::{Bridge, SaveFn, ToolSet};
use super::state::RunState;
use super::{DEFAULT_TIMEOUT_S, DEFAULT_TOOL_OUTPUT_MAX_CHARS, Shared};
use crate::client::Hooks;
use crate::tool::{Tool, ToolContext, ToolResult};

/// The freehand bash tool's description.
pub const BASH_DESCRIPTION: &str = "Run a shell command; returns its combined stdout and stderr, then a line [exit N, S.Ss] (or [killed after Ts timeout]). Set timeout_s for a slow command; for a long job run nohup CMD > LOG 2>&1 & and read LOG later.";

/// Everything one run's bash tool needs.
pub(crate) struct BashParts {
    pub shared: Arc<Shared>,
    pub state: Option<Arc<RunState>>,
    pub bridge: Option<(Arc<Bridge>, Arc<ToolSet>)>,
    pub hooks: Option<Hooks>,
}

/// The bash tool of a run. With a bridge and a non-empty set, every command gets the
/// tn-tool directory on PATH (prepended in the command itself too, since a login
/// shell's profile may reset PATH) and TOOLNEXUS_BRIDGE/_CALL_ID/_RUN in its env.
pub(crate) fn bash_tool(p: BashParts) -> Tool {
    let p = Arc::new(p);
    super::super::custom_tool(
        "bash",
        BASH_DESCRIPTION,
        json!({"type": "object", "required": ["command"], "properties": {
            "command": {"type": "string", "description": "the command line, run by bash -lc"},
            "timeout_s": {"type": "integer", "description": "seconds before the command is killed (default 120)"}}}),
        move |args: Value, ctx: ToolContext| {
            let p = p.clone();
            async move { run_bash(&p, args, ctx).await }
        },
    )
}

fn number_arg(args: &Value, key: &str) -> Option<f64> {
    match args.get(key)? {
        Value::Number(n) => n.as_f64(),
        Value::String(s) => s.trim().parse::<f64>().ok(),
        _ => None,
    }
}

async fn run_bash(p: &BashParts, args: Value, ctx: ToolContext) -> ToolResult {
    let o = &p.shared.o;
    let mut secs: i64 = if o.default_timeout_s <= 0 {
        DEFAULT_TIMEOUT_S
    } else {
        o.default_timeout_s
    };
    if let Some(v) = number_arg(&args, "timeout_s").filter(|v| *v > 0.0) {
        secs = v as i64;
    } else if let Some(v) = number_arg(&args, "timeout_seconds").filter(|v| *v > 0.0) {
        secs = v as i64;
    }
    let command = match args.get("command") {
        Some(Value::String(s)) => s.clone(),
        None | Some(Value::Null) => "<nil>".to_string(),
        Some(other) => other.to_string(),
    };
    let shell = &p.shared.shell;
    let mut command = command;
    let mut env: Vec<(String, String)> = filter_env(std::env::vars().collect(), &o.exclude_env);
    // the bridged calls' cancellation: the run's (the tool's), ended on timeout too
    let call_cancel = ctx.cancel.child_token();
    let mut _leave = None;
    if let Some((br, set)) = &p.bridge {
        let call_id = ctx
            .call_id
            .clone()
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| "bash".into());
        let save: Option<SaveFn> = p.state.as_ref().map(|st| {
            let st = st.clone();
            let f: SaveFn = Arc::new(move |parts| st.save_tool_parts(&parts));
            f
        });
        let (token, leave) = br.enter(
            call_cancel.clone(),
            set.clone(),
            call_id.clone(),
            p.hooks.clone(),
            save,
        );
        _leave = Some(leave);
        let dir = br.dir().to_string_lossy().into_owned();
        let old_path = std::env::var("PATH").unwrap_or_default();
        env.retain(|(k, _)| {
            !matches!(
                k.as_str(),
                "TOOLNEXUS_BRIDGE" | "TOOLNEXUS_CALL_ID" | "TOOLNEXUS_RUN" | "PATH"
            )
        });
        env.push(("TOOLNEXUS_BRIDGE".into(), dir.clone()));
        env.push(("TOOLNEXUS_CALL_ID".into(), call_id));
        env.push(("TOOLNEXUS_RUN".into(), token));
        env.push(("PATH".into(), format!("{dir}:{old_path}")));
        if posix_shell(&shell[0]) {
            command = format!("PATH=\"$TOOLNEXUS_BRIDGE:$PATH\"; export PATH; {command}");
        }
    }
    let t0 = Instant::now();
    let run = run_process(shell, o.dir.as_deref(), &command, env, secs, &ctx.cancel).await;
    call_cancel.cancel();
    let elapsed = t0.elapsed();
    let (out, end) = match run {
        Ok(v) => v,
        Err(e) => {
            // could not start: Go's cmd.Run error with empty output
            return ToolResult::ok(bash_result(
                &format!("{e}"),
                limit(o.tool_output_max_chars),
                "",
                false,
                secs,
                -1,
                elapsed,
            ));
        }
    };
    let out_file = p
        .state
        .as_ref()
        .and_then(|st| st.save_output(&out))
        .map(|f| f.to_string_lossy().into_owned())
        .unwrap_or_default();
    let text = String::from_utf8_lossy(&out).into_owned();
    match end {
        End::Cancelled => ToolResult::error(format!("{text}\n[cancelled]")),
        End::Timeout => ToolResult::ok(bash_result(
            &text,
            limit(o.tool_output_max_chars),
            &out_file,
            true,
            secs,
            -1,
            elapsed,
        )),
        End::Exited(code) => ToolResult::ok(bash_result(
            &text,
            limit(o.tool_output_max_chars),
            &out_file,
            false,
            secs,
            code,
            elapsed,
        )),
    }
}

/// The cap in code points; 0 = no cap.
pub(crate) fn limit(n: i64) -> usize {
    match n {
        n if n < 0 => 0,
        0 => DEFAULT_TOOL_OUTPUT_MAX_CHARS as usize,
        n => n as usize,
    }
}

/// The bash tool's result text: the output cut by the cap, exactly one newline after a
/// non-empty body (so everything before the last "\n" is the output byte for byte), then
/// the tail line.
pub(crate) fn bash_result(
    out: &str,
    limit: usize,
    out_file: &str,
    timed_out: bool,
    secs: i64,
    code: i32,
    elapsed: Duration,
) -> String {
    let tail = if timed_out {
        format!("[killed after {secs}s timeout]")
    } else {
        format!("[exit {code}, {:.1}s]", elapsed.as_secs_f64())
    };
    let mut body = cap_output(out, limit, out_file);
    if !body.is_empty() {
        body.push('\n');
    }
    body + &tail
}

/// Keeps the first limit/2 and the last limit-limit/2 characters (code points) of an
/// output longer than limit, with a marker naming the file that holds all of it. limit 0
/// = no cap.
pub(crate) fn cap_output(out: &str, limit: usize, file: &str) -> String {
    if limit == 0 {
        return out.to_string();
    }
    let chars: Vec<char> = out.chars().collect();
    let n = chars.len();
    if n <= limit {
        return out.to_string();
    }
    let (head, tail) = (limit / 2, limit - limit / 2);
    let file = if file.is_empty() { "(not saved)" } else { file };
    let mut s: String = chars[..head].iter().collect();
    s.push_str(&format!(
        "\n…[{} chars truncated; full output: {file}]…\n",
        n - limit
    ));
    s.extend(chars[n - tail..].iter());
    s
}

/// Reports whether the shell runs POSIX sh syntax, so the PATH prefix may be put in front
/// of the command; any other shell gets the env PATH only.
pub(crate) fn posix_shell(prog: &str) -> bool {
    let base = Path::new(prog)
        .file_name()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_default();
    matches!(
        base.as_str(),
        "bash" | "sh" | "dash" | "zsh" | "ksh" | "ash" | "busybox"
    )
}

/// Drops the variables whose name matches a glob pattern (path.Match: `*`, `?`, `[..]`).
pub(crate) fn filter_env(env: Vec<(String, String)>, patterns: &[String]) -> Vec<(String, String)> {
    if patterns.is_empty() {
        return env;
    }
    env.into_iter()
        .filter(|(k, _)| !patterns.iter().any(|p| glob_match(p, k)))
        .collect()
}

/// path.Match for a name without separators.
pub(crate) fn glob_match(pat: &str, name: &str) -> bool {
    let p: Vec<char> = pat.chars().collect();
    let n: Vec<char> = name.chars().collect();
    fn m(p: &[char], n: &[char]) -> bool {
        let Some(&c) = p.first() else {
            return n.is_empty();
        };
        match c {
            '*' => {
                for i in 0..=n.len() {
                    if n[..i].contains(&'/') {
                        break;
                    }
                    if m(&p[1..], &n[i..]) {
                        return true;
                    }
                }
                false
            }
            '?' => !n.is_empty() && n[0] != '/' && m(&p[1..], &n[1..]),
            '[' => {
                let Some(&x) = n.first() else { return false };
                let mut i = 1;
                let neg = p.get(i) == Some(&'^');
                if neg {
                    i += 1;
                }
                let mut hit = false;
                let mut first = true;
                loop {
                    let Some(&lo) = p.get(i) else { return false };
                    if lo == ']' && !first {
                        i += 1;
                        break;
                    }
                    first = false;
                    let lo = if lo == '\\' {
                        i += 1;
                        match p.get(i) {
                            Some(&c) => c,
                            None => return false,
                        }
                    } else {
                        lo
                    };
                    i += 1;
                    let mut hi = lo;
                    if p.get(i) == Some(&'-') && p.get(i + 1).is_some_and(|c| *c != ']') {
                        hi = p[i + 1];
                        i += 2;
                    }
                    if lo <= x && x <= hi {
                        hit = true;
                    }
                }
                hit != neg && m(&p[i..], &n[1..])
            }
            '\\' => p.len() > 1 && !n.is_empty() && p[1] == n[0] && m(&p[2..], &n[1..]),
            c => !n.is_empty() && n[0] == c && m(&p[1..], &n[1..]),
        }
    }
    m(&p, &n)
}

pub(crate) enum End {
    Exited(i32),
    Timeout,
    Cancelled,
}

/// Runs `command` in its own process group with stdout and stderr on ONE pipe (so the
/// output is the interleaving a terminal would show), until it exits, `secs` pass or
/// `cancel` fires. The group is killed in the last two cases.
#[cfg(unix)]
pub(crate) async fn run_process(
    shell: &[String],
    dir: Option<&Path>,
    command: &str,
    env: Vec<(String, String)>,
    secs: i64,
    cancel: &tokio_util::sync::CancellationToken,
) -> std::io::Result<(Vec<u8>, End)> {
    use std::os::fd::{FromRawFd, OwnedFd};
    let mut fds = [0i32; 2];
    // SAFETY: pipe fills two fresh descriptors we then own.
    if unsafe { libc::pipe(fds.as_mut_ptr()) } != 0 {
        return Err(std::io::Error::last_os_error());
    }
    // SAFETY: both descriptors are fresh and owned here.
    let (rd, wr) = unsafe { (OwnedFd::from_raw_fd(fds[0]), OwnedFd::from_raw_fd(fds[1])) };
    let wr2 = wr.try_clone()?;
    let mut cmd = Command::new(&shell[0]);
    cmd.args(&shell[1..])
        .arg(command)
        .env_clear()
        .envs(env)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::from(wr))
        .stderr(std::process::Stdio::from(wr2))
        .kill_on_drop(true)
        .process_group(0);
    if let Some(d) = dir {
        cmd.current_dir(d);
    }
    let mut child = cmd.spawn()?;
    drop(cmd); // closes the parent's copies of the write end
    let pid = child.id();
    let out = Arc::new(Mutex::new(Vec::<u8>::new()));
    let done = Arc::new(AtomicBool::new(false));
    {
        let (out, done) = (out.clone(), done.clone());
        std::thread::spawn(move || {
            use std::io::Read;
            let mut f = std::fs::File::from(rd);
            let mut buf = [0u8; 8192];
            loop {
                match f.read(&mut buf) {
                    Ok(0) => break,
                    Ok(n) => out
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .extend_from_slice(&buf[..n]),
                    Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                    Err(_) => break,
                }
            }
            done.store(true, Ordering::SeqCst);
        });
    }
    enum Raw {
        Exited(std::io::Result<std::process::ExitStatus>),
        Timeout,
        Cancelled,
    }
    let raw = tokio::select! {
        r = child.wait() => Raw::Exited(r),
        _ = tokio::time::sleep(Duration::from_secs(secs.max(0) as u64)) => Raw::Timeout,
        _ = cancel.cancelled() => Raw::Cancelled,
    };
    if !matches!(raw, Raw::Exited(_)) {
        kill_group(pid);
        let _ = child.kill().await;
    }
    // the pipe closes when every holder is gone; a detached background job can keep it
    // open, so wait a bounded while for the rest of the output
    let deadline = Instant::now() + Duration::from_secs(2);
    while !done.load(Ordering::SeqCst) && Instant::now() < deadline {
        tokio::time::sleep(Duration::from_millis(5)).await;
    }
    let bytes = out.lock().unwrap_or_else(|e| e.into_inner()).clone();
    let end = match raw {
        Raw::Cancelled => End::Cancelled,
        Raw::Timeout => End::Timeout,
        Raw::Exited(Ok(s)) => End::Exited(exit_code(&s)),
        Raw::Exited(Err(_)) => End::Exited(-1),
    };
    Ok((bytes, end))
}

#[cfg(not(unix))]
pub(crate) async fn run_process(
    shell: &[String],
    dir: Option<&Path>,
    command: &str,
    env: Vec<(String, String)>,
    secs: i64,
    cancel: &tokio_util::sync::CancellationToken,
) -> std::io::Result<(Vec<u8>, End)> {
    let mut cmd = Command::new(&shell[0]);
    cmd.args(&shell[1..])
        .arg(command)
        .env_clear()
        .envs(env)
        .stdin(std::process::Stdio::null())
        .kill_on_drop(true);
    if let Some(d) = dir {
        cmd.current_dir(d);
    }
    let fut = cmd.output();
    tokio::select! {
        r = fut => { let o = r?; let mut b = o.stdout; b.extend(o.stderr); Ok((b, End::Exited(exit_code(&o.status)))) }
        _ = tokio::time::sleep(Duration::from_secs(secs.max(0) as u64)) => Ok((Vec::new(), End::Timeout)),
        _ = cancel.cancelled() => Ok((Vec::new(), End::Cancelled)),
    }
}

#[cfg(unix)]
pub(crate) fn kill_group(pid: Option<u32>) {
    if let Some(p) = pid {
        // SAFETY: SIGKILL to the shell's own process group (it was started with setpgid).
        unsafe { libc::kill(-(p as i32), libc::SIGKILL) };
    }
}

#[cfg(not(unix))]
pub(crate) fn kill_group(_pid: Option<u32>) {}

/// The command's exit code; a shell ended by signal N is 128+N, as a shell reports a killed child,
/// and -1 is an unknown end.
fn exit_code(s: &std::process::ExitStatus) -> i32 {
    #[cfg(unix)]
    {
        use std::os::unix::process::ExitStatusExt;
        if let Some(sig) = s.signal() {
            return 128 + sig;
        }
    }
    s.code().unwrap_or(-1)
}
