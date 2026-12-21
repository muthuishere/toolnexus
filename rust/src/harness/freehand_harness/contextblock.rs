//! The first-message context block of a new transcript (SPEC §8D "First-message context
//! block"). Mirrors `golang/harness/freehand/contextblock.go`.

use std::path::Path;

use super::state::Part;
use crate::skills::SkillInfo;

/// Opens the skills lines of the first-message context block.
pub const SKILLS_HEADER: &str = "Skills (read a skill's SKILL.md when a task matches):";

/// Opens the attachment lines of the context block.
pub const ATTACHMENTS_HEADER: &str = "Attachments (files on disk, open them from bash):";

/// The context-block line naming the `n` bridged tools and the MCP servers they come
/// from.
pub fn tools_line(n: usize, servers: &[String]) -> String {
    let s = if servers.is_empty() {
        String::new()
    } else {
        format!(" ({})", servers.join(", "))
    };
    format!(
        "{n} more tools are reachable from bash{s}: tn-tool list [PREFIX] to see them, tn-tool help NAME for one's input, tn-tool call NAME '<json>' to call one."
    )
}

/// What the context block needs from the run's toolkit.
#[derive(Debug, Clone, Default)]
pub(crate) struct CtxInfo {
    /// `- NAME: DESCRIPTION (PATH)` lines.
    pub skills: Vec<String>,
    pub bridged: usize,
    pub servers: Vec<String>,
}

/// The skill lines for `skills`, in name order (byte-wise = code points); a skill
/// without a description is left out.
pub(crate) fn skill_lines(skills: &[SkillInfo]) -> Vec<String> {
    let mut sorted: Vec<&SkillInfo> = skills.iter().collect();
    sorted.sort_by(|a, b| a.name.cmp(&b.name));
    let mut out = Vec::new();
    for s in sorted {
        if s.description.is_empty() {
            continue;
        }
        let where_ = if s.origin == "logical" || s.location.is_empty() {
            format!("tn-tool call skill '{{\"name\":\"{}\"}}'", s.name)
        } else {
            s.location.clone()
        };
        out.push(format!("- {}: {} ({})", s.name, s.description, where_));
    }
    out
}

/// The environment facts of the first line; tests pin them.
#[derive(Debug, Clone)]
pub(crate) struct EnvFacts {
    pub os: String,
    /// `YYYY-MM-DD`.
    pub date: String,
    /// `""` outside a repository.
    pub git_root: String,
}

/// The facts of this machine, now.
pub(crate) fn live_facts(cwd: &Path) -> EnvFacts {
    EnvFacts {
        os: go_os_name().to_string(),
        date: local_date(),
        git_root: git_root(cwd),
    }
}

/// The OS name as Go's `runtime.GOOS` spells it.
fn go_os_name() -> &'static str {
    match std::env::consts::OS {
        "macos" => "darwin",
        other => other,
    }
}

/// Today's local date, `YYYY-MM-DD`.
fn local_date() -> String {
    #[cfg(unix)]
    {
        // SAFETY: localtime_r fills the zeroed tm we hand it from a valid time_t.
        unsafe {
            let t: libc::time_t = libc::time(std::ptr::null_mut());
            let mut tm: libc::tm = std::mem::zeroed();
            if !libc::localtime_r(&t, &mut tm).is_null() {
                return format!(
                    "{:04}-{:02}-{:02}",
                    tm.tm_year + 1900,
                    tm.tm_mon + 1,
                    tm.tm_mday
                );
            }
        }
    }
    let secs = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);
    // civil-from-days (UTC)
    let z = secs.div_euclid(86_400) + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    format!("{:04}-{:02}-{:02}", if m <= 2 { y + 1 } else { y }, m, d)
}

/// The repository root of `dir` (`""` outside one), asking git for at most two seconds.
fn git_root(dir: &Path) -> String {
    use std::process::{Command, Stdio};
    let Ok(mut child) = Command::new("git")
        .arg("-C")
        .arg(dir)
        .args(["rev-parse", "--show-toplevel"])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
    else {
        return String::new();
    };
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(2);
    loop {
        match child.try_wait() {
            Ok(Some(status)) => {
                if !status.success() {
                    return String::new();
                }
                break;
            }
            Ok(None) if std::time::Instant::now() < deadline => {
                std::thread::sleep(std::time::Duration::from_millis(5));
            }
            _ => {
                let _ = child.kill();
                let _ = child.wait();
                return String::new();
            }
        }
    }
    let mut out = String::new();
    if let Some(mut so) = child.stdout.take() {
        use std::io::Read;
        let _ = so.read_to_string(&mut out);
    }
    out.trim().to_string()
}

/// The block's first line.
pub(crate) fn environment_line(cwd: &Path, shell0: &str, facts: &EnvFacts) -> String {
    let shell = Path::new(shell0)
        .file_name()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_else(|| shell0.to_string());
    let mut line = format!(
        "Environment: cwd {} | OS {} | shell {} | date {}",
        cwd.display(),
        facts.os,
        shell,
        facts.date
    );
    if !facts.git_root.is_empty() {
        line.push_str(" | git root ");
        line.push_str(&facts.git_root);
    }
    line
}

/// The text of the leading user item of a new transcript.
pub(crate) fn context_block(
    env_line: &str,
    info: &CtxInfo,
    state_dir: &Path,
    attached: &[Part],
) -> String {
    let mut lines: Vec<String> = Vec::new();
    if !env_line.is_empty() {
        lines.push(env_line.to_string());
    }
    if !info.skills.is_empty() {
        lines.push(SKILLS_HEADER.to_string());
        lines.extend(info.skills.iter().cloned());
    }
    if info.bridged > 0 {
        lines.push(tools_line(info.bridged, &info.servers));
    }
    if !attached.is_empty() {
        lines.push(ATTACHMENTS_HEADER.to_string());
        for p in attached {
            lines.push(format!(
                "- {}  {}  {}  {} bytes",
                state_dir.join("blobs").join(&p.blob).display(),
                p.mime_type,
                p.name,
                p.bytes
            ));
        }
    }
    lines.join("\n")
}
