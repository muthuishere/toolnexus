"""Freehand core: options, pinned texts, the bash result rule, the first-message context block
and the transcript state (SPEC 8D "freehand"). Ports golang/harness/freehand (freehand.go,
bash.go, transcript.go, wire.go, attach.go, contextblock.go). The adapter itself, the bash tool
and the legacy client live in :mod:`toolnexus.harness.freehand`; the tn-tool bridge in
:mod:`toolnexus.harness.freehand_bridge`.
"""
from __future__ import annotations

import base64
import binascii
import copy
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import threading
from dataclasses import dataclass, field
from datetime import datetime
from typing import Any, Callable, Optional, Sequence

from ..content import part_supported

# --------------------------------------------------------------------------- pinned texts
#: The only placeholder of :data:`SYSTEM_PROMPT`.
TRANSCRIPT_PLACEHOLDER = "{transcript_path}"

_P1 = (
    "You are a coding agent running inside a minimal framework: one loop sends this conversation to you, runs the tool "
    "you call, and appends its result. Nothing else is decided for you. How you approach the task, how you use your "
    "context and when you stop are yours to manage; do the task as efficiently and accurately as you can."
)
_P2 = (
    "Tool: bash. Set timeout_s for a slow command; for a long job, start it detached and log to a file "
    "(nohup CMD > LOG 2>&1 &), then read the log later."
)
_P3 = (
    "Your context is the file {transcript_path}, written by the framework after every turn. You can edit it with bash "
    "to remove, shorten or reorganize anything; if the file changed, your version is what is sent next. Keep it small "
    'and relevant. To look at an image, add {"type":"image","url":"file:///path/to/image.png"} as a part of an item in '
    "that file; you will see it on the next turn."
)
_P4 = (
    "After every turn the framework appends one line with the turn number, the context size, tokens and cost so far, "
    "and elapsed time. When the task is done, reply without calling a tool: that reply ends the task, so say what was "
    "produced and where."
)

#: The pinned freehand system prompt (SPEC 8D, byte-pinned). It never varies with the toolkit;
#: ``{transcript_path}`` is replaced per run.
SYSTEM_PROMPT = "\n\n".join([_P1, _P2, _P3, _P4])
#: Added after the third paragraph with ``keep_history_tool``.
HISTORY_SENTENCE = (
    "Your context is also yours to prune with the history tool: history drop=[call ids] stubs those tool results."
)
SYSTEM_PROMPT_WITH_HISTORY = "\n\n".join([_P1, _P2, _P3, HISTORY_SENTENCE, _P4])

#: The KeepTools prompt when hide_other_builtins makes bash the model's only built-in tool (0.32 text).
KEEP_TOOLS_PROMPT = (
    "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. "
    "Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer "
    "needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, "
    "then answer briefly."
)
#: The KeepTools prompt: it adds bash and history to whatever else the host provides (0.32 text).
KEEP_TOOLS_ADAPTER_PROMPT = (
    "You also have bash, for running shell commands, writing scripts and inspecting files (set timeout_seconds for "
    "slow commands). Your context is yours to manage: when old tool output is no longer needed, call history with "
    "drop=[call ids] to replace those results with short stubs. Work until the task is done, then answer briefly."
)

BASH_DESCRIPTION = (
    "Run a shell command; returns its combined stdout and stderr, then a line [exit N, S.Ss] (or [killed after Ts "
    "timeout]). Set timeout_s for a slow command; for a long job run nohup CMD > LOG 2>&1 & and read LOG later."
)
BASH_LEGACY_DESCRIPTION = "Run a shell command; returns combined stdout/stderr."

SKILLS_HEADER = "Skills (read a skill's SKILL.md when a task matches):"
ATTACHMENTS_HEADER = "Attachments (files on disk, open them from bash):"

HOOKS_NOTICE = (
    "toolnexus/freehand: calls made through tn-tool pass Options.Hooks or the hooks of the client the adapter is "
    "layered on; with neither they run ungated"
)

PROMPT_APPEND, PROMPT_PREPEND, PROMPT_REPLACE = "append", "prepend", "replace"

DEFAULT_TIMEOUT_S = 120
DEFAULT_TOOL_OUTPUT_MAX_CHARS = 40000
DEFAULT_IMAGE_MAX_BYTES = 20 << 20

NOTE_REFUSED = "[harness] transcript.json was edited but could not be loaded (%s); the previous transcript is used."
NOTE_ROLLBACK = "[harness] the provider rejected your edited transcript.json; restored the last accepted version."

#: The clock and the machine facts of the context block (tests pin them).
now_func: Callable[[], datetime] = datetime.now


def _default_os_name() -> str:
    p = sys.platform
    if p.startswith("linux"):
        return "linux"
    if p == "win32" or p.startswith("cygwin"):
        return "windows"
    return p


os_name: str = _default_os_name()


def _default_git_root(d: str) -> str:
    try:
        out = subprocess.run(["git", "-C", d, "rev-parse", "--show-toplevel"], capture_output=True, text=True,
                             timeout=2, stdin=subprocess.DEVNULL)
    except (OSError, subprocess.SubprocessError):
        return ""
    return out.stdout.strip() if out.returncode == 0 else ""


git_root_func: Callable[[str], str] = _default_git_root


# --------------------------------------------------------------------------- options
@dataclass
class MeterUsage:
    """One model call's usage as the meter sees it. ``turn`` and ``line`` are set on the
    value ``on_meter`` receives."""

    model: str = ""
    context_tokens: int = 0
    prompt_tokens: int = 0
    completion_tokens: int = 0
    cache_read_tokens: int = 0
    cache_write_tokens: int = 0
    cache_hit_share: float = 0.0
    #: The model call's number in the conversation (from 1).
    turn: int = 0
    #: The meter note appended after the turn ("" with no_meter).
    line: str = ""


@dataclass
class MeterOptions:
    """Configures the KeepTools (0.32) meter line. ``cost`` prices one call; return None when the
    price is unknown (the line then says "cost n/a", never 0).

    Deprecated: the default surface always meters; use :attr:`FreehandOptions.cost`."""

    cost: Optional[Callable[[MeterUsage], Optional[float]]] = None


@dataclass
class PruneEvent:
    """One batched prune: the call ids whose results were actually replaced by stubs this
    turn, and the turn counter it happened on."""

    turn: int
    stubbed: list[str]


@dataclass
class TranscriptEdit:
    """What happened to a model edit of transcript.json."""

    #: The number of model calls made so far in the conversation.
    turn: int = 0
    #: "before-call" (checked before a model call), "after-round" (a round's tool results are in)
    #: or "rejected" (rolled back).
    when: str = ""
    #: The transcript the harness last wrote / the edited file (refused: the file as found).
    items_before: int = 0
    items_after: int = 0
    bytes_before: int = 0
    bytes_after: int = 0
    #: "adopted", "refused" or "rolled back".
    result: str = ""
    #: Why a file was refused.
    reason: str = ""


@dataclass
class FreehandOptions:
    """Adapter configuration (SPEC 8D freehand). Mirrors Go ``freehand.Options``.

    dir: working directory of bash ('' = the process's). shell: command prefix, default
    ["bash", "-lc"]; it may run commands elsewhere (["docker","exec","-i","c","bash","-lc"]), then
    set transcript_path_in_shell. acknowledge_trusted silences the one-time warning (it does NOT
    bypass any gate). prompt replaces the pinned SYSTEM_PROMPT (it may use {transcript_path});
    prompt_mode places it (append default, prepend, replace). keep_tools restores the 0.32 surface
    (every host tool stays a model tool, bash replaces the builtin one, history is added, no
    tn-tool bridge, no transcript file). keep_history_tool adds the history tool to the one-tool
    surface. model_tools names host tools that stay model tools beside bash on the default
    surface. hide_other_builtins (deprecated) drops the other builtins under keep_tools. hooks
    gate calls made through tn-tool; by default a run's calls pass the host hooks of the client
    running it. prune_every_turns batches history drops (0 = 4; 1 = next call). state_dir holds
    transcript.json, blobs/ and outputs/ (empty: a private per-run directory removed on close;
    set: used as given, one subdirectory per conversation id, kept). default_timeout_s is bash's
    timeout when the model sets none (0 = 120). tool_output_max_chars cuts longer bash output in
    the middle (0 = 40000; negative = no cap). image_max_bytes caps an image the model adds by
    path (0 = 20 MiB). no_meter turns the meter note off; cost prices one model call (None =
    unknown, the segment is omitted); context_window is the model's window for the meter.
    exclude_env removes environment variables matching these glob patterns from bash's
    environment. keep_host_compaction keeps stop recovery on (and, under keep_tools, the host's
    compact_on_overflow). max_turns is suggested when the host set none."""

    dir: str = ""
    shell: Optional[Sequence[str]] = None
    acknowledge_trusted: bool = False
    prompt: str = ""
    prompt_mode: str = PROMPT_APPEND
    keep_tools: bool = False
    keep_history_tool: bool = False
    model_tools: Optional[Sequence[str]] = None
    hide_other_builtins: bool = False
    hooks: Any = None
    prune_every_turns: int = 0
    on_prune: Optional[Callable[[PruneEvent], Any]] = None
    meter: Optional[MeterOptions] = None
    keep_host_compaction: bool = False
    max_turns: int = 0
    state_dir: str = ""
    default_timeout_s: int = 0
    tool_output_max_chars: int = 0
    image_max_bytes: int = 0
    no_meter: bool = False
    cost: Optional[Callable[[MeterUsage], Optional[float]]] = None
    context_window: int = 0
    on_meter: Optional[Callable[[MeterUsage], Any]] = None
    on_transcript_edit: Optional[Callable[[TranscriptEdit], Any]] = None
    exclude_env: Optional[Sequence[str]] = None
    transcript_path_in_shell: str = ""


# --------------------------------------------------------------------------- JSON like Go's
def _norm(v: Any) -> Any:
    """Floats with an integral value become ints, as Go marshals a float64 (1.0 -> 1)."""
    if isinstance(v, float):
        if v == v and abs(v) < 1e21 and v == int(v):
            return int(v)
        return v
    if isinstance(v, dict):
        return {k: _norm(x) for k, x in v.items()}
    if isinstance(v, (list, tuple)):
        return [_norm(x) for x in v]
    return v


def go_json(v: Any, *, escape_html: bool = True) -> str:
    """Compact JSON the way Go's encoding/json writes a map: keys sorted, no spaces, U+2028 and
    U+2029 escaped, and (unless escape_html is False) <, > and & escaped as \\u003c, \\u003e, \\u0026."""
    s = json.dumps(_norm(v), sort_keys=True, separators=(",", ":"), ensure_ascii=False)
    s = s.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
    if escape_html:
        s = s.replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")
    return s


def compact_json(schema: Any) -> str:
    """The input schema as compact JSON, keys sorted, no HTML escaping; None is {}."""
    if schema is None:
        return "{}"
    try:
        return go_json(schema, escape_html=False)
    except (TypeError, ValueError):
        return "{}"


def json_error_text(e: Exception) -> str:
    """A JSON parser error as one line without parentheses (the conformance <DETAIL>)."""
    if isinstance(e, json.JSONDecodeError):
        return "%s at line %d column %d" % (e.msg, e.lineno, e.colno)
    return re.sub(r"[()\n]", " ", str(e)).strip()


# --------------------------------------------------------------------------- pure rules
def tools_line(n: int, servers: Sequence[str]) -> str:
    """The context-block line naming the n bridged tools and the MCP servers they come from."""
    s = " (" + ", ".join(servers) + ")" if servers else ""
    return ("%d more tools are reachable from bash%s: tn-tool list [PREFIX] to see them, tn-tool help NAME for one's "
            "input, tn-tool call NAME '<json>' to call one." % (n, s))


def cap_output(out: str, limit: int, file: str) -> str:
    """Keep the first limit/2 and the last limit-limit/2 characters (code points) of an output
    longer than limit, with a marker naming the file that holds all of it. limit <= 0 = no cap."""
    if limit <= 0 or len(out) <= limit:
        return out
    n = len(out)
    head, tail = limit // 2, limit - limit // 2
    if not file:
        file = "(not saved)"
    return out[:head] + "\n\u2026[%d chars truncated; full output: %s]\u2026\n" % (n - limit, file) + out[n - tail:]


def bash_result(out: str, limit: int, out_file: str, timed_out: bool, secs: int, code: int, elapsed_s: float) -> str:
    """The bash tool's result text: the output cut by the cap, exactly one newline after a
    non-empty body (so everything before the last newline is the output byte for byte), then the
    tail line. ``elapsed_s`` is formatted like C's %.1f."""
    tail = "[exit %d, %.1fs]" % (code, elapsed_s)
    if timed_out:
        tail = "[killed after %ds timeout]" % secs
    body = cap_output(out, limit, out_file)
    if body != "":
        body += "\n"
    return body + tail


def list_desc(d: str) -> str:
    """The first description line, trimmed, capped at 120 code points with an ellipsis only when cut."""
    first = (d or "").split("\n", 1)[0].strip()
    return first[:120] + "\u2026" if len(first) > 120 else first


def swap_core(system: str, core: str, repl: str, mode: str) -> str:
    """Replace the core text the adapter's prompt placed in system with repl."""
    if core == repl:
        return system
    if system == core:
        return repl
    if mode == PROMPT_PREPEND and system.startswith(core + "\n\n"):
        return repl + system[len(core):]
    if mode != PROMPT_PREPEND and system.endswith("\n\n" + core):
        return system[: len(system) - len(core)] + repl
    i = system.rfind(core)
    if i >= 0:
        return system[:i] + repl + system[i + len(core):]
    return system


def skill_lines(skills: Sequence[Any]) -> list[str]:
    """The context block's skill lines, in name order (code points); a skill without a
    description is left out. ``skills`` are objects or dicts with name, description, location, origin."""

    def g(s: Any, k: str) -> str:
        v = s.get(k) if isinstance(s, dict) else getattr(s, k, None)
        return v or ""

    out: list[str] = []
    for s in sorted(skills, key=lambda s: g(s, "name")):
        if g(s, "description") == "":
            continue
        where = g(s, "location")
        if g(s, "origin") == "logical" or where == "":
            where = 'tn-tool call skill \'{"name":"' + g(s, "name") + '"}\''
        out.append("- " + g(s, "name") + ": " + g(s, "description") + " (" + where + ")")
    return out


def filter_env(env: dict[str, str], patterns: Optional[Sequence[str]]) -> dict[str, str]:
    """Drop the variables whose name matches a glob pattern."""
    if not patterns:
        return dict(env)
    import fnmatch

    pats = [p.replace("[^", "[!") for p in patterns]  # Go's path.Match negates with [^...]
    return {k: v for k, v in env.items() if not any(fnmatch.fnmatchcase(k, p) for p in pats)}


def thousands(n: int) -> str:
    return format(n, ",")


_UNSAFE_NAME = re.compile(r"[^A-Za-z0-9._-]")


def safe_dir_name(id_: str) -> str:
    """Maps a conversation id to one directory name."""
    s = _UNSAFE_NAME.sub("_", id_)
    if s != id_ or s in (".", "..") or len(s) > 80:
        digest = hashlib.sha256(id_.encode("utf-8")).hexdigest()[:8]
        if len(s) > 60:
            s = s[:60]
        s = s + "-" + digest
    return s


def sha_of(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def blob_ext(mime: str) -> str:
    return {
        "image/png": "png", "image/jpeg": "jpg", "image/jpg": "jpg", "image/gif": "gif", "image/webp": "webp",
        "application/pdf": "pdf", "audio/wav": "wav", "audio/x-wav": "wav", "audio/wave": "wav",
        "audio/mpeg": "mp3", "audio/mp3": "mp3", "text/plain": "txt",
    }.get((mime or "").lower(), "bin")


def image_mime(head: bytes) -> str:
    """Sniff png, jpeg, gif and webp by their magic bytes."""
    if head.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png"
    if head.startswith(b"\xff\xd8\xff"):
        return "image/jpeg"
    if head.startswith(b"GIF87a") or head.startswith(b"GIF89a"):
        return "image/gif"
    if len(head) >= 12 and head[:4] == b"RIFF" and head[8:12] == b"WEBP":
        return "image/webp"
    return ""


def is_remote_url(u: str) -> bool:
    low = (u or "").lower()
    return low.startswith("http://") or low.startswith("https://")


def write_atomic(path: str, data: bytes) -> None:
    """Write data to path through a temp file and a rename."""
    d, base = os.path.split(path)
    fd, tmp = tempfile.mkstemp(prefix=".tmp-" + base + "-", dir=d or ".")
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
        os.replace(tmp, path)
    except BaseException:
        try:
            os.remove(tmp)
        except OSError:
            pass
        raise


# --------------------------------------------------------------------------- items
# An item is a plain dict: {"id","role"} plus "parts" / "calls" / "call" / "text" when non-empty
# (Go's omitempty). A part: {"type"} plus text / mimeType / name / blob / bytes / url when set.
def _clean_part(p: dict[str, Any]) -> dict[str, Any]:
    out: dict[str, Any] = {"type": p.get("type") or ""}
    for k in ("text", "mimeType", "name", "blob", "bytes", "url"):
        v = p.get(k)
        if v not in (None, "", 0):
            out[k] = v
    return out


def _sorted(v: Any) -> Any:
    """v with every dict's keys sorted (Go marshals a map in key order) and integral floats as ints."""
    v = _norm(v)
    if isinstance(v, dict):
        return {k: _sorted(v[k]) for k in sorted(v)}
    if isinstance(v, list):
        return [_sorted(x) for x in v]
    return v


def _clean_item(it: dict[str, Any]) -> dict[str, Any]:
    out: dict[str, Any] = {"id": it.get("id") or "", "role": it.get("role") or ""}
    if it.get("parts"):
        out["parts"] = [_clean_part(p) for p in it["parts"]]
    if it.get("calls"):
        out["calls"] = [{"id": c.get("id") or "", "name": c.get("name") or "", "args": _sorted(c.get("args"))} for c in it["calls"]]
    if it.get("call"):
        out["call"] = it["call"]
    if it.get("text"):
        out["text"] = it["text"]
    return out


def encode_transcript(items: list[dict[str, Any]]) -> bytes:
    body = json.dumps({"items": [_clean_item(i) for i in items]}, indent=2, ensure_ascii=False)
    body = body.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
    return (body + "\n").encode("utf-8", "replace")


class _ItemError(Exception):
    pass


def _type_name(v: Any) -> str:
    return {str: "string", bool: "bool", int: "number", float: "number", list: "array", dict: "object",
            type(None): "null"}.get(type(v), type(v).__name__)


def _str_field(o: dict[str, Any], k: str, where: str) -> str:
    v = o.get(k)
    if v is None:
        return ""
    if not isinstance(v, str):
        raise _ItemError("cannot use a %s as the string %s of %s" % (_type_name(v), k, where))
    return v


def _parse_part(v: Any, where: str) -> dict[str, Any]:
    if v is None:
        return {"type": ""}
    if not isinstance(v, dict):
        raise _ItemError("cannot use a %s as a part of %s" % (_type_name(v), where))
    p: dict[str, Any] = {"type": _str_field(v, "type", where)}
    for k in ("text", "mimeType", "name", "blob", "url"):
        s = _str_field(v, k, where)
        if s:
            p[k] = s
    b = v.get("bytes")
    if b is not None:
        if isinstance(b, bool) or not isinstance(b, int):
            raise _ItemError("cannot use a %s as the integer bytes of %s" % (_type_name(b), where))
        if b:
            p["bytes"] = b
    return p


def _parse_call(v: Any, where: str) -> dict[str, Any]:
    if v is None:
        return {"id": "", "name": "", "args": None}
    if not isinstance(v, dict):
        raise _ItemError("cannot use a %s as a call of %s" % (_type_name(v), where))
    args = v.get("args")
    if args is not None and not isinstance(args, dict):
        raise _ItemError("cannot use a %s as the args of a call of %s" % (_type_name(args), where))
    return {"id": _str_field(v, "id", where), "name": _str_field(v, "name", where), "args": args}


def parse_item(v: Any) -> dict[str, Any]:
    """One item of an edited file with Go's struct decoding: unknown fields are dropped, null is
    the zero value, a wrong JSON type on a known field is an error."""
    if v is None:
        return {"id": "", "role": ""}
    if not isinstance(v, dict):
        raise _ItemError("cannot use a %s as an item" % _type_name(v))
    where = "item"
    it: dict[str, Any] = {"id": _str_field(v, "id", where), "role": _str_field(v, "role", where)}
    for key, parse in (("parts", _parse_part), ("calls", _parse_call)):
        raw = v.get(key)
        if raw is None:
            continue
        if not isinstance(raw, list):
            raise _ItemError("cannot use a %s as the array %s of an item" % (_type_name(raw), key))
        parsed = [parse(x, where) for x in raw]
        if parsed:
            it[key] = parsed
    for k in ("call", "text"):
        s = _str_field(v, k, where)
        if s:
            it[k] = s
    return it


def validate_items(items: list[dict[str, Any]]) -> Optional[str]:
    """Checks the shape SPEC 8D requires of the file; returns the reason it is not valid, or None."""
    if not items:
        return "no items"
    if items[0].get("role") != "user":
        return "the first item is not a user item"
    open_: set[str] = set()  # calls of the latest assistant item still waiting for a result
    seen: set[str] = set()
    for i, it in enumerate(items):
        label = it.get("id") or "#%d" % (i + 1)
        role = it.get("role")
        if role in ("user", "note"):
            continue
        if role == "assistant":
            if open_:
                return "call %s has no tool result" % min(open_)
            for c in it.get("calls") or []:
                if not c.get("id") or not c.get("name"):
                    return "item %s has a call without an id or name" % label
                if c["id"] in seen:
                    return "call id %s is used twice" % c["id"]
                seen.add(c["id"])
                open_.add(c["id"])
        elif role == "tool":
            call = it.get("call") or ""
            if call not in open_:
                if call in seen:
                    return ("call %s has more than one tool result, or its result does not follow the assistant "
                            "item that made it" % call)
                return "tool result %s answers no call" % label
            open_.discard(call)
        else:
            return 'item %s has unknown role "%s"' % (label, role or "")
    if open_:
        return "call %s has no tool result" % min(open_)
    return None


# --------------------------------------------------------------------------- wire helpers
def _maps(v: Any) -> list[dict[str, Any]]:
    return [x for x in v if isinstance(x, dict)] if isinstance(v, list) else []


def _s(m: dict[str, Any], k: str) -> str:
    v = m.get(k)
    return v if isinstance(v, str) else ""


def _is_system(m: Any) -> bool:
    return isinstance(m, dict) and m.get("role") == "system"


def _has_tool_result(m: dict[str, Any]) -> bool:
    for b in _maps(m.get("content")):
        if b.get("type") == "tool_result":
            return True
    for b in _maps(m.get("parts")) if m.get("role") != "tool" else []:
        if "functionResponse" in b:
            return True
    return False


def _part_from_map(m: dict[str, Any]) -> Optional[dict[str, Any]]:
    """A section 1B part (or an anthropic text/image block) from a dict, or None."""
    t = _s(m, "type")
    if t == "text":
        return {"type": "text", "text": _s(m, "text")}
    if t in ("image", "file", "audio"):
        cp = {"type": t, "mimeType": _s(m, "mimeType"), "data": _s(m, "data"), "url": _s(m, "url"), "name": _s(m, "name")}
        src = m.get("source")
        if isinstance(src, dict):  # anthropic image block
            cp["data"] = _s(src, "data")
            cp["mimeType"] = _s(src, "media_type")
        return cp
    return None


def _content_parts(v: Any) -> Optional[list[dict[str, Any]]]:
    """A section 1B part list in any of its in-memory shapes, or None when v is not one."""
    if not isinstance(v, list):
        return None
    out: list[dict[str, Any]] = []
    for e in v:
        if hasattr(e, "type") and not isinstance(e, dict):  # a ContentPart
            from ..content import to_dict

            e = to_dict(e)
        if not isinstance(e, dict):
            return None
        cp = _part_from_map(e)
        if cp is None:
            return None
        out.append(cp)
    return out or None


def _join_text(parts: list[dict[str, Any]]) -> str:
    return "\n".join(p.get("text") or "" for p in parts if p.get("type") == "text")


def _cp(type_: str, **kw: Any) -> dict[str, Any]:
    """A section 1B part dict with only the fields it carries."""
    out: dict[str, Any] = {"type": type_}
    for k, v in kw.items():
        if v not in (None, ""):
            out[k] = v
    return out


def _text_cp(t: str) -> dict[str, Any]:
    return {"type": "text", "text": t}




# --------------------------------------------------------------------------- run state
@dataclass
class CtxInfo:
    """What the context block needs from the run's toolkit."""

    skills: list[str] = field(default_factory=list)  # "- NAME: DESCRIPTION (PATH)" lines
    bridged: int = 0
    servers: list[str] = field(default_factory=list)


class RunState:
    """One run's (or one conversation's) transcript: transcript.json, blobs/ and outputs/ under
    a state directory, and the bookkeeping (freehand.json) that lets a resumed conversation
    continue. The adapter ``a`` supplies ``o`` (options), ``shell``, ``work_dir()`` and ``core_text()``."""

    def __init__(self, a: Any, dir: str, style: str, start: datetime) -> None:  # noqa: A002
        self.a = a
        self.lock = threading.RLock()
        self.dir = dir
        self.style = style or "openai"
        self.start = start
        self.items: list[dict[str, Any]] = []
        self.meta: dict[str, Any] = {"hostSeen": 0, "nextId": 0, "calls": 0, "in": 0, "cached": 0, "out": 0,
                                     "cost": 0.0, "costKnown": True}
        self.fresh = True  # attached by this run: the next sync applies the resume rule
        self.sha = ""  # SHA-256 of the transcript.json the harness last wrote or adopted
        self.size = 0
        self.refused = ""  # SHA-256 of a refused file, not reported twice
        self.sys: Any = None  # the leading system message of the last request (openai)
        self.pending: Optional[MeterUsage] = None
        self.bash_turn = 0
        self.bash_k = 0
        self.info = CtxInfo()
        self.last_sent: list[dict[str, Any]] = []
        self.last_accepted: list[dict[str, Any]] = []
        self.since: list[dict[str, Any]] = []  # appended after last_accepted was taken
        self.accepted = False
        self.edit_in_flight = False
        self.dirty = False

    # ------------------------------------------------------------------ files
    def transcript_path(self) -> str:
        return os.path.join(self.dir, "transcript.json")

    def meta_path(self) -> str:
        return os.path.join(self.dir, "freehand.json")

    def load(self) -> None:
        """Read a stored transcript and its bookkeeping, when present."""
        try:
            with open(self.meta_path(), "rb") as f:
                m = json.loads(f.read().decode("utf-8"))
            if isinstance(m, dict):
                for k in self.meta:
                    if k in m and isinstance(m[k], type(self.meta[k])) or (k in m and k == "cost" and isinstance(m[k], (int, float))):
                        self.meta[k] = m[k]
        except (OSError, ValueError):
            pass
        try:
            with open(self.transcript_path(), "rb") as f:
                b = f.read()
            raw = json.loads(b.decode("utf-8"))
            items = [parse_item(x) for x in raw["items"]]
        except (OSError, ValueError, KeyError, TypeError, _ItemError):
            return
        if validate_items(items) is not None:
            return
        self.items = items
        self.sha, self.size = sha_of(b), len(b)

    def save(self) -> None:
        """Write transcript.json and freehand.json. The lock is held."""
        b = encode_transcript(self.items)
        try:
            write_atomic(self.transcript_path(), b)
            self.sha, self.size = sha_of(b), len(b)
        except OSError:
            pass
        try:
            write_atomic(self.meta_path(), json.dumps(_norm(self.meta), separators=(",", ":")).encode("utf-8"))
        except OSError:
            pass
        self.dirty = False

    # ------------------------------------------------------------------ items
    def append_item(self, it: dict[str, Any]) -> None:
        """Add it with a fresh id (unless it has one) and record it for a rollback."""
        if not it.get("id"):
            self.meta["nextId"] += 1
            it["id"] = "i%d" % self.meta["nextId"]
        self.items.append(it)
        if self.accepted:
            self.since.append(it)
        self.dirty = True

    def note(self, text: str) -> None:
        self.append_item({"role": "note", "text": text})

    def sync(self, msgs: list[Any], when: str) -> None:
        """Bring the transcript up to date at a turn boundary: adopt (or refuse) a model edit of the
        file, append the messages the loop added since the last sync, then the notes, and write the
        file. The lock is held."""
        adopt = self.check_edit(when)
        before = len(self.items)
        fresh = self.new_messages(msgs)
        new_items, attached = self.from_wire(fresh)
        if not self.items and adopt is None:
            block = self.context_block(attached)
            if block:
                self.items.append({"id": "c0", "role": "user", "parts": [_text_cp(block)]})
                self.dirty = True
        for it in new_items:
            self.append_item(it)
        if adopt is not None:
            t = len(self.items) - before
            msg = "[harness] loaded your edited transcript.json (%d -> %d items" % (adopt.items_before, adopt.items_after)
            if t > 0:
                msg += "; the %d items of the current turn were appended after them" % t
            self.note(msg + ").")
        if self.pending is not None:
            if not self.a.o.no_meter and self.pending.line != "":
                self.note(self.pending.line)
            self.pending = None
        if self.dirty:
            self.save()
        if adopt is not None and self.a.o.on_transcript_edit is not None:
            adopt.turn = self.meta["calls"]
            self.a.o.on_transcript_edit(adopt)

    def new_messages(self, msgs: list[Any]) -> list[Any]:
        """The loop messages not yet in the transcript."""
        host_seen = self.meta["hostSeen"]
        if self.fresh and self.items and len(msgs) <= host_seen:
            # a resumed conversation whose host history is no longer than when the file was last
            # synced: the host rewound or dropped turns, so the file no longer describes it.
            # Rebuild from the host's history (keeping c0).
            self.items = keep_context_block(self.items)
            out = msgs
        elif self.fresh and self.items:
            # a resumed conversation: the host's history is already in the file
            if host_seen > 0 and len(msgs) > host_seen and not _is_system(msgs[host_seen]):
                out = msgs[host_seen:]
            else:
                out = trailing_turn(msgs)
        elif len(msgs) >= host_seen:
            out = msgs[host_seen:]
        else:
            # the host shortened its working transcript (a reactive compaction): rebuild
            self.items = keep_context_block(self.items)
            out = msgs
        self.fresh = False
        self.meta["hostSeen"] = len(msgs)
        return list(out)

    # ------------------------------------------------------------------ edits
    def check_edit(self, when: str) -> Optional[TranscriptEdit]:
        """Compare transcript.json with what the harness last wrote and adopt a valid edit (None
        when there is none or it was refused). The lock is held."""
        try:
            with open(self.transcript_path(), "rb") as f:
                b = f.read()
        except OSError:
            return None
        if self.sha == "":
            return None  # never written yet: the harness writes it
        digest = sha_of(b)
        if digest == self.sha or digest == self.refused:
            return None
        ev = TranscriptEdit(when=when, items_before=len(self.items), bytes_before=self.size, bytes_after=len(b))
        reason = ""
        items: list[dict[str, Any]] = []
        count = 0
        try:
            raw = json.loads(b.decode("utf-8"))
        except (ValueError, UnicodeDecodeError) as e:
            raw = None
            reason = "not valid JSON: " + json_error_text(e)
        if not reason and not isinstance(raw, dict):
            reason = "not valid JSON: the top level is not an object"
        if not reason and not isinstance(raw.get("items"), list):
            reason = "no items array"
        if not reason:
            lst = raw["items"]
            count = len(lst)
            try:
                items = [parse_item(x) for x in lst]
            except _ItemError as e:
                reason = "an item is not a valid object: " + json_error_text(e)
            else:
                reason = validate_items(items) or ""
        if reason:
            self.refused = digest
            ev.result, ev.reason, ev.items_after = "refused", reason, count
            self.note(NOTE_REFUSED % reason)
            if self.a.o.on_transcript_edit is not None:
                e = copy.copy(ev)
                e.turn = self.meta["calls"]
                self.a.o.on_transcript_edit(e)
            return None
        self.load_input_parts(items)
        for it in items:
            if not it.get("id"):
                self.meta["nextId"] += 1
                it["id"] = "i%d" % self.meta["nextId"]
        self.items = items
        self.sha, self.size = digest, len(b)
        self.edit_in_flight = True
        self.dirty = True
        ev.result, ev.items_after = "adopted", len(items)
        return ev

    def rejected(self, status: int, body: str) -> Optional[dict[str, Any]]:
        """Restore the last transcript the provider accepted when it refused a request that carried
        an adopted edit, and retry the call once with it. Returns the override or None."""
        with self.lock:
            if not self.edit_in_flight or not self.accepted:
                return None
            low = (body or "").lower()
            if status != 400 and not (status == 422 and ("message" in low or "input" in low)):
                return None
            before, bytes_before = len(self.items), self.size
            self.items = list(self.last_accepted) + list(self.since)
            self.since = list(self.since)
            self.edit_in_flight = False
            self.note(NOTE_ROLLBACK)
            self.save()
            if self.a.o.on_transcript_edit is not None:
                self.a.o.on_transcript_edit(TranscriptEdit(
                    turn=self.meta["calls"], when="rejected", items_before=before, items_after=len(self.items),
                    bytes_before=bytes_before, bytes_after=self.size, result="rolled back"))
            send = self.render()
            self.last_sent = list(self.items)
            return {"send": send}

    # ------------------------------------------------------------------ meter
    def observe(self, model: str, u: dict[str, Any]) -> None:
        """Record one model call: the meter's numbers, and that the request was accepted (the
        transcript it carried becomes the rollback point)."""
        with self.lock:
            o = self.a.o
            self.meta["calls"] += 1
            self.last_accepted, self.since, self.accepted = self.last_sent, [], True
            self.edit_in_flight = False
            self.dirty = True
            prompt = int(u.get("prompt_tokens") or 0)
            comp = int(u.get("completion_tokens") or 0)
            cr = int(u.get("cache_read_tokens") or 0)
            cw = int(u.get("cache_write_tokens") or 0)
            if prompt + comp + cr + cw == 0:
                return  # no usage reported: no meter line
            ctx = prompt + cw
            if self.style == "anthropic":
                ctx += cr  # anthropic's input_tokens excludes the cache
            mu = MeterUsage(model=model, context_tokens=ctx, prompt_tokens=prompt, completion_tokens=comp,
                            cache_read_tokens=cr, cache_write_tokens=cw, turn=self.meta["calls"])
            if ctx > 0:
                mu.cache_hit_share = cr / ctx
            self.meta["in"] += ctx
            self.meta["cached"] += cr
            self.meta["out"] += comp
            cost = o.cost
            if cost is None and o.meter is not None:
                cost = o.meter.cost
            usd = cost(mu) if cost is not None else None
            if usd is not None and self.meta["costKnown"]:
                self.meta["cost"] += usd
            else:
                self.meta["costKnown"] = False
            if not o.no_meter:
                mu.line = self.meter_line(ctx)
            self.pending = mu
            if o.on_meter is not None:
                o.on_meter(mu)

    def meter_line(self, ctx_tokens: int) -> str:
        """SPEC 8D's meter note."""
        o = self.a.o
        s = "[harness] turn %d | context %s" % (self.meta["calls"], thousands(ctx_tokens))
        if o.context_window > 0:
            s += " / %s" % thousands(o.context_window)
        s += " tokens | total in %s (cached %s) out %s" % (
            thousands(self.meta["in"]), thousands(self.meta["cached"]), thousands(self.meta["out"]))
        if self.meta["costKnown"]:
            s += " | $%.2f" % self.meta["cost"]
        td = now_func() - self.start
        ns = ((td.days * 86400 + td.seconds) * 1_000_000 + td.microseconds) * 1000
        mins, nsec = divmod(ns, 60_000_000_000)
        s += " | %.1f min elapsed" % (float(mins) + float(nsec) / (60 * 1e9))
        return s

    def save_output(self, out: str) -> str:
        """Keep one bash call's full output under outputs/ and return its path ("" when it could not
        be written)."""
        with self.lock:
            turn = self.meta["calls"]
            if self.bash_turn != turn:
                self.bash_turn, self.bash_k = turn, 0
            self.bash_k += 1
            k = self.bash_k
        d = os.path.join(self.dir, "outputs")
        try:
            os.makedirs(d, mode=0o700, exist_ok=True)
            p = os.path.join(d, "t%03d_c%d.txt" % (turn, k))
            with open(p, "wb") as f:
                f.write(out.encode("utf-8", "surrogateescape") if _has_surrogates(out) else out.encode("utf-8"))
            os.chmod(p, 0o600)
            return p
        except OSError:
            return ""

    # ------------------------------------------------------------------ context block
    def environment_line(self) -> str:
        cwd = self.a.work_dir()
        line = "Environment: cwd %s | OS %s | shell %s | date %s" % (
            cwd, os_name, os.path.basename(self.a.shell[0]), now_func().strftime("%Y-%m-%d"))
        root = git_root_func(cwd)
        if root:
            line += " | git root " + root
        return line

    def context_block(self, attached: list[dict[str, Any]]) -> str:
        """The text of the leading user item of a new transcript."""
        lines: list[str] = []
        env = self.environment_line()
        if env:
            lines.append(env)
        if self.info.skills:
            lines.append(SKILLS_HEADER)
            lines.extend(self.info.skills)
        if self.info.bridged > 0:
            lines.append(tools_line(self.info.bridged, self.info.servers))
        if attached:
            lines.append(ATTACHMENTS_HEADER)
            for p in attached:
                lines.append("- %s  %s  %s  %d bytes" % (
                    os.path.join(self.dir, "blobs", p["blob"]), p.get("mimeType", ""), p.get("name", ""), p.get("bytes", 0)))
        return "\n".join(lines)

    # ------------------------------------------------------------------ system message
    def current_system(self, sys_msg: Any) -> Any:
        """The system message to send: a stored system message (a resumed conversation) carries the
        transcript path an earlier run filled in, often a private directory removed since, so the core
        text inside it is pointed at this run's transcript.json."""
        if not isinstance(sys_msg, dict) or not isinstance(sys_msg.get("content"), str):
            return sys_msg
        text = sys_msg["content"]
        path = self.a.o.transcript_path_in_shell or self.transcript_path()
        fixed = rerender_path(text, self.a.core_text(), path)
        if fixed == text:
            return sys_msg
        return {**sys_msg, "content": fixed}

    # ------------------------------------------------------------------ blobs and attachments
    def save_blob(self, kind: str, mime: str, name: str, data: bytes) -> dict[str, Any]:
        blob = hashlib.sha256(data).hexdigest() + "." + blob_ext(mime)
        d = os.path.join(self.dir, "blobs")
        os.makedirs(d, mode=0o700, exist_ok=True)
        p = os.path.join(d, blob)
        if not os.path.exists(p):
            write_atomic(p, data)
        return _clean_part({"type": kind, "mimeType": mime, "name": name, "blob": blob, "bytes": len(data)})

    def read_blob(self, blob: str) -> bytes:
        if blob != os.path.basename(blob) or blob.startswith("."):
            raise OSError("bad blob name")
        with open(os.path.join(self.dir, "blobs", blob), "rb") as f:
            return f.read()

    def store_part(self, cp: dict[str, Any]) -> dict[str, Any]:
        """A section 1B part as a transcript part: text stays text, inline data becomes a blob, a
        remote URL is kept."""
        t = cp.get("type") or ""
        if t in ("text", ""):
            return _clean_part({"type": "text", "text": cp.get("text") or ""})
        data_b64, mime, url = cp.get("data") or "", cp.get("mimeType") or "", cp.get("url") or ""
        if data_b64:
            try:
                data = base64.b64decode(data_b64, validate=True)
            except (binascii.Error, ValueError):
                return _clean_part({"type": "text", "text": "[%s not stored: bad base64]" % t})
        elif url.startswith("data:"):
            meta, _, payload = url[5:].partition(",")
            m = meta.split(";", 1)[0]
            if m != "" and mime == "":
                mime = m
            try:
                data = base64.b64decode(payload, validate=True)
            except (binascii.Error, ValueError):
                return _clean_part({"type": "text", "text": "[%s not stored: bad data URL]" % t})
        else:
            return _clean_part({"type": t, "mimeType": mime, "name": cp.get("name") or "", "url": url})
        try:
            return self.save_blob(t, mime, cp.get("name") or "", data)
        except OSError as e:
            return _clean_part({"type": "text", "text": "[%s not stored: %s]" % (t, e)})

    def save_tool_parts(self, parts: Sequence[Any]) -> list[str]:
        """Store a bridged tool's non-text parts and return one announcement line per part, for
        tn-tool's output."""
        with self.lock:
            lines: list[str] = []
            for cp in parts:
                if not isinstance(cp, dict):
                    from ..content import to_dict

                    cp = to_dict(cp)
                if cp.get("type") in ("text", "", None):
                    continue
                p = self.store_part(cp)
                if not p.get("blob"):
                    if p.get("url"):
                        lines.append("[%s at %s %s]" % (cp.get("type"), p["url"], cp.get("mimeType") or ""))
                    else:
                        lines.append(p.get("text") or "")
                    continue
                lines.append("[%s saved: %s %s %d bytes; add it to transcript.json to view it]" % (
                    p["type"], os.path.join(self.dir, "blobs", p["blob"]), p.get("mimeType", ""), p.get("bytes", 0)))
            return lines

    def allowed_roots(self) -> list[str]:
        out: list[str] = []
        for r in (self.a.work_dir(), self.dir, tempfile.gettempdir(), "/tmp"):
            if not r:
                continue
            try:
                out.append(os.path.realpath(r, strict=True))
            except OSError:
                pass
        return out

    def load_image(self, url: str) -> tuple[Optional[dict[str, Any]], str]:
        """Load an input-form image part, or say why it cannot."""
        p = url[len("file://"):] if url.startswith("file://") else url
        if not os.path.isabs(p):
            p = os.path.join(self.a.work_dir(), p)
        try:
            real = os.path.realpath(p, strict=True)
            st = os.stat(real)
        except OSError:
            return None, "not found"
        import stat as _stat

        if not _stat.S_ISREG(st.st_mode):
            return None, "not a regular file"
        if not any(_within(real, r) for r in self.allowed_roots()):
            return None, "outside allowed folders"
        limit = self.a.o.image_max_bytes
        if limit <= 0:
            limit = DEFAULT_IMAGE_MAX_BYTES
        if st.st_size > limit:
            return None, "too large"
        try:
            with open(real, "rb") as f:
                data = f.read(limit + 1)
        except OSError:
            return None, "not found"
        mime = image_mime(data)
        if mime == "":
            return None, "not an image"
        try:
            return self.save_blob("image", mime, os.path.basename(real), data), ""
        except OSError:
            return None, "not found"

    def load_input_parts(self, items: list[dict[str, Any]]) -> None:
        """Rewrite every input-form image part of an edited transcript to the stored form, or to the
        text [image not attached: REASON]."""
        for it in items:
            parts = it.get("parts") or []
            for j, p in enumerate(parts):
                u = p.get("url") or ""
                if p.get("blob") or u == "" or is_remote_url(u) or u.startswith("data:"):
                    continue
                if p.get("type") != "image":
                    parts[j] = {"type": "text", "text": "[%s not attached: only images can be added by path]" % p.get("type")}
                    continue
                part, why = self.load_image(u)
                if why:
                    parts[j] = {"type": "text", "text": "[image not attached: " + why + "]"}
                else:
                    parts[j] = part

    # ------------------------------------------------------------------ wire -> items
    def from_wire(self, msgs: list[Any]) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
        """Convert loop messages (openai or anthropic canonical shapes) to items, storing
        attachments as blobs. Also returns the user attachments it stored (for the context block)."""
        items: list[dict[str, Any]] = []
        attached: list[dict[str, Any]] = []
        for m in msgs:
            if not isinstance(m, dict):
                continue
            role = m.get("role")
            if role == "system":
                continue
            if role == "user":
                if _has_tool_result(m):
                    text: list[dict[str, Any]] = []
                    for b in _maps(m.get("content")):
                        if b.get("type") == "tool_result":
                            items.append({"role": "tool", "call": _s(b, "tool_use_id"),
                                          "parts": self.result_parts(b.get("content"), b.get("parts"))})
                        elif b.get("type") == "text":
                            text.append({"type": "text", "text": _s(b, "text")})
                    if text:
                        items.append({"role": "user", "parts": text})
                    continue
                parts = self.user_parts(m.get("content"))
                for p in parts:
                    if p.get("blob"):
                        attached.append(p)
                items.append({"role": "user", "parts": parts})
            elif role in ("assistant", "model"):
                items.append(self.assistant_item(m))
            elif role == "tool":
                items.append({"role": "tool", "call": _s(m, "tool_call_id"),
                              "parts": self.result_parts(m.get("content"), m.get("parts"))})
        return items, attached

    def user_parts(self, content: Any) -> list[dict[str, Any]]:
        """A user message's content as transcript parts."""
        if isinstance(content, str):
            return [{"type": "text", "text": content}]
        cps = _content_parts(content)
        if cps is not None:
            return [self.store_part(cp) for cp in cps]
        out = [{"type": "text", "text": b["text"]} for b in _maps(content) if isinstance(b.get("text"), str)]
        if not out:
            out = [{"type": "text", "text": "<nil>" if content is None else str(content)}]
        return out

    def result_parts(self, content: Any, parts: Any) -> list[dict[str, Any]]:
        """A tool result: its text, then its attachments."""
        out: list[dict[str, Any]] = []
        if isinstance(content, str):
            out.append({"type": "text", "text": content})
        else:
            cps = _content_parts(content)
            if cps is not None:
                out.extend(self.store_part(cp) for cp in cps)
            else:
                out.extend({"type": "text", "text": b["text"]} for b in _maps(content) if isinstance(b.get("text"), str))
        cps = _content_parts(parts)
        if cps is not None:
            out.extend(self.store_part(cp) for cp in cps)
        if not out:
            out = [{"type": "text", "text": ""}]
        return out

    def assistant_item(self, m: dict[str, Any]) -> dict[str, Any]:
        """An assistant message (openai content + tool_calls, or anthropic text/tool_use blocks) as an item."""
        it: dict[str, Any] = {"role": "assistant"}
        parts: list[dict[str, Any]] = []
        calls: list[dict[str, Any]] = []
        c = m.get("content")
        if isinstance(c, str):
            if c != "":
                parts.append({"type": "text", "text": c})
        else:
            for b in _maps(c):
                if b.get("type") == "text":
                    t = _s(b, "text")
                    if t != "":
                        parts.append({"type": "text", "text": t})
                elif b.get("type") == "tool_use":
                    args = b.get("input")
                    calls.append({"id": _s(b, "id"), "name": _s(b, "name"), "args": args if isinstance(args, dict) else {}})
        for tc in _maps(m.get("tool_calls")):
            fn = tc.get("function") if isinstance(tc.get("function"), dict) else {}
            args: Any = {}
            a = fn.get("arguments")
            if isinstance(a, str):
                if a.strip() != "":
                    try:
                        parsed = json.loads(a)
                    except ValueError:
                        args = {"_raw": a}
                    else:
                        if parsed is None:
                            args = None
                        elif isinstance(parsed, dict):
                            args = parsed
                        else:
                            args = {"_raw": a}
            elif isinstance(a, dict):
                args = a
            calls.append({"id": _s(tc, "id"), "name": _s(fn, "name"), "args": args})
        if parts:
            it["parts"] = parts
        if calls:
            it["calls"] = calls
        return it

    # ------------------------------------------------------------------ items -> wire
    def render(self) -> list[Any]:
        """The request messages for the style, from the transcript. The lock is held."""
        out: list[Any] = []
        if self.sys is not None and self.style != "anthropic":
            out.append(self.sys)
        names: dict[str, str] = {}
        anthropic = self.style == "anthropic"
        items = self.items
        i = 0
        while i < len(items):
            it = items[i]
            role = it.get("role")
            if role == "user":
                out.append({"role": "user", "content": self.user_content(it.get("parts") or [])})
            elif role == "note":
                lines = [it.get("text") or ""]
                while i + 1 < len(items) and items[i + 1].get("role") == "note":
                    i += 1
                    lines.append(items[i].get("text") or "")
                out.append({"role": "user", "content": "\n".join(lines)})
            elif role == "assistant":
                calls = it.get("calls") or []
                for c in calls:
                    names[c.get("id")] = c.get("name")
                if anthropic:
                    blocks: list[Any] = []
                    t = _join_text(it.get("parts") or [])
                    if t != "":
                        blocks.append({"type": "text", "text": t})
                    for c in calls:
                        blocks.append({"type": "tool_use", "id": c["id"], "name": c["name"], "input": c.get("args") or {}})
                    if blocks:
                        out.append({"role": "assistant", "content": blocks})
                else:
                    msg: dict[str, Any] = {"role": "assistant", "content": _join_text(it.get("parts") or [])}
                    if calls:
                        msg["tool_calls"] = [{"id": c["id"], "type": "function",
                                              "function": {"name": c["name"], "arguments": go_json(c.get("args") or {})}}
                                             for c in calls]
                    out.append(msg)
            elif role == "tool":
                if anthropic:
                    blocks = []
                    while True:
                        t = items[i]
                        text, atts = self.result_content(t.get("parts") or [])
                        b: dict[str, Any] = {"type": "tool_result", "tool_use_id": t.get("call"), "content": text}
                        if atts:
                            b["parts"] = atts
                        blocks.append(b)
                        if i + 1 < len(items) and items[i + 1].get("role") == "tool":
                            i += 1
                            continue
                        break
                    out.append({"role": "user", "content": blocks})
                else:
                    text, atts = self.result_content(it.get("parts") or [])
                    msg = {"role": "tool", "tool_call_id": it.get("call"), "content": text}
                    if atts:
                        msg["parts"] = atts
                        msg["name"] = names.get(it.get("call"), "")
                    out.append(msg)
            i += 1
        return out

    def user_content(self, parts: list[dict[str, Any]]) -> Any:
        """A plain string for one text part, else a section 1B part list."""
        if len(parts) == 1 and parts[0].get("type") == "text":
            return parts[0].get("text") or ""
        out = [self.render_part(p) for p in parts]
        return out if out else ""

    def result_content(self, parts: list[dict[str, Any]]) -> tuple[str, list[dict[str, Any]]]:
        """A tool result's text and the attachments the style carries; the others become text."""
        texts: list[str] = []
        atts: list[dict[str, Any]] = []
        for p in parts:
            cp = self.render_part(p)
            if cp.get("type") == "text":
                texts.append(cp.get("text", ""))
            else:
                atts.append(cp)
        return "\n".join(texts), atts

    def _supported(self, cp: dict[str, Any]) -> bool:
        return part_supported(self.style, cp)  # type: ignore[arg-type]

    def render_part(self, p: dict[str, Any]) -> dict[str, Any]:
        """A transcript part as a section 1B part the style can carry, or a text note naming its file."""
        t = p.get("type")
        if t == "text":
            return _text_cp(p.get("text") or "")
        if p.get("blob"):
            try:
                data = self.read_blob(p["blob"])
            except OSError:
                return _text_cp("[%s missing: blobs/%s]" % (t, p["blob"]))
            cp = _cp(t, mimeType=p.get("mimeType"), data=base64.b64encode(data).decode("ascii"), name=p.get("name"))
            if not self._supported(cp):
                return _text_cp("[%s attached: blobs/%s %s %d bytes; open it from bash]" % (
                    t, p["blob"], p.get("mimeType", ""), p.get("bytes", 0)))
            return cp
        u = p.get("url") or ""
        if is_remote_url(u):
            cp = _cp(t, mimeType=p.get("mimeType"), url=u, name=p.get("name"))
            if not self._supported(cp):
                return _text_cp("[%s attached: %s]" % (t, u))
            return cp
        if u != "":
            return _text_cp("[image not attached: not loaded]")
        return _text_cp("")


def _has_surrogates(s: str) -> bool:
    try:
        s.encode("utf-8")
        return False
    except UnicodeEncodeError:
        return True


def _within(p: str, root: str) -> bool:
    try:
        rel = os.path.relpath(p, root)
    except ValueError:
        return False
    return rel != ".." and not rel.startswith(".." + os.sep) and not os.path.isabs(rel)


def keep_context_block(items: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """items reduced to the first-message context block (c0)."""
    return [it for it in items if it.get("id") == "c0"]


def trailing_turn(msgs: list[Any]) -> list[Any]:
    """The messages after the last assistant or tool message."""
    for i in range(len(msgs) - 1, -1, -1):
        m = msgs[i]
        if not isinstance(m, dict):
            continue
        if m.get("role") in ("assistant", "tool", "model"):
            return msgs[i + 1:]
        if _has_tool_result(m):
            return msgs[i + 1:]
    return msgs


def rerender_path(system: str, core: str, path: str) -> str:
    """Replace, in system, the core text as rendered with any transcript path by the core text
    rendered with path."""
    if path == "" or TRANSCRIPT_PLACEHOLDER not in core:
        return system
    parts = core.split(TRANSCRIPT_PLACEHOLDER)
    pat: list[str] = []
    for i, p in enumerate(parts):
        if i > 0:
            pat.append(r"[^\n]*" if p == "" and i == len(parts) - 1 else r"[^\n]*?")
        pat.append(re.escape(p))
    try:
        rx = re.compile("".join(pat))
    except re.error:
        return system
    repl = core.replace(TRANSCRIPT_PLACEHOLDER, path)
    return rx.sub(lambda _m: repl, system)
