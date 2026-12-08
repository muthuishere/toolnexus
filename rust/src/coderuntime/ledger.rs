//! The process ledger (SPEC §8D.2): one JSON file per engine child, written before the
//! child runs its first script and removed when it is closed, so a file that outlives its
//! host marks a child that may need reaping. Mirrors `golang/coderuntime/ledger.go`.

use std::path::{Path, PathBuf};
use std::sync::OnceLock;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

/// The toolnexus state directory: `TOOLNEXUS_STATE_DIR`, else `XDG_STATE_HOME/toolnexus`,
/// else `~/Library/Application Support/toolnexus` (macOS), `%LOCALAPPDATA%\toolnexus`
/// (Windows), `~/.local/state/toolnexus`.
pub fn state_dir() -> PathBuf {
    if let Some(d) = std::env::var_os("TOOLNEXUS_STATE_DIR").filter(|d| !d.is_empty()) {
        return PathBuf::from(d);
    }
    if cfg!(windows) {
        if let Some(d) = std::env::var_os("LOCALAPPDATA").filter(|d| !d.is_empty()) {
            return PathBuf::from(d).join("toolnexus");
        }
    } else if let Some(d) = std::env::var_os("XDG_STATE_HOME").filter(|d| !d.is_empty()) {
        return PathBuf::from(d).join("toolnexus");
    }
    let home = std::env::var_os(if cfg!(windows) { "USERPROFILE" } else { "HOME" })
        .filter(|h| !h.is_empty())
        .map(PathBuf::from);
    let Some(home) = home else {
        return std::env::temp_dir().join("toolnexus");
    };
    if cfg!(target_os = "macos") {
        home.join("Library")
            .join("Application Support")
            .join("toolnexus")
    } else if cfg!(windows) {
        home.join("AppData").join("Local").join("toolnexus")
    } else {
        home.join(".local").join("state").join("toolnexus")
    }
}

/// Where the ledger keeps one JSON file per engine child (`None` ⇒ [`state_dir`]).
pub fn procs_dir(state: Option<&Path>) -> PathBuf {
    state
        .map(Path::to_path_buf)
        .unwrap_or_else(state_dir)
        .join("procs")
}

// -- time ------------------------------------------------------------------------------

fn days_from_civil(y: i64, m: i64, d: i64) -> i64 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let doy = (153 * (if m > 2 { m - 3 } else { m + 9 }) + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

fn civil_from_days(z: i64) -> (i64, i64, i64) {
    let z = z + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    (if m <= 2 { y + 1 } else { y }, m, d)
}

/// Unix seconds as RFC 3339 UTC (`2026-12-08T06:30:00Z`).
pub(crate) fn fmt_rfc3339(secs: i64) -> String {
    let (y, m, d) = civil_from_days(secs.div_euclid(86_400));
    let r = secs.rem_euclid(86_400);
    format!(
        "{y:04}-{m:02}-{d:02}T{:02}:{:02}:{:02}Z",
        r / 3600,
        r % 3600 / 60,
        r % 60
    )
}

/// Parses an RFC 3339 timestamp (`Z` or a numeric offset) to Unix seconds.
pub(crate) fn parse_rfc3339(s: &str) -> Option<i64> {
    let b = s.as_bytes();
    if b.len() < 20 || b[4] != b'-' || b[7] != b'-' || (b[10] != b'T' && b[10] != b't') {
        return None;
    }
    let n = |a: usize, z: usize| s.get(a..z)?.parse::<i64>().ok();
    let (y, mo, d, h, mi, se) = (
        n(0, 4)?,
        n(5, 7)?,
        n(8, 10)?,
        n(11, 13)?,
        n(14, 16)?,
        n(17, 19)?,
    );
    let mut i = 19;
    if b.get(i) == Some(&b'.') {
        i += 1;
        while b.get(i).is_some_and(u8::is_ascii_digit) {
            i += 1;
        }
    }
    let off = match b.get(i)? {
        b'Z' | b'z' => 0,
        sign @ (b'+' | b'-') => {
            let oh = n(i + 1, i + 3)?;
            let om = n(i + 4, i + 6)?;
            (oh * 3600 + om * 60) * if *sign == b'+' { 1 } else { -1 }
        }
        _ => return None,
    };
    Some(days_from_civil(y, mo, d) * 86_400 + h * 3600 + mi * 60 + se - off)
}

pub(crate) fn now_secs() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

pub(crate) fn now_rfc3339() -> String {
    fmt_rfc3339(now_secs())
}

// -- processes -------------------------------------------------------------------------

/// The OS start time of `pid`, normalised to RFC 3339 UTC, from `ps -o lstart=`
/// (LC_ALL=C; second resolution; the same call is used to record and to verify, so the
/// two always compare like for like).
#[cfg(unix)]
pub(crate) fn proc_start_time(pid: i64) -> Result<String, String> {
    let out = std::process::Command::new("ps")
        .args(["-o", "lstart=", "-p", &pid.to_string()])
        .env("LC_ALL", "C")
        .env("LANG", "C")
        .output()
        .map_err(|e| e.to_string())?;
    if !out.status.success() {
        return Err("no such process".into());
    }
    let text = String::from_utf8_lossy(&out.stdout);
    let s = text.split_whitespace().collect::<Vec<_>>().join(" ");
    if s.is_empty() {
        return Err("no such process".into());
    }
    Ok(parse_lstart(&s).map(fmt_rfc3339).unwrap_or(s))
}

/// `Mon Jan 2 15:04:05 2006` in the local zone to Unix seconds.
#[cfg(unix)]
fn parse_lstart(s: &str) -> Option<i64> {
    let f: Vec<&str> = s.split(' ').collect();
    if f.len() != 5 {
        return None;
    }
    const MONTHS: [&str; 12] = [
        "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
    ];
    let mon = MONTHS.iter().position(|m| *m == f[1])?;
    let mut hms = f[3].split(':').map(|x| x.parse::<i32>().ok());
    let (h, mi, se) = (hms.next()??, hms.next()??, hms.next()??);
    // SAFETY: tm is plain data; mktime only reads and normalises it.
    let t = unsafe {
        let mut tm: libc::tm = std::mem::zeroed();
        tm.tm_year = f[4].parse::<i32>().ok()? - 1900;
        tm.tm_mon = mon as i32;
        tm.tm_mday = f[2].parse().ok()?;
        tm.tm_hour = h;
        tm.tm_min = mi;
        tm.tm_sec = se;
        tm.tm_isdst = -1;
        libc::mktime(&mut tm)
    };
    (t != -1).then_some(t as i64)
}

#[cfg(not(unix))]
pub(crate) fn proc_start_time(_pid: i64) -> Result<String, String> {
    Err("process start time is not supported on this platform".into())
}

#[cfg(unix)]
pub(crate) fn pid_alive(pid: i64) -> bool {
    if pid <= 0 || pid > i32::MAX as i64 {
        return false;
    }
    // SAFETY: signal 0 only checks for existence and permission.
    let r = unsafe { libc::kill(pid as i32, 0) };
    r == 0 || std::io::Error::last_os_error().raw_os_error() == Some(libc::EPERM)
}

#[cfg(not(unix))]
pub(crate) fn pid_alive(_pid: i64) -> bool {
    false
}

#[cfg(unix)]
fn terminate(pid: i64) {
    // SAFETY: plain kill(2) on a pid the caller verified against its recorded start time.
    unsafe { libc::kill(pid as i32, libc::SIGTERM) };
}

#[cfg(unix)]
fn force_kill(pid: i64) {
    // SAFETY: as above.
    unsafe { libc::kill(pid as i32, libc::SIGKILL) };
}

#[cfg(not(unix))]
fn terminate(pid: i64) {
    let _ = std::process::Command::new("taskkill")
        .args(["/PID", &pid.to_string(), "/F"])
        .output();
}

#[cfg(not(unix))]
fn force_kill(pid: i64) {
    terminate(pid);
}

/// This process's OS start time in the same format as `procStart`.
pub(crate) fn host_started_at() -> String {
    static V: OnceLock<String> = OnceLock::new();
    V.get_or_init(|| proc_start_time(std::process::id() as i64).unwrap_or_default())
        .clone()
}

// -- entries ---------------------------------------------------------------------------

/// One ledger file: a runtime child this host started.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct Entry {
    pub pid: i64,
    #[serde(rename = "startedAt", default)]
    pub started_at: String,
    #[serde(rename = "procStart", default)]
    pub proc_start: String,
    #[serde(rename = "hostPid", default)]
    pub host_pid: i64,
    #[serde(rename = "hostStartedAt", default)]
    pub host_started_at: String,
    #[serde(default)]
    pub runtime: String,
    #[serde(rename = "runtimeVersion", default)]
    pub runtime_version: String,
    #[serde(rename = "sessionId", default)]
    pub session_id: String,
    #[serde(rename = "lastSeenAt", default)]
    pub last_seen_at: String,
}

/// A ledger entry plus what is true of it right now.
#[derive(Debug, Clone, Default, Serialize)]
pub struct ProcInfo {
    #[serde(flatten)]
    pub entry: Entry,
    #[serde(skip)]
    pub path: PathBuf,
    /// True for children of this very host process.
    pub current: bool,
    #[serde(rename = "hostAlive")]
    pub host_alive: bool,
    #[serde(rename = "childAlive")]
    pub child_alive: bool,
    /// True when the child's pid is live but its start time differs.
    #[serde(rename = "pidReused")]
    pub pid_reused: bool,
}

pub(crate) fn sanitize(s: &str) -> String {
    s.chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.') {
                c
            } else {
                '_'
            }
        })
        .collect()
}

pub(crate) fn entry_path(state: Option<&Path>, session_id: &str) -> PathBuf {
    procs_dir(state).join(format!("{}.json", sanitize(session_id)))
}

/// Writes `data` to a temp file in the same directory and renames it into place.
pub(crate) fn atomic_write(path: &Path, data: &[u8]) -> std::io::Result<()> {
    use std::sync::atomic::{AtomicU64, Ordering};
    static N: AtomicU64 = AtomicU64::new(0);
    let dir = path.parent().unwrap_or_else(|| Path::new("."));
    let tmp = dir.join(format!(
        ".tmp-{}-{}",
        std::process::id(),
        N.fetch_add(1, Ordering::Relaxed)
    ));
    let r = std::fs::write(&tmp, data).and_then(|_| {
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            std::fs::set_permissions(&tmp, std::fs::Permissions::from_mode(0o644))?;
        }
        std::fs::rename(&tmp, path)
    });
    if r.is_err() {
        let _ = std::fs::remove_file(&tmp);
    }
    r
}

pub(crate) fn write_entry(state: Option<&Path>, e: &Entry) -> std::io::Result<()> {
    std::fs::create_dir_all(procs_dir(state))?;
    let b = serde_json::to_vec_pretty(e).map_err(std::io::Error::other)?;
    atomic_write(&entry_path(state, &e.session_id), &b)
}

pub(crate) fn remove_entry(state: Option<&Path>, session_id: &str) {
    let _ = std::fs::remove_file(entry_path(state, session_id));
}

pub(crate) fn write_entry_if_present(state: Option<&Path>, e: &Entry) -> std::io::Result<()> {
    std::fs::metadata(entry_path(state, &e.session_id))?;
    write_entry(state, e)
}

fn read_entry(path: &Path) -> Result<Entry, String> {
    let b = std::fs::read(path).map_err(|e| e.to_string())?;
    let e: Entry = serde_json::from_slice(&b).map_err(|e| e.to_string())?;
    if e.pid <= 0 {
        return Err("entry has no pid".into());
    }
    Ok(e)
}

fn host_alive(e: &Entry) -> bool {
    if !pid_alive(e.host_pid) {
        return false;
    }
    if e.host_started_at.is_empty() {
        return true;
    }
    match proc_start_time(e.host_pid) {
        Ok(cur) => cur == e.host_started_at,
        Err(_) => true,
    }
}

fn info(path: PathBuf, e: Entry) -> ProcInfo {
    let me = host_started_at();
    let current = e.host_pid == std::process::id() as i64
        && (e.host_started_at.is_empty() || me.is_empty() || e.host_started_at == me);
    let mut pi = ProcInfo {
        host_alive: host_alive(&e),
        current,
        path,
        ..Default::default()
    };
    if pid_alive(e.pid) {
        pi.child_alive = true;
        // The child counts as ours only when its live start time matches; an unreadable
        // start time cannot be verified, so it is never killed.
        match proc_start_time(e.pid) {
            Ok(cur) if !e.proc_start.is_empty() && cur == e.proc_start => {}
            r => {
                pi.child_alive = false;
                pi.pid_reused = r.is_ok();
            }
        }
    }
    pi.entry = e;
    pi
}

/// Reads the ledger under `state` (`None` ⇒ [`state_dir`]), oldest first.
pub fn list_procs(state: Option<&Path>) -> std::io::Result<Vec<ProcInfo>> {
    let dir = procs_dir(state);
    let rd = match std::fs::read_dir(&dir) {
        Ok(rd) => rd,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(e) => return Err(e),
    };
    let mut out = Vec::new();
    for de in rd.flatten() {
        let p = de.path();
        if p.is_dir() || p.extension().and_then(|x| x.to_str()) != Some("json") {
            continue;
        }
        if let Ok(e) = read_entry(&p) {
            out.push(info(p, e));
        }
    }
    out.sort_by(|a, b| a.entry.started_at.cmp(&b.entry.started_at));
    Ok(out)
}

/// What [`reap_stale`] did (or would do) with one entry.
#[derive(Debug, Clone, Serialize)]
pub struct ReapResult {
    #[serde(flatten)]
    pub proc: ProcInfo,
    /// One of: killed, would-kill, removed, would-remove (child gone, pid reused or start
    /// time unverifiable: nothing killed).
    pub action: String,
    pub reason: String,
}

/// Kills children whose host is dead, or whose entry has not been refreshed for longer
/// than `older_than` (zero = only dead hosts). It never touches this host's own children.
/// A child is killed only when the live process's start time equals the recorded
/// `procStart`; on mismatch (pid reuse) or when the process is gone, the entry is just
/// removed. Kill is SIGTERM, then SIGKILL after a 2 s grace.
pub fn reap_stale(
    state: Option<&Path>,
    older_than: Duration,
    dry_run: bool,
) -> std::io::Result<Vec<ReapResult>> {
    reap(state, older_than, dry_run, Duration::from_secs(2))
}

pub(crate) fn reap(
    state: Option<&Path>,
    older_than: Duration,
    dry_run: bool,
    grace: Duration,
) -> std::io::Result<Vec<ReapResult>> {
    let mut out = Vec::new();
    for p in list_procs(state)? {
        if p.current {
            continue;
        }
        let (mut stale, mut reason) = (false, String::new());
        if !p.host_alive {
            (stale, reason) = (true, "host is dead".into());
        } else if !older_than.is_zero() {
            let seen = parse_rfc3339(&p.entry.last_seen_at);
            if seen.is_none_or(|t| now_secs() - t > older_than.as_secs() as i64) {
                (stale, reason) = (true, format!("not seen for over {older_than:?}"));
            }
        }
        if !stale {
            continue;
        }
        let mut kill = false;
        if p.pid_reused {
            reason += "; pid now belongs to another process (start time differs), nothing killed";
        } else if !p.child_alive {
            reason += "; child already gone or not verifiable";
        } else {
            kill = true;
        }
        let action = match (kill, dry_run) {
            (true, true) => "would-kill",
            (true, false) => {
                kill_gracefully(p.entry.pid, grace);
                "killed"
            }
            (false, true) => "would-remove",
            (false, false) => "removed",
        };
        if !dry_run {
            let _ = std::fs::remove_file(&p.path);
        }
        out.push(ReapResult {
            proc: p,
            action: action.into(),
            reason,
        });
    }
    Ok(out)
}

/// SIGTERM (taskkill on Windows), waits up to `grace`, then SIGKILL.
fn kill_gracefully(pid: i64, grace: Duration) {
    terminate(pid);
    let deadline = std::time::Instant::now() + grace;
    while std::time::Instant::now() < deadline {
        if !pid_alive(pid) {
            return;
        }
        std::thread::sleep(Duration::from_millis(25));
    }
    force_kill(pid);
}

/// The sweep run at client creation: dead hosts only, errors ignored.
pub fn sweep_quiet(state: Option<&Path>) {
    let _ = reap_stale(state, Duration::ZERO, false);
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    struct Tmp(PathBuf);
    impl Tmp {
        fn new() -> Tmp {
            static N: AtomicU64 = AtomicU64::new(0);
            let p = std::env::temp_dir().join(format!(
                "tn-ledger-{}-{}",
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

    /// A sleep reparented to init, like a child whose host died (killed on drop).
    struct Orphan(i64);
    impl Orphan {
        fn new(script: &str) -> Orphan {
            let out = std::process::Command::new("sh")
                .args(["-c", script])
                .output()
                .expect("sh");
            Orphan(
                String::from_utf8_lossy(&out.stdout)
                    .trim()
                    .parse()
                    .expect("pid"),
            )
        }
        fn sleep() -> Orphan {
            Orphan::new("sleep 300 >/dev/null 2>&1 & echo $!")
        }
    }
    impl Drop for Orphan {
        fn drop(&mut self) {
            force_kill(self.0);
        }
    }

    fn dead_pid() -> i64 {
        let mut c = std::process::Command::new("true").spawn().expect("true");
        let pid = c.id() as i64;
        c.wait().unwrap();
        pid
    }

    fn seed(dir: &Path, mut e: Entry) {
        if e.started_at.is_empty() {
            e.started_at = now_rfc3339();
        }
        if e.last_seen_at.is_empty() {
            e.last_seen_at = e.started_at.clone();
        }
        if e.session_id.is_empty() {
            e.session_id = format!("seed-{}", e.pid);
        }
        write_entry(Some(dir), &e).unwrap();
    }

    fn wait_dead(pid: i64, within: Duration) -> bool {
        let end = std::time::Instant::now() + within;
        while std::time::Instant::now() < end {
            if !pid_alive(pid) {
                return true;
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        !pid_alive(pid)
    }

    const G: Duration = Duration::from_millis(300);

    #[test]
    fn rfc3339_round_trips() {
        assert_eq!(fmt_rfc3339(0), "1970-01-01T00:00:00Z");
        assert_eq!(fmt_rfc3339(1_796_711_400), "2026-12-08T06:30:00Z");
        for s in [0, 86_399, 951_782_400, 1_796_711_400, 4_102_444_800] {
            assert_eq!(parse_rfc3339(&fmt_rfc3339(s)), Some(s));
        }
        assert_eq!(
            parse_rfc3339("2026-12-08T08:30:00+02:00"),
            Some(1_796_711_400)
        );
        assert_eq!(parse_rfc3339("garbage"), None);
    }

    #[test]
    fn state_dir_resolution() {
        // env is process-global: this is the only test that touches it.
        // SAFETY: no other test in this binary reads these variables concurrently.
        unsafe {
            std::env::set_var("TOOLNEXUS_STATE_DIR", "/x/state");
        }
        assert_eq!(state_dir(), PathBuf::from("/x/state"));
        assert_eq!(procs_dir(None), PathBuf::from("/x/state/procs"));
        assert_eq!(procs_dir(Some(Path::new("/y"))), PathBuf::from("/y/procs"));
        unsafe {
            std::env::remove_var("TOOLNEXUS_STATE_DIR");
        }
        assert!(state_dir().to_string_lossy().contains("toolnexus"));
    }

    #[test]
    fn proc_start_time_is_stable_and_utc() {
        let a = proc_start_time(std::process::id() as i64).unwrap();
        assert!(a.ends_with('Z') && parse_rfc3339(&a).is_some(), "{a}");
        assert_eq!(a, host_started_at());
        assert!(proc_start_time(dead_pid()).is_err());
    }

    #[test]
    fn reap_kills_orphan_after_host_died() {
        let dir = Tmp::new();
        let o = Orphan::sleep();
        seed(
            &dir.0,
            Entry {
                pid: o.0,
                proc_start: proc_start_time(o.0).unwrap(),
                host_pid: dead_pid(),
                host_started_at: "2020-01-01T00:00:00Z".into(),
                runtime: "node".into(),
                ..Default::default()
            },
        );
        let r = reap(Some(&dir.0), Duration::ZERO, true, G).unwrap();
        assert!(r.len() == 1 && r[0].action == "would-kill", "{r:?}");
        assert!(pid_alive(o.0), "dry run killed the child");
        assert_eq!(
            list_procs(Some(&dir.0)).unwrap().len(),
            1,
            "dry run removed the entry"
        );
        let r = reap(Some(&dir.0), Duration::ZERO, false, G).unwrap();
        assert!(r.len() == 1 && r[0].action == "killed", "{r:?}");
        assert!(
            wait_dead(o.0, Duration::from_secs(3)),
            "orphan survived reap"
        );
        assert!(
            list_procs(Some(&dir.0)).unwrap().is_empty(),
            "entry not deleted"
        );
    }

    #[test]
    fn reap_escalates_to_sigkill() {
        let dir = Tmp::new();
        // a child that ignores SIGTERM
        let o = Orphan::new("(trap '' TERM; while :; do sleep 1; done) >/dev/null 2>&1 & echo $!");
        seed(
            &dir.0,
            Entry {
                pid: o.0,
                proc_start: proc_start_time(o.0).unwrap(),
                host_pid: dead_pid(),
                ..Default::default()
            },
        );
        reap(
            Some(&dir.0),
            Duration::ZERO,
            false,
            Duration::from_millis(400),
        )
        .unwrap();
        assert!(
            wait_dead(o.0, Duration::from_secs(3)),
            "SIGTERM-ignoring child not killed after grace"
        );
    }

    #[test]
    fn reap_pid_reuse_kills_nothing() {
        let dir = Tmp::new();
        let o = Orphan::sleep(); // a live, unrelated process now owns the recorded pid
        seed(
            &dir.0,
            Entry {
                pid: o.0,
                proc_start: "2001-01-01T00:00:00Z".into(),
                host_pid: dead_pid(),
                ..Default::default()
            },
        );
        let r = reap(Some(&dir.0), Duration::ZERO, false, G).unwrap();
        assert!(
            r.len() == 1 && r[0].action == "removed" && r[0].proc.pid_reused,
            "{r:?}"
        );
        std::thread::sleep(Duration::from_millis(300));
        assert!(
            pid_alive(o.0),
            "killed a process whose start time did not match"
        );
        assert!(
            list_procs(Some(&dir.0)).unwrap().is_empty(),
            "stale entry kept"
        );
    }

    #[test]
    fn reap_never_touches_current_host_or_live_fresh_hosts() {
        let dir = Tmp::new();
        let mine = Orphan::sleep();
        seed(
            &dir.0,
            Entry {
                pid: mine.0,
                proc_start: proc_start_time(mine.0).unwrap(),
                host_pid: std::process::id() as i64,
                host_started_at: host_started_at(),
                session_id: "mine".into(),
                last_seen_at: fmt_rfc3339(now_secs() - 5 * 3600),
                ..Default::default()
            },
        );
        let other = Orphan::sleep();
        let ppid = std::os::unix::process::parent_id() as i64;
        let (ops, pps) = (
            proc_start_time(other.0).unwrap(),
            proc_start_time(ppid).unwrap(),
        );
        seed(
            &dir.0,
            Entry {
                pid: other.0,
                proc_start: ops.clone(),
                host_pid: ppid,
                host_started_at: pps.clone(),
                session_id: "live-fresh".into(),
                ..Default::default()
            },
        );
        let r = reap(Some(&dir.0), Duration::ZERO, false, G).unwrap();
        assert!(
            r.is_empty() && pid_alive(mine.0) && pid_alive(other.0),
            "{r:?}"
        );
        let r = reap(Some(&dir.0), Duration::from_secs(3600), false, G).unwrap();
        assert!(r.is_empty(), "a fresh entry is not older than 1h: {r:?}");
        // a live host that stopped refreshing: reaped with older_than, still never the current host
        seed(
            &dir.0,
            Entry {
                pid: other.0,
                proc_start: ops,
                host_pid: ppid,
                host_started_at: pps,
                session_id: "live-stale".into(),
                last_seen_at: fmt_rfc3339(now_secs() - 3 * 3600),
                ..Default::default()
            },
        );
        let r = reap(Some(&dir.0), Duration::from_secs(3600), false, G).unwrap();
        assert!(
            r.len() == 1 && r[0].proc.entry.session_id == "live-stale" && r[0].action == "killed",
            "{r:?}"
        );
        assert!(
            wait_dead(other.0, Duration::from_secs(3)) && pid_alive(mine.0),
            "wrong process killed"
        );
    }

    #[test]
    fn reap_host_pid_reuse() {
        // the host pid is alive (it is us) but its recorded start time is not ours: that
        // host is dead, its child is reaped.
        let dir = Tmp::new();
        let o = Orphan::sleep();
        seed(
            &dir.0,
            Entry {
                pid: o.0,
                proc_start: proc_start_time(o.0).unwrap(),
                host_pid: std::process::id() as i64,
                host_started_at: "1999-01-01T00:00:00Z".into(),
                ..Default::default()
            },
        );
        let r = reap(Some(&dir.0), Duration::ZERO, false, G).unwrap();
        assert!(r.len() == 1 && r[0].action == "killed", "{r:?}");
    }

    #[test]
    fn quiet_sweep_at_creation() {
        let dir = Tmp::new();
        let o = Orphan::sleep();
        seed(
            &dir.0,
            Entry {
                pid: o.0,
                proc_start: proc_start_time(o.0).unwrap(),
                host_pid: dead_pid(),
                ..Default::default()
            },
        );
        sweep_quiet(Some(&dir.0));
        assert!(
            wait_dead(o.0, Duration::from_secs(3)),
            "quiet sweep left an orphan"
        );
    }
}
