//! The transcript file and the per-run state behind it (SPEC §8D "Context is a file"):
//! items, adoption / refusal / rollback of a model edit, the meter, attachments as
//! blobs, and the conversion to and from the client's wire messages. Mirrors
//! `golang/harness/freehand/{transcript,wire,attach}.go`.

use std::collections::{BTreeSet, HashMap};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use base64::Engine;
use serde::{Deserialize, Deserializer, Serialize};
use serde_json::{Map, Value, json};
use sha2::{Digest, Sha256};

use super::contextblock::{CtxInfo, EnvFacts, context_block, environment_line, live_facts};
use super::{FreehandHarnessOptions, MeterUsage, Shared, TRANSCRIPT_PLACEHOLDER, TranscriptEdit};
use crate::client::{AfterLlmEvent, RejectedEvent, Style};
use crate::tool::ContentPart;

fn nd<'de, D, T>(d: D) -> Result<T, D::Error>
where
    D: Deserializer<'de>,
    T: Default + Deserialize<'de>,
{
    Ok(Option::<T>::deserialize(d)?.unwrap_or_default())
}

fn is_zero(n: &i64) -> bool {
    *n == 0
}

/// A text part or an attachment part. Stored attachment form: `type` image|file|audio,
/// `mimeType`, `name`, `blob` (`<sha256>.<ext>` under `blobs/`), `bytes`. Input form (a
/// model edit): type image and `url` (`file:///abs`, or a path relative to bash's directory).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct Part {
    #[serde(rename = "type", default, deserialize_with = "nd")]
    pub kind: String,
    #[serde(
        default,
        deserialize_with = "nd",
        skip_serializing_if = "String::is_empty"
    )]
    pub text: String,
    #[serde(
        rename = "mimeType",
        default,
        deserialize_with = "nd",
        skip_serializing_if = "String::is_empty"
    )]
    pub mime_type: String,
    #[serde(
        default,
        deserialize_with = "nd",
        skip_serializing_if = "String::is_empty"
    )]
    pub name: String,
    #[serde(
        default,
        deserialize_with = "nd",
        skip_serializing_if = "String::is_empty"
    )]
    pub blob: String,
    #[serde(default, deserialize_with = "nd", skip_serializing_if = "is_zero")]
    pub bytes: i64,
    #[serde(
        default,
        deserialize_with = "nd",
        skip_serializing_if = "String::is_empty"
    )]
    pub url: String,
}

impl Part {
    pub(crate) fn text(s: impl Into<String>) -> Part {
        Part {
            kind: "text".into(),
            text: s.into(),
            ..Default::default()
        }
    }
}

/// One tool call of an assistant item.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct Call {
    #[serde(default, deserialize_with = "nd")]
    pub id: String,
    #[serde(default, deserialize_with = "nd")]
    pub name: String,
    #[serde(default)]
    pub args: Option<Map<String, Value>>,
}

/// One entry of transcript.json. The file never depends on the provider style; the harness
/// converts items to and from the client's messages.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct Item {
    #[serde(default, deserialize_with = "nd")]
    pub id: String,
    #[serde(default, deserialize_with = "nd")]
    pub role: String,
    #[serde(
        default,
        deserialize_with = "nd",
        skip_serializing_if = "Vec::is_empty"
    )]
    pub parts: Vec<Part>,
    #[serde(
        default,
        deserialize_with = "nd",
        skip_serializing_if = "Vec::is_empty"
    )]
    pub calls: Vec<Call>,
    #[serde(
        default,
        deserialize_with = "nd",
        skip_serializing_if = "String::is_empty"
    )]
    pub call: String,
    #[serde(
        default,
        deserialize_with = "nd",
        skip_serializing_if = "String::is_empty"
    )]
    pub text: String,
}

#[derive(Debug, Default, Deserialize)]
struct RawTranscript {
    #[serde(default, deserialize_with = "nd")]
    items: Vec<Value>,
}

/// Parses transcript.json the way Go's `json.Unmarshal` reads it: a `null` item is an
/// empty item (validation then refuses it), any other non-object is an error.
pub(crate) fn parse_transcript(b: &[u8]) -> Result<Vec<Item>, String> {
    let raw: RawTranscript = serde_json::from_slice(b).map_err(|e| e.to_string())?;
    raw.items
        .into_iter()
        .map(|v| match v {
            Value::Null => Ok(Item::default()),
            v => serde_json::from_value::<Item>(v).map_err(|e| e.to_string()),
        })
        .collect()
}

/// The harness's own bookkeeping next to the transcript (freehand.json).
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct StateMeta {
    #[serde(rename = "hostSeen")]
    pub host_seen: usize,
    #[serde(rename = "nextId")]
    pub next_id: usize,
    pub calls: usize,
    #[serde(rename = "in")]
    pub input: i64,
    pub cached: i64,
    pub out: i64,
    pub cost: f64,
    #[serde(rename = "costKnown")]
    pub cost_known: bool,
}

const NOTE_REFUSED: &str = "[harness] transcript.json was edited but could not be loaded (";
const NOTE_REFUSED_END: &str = "); the previous transcript is used.";
const NOTE_ROLLBACK: &str = "[harness] the provider rejected your edited transcript.json; restored the last accepted version.";

/// A name safe as one directory name.
pub(crate) fn safe_dir_name(id: &str) -> String {
    let mut s = String::new();
    for c in id.chars() {
        if c.is_ascii_alphanumeric() || c == '.' || c == '_' || c == '-' {
            s.push(c);
        } else {
            // Go replaces per byte: a multi-byte character becomes several underscores
            for _ in 0..c.len_utf8() {
                s.push('_');
            }
        }
    }
    if s != id || s == "." || s == ".." || s.len() > 80 {
        let sum = Sha256::digest(id.as_bytes());
        if s.len() > 60 {
            s.truncate(60);
        }
        return format!("{s}-{}", hex(&sum[..4]));
    }
    s
}

pub(crate) fn hex(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

fn sha_of(b: &[u8]) -> String {
    hex(&Sha256::digest(b))
}

fn encode_transcript(items: &[Item]) -> Vec<u8> {
    let mut v = serde_json::to_vec_pretty(&json!({ "items": items })).unwrap_or_default();
    v.push(b'\n');
    v
}

/// Writes `b` to `p` through a temp file and a rename.
pub(crate) fn write_atomic(p: &Path, b: &[u8]) -> std::io::Result<()> {
    let dir = p.parent().unwrap_or_else(|| Path::new("."));
    let base = p
        .file_name()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_default();
    let tmp = dir.join(format!(".tmp-{base}-{}", uuid::Uuid::new_v4().simple()));
    let r = (|| {
        #[cfg(unix)]
        let mut f = {
            use std::os::unix::fs::OpenOptionsExt;
            std::fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .mode(0o600)
                .open(&tmp)?
        };
        #[cfg(not(unix))]
        let mut f = std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&tmp)?;
        std::io::Write::write_all(&mut f, b)?;
        drop(f);
        std::fs::rename(&tmp, p)
    })();
    if r.is_err() {
        let _ = std::fs::remove_file(&tmp);
    }
    r
}

pub(crate) fn mkdir_private(p: &Path) -> std::io::Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        std::fs::DirBuilder::new()
            .recursive(true)
            .mode(0o700)
            .create(p)
    }
    #[cfg(not(unix))]
    {
        std::fs::create_dir_all(p)
    }
}

/// The extension a blob of `mime` gets.
pub(crate) fn blob_ext(mime: &str) -> &'static str {
    match mime.to_lowercase().as_str() {
        "image/png" => "png",
        "image/jpeg" | "image/jpg" => "jpg",
        "image/gif" => "gif",
        "image/webp" => "webp",
        "application/pdf" => "pdf",
        "audio/wav" | "audio/x-wav" | "audio/wave" => "wav",
        "audio/mpeg" | "audio/mp3" => "mp3",
        "text/plain" => "txt",
        _ => "bin",
    }
}

fn is_remote_url(u: &str) -> bool {
    let l = u.to_lowercase();
    l.starts_with("http://") || l.starts_with("https://")
}

/// Sniffs png, jpeg, gif and webp by their magic bytes.
fn image_mime(head: &[u8]) -> &'static str {
    if head.starts_with(b"\x89PNG\r\n\x1a\n") {
        "image/png"
    } else if head.starts_with(&[0xFF, 0xD8, 0xFF]) {
        "image/jpeg"
    } else if head.starts_with(b"GIF87a") || head.starts_with(b"GIF89a") {
        "image/gif"
    } else if head.len() >= 12 && &head[..4] == b"RIFF" && &head[8..12] == b"WEBP" {
        "image/webp"
    } else {
        ""
    }
}

pub(crate) fn read_blob(dir: &Path, blob: &str) -> Result<Vec<u8>, String> {
    let base = Path::new(blob)
        .file_name()
        .map(|s| s.to_string_lossy().into_owned());
    if base.as_deref() != Some(blob) || blob.starts_with('.') {
        return Err("bad blob name".into());
    }
    std::fs::read(dir.join("blobs").join(blob)).map_err(|e| e.to_string())
}

/// `%.1f` of `x` the way C's printf rounds it (the exact binary value, ties to even).
pub(crate) fn fmt1(x: f64) -> String {
    format!("{x:.1}")
}

/// `n` with thousands separated by commas.
pub(crate) fn thousands(n: i64) -> String {
    let s = n.to_string();
    let (neg, s) = match s.strip_prefix('-') {
        Some(r) => (true, r.to_string()),
        None => (false, s),
    };
    let mut out = String::new();
    for (i, c) in s.chars().enumerate() {
        if i > 0 && (s.len() - i) % 3 == 0 {
            out.push(',');
        }
        out.push(c);
    }
    if neg { format!("-{out}") } else { out }
}

/// The clock of a run: the real one, or (in tests) a fixed elapsed time.
#[derive(Clone, Copy)]
#[cfg_attr(not(test), allow(dead_code))]
pub(crate) enum Clock {
    Real(Instant),
    Fixed(Duration),
}

impl Clock {
    fn elapsed(&self) -> Duration {
        match self {
            Clock::Real(t) => t.elapsed(),
            Clock::Fixed(d) => *d,
        }
    }
}

/// One run's (or one conversation's) transcript.
pub(crate) struct RunState {
    pub dir: PathBuf,
    m: Mutex<Inner>,
}

pub(crate) struct Inner {
    shared: Arc<Shared>,
    dir: PathBuf,
    style: Style,
    pub clock: Clock,
    /// Tests pin the environment facts of the context block.
    pub facts: Option<EnvFacts>,

    items: Vec<Item>,
    meta: StateMeta,
    /// attached by this run: the next sync applies the resume rule
    fresh: bool,
    /// SHA-256 of the transcript.json the harness last wrote or adopted
    sha: String,
    size: usize,
    /// SHA-256 of a refused file, not reported twice
    refused: String,
    /// the leading system message of the last request (openai)
    sys: Option<Value>,
    pub pending: Option<MeterUsage>,
    bash_turn: usize,
    bash_k: usize,
    pub info: CtxInfo,

    last_sent: Vec<Item>,
    last_accepted: Vec<Item>,
    since: Vec<Item>,
    accepted: bool,
    edit_in_flight: bool,
    dirty: bool,
}

impl RunState {
    pub fn new(shared: Arc<Shared>, dir: PathBuf, style: Style) -> RunState {
        let mut inner = Inner {
            shared,
            dir: dir.clone(),
            style,
            clock: Clock::Real(Instant::now()),
            facts: None,
            items: Vec::new(),
            meta: StateMeta {
                cost_known: true,
                ..Default::default()
            },
            fresh: true,
            sha: String::new(),
            size: 0,
            refused: String::new(),
            sys: None,
            pending: None,
            bash_turn: 0,
            bash_k: 0,
            info: CtxInfo::default(),
            last_sent: Vec::new(),
            last_accepted: Vec::new(),
            since: Vec::new(),
            accepted: false,
            edit_in_flight: false,
            dirty: false,
        };
        inner.load();
        RunState {
            dir,
            m: Mutex::new(inner),
        }
    }

    pub fn lock(&self) -> MutexGuard<'_, Inner> {
        self.m.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn transcript_path(&self) -> PathBuf {
        self.dir.join("transcript.json")
    }

    /// Stores a bridged tool's non-text parts and returns one announcement line per part.
    pub fn save_tool_parts(&self, parts: &[ContentPart]) -> Vec<String> {
        self.lock().save_tool_parts(parts)
    }

    /// Tests: pretends `n` model calls were made.
    #[cfg(test)]
    pub fn set_calls(&self, n: usize) {
        self.lock().meta.calls = n;
    }

    /// Keeps one bash call's full output under outputs/ and returns its path (None when
    /// it could not be written).
    pub fn save_output(&self, out: &[u8]) -> Option<PathBuf> {
        let (turn, k) = {
            let mut g = self.lock();
            let turn = g.meta.calls;
            if g.bash_turn != turn {
                g.bash_turn = turn;
                g.bash_k = 0;
            }
            g.bash_k += 1;
            (turn, g.bash_k)
        };
        let dir = self.dir.join("outputs");
        mkdir_private(&dir).ok()?;
        let p = dir.join(format!("t{turn:03}_c{k}.txt"));
        write_file_private(&p, out).ok()?;
        Some(p)
    }
}

fn write_file_private(p: &Path, b: &[u8]) -> std::io::Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        let mut f = std::fs::OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .mode(0o600)
            .open(p)?;
        std::io::Write::write_all(&mut f, b)
    }
    #[cfg(not(unix))]
    {
        std::fs::write(p, b)
    }
}

impl Inner {
    fn opts(&self) -> &FreehandHarnessOptions {
        &self.shared.o
    }

    fn transcript_path(&self) -> PathBuf {
        self.dir.join("transcript.json")
    }

    fn meta_path(&self) -> PathBuf {
        self.dir.join("freehand.json")
    }

    /// Reads a stored transcript and its bookkeeping, when present.
    fn load(&mut self) {
        if let Ok(b) = std::fs::read(self.meta_path())
            && let Ok(m) = serde_json::from_slice::<StateMeta>(&b)
        {
            self.meta = m;
        }
        let Ok(b) = std::fs::read(self.transcript_path()) else {
            return;
        };
        let Ok(items) = parse_transcript(&b) else {
            return;
        };
        if validate_items(&items).is_err() {
            return;
        }
        self.items = items;
        self.sha = sha_of(&b);
        self.size = b.len();
    }

    /// Writes transcript.json and freehand.json.
    pub fn save(&mut self) {
        let b = encode_transcript(&self.items);
        if write_atomic(&self.transcript_path(), &b).is_ok() {
            self.sha = sha_of(&b);
            self.size = b.len();
        }
        if let Ok(mb) = serde_json::to_vec(&self.meta) {
            let _ = write_atomic(&self.meta_path(), &mb);
        }
        self.dirty = false;
    }

    /// Flushes at the run's end.
    pub fn flush(&mut self) {
        if self.dirty {
            self.save();
        }
    }

    /// Adds `it` with a fresh id (unless it has one) and records it for a rollback.
    fn append_item(&mut self, mut it: Item) {
        if it.id.is_empty() {
            self.meta.next_id += 1;
            it.id = format!("i{}", self.meta.next_id);
        }
        self.items.push(it.clone());
        if self.accepted {
            self.since.push(it);
        }
        self.dirty = true;
    }

    fn note(&mut self, text: String) {
        self.append_item(Item {
            role: "note".into(),
            text,
            ..Default::default()
        });
    }

    fn work_dir(&self) -> PathBuf {
        self.shared.work_dir()
    }

    // ---- attachments ----

    fn save_blob(&self, kind: &str, mime: &str, name: &str, data: &[u8]) -> std::io::Result<Part> {
        let blob = format!("{}.{}", sha_of(data), blob_ext(mime));
        let dir = self.dir.join("blobs");
        mkdir_private(&dir)?;
        let p = dir.join(&blob);
        if std::fs::metadata(&p).is_err() {
            write_atomic(&p, data)?;
        }
        Ok(Part {
            kind: kind.into(),
            mime_type: mime.into(),
            name: name.into(),
            blob,
            bytes: data.len() as i64,
            ..Default::default()
        })
    }

    /// Converts a §1B part to a transcript part: text stays text, inline data becomes a
    /// blob, a remote URL is kept.
    fn store_part(&self, cp: &ContentPart) -> Part {
        if cp.kind == "text" || cp.kind.is_empty() {
            return Part::text(cp.text.clone());
        }
        let b64 = base64::engine::general_purpose::STANDARD;
        let mut mime = cp.mime_type.clone();
        let data: Vec<u8> = if !cp.data.is_empty() {
            match b64.decode(&cp.data) {
                Ok(b) => b,
                Err(_) => return Part::text(format!("[{} not stored: bad base64]", cp.kind)),
            }
        } else if let Some(rest) = cp.url.strip_prefix("data:") {
            let (meta, payload) = rest.split_once(',').unwrap_or((rest, ""));
            let m = meta.split(';').next().unwrap_or("");
            if !m.is_empty() && mime.is_empty() {
                mime = m.to_string();
            }
            match b64.decode(payload) {
                Ok(b) => b,
                Err(_) => return Part::text(format!("[{} not stored: bad data URL]", cp.kind)),
            }
        } else {
            return Part {
                kind: cp.kind.clone(),
                mime_type: mime,
                name: cp.name.clone(),
                url: cp.url.clone(),
                ..Default::default()
            };
        };
        match self.save_blob(&cp.kind, &mime, &cp.name, &data) {
            Ok(p) => p,
            Err(e) => Part::text(format!("[{} not stored: {e}]", cp.kind)),
        }
    }

    /// Stores a bridged tool's non-text parts and returns one announcement line per part.
    pub fn save_tool_parts(&mut self, parts: &[ContentPart]) -> Vec<String> {
        let mut lines = Vec::new();
        for cp in parts {
            if cp.kind == "text" || cp.kind.is_empty() {
                continue;
            }
            let p = self.store_part(cp);
            if p.blob.is_empty() {
                if !p.url.is_empty() {
                    lines.push(format!("[{} at {} {}]", cp.kind, p.url, cp.mime_type));
                } else {
                    lines.push(p.text);
                }
                continue;
            }
            lines.push(format!(
                "[{} saved: {} {} {} bytes; add it to transcript.json to view it]",
                p.kind,
                self.dir.join("blobs").join(&p.blob).display(),
                p.mime_type,
                p.bytes
            ));
        }
        lines
    }

    fn allowed_roots(&self) -> Vec<PathBuf> {
        let mut out = Vec::new();
        for r in [
            self.work_dir(),
            self.dir.clone(),
            std::env::temp_dir(),
            PathBuf::from("/tmp"),
        ] {
            if r.as_os_str().is_empty() {
                continue;
            }
            if let Ok(rr) = std::fs::canonicalize(&r) {
                out.push(rr);
            }
        }
        out
    }

    /// Loads an input-form image part, or says why it cannot.
    fn load_image(&self, url: &str) -> Result<Part, &'static str> {
        let raw = url.strip_prefix("file://").unwrap_or(url);
        let mut p = PathBuf::from(raw);
        if !p.is_absolute() {
            p = self.work_dir().join(p);
        }
        let real = std::fs::canonicalize(&p).map_err(|_| "not found")?;
        let md = std::fs::metadata(&real).map_err(|_| "not found")?;
        if !md.is_file() {
            return Err("not a regular file");
        }
        if !self.allowed_roots().iter().any(|r| real.starts_with(r)) {
            return Err("outside allowed folders");
        }
        let max = match self.opts().image_max_bytes {
            0 => super::DEFAULT_IMAGE_MAX_BYTES,
            n => n,
        };
        if md.len() > max {
            return Err("too large");
        }
        let data = {
            use std::io::Read;
            let f = std::fs::File::open(&real).map_err(|_| "not found")?;
            let mut buf = Vec::new();
            f.take(max + 1)
                .read_to_end(&mut buf)
                .map_err(|_| "not found")?;
            buf
        };
        let mime = image_mime(&data);
        if mime.is_empty() {
            return Err("not an image");
        }
        let name = real
            .file_name()
            .map(|s| s.to_string_lossy().into_owned())
            .unwrap_or_default();
        self.save_blob("image", mime, &name, &data)
            .map_err(|_| "not found")
    }

    /// Rewrites every input-form image part of an edited transcript to the stored form,
    /// or to the text `[image not attached: REASON]`.
    fn load_input_parts(&self, items: &mut [Item]) {
        for it in items.iter_mut() {
            for p in it.parts.iter_mut() {
                if !p.blob.is_empty()
                    || p.url.is_empty()
                    || is_remote_url(&p.url)
                    || p.url.starts_with("data:")
                {
                    continue;
                }
                if p.kind != "image" {
                    *p = Part::text(format!(
                        "[{} not attached: only images can be added by path]",
                        p.kind
                    ));
                    continue;
                }
                match self.load_image(&p.url.clone()) {
                    Ok(part) => *p = part,
                    Err(why) => *p = Part::text(format!("[image not attached: {why}]")),
                }
            }
        }
    }

    // ---- sync ----

    /// Brings the transcript up to date at a turn boundary: adopts (or refuses) a model
    /// edit of the file, appends the messages the loop added since the last sync, then the
    /// notes, and writes the file.
    pub fn sync(&mut self, msgs: &[Value], when: &str) {
        let adopt = self.check_edit(when);
        let before = self.items.len();
        let fresh = self.new_messages(msgs);
        let (new_items, attached) = self.items_from_wire(&fresh);
        if self.items.is_empty() && adopt.is_none() {
            let block = self.context_block(&attached);
            if !block.is_empty() {
                self.items.push(Item {
                    id: "c0".into(),
                    role: "user".into(),
                    parts: vec![Part::text(block)],
                    ..Default::default()
                });
                self.dirty = true;
            }
        }
        for it in new_items {
            self.append_item(it);
        }
        if let Some(a) = &adopt {
            let t = self.items.len() - before;
            let mut msg = format!(
                "[harness] loaded your edited transcript.json ({} -> {} items",
                a.items_before, a.items_after
            );
            if t > 0 {
                msg.push_str(&format!(
                    "; the {t} items of the current turn were appended after them"
                ));
            }
            self.note(format!("{msg})."));
        }
        if let Some(p) = self.pending.take()
            && !self.opts().no_meter
            && !p.line.is_empty()
        {
            self.note(p.line);
        }
        if self.dirty {
            self.save();
        }
        if let (Some(a), Some(cb)) = (adopt, self.opts().on_transcript_edit.clone()) {
            let mut ev = a;
            ev.turn = self.meta.calls;
            cb(&ev);
        }
    }

    fn context_block(&self, attached: &[Part]) -> String {
        let cwd = self.work_dir();
        let facts = self.facts.clone().unwrap_or_else(|| live_facts(&cwd));
        let env = environment_line(&cwd, &self.shared.shell[0], &facts);
        context_block(&env, &self.info, &self.dir, attached)
    }

    /// The loop messages not yet in the transcript.
    fn new_messages(&mut self, msgs: &[Value]) -> Vec<Value> {
        let out: Vec<Value>;
        if self.fresh && !self.items.is_empty() && msgs.len() <= self.meta.host_seen {
            // a resumed conversation whose host history is no longer than when the file
            // was last synced: the host rewound or dropped turns, so the file no longer
            // describes it. Rebuild from the host's history (keeping c0).
            self.items = keep_context_block(&self.items);
            out = msgs.to_vec();
        } else if self.fresh && !self.items.is_empty() {
            // a resumed conversation: the host's history is already in the file
            if self.meta.host_seen > 0
                && msgs.len() > self.meta.host_seen
                && !is_system(&msgs[self.meta.host_seen])
            {
                out = msgs[self.meta.host_seen..].to_vec();
            } else {
                out = trailing_turn(msgs).to_vec();
            }
        } else if msgs.len() >= self.meta.host_seen {
            out = msgs[self.meta.host_seen..].to_vec();
        } else {
            // the host shortened its working transcript (a reactive compaction): rebuild
            self.items = keep_context_block(&self.items);
            out = msgs.to_vec();
        }
        self.fresh = false;
        self.meta.host_seen = msgs.len();
        out
    }

    /// Compares transcript.json with what the harness last wrote and adopts a valid edit
    /// (None when there is none or it was refused).
    fn check_edit(&mut self, when: &str) -> Option<TranscriptEdit> {
        let b = std::fs::read(self.transcript_path()).ok()?;
        if self.sha.is_empty() {
            return None; // never written yet: the harness writes it again
        }
        let sum = sha_of(&b);
        if sum == self.sha || sum == self.refused {
            return None;
        }
        let mut ev = TranscriptEdit {
            when: when.into(),
            items_before: self.items.len(),
            bytes_before: self.size,
            bytes_after: b.len(),
            ..Default::default()
        };
        let mut reason = String::new();
        let mut parsed: Vec<Item> = Vec::new();
        let mut array_len = 0usize;
        match serde_json::from_slice::<Map<String, Value>>(&b) {
            Err(e) => reason = format!("not valid JSON: {e}"),
            Ok(raw) => match raw.get("items") {
                Some(Value::Array(a)) => {
                    array_len = a.len();
                    match parse_transcript(&b) {
                        Err(e) => reason = format!("an item is not a valid object: {e}"),
                        Ok(items) => match validate_items(&items) {
                            Err(e) => reason = e,
                            Ok(()) => parsed = items,
                        },
                    }
                }
                _ => reason = "no items array".into(),
            },
        }
        if !reason.is_empty() {
            self.refused = sum;
            ev.result = "refused".into();
            ev.items_after = array_len;
            ev.reason = reason.clone();
            self.note(format!("{NOTE_REFUSED}{reason}{NOTE_REFUSED_END}"));
            if let Some(cb) = self.opts().on_transcript_edit.clone() {
                let mut e = ev.clone();
                e.turn = self.meta.calls;
                cb(&e);
            }
            return None;
        }
        self.load_input_parts(&mut parsed);
        for it in parsed.iter_mut() {
            if it.id.is_empty() {
                self.meta.next_id += 1;
                it.id = format!("i{}", self.meta.next_id);
            }
        }
        ev.items_after = parsed.len();
        self.items = parsed;
        self.sha = sum;
        self.size = b.len();
        self.edit_in_flight = true;
        self.dirty = true;
        ev.result = "adopted".into();
        Some(ev)
    }

    // ---- hooks' halves ----

    /// The system message to send: a stored system message (a resumed conversation)
    /// carries the transcript path an earlier run filled in, often a private directory
    /// removed since, so the core text inside it is pointed at this run's transcript.json.
    pub fn current_system(&self, sys: &Value) -> Value {
        let Some(text) = sys.get("content").and_then(Value::as_str) else {
            return sys.clone();
        };
        let path = if self.opts().transcript_path_in_shell.is_empty() {
            self.transcript_path().to_string_lossy().into_owned()
        } else {
            self.opts().transcript_path_in_shell.clone()
        };
        let fixed = rerender_path(text, &self.shared.core_text(), &path);
        if fixed == text {
            return sys.clone();
        }
        let mut out = sys.clone();
        out["content"] = Value::String(fixed);
        out
    }

    /// Sync and render before a model call: the messages for THIS call.
    pub fn before_call(&mut self, messages: &[Value]) -> Vec<Value> {
        self.sys = match messages.first() {
            Some(m) if is_system(m) => Some(self.current_system(m)),
            _ => None,
        };
        self.sync(messages, "before-call");
        let send = self.render();
        self.last_sent = self.items.clone();
        send
    }

    pub fn after_round(&mut self, messages: &[Value]) {
        self.sync(messages, "after-round");
    }

    /// Restores the last transcript the provider accepted when it refused a request that
    /// carried an adopted edit, and retries the call once with it.
    pub fn on_rejected(&mut self, ev: &RejectedEvent) -> Option<Vec<Value>> {
        if !self.edit_in_flight || !self.accepted {
            return None;
        }
        if ev.status != 400 && !(ev.status == 422 && mentions_messages(&ev.body)) {
            return None;
        }
        let (before, bytes_before) = (self.items.len(), self.size);
        let mut restored = self.last_accepted.clone();
        restored.extend(self.since.iter().cloned());
        self.items = restored;
        self.edit_in_flight = false;
        self.note(NOTE_ROLLBACK.to_string());
        self.save();
        if let Some(cb) = self.opts().on_transcript_edit.clone() {
            cb(&TranscriptEdit {
                turn: self.meta.calls,
                when: "rejected".into(),
                items_before: before,
                items_after: self.items.len(),
                bytes_before,
                bytes_after: self.size,
                result: "rolled back".into(),
                reason: String::new(),
            });
        }
        let send = self.render();
        self.last_sent = self.items.clone();
        Some(send)
    }

    /// Records one model call: the meter's numbers, and that the request was accepted (the
    /// transcript it carried becomes the rollback point).
    pub fn observe(&mut self, ev: &AfterLlmEvent) {
        self.meta.calls += 1;
        self.last_accepted = self.last_sent.clone();
        self.since.clear();
        self.accepted = true;
        self.edit_in_flight = false;
        self.dirty = true;
        let u = ev.usage;
        if u.prompt_tokens + u.completion_tokens + u.cache_read_tokens + u.cache_write_tokens == 0 {
            return; // no usage reported: no meter line
        }
        let mut ctx_tokens = u.prompt_tokens + u.cache_write_tokens;
        if self.style == Style::Anthropic {
            ctx_tokens += u.cache_read_tokens; // anthropic's input_tokens excludes the cache
        }
        let mut mu = MeterUsage {
            model: ev.model.clone(),
            context_tokens: ctx_tokens,
            prompt_tokens: u.prompt_tokens,
            completion_tokens: u.completion_tokens,
            cache_read_tokens: u.cache_read_tokens,
            cache_write_tokens: u.cache_write_tokens,
            turn: self.meta.calls,
            ..Default::default()
        };
        if ctx_tokens > 0 {
            mu.cache_hit_share = u.cache_read_tokens as f64 / ctx_tokens as f64;
        }
        self.meta.input += ctx_tokens;
        self.meta.cached += u.cache_read_tokens;
        self.meta.out += u.completion_tokens;
        let cost = self
            .opts()
            .cost
            .clone()
            .or_else(|| self.opts().meter.as_ref().and_then(|m| m.cost.clone()));
        match cost {
            None => self.meta.cost_known = false,
            Some(f) => match f(&mu) {
                Some(usd) if self.meta.cost_known => self.meta.cost += usd,
                _ => self.meta.cost_known = false,
            },
        }
        if !self.opts().no_meter {
            mu.line = self.meter_line(ctx_tokens);
        }
        self.pending = Some(mu.clone());
        if let Some(cb) = self.opts().on_meter.clone() {
            cb(&mu);
        }
    }

    /// Renders SPEC §8D's meter note.
    fn meter_line(&self, ctx_tokens: i64) -> String {
        let mut b = format!(
            "[harness] turn {} | context {}",
            self.meta.calls,
            thousands(ctx_tokens)
        );
        let w = self.opts().context_window;
        if w > 0 {
            b.push_str(&format!(" / {}", thousands(w)));
        }
        b.push_str(&format!(
            " tokens | total in {} (cached {}) out {}",
            thousands(self.meta.input),
            thousands(self.meta.cached),
            thousands(self.meta.out)
        ));
        if self.meta.cost_known {
            b.push_str(&format!(" | ${:.2}", self.meta.cost));
        }
        let d = self.clock.elapsed();
        // Go's Duration.Minutes: whole minutes plus the remaining nanoseconds / 60e9
        let nsec = (d.as_secs() % 60) as f64 * 1e9 + d.subsec_nanos() as f64;
        let mins = (d.as_secs() / 60) as f64 + nsec / (60.0 * 1e9);
        b.push_str(&format!(" | {} min elapsed", fmt1(mins)));
        b
    }

    // ---- wire -> items ----

    /// Converts loop messages (openai or anthropic canonical shapes) to items, storing
    /// attachments as blobs. It also returns the user attachments it stored (for the
    /// context block).
    fn items_from_wire(&self, msgs: &[Value]) -> (Vec<Item>, Vec<Part>) {
        let mut items = Vec::new();
        let mut attached = Vec::new();
        for m in msgs {
            let Some(m) = m.as_object() else { continue };
            let role = m.get("role").and_then(Value::as_str).unwrap_or("");
            match role {
                "system" => {}
                "user" => {
                    if has_tool_result(m) {
                        let mut text = Vec::new();
                        for b in to_maps(m.get("content")) {
                            match b.get("type").and_then(Value::as_str) {
                                Some("tool_result") => {
                                    let id = str_of(b, "tool_use_id");
                                    items.push(Item {
                                        role: "tool".into(),
                                        call: id,
                                        parts: self.result_parts(b.get("content"), b.get("parts")),
                                        ..Default::default()
                                    });
                                }
                                Some("text") => text.push(Part::text(str_of(b, "text"))),
                                _ => {}
                            }
                        }
                        if !text.is_empty() {
                            items.push(Item {
                                role: "user".into(),
                                parts: text,
                                ..Default::default()
                            });
                        }
                        continue;
                    }
                    let parts = self.user_parts(m.get("content"));
                    for p in &parts {
                        if !p.blob.is_empty() {
                            attached.push(p.clone());
                        }
                    }
                    items.push(Item {
                        role: "user".into(),
                        parts,
                        ..Default::default()
                    });
                }
                "assistant" | "model" => items.push(self.assistant_item(m)),
                "tool" => {
                    items.push(Item {
                        role: "tool".into(),
                        call: str_of(m, "tool_call_id"),
                        parts: self.result_parts(m.get("content"), m.get("parts")),
                        ..Default::default()
                    });
                }
                _ => {}
            }
        }
        (items, attached)
    }

    /// A user message's content.
    fn user_parts(&self, content: Option<&Value>) -> Vec<Part> {
        if let Some(Value::String(s)) = content {
            return vec![Part::text(s.clone())];
        }
        if let Some(cps) = content_parts(content) {
            return cps.iter().map(|cp| self.store_part(cp)).collect();
        }
        let mut out = Vec::new();
        for b in to_maps(content) {
            if let Some(t) = b.get("text").and_then(Value::as_str) {
                out.push(Part::text(t));
            }
        }
        if out.is_empty() {
            out = vec![Part::text(sprint(content))];
        }
        out
    }

    /// A tool result: its text, then its attachments.
    fn result_parts(&self, content: Option<&Value>, parts: Option<&Value>) -> Vec<Part> {
        let mut out = Vec::new();
        match content {
            Some(Value::String(c)) => out.push(Part::text(c.clone())),
            other => {
                if let Some(cps) = content_parts(other) {
                    for cp in &cps {
                        out.push(self.store_part(cp));
                    }
                } else {
                    for b in to_maps(other) {
                        if let Some(t) = b.get("text").and_then(Value::as_str) {
                            out.push(Part::text(t));
                        }
                    }
                }
            }
        }
        if let Some(cps) = content_parts(parts) {
            for cp in &cps {
                out.push(self.store_part(cp));
            }
        }
        if out.is_empty() {
            out.push(Part::text(""));
        }
        out
    }

    /// An assistant message (openai content + tool_calls, or anthropic text/tool_use blocks).
    fn assistant_item(&self, m: &Map<String, Value>) -> Item {
        let mut it = Item {
            role: "assistant".into(),
            ..Default::default()
        };
        match m.get("content") {
            Some(Value::String(c)) => {
                if !c.is_empty() {
                    it.parts.push(Part::text(c.clone()));
                }
            }
            other => {
                for b in to_maps(other) {
                    match b.get("type").and_then(Value::as_str) {
                        Some("text") => {
                            let t = str_of(b, "text");
                            if !t.is_empty() {
                                it.parts.push(Part::text(t));
                            }
                        }
                        Some("tool_use") => {
                            let args = match b.get("input") {
                                Some(Value::Object(o)) => o.clone(),
                                _ => Map::new(),
                            };
                            it.calls.push(Call {
                                id: str_of(b, "id"),
                                name: str_of(b, "name"),
                                args: Some(args),
                            });
                        }
                        _ => {}
                    }
                }
            }
        }
        for tc in to_maps(m.get("tool_calls")) {
            let fun = tc.get("function").and_then(Value::as_object);
            let name = fun.map(|f| str_of(f, "name")).unwrap_or_default();
            let mut args = Map::new();
            match fun.and_then(|f| f.get("arguments")) {
                Some(Value::String(a)) => {
                    if !a.trim().is_empty() {
                        match serde_json::from_str::<Value>(a) {
                            Ok(Value::Object(o)) => args = o,
                            Ok(Value::Null) => {}
                            _ => {
                                args = Map::new();
                                args.insert("_raw".into(), Value::String(a.clone()));
                            }
                        }
                    }
                }
                Some(Value::Object(o)) => args = o.clone(),
                _ => {}
            }
            it.calls.push(Call {
                id: str_of(tc, "id"),
                name,
                args: Some(args),
            });
        }
        it
    }

    // ---- items -> wire ----

    /// Builds the request messages for the style from the transcript.
    pub fn render(&self) -> Vec<Value> {
        let mut out: Vec<Value> = Vec::with_capacity(self.items.len() + 1);
        if let Some(sys) = &self.sys
            && self.style != Style::Anthropic
        {
            out.push(sys.clone());
        }
        let mut names: HashMap<String, String> = HashMap::new();
        let anthropic = self.style == Style::Anthropic;
        let items = &self.items;
        let mut i = 0;
        while i < items.len() {
            let it = &items[i];
            match it.role.as_str() {
                "user" => {
                    out.push(json!({"role": "user", "content": self.user_content(&it.parts)}))
                }
                "note" => {
                    let mut lines = vec![it.text.clone()];
                    while i + 1 < items.len() && items[i + 1].role == "note" {
                        i += 1;
                        lines.push(items[i].text.clone());
                    }
                    out.push(json!({"role": "user", "content": lines.join("\n")}));
                }
                "assistant" => {
                    for c in &it.calls {
                        names.insert(c.id.clone(), c.name.clone());
                    }
                    if anthropic {
                        let mut blocks: Vec<Value> = Vec::new();
                        let t = join_text(&it.parts);
                        if !t.is_empty() {
                            blocks.push(json!({"type": "text", "text": t}));
                        }
                        for c in &it.calls {
                            let args = c.args.clone().unwrap_or_default();
                            blocks.push(json!({"type": "tool_use", "id": c.id, "name": c.name, "input": args}));
                        }
                        if !blocks.is_empty() {
                            out.push(json!({"role": "assistant", "content": blocks}));
                        }
                        i += 1;
                        continue;
                    }
                    let mut msg = json!({"role": "assistant", "content": join_text(&it.parts)});
                    if !it.calls.is_empty() {
                        let calls: Vec<Value> = it
                            .calls
                            .iter()
                            .map(|c| {
                                let args = c.args.clone().unwrap_or_default();
                                let b =
                                    serde_json::to_string(&Value::Object(args)).unwrap_or_default();
                                json!({"id": c.id, "type": "function",
                                    "function": {"name": c.name, "arguments": b}})
                            })
                            .collect();
                        msg["tool_calls"] = Value::Array(calls);
                    }
                    out.push(msg);
                }
                "tool" => {
                    if anthropic {
                        let mut blocks: Vec<Value> = Vec::new();
                        loop {
                            let t = &items[i];
                            let (text, atts) = self.result_content(&t.parts);
                            let mut b = json!({"type": "tool_result", "tool_use_id": t.call, "content": text});
                            if !atts.is_empty() {
                                b["parts"] = serde_json::to_value(&atts).unwrap_or(Value::Null);
                            }
                            blocks.push(b);
                            if i + 1 < items.len() && items[i + 1].role == "tool" {
                                i += 1;
                                continue;
                            }
                            break;
                        }
                        out.push(json!({"role": "user", "content": blocks}));
                        i += 1;
                        continue;
                    }
                    let (text, atts) = self.result_content(&it.parts);
                    let mut msg = json!({"role": "tool", "tool_call_id": it.call, "content": text});
                    if !atts.is_empty() {
                        msg["parts"] = serde_json::to_value(&atts).unwrap_or(Value::Null);
                        msg["name"] =
                            Value::String(names.get(&it.call).cloned().unwrap_or_default());
                    }
                    out.push(msg);
                }
                _ => {}
            }
            i += 1;
        }
        out
    }

    /// A plain string for one text part, else a §1B part list.
    fn user_content(&self, parts: &[Part]) -> Value {
        if parts.len() == 1 && parts[0].kind == "text" {
            return Value::String(parts[0].text.clone());
        }
        let out: Vec<ContentPart> = parts.iter().map(|p| self.render_part(p)).collect();
        if out.is_empty() {
            return Value::String(String::new());
        }
        serde_json::to_value(&out).unwrap_or(Value::Null)
    }

    /// A tool result's text and the attachments the style carries; the others become text.
    fn result_content(&self, parts: &[Part]) -> (String, Vec<ContentPart>) {
        let mut texts = Vec::new();
        let mut atts = Vec::new();
        for p in parts {
            let cp = self.render_part(p);
            if cp.kind == "text" {
                texts.push(cp.text);
                continue;
            }
            atts.push(cp);
        }
        (texts.join("\n"), atts)
    }

    /// Turns a transcript part into a §1B part the style can carry, or a text note naming
    /// its file.
    fn render_part(&self, p: &Part) -> ContentPart {
        let text = |s: String| ContentPart {
            kind: "text".into(),
            text: s,
            ..Default::default()
        };
        if p.kind == "text" {
            return text(p.text.clone());
        }
        if !p.blob.is_empty() {
            let data = match read_blob(&self.dir, &p.blob) {
                Ok(d) => d,
                Err(_) => return text(format!("[{} missing: blobs/{}]", p.kind, p.blob)),
            };
            let cp = ContentPart {
                kind: p.kind.clone(),
                mime_type: p.mime_type.clone(),
                data: base64::engine::general_purpose::STANDARD.encode(data),
                name: p.name.clone(),
                ..Default::default()
            };
            if !crate::client::part_supported(self.style, &cp) {
                return text(format!(
                    "[{} attached: blobs/{} {} {} bytes; open it from bash]",
                    p.kind, p.blob, p.mime_type, p.bytes
                ));
            }
            return cp;
        }
        if is_remote_url(&p.url) {
            let cp = ContentPart {
                kind: p.kind.clone(),
                mime_type: p.mime_type.clone(),
                url: p.url.clone(),
                name: p.name.clone(),
                ..Default::default()
            };
            if !crate::client::part_supported(self.style, &cp) {
                return text(format!("[{} attached: {}]", p.kind, p.url));
            }
            return cp;
        }
        if !p.url.is_empty() {
            return text("[image not attached: not loaded]".into());
        }
        text(String::new())
    }
}

// ---- helpers ----

fn str_of(m: &Map<String, Value>, k: &str) -> String {
    m.get(k)
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string()
}

fn sprint(v: Option<&Value>) -> String {
    match v {
        None | Some(Value::Null) => "<nil>".into(),
        Some(Value::String(s)) => s.clone(),
        Some(o) => o.to_string(),
    }
}

/// An array of objects (anything else reads as empty).
fn to_maps(v: Option<&Value>) -> Vec<&Map<String, Value>> {
    match v {
        Some(Value::Array(a)) => a.iter().filter_map(Value::as_object).collect(),
        _ => Vec::new(),
    }
}

/// Reads a §1B part list.
fn content_parts(v: Option<&Value>) -> Option<Vec<ContentPart>> {
    let Some(Value::Array(a)) = v else {
        return None;
    };
    let mut out = Vec::new();
    for e in a {
        out.push(part_from_map(e.as_object()?)?);
    }
    if out.is_empty() { None } else { Some(out) }
}

/// Reads a §1B part (or an anthropic text/image block).
fn part_from_map(m: &Map<String, Value>) -> Option<ContentPart> {
    let t = str_of(m, "type");
    match t.as_str() {
        "text" => Some(ContentPart {
            kind: t,
            text: str_of(m, "text"),
            ..Default::default()
        }),
        "image" | "file" | "audio" => {
            let mut cp = ContentPart {
                kind: t,
                mime_type: str_of(m, "mimeType"),
                data: str_of(m, "data"),
                url: str_of(m, "url"),
                name: str_of(m, "name"),
                ..Default::default()
            };
            if let Some(src) = m.get("source").and_then(Value::as_object) {
                cp.data = str_of(src, "data");
                cp.mime_type = str_of(src, "media_type");
            }
            Some(cp)
        }
        _ => None,
    }
}

fn has_tool_result(m: &Map<String, Value>) -> bool {
    to_maps(m.get("content"))
        .iter()
        .any(|b| b.get("type").and_then(Value::as_str) == Some("tool_result"))
}

fn join_text(parts: &[Part]) -> String {
    parts
        .iter()
        .filter(|p| p.kind == "text")
        .map(|p| p.text.as_str())
        .collect::<Vec<_>>()
        .join("\n")
}

fn is_system(m: &Value) -> bool {
    m.get("role").and_then(Value::as_str) == Some("system")
}

/// The messages after the last assistant or tool message.
fn trailing_turn(msgs: &[Value]) -> &[Value] {
    for i in (0..msgs.len()).rev() {
        let Some(m) = msgs[i].as_object() else {
            continue;
        };
        if matches!(
            m.get("role").and_then(Value::as_str),
            Some("assistant" | "tool" | "model")
        ) {
            return &msgs[i + 1..];
        }
        if has_tool_result(m) {
            return &msgs[i + 1..];
        }
    }
    msgs
}

/// `items` reduced to the first-message context block (c0).
fn keep_context_block(items: &[Item]) -> Vec<Item> {
    items.iter().filter(|it| it.id == "c0").cloned().collect()
}

fn mentions_messages(body: &str) -> bool {
    let b = body.to_lowercase();
    b.contains("message") || b.contains("input")
}

/// Replaces, in `system`, the core text as rendered with any transcript path by the core
/// text rendered with `path`.
pub(crate) fn rerender_path(system: &str, core: &str, path: &str) -> String {
    if path.is_empty() || !core.contains(TRANSCRIPT_PLACEHOLDER) {
        return system.to_string();
    }
    let parts: Vec<&str> = core.split(TRANSCRIPT_PLACEHOLDER).collect();
    let mut pat = String::new();
    for (i, p) in parts.iter().enumerate() {
        if i > 0 {
            if p.is_empty() && i == parts.len() - 1 {
                pat.push_str(r"[^\n]*");
            } else {
                pat.push_str(r"[^\n]*?");
            }
        }
        pat.push_str(&regex::escape(p));
    }
    let Ok(re) = regex::Regex::new(&pat) else {
        return system.to_string();
    };
    let repl = core.replace(TRANSCRIPT_PLACEHOLDER, path);
    re.replace_all(system, regex::NoExpand(&repl)).into_owned()
}

/// Checks the shape SPEC §8D requires of the file.
pub(crate) fn validate_items(items: &[Item]) -> Result<(), String> {
    if items.is_empty() {
        return Err("no items".into());
    }
    if items[0].role != "user" {
        return Err("the first item is not a user item".into());
    }
    // calls of the latest assistant item still waiting for a result
    let mut open: BTreeSet<String> = BTreeSet::new();
    let mut seen: BTreeSet<String> = BTreeSet::new();
    for (i, it) in items.iter().enumerate() {
        let label = if it.id.is_empty() {
            format!("#{}", i + 1)
        } else {
            it.id.clone()
        };
        match it.role.as_str() {
            "user" | "note" => {}
            "assistant" => {
                if let Some(k) = open.iter().next() {
                    return Err(format!("call {k} has no tool result"));
                }
                for c in &it.calls {
                    if c.id.is_empty() || c.name.is_empty() {
                        return Err(format!("item {label} has a call without an id or name"));
                    }
                    if seen.contains(&c.id) {
                        return Err(format!("call id {} is used twice", c.id));
                    }
                    seen.insert(c.id.clone());
                    open.insert(c.id.clone());
                }
            }
            "tool" => {
                if !open.contains(&it.call) {
                    if seen.contains(&it.call) {
                        return Err(format!(
                            "call {} has more than one tool result, or its result does not follow the assistant item that made it",
                            it.call
                        ));
                    }
                    return Err(format!("tool result {label} answers no call"));
                }
                open.remove(&it.call);
            }
            other => return Err(format!("item {label} has unknown role {other:?}")),
        }
    }
    if let Some(k) = open.iter().next() {
        return Err(format!("call {k} has no tool result"));
    }
    Ok(())
}
