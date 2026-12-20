"""Unified LLM client — the host loop.

Give it a plain base URL + a style ("openai" | "anthropic") and it runs the whole
tool-calling agent loop against a :class:`Toolkit`. See ../../SPEC.md §8. Mirrors
the JS reference (``js/src/client.ts``).

Uses only the standard library (``urllib`` + ``json``); the blocking POST runs in
a thread via ``asyncio.to_thread``. For streaming, the blocking SSE read runs in a
worker thread that feeds an :class:`asyncio.Queue`, and the async generator yields
from that queue (no third-party deps). The API key is read from the ``api_key`` arg,
the env var named by ``api_key_env``, or ONLY the env var belonging to the
``base_url`` host (SPEC §4C) — never another provider's — and is NEVER printed.

Resilience: the LLM request retries on 429/500/502/503/504/529 + network errors (widen the set
with ``retryable_statuses``) with exponential
backoff + jitter (honoring ``Retry-After``); a whole-run ``timeout_ms`` deadline
(and an optional external :class:`asyncio.Event` cancel token) aborts the run.
Aborts/timeouts are not retried.

Memory: ``run(prompt, toolkit, history=...)`` continues a prior transcript;
:class:`Conversation` (``client.conversation(toolkit)``) is the stateful wrapper.
"""
from __future__ import annotations

import asyncio
import contextvars
import copy
import inspect
import itertools
import json
import os
import queue as queue_mod
import random
import re
import sys
import functools
import http.client
import select
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import weakref
from dataclasses import dataclass, field
from datetime import datetime, timezone
from typing import Any, AsyncGenerator, Callable, Iterable, Literal, Mapping, Optional, Protocol, TypedDict, Union

from .content import (
    ContentPartError,
    UnsupportedPartError,
    encode_part,
    get_max_part_bytes,
    is_part_dict,
    normalize_parts,
    placeholder_text,
    summarize,
)
from .toolkit import Toolkit
from .translate import (
    TranslatedToolCall,
    TranslateResult,
    args_string,
    finish_reason_for,
    has_system_message,
    openai_messages_to_anthropic,
    openai_tool_choice_to_anthropic,
    openai_tools_to_anthropic,
)
from .prompt_cache import PromptCacheOptions, apply_prompt_cache
from .tool_tiers import ToolPlan, ToolTier, ToolTierOptions, build_plan, tool_search
from .tool_concurrency import is_concurrency_safe, resolve_max_tool_concurrency, schedule_calls
from .types import Answer, Request, Tool, ToolContext, ToolResult, pending_of
from .seam import _RUN_INFO, ClientOverrides, RejectedEvent, RunInfo, chain_hooks, lookup_harness
from .adapters import to_anthropic as _to_anthropic, to_openai as _to_openai

# §10 Suspension resolver: (request) -> answer, idiomatic async per port. May be a
# plain sync callable or an async coroutine; its interior is unconstrained.
WaitFor = Callable[[Request], Any]

ClientStyle = Literal["openai", "anthropic"]

# §8 Resilience. What to do with a failed LLM call.
ErrorTier = Literal["retry", "fail"]


class ErrorInfo(TypedDict, total=False):
    """§8 Resilience. Context passed to ``on_error`` for each failed LLM attempt.

    ``status`` is present on a non-ok HTTP response; ``error`` on a transport/network
    throw. ``attempt`` is the zero-based try index. ``retryable`` is whether the
    status/error is in the default retryable set (429/500/502/503/504/529 + network,
    widened by ``retryable_statuses``).
    """

    error: Any
    status: int
    attempt: int
    retryable: bool


# §8 Resilience. Classify each failed LLM attempt into "retry" or "fail". Omit ⇒ the
# default classifier (retryable-within-budget ⇒ retry, else fail) — byte-identical to
# today. A "retry" is always bounded by ``retries``; the classifier cannot loop unbounded.
ErrorClassifier = Callable[[ErrorInfo], ErrorTier]

#: The default retryable set: ``429`` plus the 5xx worth another try — and ``529 Overloaded``,
#: which TypeSafe documents as "retry with backoff" and which an enumeration made terminal.
#:
#: It is an ENUMERATION on purpose. "Any 5xx" would sweep in permanently-broken statuses
#: (``501 Not Implemented``, ``505 HTTP Version Not Supported``) and change the retry behaviour
#: of every existing host without asking. A backend with its own transient status — a Cloudflare
#: origin answering ``520``–``527``, say — opts in declaratively through ``retryable_statuses``,
#: which ADDS to this set and cannot remove from it.
_RETRYABLE = frozenset({429, 500, 502, 503, 504, 529})


def _is_retryable_status(status: int, extra: Optional[Iterable[int]] = None) -> bool:
    """Whether a status is retryable by default, optionally widened by ``retryable_statuses``.

    ``extra`` is ADDITIVE: it can only make more statuses retryable, never fewer, so a host
    cannot accidentally drop ``429`` and lose ``Retry-After`` handling with it. It decides the
    DEFAULT classification only — ``on_error`` still runs afterwards and has the final say on
    every attempt, so ``on_error`` returning ``"fail"`` overrides a status the host listed here.

    Shared with §8B's classifier, which adds ``408`` to it rather than inventing a second policy.
    """
    return status in _RETRYABLE or (extra is not None and status in extra)

# Lifecycle hooks (see ../../SPEC.md §8 "Hooks"). ``hooks`` is any object/mapping
# carrying optional callables under snake_case keys — each async-OR-sync:
#   before_llm({"messages", "tools", "model", "turn"})
#       -> optionally {"messages"?, "tools"?, "model"?} to replace them; a non-empty
#          "model" is sent for THAT turn only (body + after_llm event).
#   after_llm({"response", "model", "turn"})  -> observe (response carries usage).
#   before_tool({"name", "args", "id", "turn"})
#       -> {"result": ToolResult} to SHORT-CIRCUIT, or {"args": {...}} to rewrite.
#   after_tool({"name", "args", "result", "id", "turn"})
#       -> {"result": ToolResult} to replace the result.
#   after_round({"turn", "final", "text", "messages"})  (#192)
#       -> optionally {"inject": [str, ...]}: each non-empty string is appended as a
#          {"role": "user", "content": s} message. Fires after a round's tool results
#          (final=False), or when the model answered with a turn remaining (final=True);
#          a non-empty inject on a final round CONTINUES the loop.
Hooks = Any


class RunTimeout(TimeoutError):
    """Raised when a run exceeds ``timeout_ms`` (or the external cancel token fires)."""


class RunCancelled(Exception):
    """Raised when an external cancel token (``asyncio.Event``) is set mid-run."""


def _get_hook(hooks: Any, name: str) -> Optional[Any]:
    """Pull a hook callable off a dict/mapping OR an attribute-bearing object."""
    if hooks is None:
        return None
    if isinstance(hooks, Mapping):
        fn = hooks.get(name)
    else:
        fn = getattr(hooks, name, None)
    return fn if callable(fn) else None


async def _call_hook(fn: Any, ev: dict[str, Any]) -> Any:
    """Invoke a hook tolerant of sync OR async callables."""
    r = fn(ev)
    if inspect.isawaitable(r):
        r = await r
    return r


def _empty_usage() -> dict[str, int]:
    return {"prompt_tokens": 0, "completion_tokens": 0, "total_tokens": 0}


# --------------------------------------------------------------------------- #
# The §8 RUN status vocabulary — THREE values. It is NOT the §7D TaskStatus
# vocabulary (seven values, in `toolnexus.agents.runtime`), which contains
# `timeout` while this one does not. Two distinct vocabularies that share a field
# NAME (`status`): D5 (#92.1, ADR 0027) names both rather than renaming either.
RUN_STATUS_DONE = "done"
RUN_STATUS_PENDING = "pending"
RUN_STATUS_INCOMPLETE = "incomplete"
#: The closed set, in SPEC order.
RUN_STATUSES = (RUN_STATUS_DONE, RUN_STATUS_PENDING, RUN_STATUS_INCOMPLETE)

#: The §7D ``limit`` names a run may carry (``status == "incomplete"``).
LIMIT_MAX_TURNS = "maxTurns"
LIMIT_COMPLETION = "completion"
LIMIT_TIMEOUT = "timeout"
LIMIT_VERIFY = "verify"


@dataclass
class RunResult:
    text: str
    messages: list[dict[str, Any]]
    # Every tool call made, each carrying name, args, output, is_error, metadata.
    tool_calls: list[dict[str, Any]] = field(default_factory=list)
    # Total number of tool calls (= len(tool_calls)).
    tool_call_count: int = 0
    # Number of LLM round trips.
    turns: int = 0
    # Aggregated token usage across all turns.
    usage: dict[str, int] = field(default_factory=_empty_usage)
    # The model used.
    model: str = ""
    # "done" normally; "pending" iff a tool suspended and no wait_for was set (§10);
    # "incomplete" iff a §7D limit stopped the run — here, ``max_turns`` exhausted
    # while the model was still emitting tool calls with no final text (loud, never
    # a silent "done").
    status: Literal["done", "pending", "incomplete"] = "done"
    # §7D: which limit stopped the run (e.g. "maxTurns") — set ONLY when
    # status == "incomplete"; None otherwise.
    limit: Optional[str] = None
    # The unresolved suspension — present iff status == "pending" (§10).
    pending: Optional[Request] = None
    # §8/§7G: every non-text part the run's tool calls produced, in call order, each
    # ``{type, mimeType, url?, data?, name?, path?, from, callId}`` (``from`` = tool name, ``callId`` =
    # the model's tool-call id). Always a list ([] when none).
    files: list[dict[str, Any]] = field(default_factory=list)
    # §8E: the verify outcome ``{passed, retries, output}`` — present iff ``verify`` was configured.
    verify: Optional[dict[str, Any]] = None
    # §8E: the id ask/stream used (empty for run() without an id).
    conversation_id: str = ""
    # §8E: True iff status == "incomplete" — ask again with the same id to continue.
    resumable: bool = False


class _CallRecord(dict):
    """A ``RunResult.tool_calls`` entry. A plain dict on the wire; carries the model's
    tool-call id as an attribute so ``RunResult.files`` can be derived without adding a
    key to the entry."""

    call_id: Any = None
    part_paths: Optional[list[Optional[str]]] = None


# Per-run sink for files an in-process model produced itself (e.g. an ACP agent's own
# tool calls, which are never RunResult.tool_calls). Set by run/ask/stream; the worker
# thread sees it through the copied context; appended after the client-tool files.
_RUN_SEQ = itertools.count(1)

_AGENT_FILES: "contextvars.ContextVar[Optional[list[dict[str, Any]]]]" = contextvars.ContextVar(
    "toolnexus_agent_files", default=None
)


def _add_agent_files(answer: dict[str, Any], sink: Optional[list[dict[str, Any]]]) -> None:
    files = answer.get("files")
    if sink is not None and isinstance(files, list):
        sink.extend(f for f in files if isinstance(f, dict))


def _run_files(tool_calls: list[dict[str, Any]]) -> list[dict[str, Any]]:
    out: list[dict[str, Any]] = []
    for rec in tool_calls:
        paths = getattr(rec, "part_paths", None) or []
        for i, p in enumerate(rec.get("parts") or []):
            if not isinstance(p, dict) or p.get("type") == "text":
                continue
            f = dict(p)
            if i < len(paths) and paths[i]:
                f["path"] = paths[i]  # §7G.12 D20
            f["from"] = rec.get("name")
            f["callId"] = getattr(rec, "call_id", None)
            out.append(f)
    out.extend(_AGENT_FILES.get() or [])
    return out


def _add_usage(acc: dict[str, int], raw: Any, style: ClientStyle) -> None:
    """Accumulate one response's token usage into ``acc`` (mirrors JS ``addUsage``)."""
    if not raw:
        return

    def cache(key: str, n: Any) -> None:
        # §8 prompt caching: present only once a provider reported cache tokens, so a
        # response without them leaves the usage dict exactly as before.
        if isinstance(n, (int, float)) and not isinstance(n, bool) and n:
            acc[key] = acc.get(key, 0) + int(n)

    if style == "anthropic":
        prompt = raw.get("input_tokens") or 0
        completion = raw.get("output_tokens") or 0
        acc["prompt_tokens"] += prompt
        acc["completion_tokens"] += completion
        acc["total_tokens"] += prompt + completion
        # input_tokens EXCLUDES both: the context actually sent is
        # prompt_tokens + cache_read_tokens + cache_write_tokens.
        cache("cache_read_tokens", raw.get("cache_read_input_tokens"))
        cache("cache_write_tokens", raw.get("cache_creation_input_tokens"))
    else:
        details = raw.get("prompt_tokens_details")
        if isinstance(details, dict):
            # Already INCLUDED in prompt_tokens under openai — do not add it again.
            cache("cache_read_tokens", details.get("cached_tokens"))
        prompt = raw.get("prompt_tokens") or 0
        completion = raw.get("completion_tokens") or 0
        acc["prompt_tokens"] += prompt
        acc["completion_tokens"] += completion
        acc["total_tokens"] += raw.get("total_tokens") or (prompt + completion)


def _host_of(base_url: str) -> str:
    """The lowercased host of an https base URL; "" for anything else (a provider
    key is never sent over plain http)."""
    try:
        u = urllib.parse.urlsplit(base_url)
    except ValueError:
        return ""
    if u.scheme != "https":
        return ""
    return (u.hostname or "").lower()


def _key_env_for_base_url(base_url: str) -> str:
    """The env var whose key may be sent to ``base_url``'s host, or "" when none may."""
    h = _host_of(base_url)
    if h == "api.openai.com":
        return "OPENAI_API_KEY"
    if h == "api.anthropic.com":
        return "ANTHROPIC_API_KEY"
    if h == "openrouter.ai" or h.endswith(".openrouter.ai"):
        return "OPENROUTER_API_KEY"
    return ""


def _resolve_key(api_key: Optional[str], base_url: str, api_key_env: Optional[str] = None) -> str:
    """The API key (SPEC §4C, security). An explicit ``api_key`` is used as-is.
    Otherwise ONLY ``api_key_env`` (an env var NAME), else the one env var that
    belongs to the ``base_url`` host — never another provider's key. The value is
    never logged or put in an error."""
    if api_key:
        return api_key
    env_name = api_key_env or _key_env_for_base_url(base_url)
    if not env_name:
        raise RuntimeError(
            "No API key: set api_key or api_key_env (provider env vars are only used for "
            "https://api.openai.com, https://api.anthropic.com and https://openrouter.ai, "
            f"never for {base_url!r})"
        )
    key = os.environ.get(env_name)
    if not key:
        raise RuntimeError(f"No API key: set api_key or {env_name}")
    return key


_RETRY_AFTER_MAX = 2147483647  # ~68 years; the widest second count all seven ports hold exactly


def _should_retry_override(value: Optional[str]) -> Optional[bool]:
    """The provider's ``x-should-retry`` verdict (§8): trimmed ``true``/``false``,
    case-insensitive; anything else (or absent) is no opinion."""
    if value is None:
        return None
    v = value.strip().lower()
    return True if v == "true" else False if v == "false" else None


def _parse_retry_after(value: Optional[str]) -> Optional[int]:
    """Honour ``Retry-After`` only in its delay-seconds form.

    RFC 9110 §10.2.3 defines ``delay-seconds`` as ``1*DIGIT`` — unsigned, whole.
    ``str.isdigit`` is deliberately not used: it accepts superscripts and other
    Unicode digits that ``int()`` then rejects. Fractional, signed, HTTP-date and
    out-of-range values are not delays we can honour, so the caller falls back to
    backoff rather than guessing. ``0`` is a real answer — the server is saying
    "retry now" — so it comes back as ``0``, not ``None``, and every caller must
    test ``is not None`` rather than truthiness.
    """
    if not value:
        return None
    s = value.strip()
    if not s or any(c not in "0123456789" for c in s):
        return None
    n = int(s)
    return n if n <= _RETRY_AFTER_MAX else None


#: Account identifiers a provider routinely reflects back in an error body. A CAP
#: IS NOT REDACTION — the leaking body in issue #91 was 96 bytes, well under any
#: cap — so the values are replaced, not truncated (D5, #91/#92, ADR 0027).
REDACTED = "«redacted»"
_REDACT_KEYS = ("user_id", "account_id", "org_id", "organization")
_REDACT_RE = re.compile(
    r'("(?:' + "|".join(_REDACT_KEYS) + r')"\s*:\s*)(".*?(?<!\\)"|[^,}\s]+)'
)
#: Cap on the provider body carried in an error message (the classifier's cap,
#: lifted to the §8 client path).
MAX_ERROR_BODY = 200


def redact_identifiers(text: str) -> str:
    """Replace account-identifier VALUES with :data:`REDACTED`, keys intact."""
    return _REDACT_RE.sub(lambda m: m.group(1) + f'"{REDACTED}"', text)


def safe_error_body(status: int, text: str) -> str:
    """The provider body as it is allowed to be READ — redacted, never capped.

    A 401/403 body is dropped entirely: a gateway happily reflects the credential
    or the ``Authorization`` header it was sent. Every other body keeps all of its
    bytes with account-identifier VALUES replaced. This is the classifier's policy
    (``classifier._cause``) lifted to the §8 client path, which had neither.
    """
    if status in (401, 403):
        return ""
    return redact_identifiers(text).strip()


def capped_error_body(status: int, text: str) -> str:
    """:func:`safe_error_body` capped at :data:`MAX_ERROR_BODY` — the MESSAGE form.

    The cap is presentational (addendum A5): the typed ``body`` field carries the
    whole redacted body, because a host that caught a typed error asked for all of
    it. A CAP IS NOT REDACTION — the body that leaked in issue #91 was 96 bytes.
    """
    body = safe_error_body(status, text)
    return body[:MAX_ERROR_BODY] + "…" if len(body) > MAX_ERROR_BODY else body


class ProviderError(Exception):
    """A provider answered with an HTTP error status (§8).

    Typed so a host can branch without string-matching: ``status`` (the HTTP
    status), ``body`` (the provider's FULL text, redacted per :func:`safe_error_body`;
    only the message form is capped — addendum A5) and ``retry_after`` (the raw
    ``Retry-After`` header verbatim, or None when the response did not send one —
    deliberately NOT pre-parsed, so an HTTP-date or otherwise un-honourable value
    still reaches the host intact). ``text`` is a
    deprecated alias for ``body``.
    """

    def __init__(self, status: int, text: str, retry_after: Optional[str], should_retry: Optional[str] = None) -> None:
        body = safe_error_body(status, text)
        shown = capped_error_body(status, text)
        super().__init__(f"LLM {status}: {shown}" if shown else f"LLM {status}")
        self.status = status
        self.body = body
        self.text = body
        self.retry_after = retry_after
        #: The raw ``x-should-retry`` header, or None (§8 x-should-retry override).
        self.should_retry = should_retry


#: Back-compat alias — the type was private before it was worth catching.
_HttpError = ProviderError

#: §7F.1 — the provider-body markers that mean "the prompt does not fit".
_OVERFLOW_MARKERS = (
    "context_length_exceeded",
    "maximum context length",
    "prompt is too long",
    "prompt_too_long",
    "request_too_large",
    "context window",
)


def is_context_overflow(status: int, body: Optional[str]) -> bool:
    """SPEC §7F.1: True iff ``status`` is 400 or 413 AND the (redacted) provider body,
    lowercased, contains one of the pinned overflow markers. Nothing else counts."""
    if status not in (400, 413) or not body:
        return False
    low = body.lower()
    return any(m in low for m in _OVERFLOW_MARKERS)


class ContextOverflowError(ProviderError):
    """SPEC §7F.1: reactive compaction could not make the prompt fit.

    ``compactions`` is the rapid-refill streak at failure (3 from the breaker, else the
    compactions in the current chain); ``status``/``body`` come from the last provider
    error, redacted exactly as :class:`ProviderError`. A failure, never a Pending."""

    def __init__(self, compactions: int, status: int, body: str) -> None:
        Exception.__init__(
            self, f"context overflow: {compactions} reactive compaction(s) did not make the prompt fit"
        )
        self.compactions = compactions
        self.status = status
        self.body = body
        self.text = body
        self.retry_after = None


class _OverflowState:
    """Per-run breaker counters (§7F.1): ``ok_since`` successful LLM calls since the last
    reactive compaction; ``streak`` compactions in the current rapid chain."""

    __slots__ = ("ok_since", "streak")

    def __init__(self) -> None:
        self.ok_since = 0
        self.streak = 0


def _open(url: str, headers: dict[str, str], payload: dict[str, Any], timeout: float):
    """Open a POST request, returning the live response object (caller closes/reads)."""
    body = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(url, data=body, method="POST", headers=headers)
    try:
        return urllib.request.urlopen(req, timeout=timeout)
    except urllib.error.HTTPError as e:
        text = e.read().decode("utf-8", errors="replace")
        ra = e.headers.get("Retry-After") if e.headers else None
        sr = e.headers.get("x-should-retry") if e.headers else None
        raise _HttpError(e.code, text, ra, sr) from None


_KEEPALIVE = threading.local()


def _post(url: str, headers: dict[str, str], payload: dict[str, Any], timeout: float) -> dict[str, Any]:
    """Blocking JSON POST → parsed dict (raises ``_HttpError`` on HTTP error).

    Reuses one persistent HTTP/1.1 connection per worker thread and host: a fresh TCP
    connect per POST was the largest single cost of a turn. A connection the server closed
    while idle is retried once on a new one. When a proxy env var applies, it goes through
    ``urllib`` as before so proxy handling is unchanged."""
    u = urllib.parse.urlsplit(url)
    if u.scheme not in ("http", "https") or _proxied(u):
        with _open(url, headers, payload, timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    body = json.dumps(payload).encode("utf-8")
    path = u.path or "/"
    if u.query:
        path += "?" + u.query
    key = (u.scheme, u.hostname, u.port)
    pool = getattr(_KEEPALIVE, "conns", None)
    if pool is None:
        pool = _KEEPALIVE.conns = {}
    for attempt in (0, 1):
        conn = pool.get(key)
        if conn is not None and _peer_closed(conn):
            conn.close()  # the server dropped it while idle: nothing was sent on it
            pool.pop(key, None)
            conn = None
        reused = conn is not None
        if conn is None:
            cls = http.client.HTTPSConnection if u.scheme == "https" else http.client.HTTPConnection
            conn = pool[key] = cls(u.hostname, u.port, timeout=timeout)
        else:
            conn.timeout = timeout
            if conn.sock is not None:
                conn.sock.settimeout(timeout)
        try:
            conn.request("POST", path, body, {"Content-Length": str(len(body)), **headers})
        except (BrokenPipeError, ConnectionResetError):
            conn.close()
            pool.pop(key, None)
            # Failed while sending on a reused connection: the request never reached the
            # server intact, so one retry on a fresh connection cannot double-bill it.
            if reused and attempt == 0:
                continue
            raise
        except BaseException:
            conn.close()
            pool.pop(key, None)
            raise
        try:
            resp = conn.getresponse()
            data = resp.read()
        except BaseException:
            # Failed after the request was sent: the server may have processed it, so a
            # POST is never retried here.
            conn.close()
            pool.pop(key, None)
            raise
        if resp.will_close:
            conn.close()
            pool.pop(key, None)
        if resp.status >= 400:
            raise _HttpError(resp.status, data.decode("utf-8", errors="replace"), resp.getheader("Retry-After"))
        return json.loads(data.decode("utf-8"))
    raise AssertionError("unreachable")  # pragma: no cover


def _peer_closed(conn: http.client.HTTPConnection) -> bool:
    """True when an idle kept-alive socket is already readable: on a connection with no request
    in flight that can only be the server's close (or junk), so the socket is not reusable."""
    sock = conn.sock
    if sock is None:
        return False
    try:
        readable, _, _ = select.select([sock], [], [], 0)
    except (OSError, ValueError):
        return True
    return bool(readable)


@functools.lru_cache(maxsize=64)
def _proxied_host(scheme: str, host: str) -> bool:
    proxies = urllib.request.getproxies()
    return bool(proxies.get(scheme)) and not urllib.request.proxy_bypass(host)


def _proxied(u: urllib.parse.SplitResult) -> bool:
    """True when urllib would route this URL through a proxy. Cached per scheme and host:
    on macOS each lookup queries SystemConfiguration, and ``urlopen``'s default opener also
    reads the proxy settings only once per process."""
    return _proxied_host(u.scheme, u.hostname or "")


# --------------------------------------------------------------------------- #
# Gap 2 — injectable HTTP transport for the LLM path.
# --------------------------------------------------------------------------- #
#
# This port drives LLM requests with the standard library (``urllib``) in worker
# threads, not ``httpx``, so the idiomatic injection point is a small transport
# object exposing the two workers the loop uses: ``post`` (non-streaming, returns a
# parsed dict) and ``open`` (streaming, returns a live response with ``read1``/``read``/
# ``close``). Supply an ``http_transport`` to route the LLM path through a custom
# implementation (observability, proxying, a recording double in tests); None ⇒ the
# default urllib transport. Scope is the LLM path only — MCP transports use the MCP
# SDK's own clients (§8 Gap 2, A5). Mirrors Go's injectable ``*http.Client``.
class HttpTransport(Protocol):
    def post(self, url: str, headers: dict[str, str], payload: dict[str, Any], timeout: float) -> dict[str, Any]:
        """Blocking JSON POST → parsed dict (raise ``_HttpError`` on HTTP error)."""
        ...

    def open(self, url: str, headers: dict[str, str], payload: dict[str, Any], timeout: float):  # noqa: A003
        """Open a streaming POST, returning a live response object the caller reads/closes."""
        ...


class UrllibTransport:
    """Default HTTP transport for the LLM path — stdlib ``urllib`` (today's behavior)."""

    def post(self, url: str, headers: dict[str, str], payload: dict[str, Any], timeout: float) -> dict[str, Any]:
        return _post(url, headers, payload, timeout)

    def open(self, url: str, headers: dict[str, str], payload: dict[str, Any], timeout: float):  # noqa: A003
        return _open(url, headers, payload, timeout)


# §7G.6 model visibility: only image parts of a media tool result reach the model.
from .media import model_parts as _model_parts  # noqa: E402


def _tool_message(call_id: Any, name: str, result: ToolResult) -> dict[str, Any]:
    """The canonical OpenAI-shape tool message. ``parts``/``name`` ride along only when
    the tool returned non-text content — absent ⇒ byte-identical to a pre-0.17 message."""
    msg: dict[str, Any] = {"role": "tool", "tool_call_id": call_id, "content": result.output}
    parts = _model_parts(result)
    if parts:
        msg["parts"] = parts
        msg["name"] = name
    return msg


def _tool_result_block(use_id: Any, result: ToolResult) -> dict[str, Any]:
    """The canonical Anthropic-shape tool_result block, with ``parts`` when present."""
    block: dict[str, Any] = {
        "type": "tool_result",
        "tool_use_id": use_id,
        "content": result.output,
        "is_error": result.is_error,
    }
    parts = _model_parts(result)
    if parts:
        block["parts"] = parts
    return block


class _TurnLog:
    """What a stateful turn has produced so far: the live transcript and every
    tool result that finished, by call id — so an interrupted turn can be saved."""

    def __init__(self) -> None:
        self.messages: Optional[list[dict[str, Any]]] = None
        self.done: dict[Any, ToolResult] = {}


_INTERRUPTED = ToolResult(output="interrupted: the turn ended before this tool returned. Whether its side effects happened is unknown. Do not re-run it automatically; check first.", is_error=True)


def _close_tool_calls(
    messages: list[dict[str, Any]], done: dict[Any, ToolResult], style: str
) -> list[dict[str, Any]]:
    """Give every trailing assistant tool call a result: the finished one when it
    completed, else a synthetic ``{is_error: True, output: "interrupted: the turn ended before this tool returned. ..."}`` — in
    the active dialect's shape — so the saved transcript stays valid."""
    out = list(messages)
    idx = next((i for i in range(len(out) - 1, -1, -1) if out[i].get("role") == "assistant"), -1)
    if idx < 0:
        return out
    asst = out[idx]
    if style == "anthropic":
        content = asst.get("content")
        uses = [b for b in content if isinstance(b, dict) and b.get("type") == "tool_use"] if isinstance(content, list) else []
        if not uses:
            return out
        answered: set[Any] = set()
        for m in out[idx + 1:]:
            c = m.get("content")
            if isinstance(c, list):
                answered |= {b.get("tool_use_id") for b in c if isinstance(b, dict) and b.get("type") == "tool_result"}
        missing = [
            _tool_result_block(u.get("id"), done.get(u.get("id"), _INTERRUPTED))
            for u in uses
            if u.get("id") not in answered
        ]
        if missing:
            out.append({"role": "user", "content": missing})
        return out
    calls = asst.get("tool_calls") or []
    answered = {m.get("tool_call_id") for m in out[idx + 1:] if m.get("role") == "tool"}
    for c in calls:
        cid = c.get("id")
        if cid not in answered:
            name = (c.get("function") or {}).get("name", "")
            out.append(_tool_message(cid, name, done.get(cid, _INTERRUPTED)))
    return out


def _prompt_content(prompt: Union[str, list[Any]]) -> Any:
    """§7 loop input: a string stays a string (the assembled user message is
    byte-identical to a pre-0.17 port); a list of §1B parts is normalised into canonical
    part dicts, preserving the caller's ordering — which is semantic to a model."""
    if isinstance(prompt, str):
        return prompt
    return normalize_parts(prompt)


def _safe_json(s: Any) -> dict[str, Any]:
    if isinstance(s, dict):
        return s
    try:
        v = json.loads(s or "{}")
    except Exception:
        return {}
    # Arguments that are not a JSON object (an array, a scalar) become {} (SPEC §8).
    return v if isinstance(v, dict) else {}


# §8 stop-reason recovery: the three pinned user messages (byte-exact, SPEC §8).
RECOVERY_NUDGE = "Your previous response contained no answer. Continue and give your answer."
RECOVERY_CONTINUE = (
    "Your previous response was cut off at the output token limit. "
    "Continue exactly where it stopped, without repeating anything."
)
RECOVERY_CORRECTIVE = (
    "Your previous tool call could not be used: its arguments were not a valid JSON object. "
    "Call the tool again with arguments that are a single valid JSON object matching its input schema."
)


def _malformed_json_args(raw: Any) -> bool:
    """A raw argument string that is non-empty after trimming and does not parse to a
    JSON object. Empty/absent ⇒ ``{}`` ⇒ not malformed; an already-decoded dict is fine."""
    if raw is None or isinstance(raw, dict):
        return False
    if not isinstance(raw, str):
        return True
    if not raw.strip():
        return False
    try:
        return not isinstance(json.loads(raw), dict)
    except Exception:
        return True


class _VerifyState:
    """Per-run §8E verify-and-retry accounting."""

    def __init__(self) -> None:
        self.retries = 0
        self.passed = False
        self.output = ""

    def as_dict(self) -> dict[str, Any]:
        return {"passed": self.passed, "retries": self.retries, "output": self.output}


def _cache_hit_share(style: str, prompt: int, cache_read: int, cache_write: int) -> float:
    """§8E: cacheRead / total input. Anthropic reports the prompt EXCLUDING cache tokens
    (total = prompt + read + write); OpenAI's prompt already INCLUDES the cached part."""
    if cache_read <= 0:
        return 0.0
    total = prompt if style != "anthropic" else prompt + cache_read + cache_write
    return min(1.0, cache_read / total) if total > 0 else 0.0


class _Recovery:
    """Per-run recovery budgets (SPEC §8 stop-reason recovery). ``decide`` returns the
    pinned message to append (spending its budget), or None to proceed as without it."""

    def __init__(self, enabled: bool, max_turns: int) -> None:
        self.enabled = enabled
        self.max_turns = max_turns
        self.corrective = 1
        self.cont = 3
        self.nudge = 1
        self.carry = ""

    def decide(self, turn: int, has_calls: bool, malformed: bool, truncated: bool, text: str) -> Optional[str]:
        if not self.enabled or turn >= self.max_turns - 1:
            return None
        if has_calls:
            if malformed and self.corrective > 0:
                self.corrective -= 1
                return RECOVERY_CORRECTIVE
            return None
        if truncated:
            if self.cont > 0:
                self.cont -= 1
                return RECOVERY_CONTINUE
            return None
        if not text.strip() and self.nudge > 0:
            self.nudge -= 1
            return RECOVERY_NUDGE
        return None


def _object_input(v: Any) -> dict[str, Any]:
    """An Anthropic ``tool_use.input`` that is not an object (a raw string a provider
    could not parse, an array) runs as ``{}`` (SPEC §8)."""
    return v if isinstance(v, dict) else {}


def _last_text(messages: list[dict[str, Any]]) -> str:
    for m in reversed(messages):
        if m.get("role") == "assistant" and isinstance(m.get("content"), str):
            return m["content"]
    return ""


# --------------------------------------------------------------------------- #
# Observability — semantic metric events (§8) + zero-dependency Prometheus text
# --------------------------------------------------------------------------- #
#
# ``on_metric`` receives readable, snake_case dict events (idiomatic Python — the
# field CASING is NOT byte-identical to the JS reference, exactly like RunResult's
# ``tool_calls``; only ``metrics()`` text below is byte-identical across ports):
#   {"event": "llm", "model", "status": "ok"|"error", "ms",
#    "prompt_tokens", "completion_tokens"}                    — one per LLM call
#   {"event": "tool", "tool", "source", "is_error", "ms",
#    "pending"?}                                              — one per tool call
#    (``pending`` is True when the result is a §10 suspension: never a tool error)
#   {"event": "run", "model", "turns", "tool_calls",
#    "total_tokens", "ms", "error"?}                          — one per run/ask
# The same events also feed the built-in Prometheus registry (``client.metrics()``).
MetricEvent = dict[str, Any]
OnMetric = Callable[[MetricEvent], None]


def _now() -> float:
    return time.monotonic()


def _ms_since(start: float) -> float:
    """Elapsed milliseconds since ``start`` (a ``time.monotonic()`` reading)."""
    return (time.monotonic() - start) * 1000.0


def _per_call_cache(raw: Any, style: ClientStyle) -> tuple[int, int]:
    """Per-call (cache_read, cache_write) tokens from one raw usage payload; (0, 0) when
    the provider reported none. prompt_tokens stays as the provider reports it: anthropic
    EXCLUDES cache tokens, openai INCLUDES the cached part (do not add it again)."""
    acc = {"prompt_tokens": 0, "completion_tokens": 0, "total_tokens": 0}
    _add_usage(acc, raw, style)
    return (acc.get("cache_read_tokens", 0), acc.get("cache_write_tokens", 0))


def _per_call(raw: Any, style: ClientStyle) -> tuple[int, int]:
    """Per-call (prompt, completion) tokens from one raw usage payload (not summed)."""
    if not raw:
        return (0, 0)
    if style == "anthropic":
        return (raw.get("input_tokens") or 0, raw.get("output_tokens") or 0)
    return (raw.get("prompt_tokens") or 0, raw.get("completion_tokens") or 0)


def _call_usage(raw: Any, style: ClientStyle) -> dict[str, int]:
    """One call's usage as the `after_llm` event reports it (§8D.1): the provider's own
    numbers for THAT call, as the "llm" metric reads them (anthropic excludes cache tokens,
    openai includes the cached part); zeros when the provider reported none."""
    prompt, completion = _per_call(raw, style)
    cr, cw = _per_call_cache(raw, style)
    return {"prompt_tokens": prompt, "completion_tokens": completion, "cache_read_tokens": cr,
            "cache_write_tokens": cw, "total_tokens": prompt + completion}


def _stream_usage(usage: dict[str, int], p: int, c: int, cr: int, cw: int) -> dict[str, int]:
    """One streamed call's usage: the run's sums minus their values before the call."""
    prompt, completion = usage["prompt_tokens"] - p, usage["completion_tokens"] - c
    return {"prompt_tokens": prompt, "completion_tokens": completion,
            "cache_read_tokens": usage.get("cache_read_tokens", 0) - cr,
            "cache_write_tokens": usage.get("cache_write_tokens", 0) - cw, "total_tokens": prompt + completion}


# FIXED across all ports for byte-parity of *_duration_seconds histograms. Seconds.
_DURATION_BUCKETS = [0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60]
# ``le`` label values rendered exactly like JS ``String(bucket)`` (1 not 1.0).
_DURATION_BUCKET_LES = ["0.05", "0.1", "0.25", "0.5", "1", "2.5", "5", "10", "30", "60"]


def _fmt_num(x: float) -> str:
    """Render a number like JS ``String()``: integral values without a decimal point."""
    f = float(x)
    if f.is_integer():
        return str(int(f))
    return repr(f)


def _escape_label(v: str) -> str:
    """Escape a Prometheus label value: backslash, double-quote, newline."""
    return v.replace("\\", "\\\\").replace('"', '\\"').replace("\n", "\\n")


def _label_str(pairs: list[tuple[str, str]]) -> str:
    """Render ordered label pairs to ``k="v",k="v"`` (order is load-bearing for parity)."""
    return ",".join(f'{k}="{_escape_label(v)}"' for k, v in pairs)


def _with_le(base: str, le: str) -> str:
    return f'{base},le="{le}"' if base else f'le="{le}"'


class _Hist:
    __slots__ = ("counts", "sum", "count")

    def __init__(self) -> None:
        self.counts = [0] * len(_DURATION_BUCKETS)
        self.sum = 0.0
        self.count = 0


class MetricsRegistry:
    """In-memory cumulative registry that turns the same semantic events ``on_metric``
    sees into the Prometheus counters/histograms of §8, and renders the text exposition
    format by hand (no dependency). The rendered text is byte-identical across all ports.
    """

    def __init__(self) -> None:
        self._llm_requests: dict[str, float] = {}   # labels: model,status
        self._llm_tokens: dict[str, float] = {}     # labels: type
        self._llm_duration: dict[str, _Hist] = {}   # labels: model
        self._tool_calls: dict[str, float] = {}     # labels: tool,source,is_error,pending
        self._tool_duration: dict[str, _Hist] = {}  # labels: tool
        self._run_errors: dict[str, float] = {}     # labels: model

    def record(self, ev: MetricEvent) -> None:
        et = ev.get("event")
        if et == "llm":
            self._inc(self._llm_requests, _label_str([("model", ev["model"]), ("status", ev["status"])]))
            if ev["status"] == "ok":
                self._inc(self._llm_tokens, _label_str([("type", "prompt")]), ev["prompt_tokens"])
                self._inc(self._llm_tokens, _label_str([("type", "completion")]), ev["completion_tokens"])
                # cache series only once a provider reported cache tokens: no cache data
                # leaves the rendered output byte-identical to before.
                if (ev.get("cache_read_tokens") or 0) > 0:
                    self._inc(self._llm_tokens, _label_str([("type", "cache_read")]), ev["cache_read_tokens"])
                if (ev.get("cache_write_tokens") or 0) > 0:
                    self._inc(self._llm_tokens, _label_str([("type", "cache_write")]), ev["cache_write_tokens"])
            self._observe(self._llm_duration, _label_str([("model", ev["model"])]), ev["ms"] / 1000)
        elif et == "tool":
            self._inc(
                self._tool_calls,
                _label_str([("tool", ev["tool"]), ("source", ev["source"]), ("is_error", "true" if ev["is_error"] else "false"), ("pending", "true" if ev.get("pending") else "false")]),
            )
            self._observe(self._tool_duration, _label_str([("tool", ev["tool"])]), ev["ms"] / 1000)
        elif et == "run":
            if ev.get("error"):
                self._inc(self._run_errors, _label_str([("model", ev["model"])]))

    @staticmethod
    def _inc(m: dict[str, float], key: str, by: float = 1) -> None:
        m[key] = m.get(key, 0) + by

    @staticmethod
    def _observe(m: dict[str, _Hist], key: str, seconds: float) -> None:
        h = m.get(key)
        if h is None:
            h = _Hist()
            m[key] = h
        h.sum += seconds
        h.count += 1
        for i, bucket in enumerate(_DURATION_BUCKETS):
            if seconds <= bucket:
                h.counts[i] += 1

    def render(self) -> str:
        out: list[str] = []
        self._render_counter(out, "toolnexus_llm_requests_total", "Total LLM requests.", self._llm_requests)
        self._render_counter(out, "toolnexus_llm_tokens_total", "Total tokens, by type.", self._llm_tokens)
        self._render_histogram(out, "toolnexus_llm_request_duration_seconds", "LLM request duration in seconds.", self._llm_duration)
        self._render_counter(out, "toolnexus_tool_calls_total", "Total tool calls.", self._tool_calls)
        self._render_histogram(out, "toolnexus_tool_duration_seconds", "Tool execution duration in seconds.", self._tool_duration)
        self._render_counter(out, "toolnexus_run_errors_total", "Total run errors.", self._run_errors)
        return "\n".join(out) + "\n"

    @staticmethod
    def _render_counter(out: list[str], name: str, help_text: str, m: dict[str, float]) -> None:
        out.append(f"# HELP {name} {help_text}")
        out.append(f"# TYPE {name} counter")
        for key in sorted(m.keys()):
            v = _fmt_num(m[key])
            out.append(f"{name}{{{key}}} {v}" if key else f"{name} {v}")

    @staticmethod
    def _render_histogram(out: list[str], name: str, help_text: str, m: dict[str, _Hist]) -> None:
        out.append(f"# HELP {name} {help_text}")
        out.append(f"# TYPE {name} histogram")
        for key in sorted(m.keys()):
            h = m[key]
            for i, le in enumerate(_DURATION_BUCKET_LES):
                out.append(f"{name}_bucket{{{_with_le(key, le)}}} {_fmt_num(h.counts[i])}")
            out.append(f"{name}_bucket{{{_with_le(key, '+Inf')}}} {_fmt_num(h.count)}")
            out.append(f"{name}_sum{{{key}}} {_fmt_num(h.sum)}" if key else f"{name}_sum {_fmt_num(h.sum)}")
            out.append(f"{name}_count{{{key}}} {_fmt_num(h.count)}" if key else f"{name}_count {_fmt_num(h.count)}")


class ConversationStore(Protocol):
    """Where ``ask()`` conversations are remembered — two async methods. Ship the
    in-memory default; implement this for a file/db/redis provider to persist
    across processes. Mirrors the JS ``ConversationStore`` interface.
    """

    async def get(self, id: str) -> Optional[list[dict[str, Any]]]:  # noqa: A002
        """Return the stored transcript for ``id``, or None if none."""
        ...

    async def save(self, id: str, messages: list[dict[str, Any]]) -> None:  # noqa: A002
        """Persist the (updated) transcript for ``id``."""
        ...


class InMemoryConversationStore:
    """Default conversation provider — keeps transcripts in memory for the client's
    lifetime. Copies on get/save so callers can't mutate the stored transcript.
    Mirrors the JS ``InMemoryConversationStore``.
    """

    def __init__(self) -> None:
        self._map: dict[str, list[dict[str, Any]]] = {}
        self._updated: dict[str, datetime] = {}

    async def get(self, id: str) -> Optional[list[dict[str, Any]]]:  # noqa: A002
        m = self._map.get(id)
        return list(m) if m is not None else None

    async def save(self, id: str, messages: list[dict[str, Any]]) -> None:  # noqa: A002
        self._map[id] = list(messages)
        self._updated[id] = datetime.now(timezone.utc)

    async def list(self) -> list["ConversationEntry"]:
        """Every stored conversation, newest first (ties by id ascending)."""
        return _sort_entries(ConversationEntry(i, t) for i, t in self._updated.items())

    async def delete(self, id: str) -> None:  # noqa: A002
        """Remove ``id``; absent is not an error."""
        self._map.pop(id, None)
        self._updated.pop(id, None)


@dataclass(frozen=True)
class ConversationEntry:
    """One ``list()`` row of a shipped conversation store (SPEC.md "Conversation memory")."""

    id: str
    updated_at: datetime


def _sort_entries(entries: Iterable[ConversationEntry]) -> list[ConversationEntry]:
    """Newest first; ties broken by id ascending (stable two-pass sort)."""
    by_id = sorted(entries, key=lambda e: e.id)
    return sorted(by_id, key=lambda e: e.updated_at, reverse=True)


_CONV_ID_RE = re.compile(r"^[A-Za-z0-9._-]{1,128}$")
_CONV_VERSION = 1


def _check_conv_id(id: str) -> None:  # noqa: A002
    if not isinstance(id, str) or not _CONV_ID_RE.match(id) or id in (".", ".."):
        raise ValueError(f"invalid conversation id: {id!r}")


def _full_fsync(fd: int) -> None:
    """Strongest flush the OS offers: F_FULLFSYNC on macOS, else fsync."""
    try:
        import fcntl
    except ImportError:  # Windows
        fcntl = None  # type: ignore[assignment]
    full = getattr(fcntl, "F_FULLFSYNC", None)
    if full is not None:
        try:
            fcntl.fcntl(fd, full)
            return
        except OSError:
            pass  # filesystem without F_FULLFSYNC support: fall back
    os.fsync(fd)


class FileConversationStore:
    """Durable conversation provider — one JSON file per id under ``root``.

    ``<root>/<id>.json`` holds ``{"version": 1, "messages": [...]}``. ``save`` writes
    a temp file (0600) in ``root``, fsyncs and renames it over the old file, so a
    reader sees the old or the new transcript, never a torn one (power-loss
    durability of the rename is best-effort). Same-id saves are serialized within
    a process; across processes the last rename wins. Ids must match
    ``^[A-Za-z0-9._-]{1,128}$`` (not ``.``/``..``) — anything else is rejected.
    """

    def __init__(self, root: Union[str, "os.PathLike[str]"], sync: str = "full") -> None:
        """``sync`` is the durability mode: ``"full"`` (default — ``F_FULLFSYNC`` on
        macOS, else ``fsync``, then a best-effort directory fsync), ``"fsync"`` (plain
        ``fsync``, no directory fsync) or ``"none"`` (no flush). Temp-then-rename holds
        in every mode; an unknown mode raises ``ValueError``."""
        if root is None or not os.fspath(root):
            raise ValueError("FileConversationStore: root is required")
        if sync not in ("full", "fsync", "none"):
            raise ValueError(f"FileConversationStore: unknown sync mode {sync!r}")
        self.root = os.fspath(root)
        self.sync = sync
        self._locks: dict[str, threading.Lock] = {}
        self._thread_lock = threading.Lock()

    def _path(self, id: str) -> str:  # noqa: A002
        _check_conv_id(id)
        return os.path.join(self.root, id + ".json")

    def _lock(self, id: str) -> threading.Lock:  # noqa: A002
        with self._thread_lock:
            lk = self._locks.get(id)
            if lk is None:
                lk = self._locks[id] = threading.Lock()
            return lk

    async def get(self, id: str) -> Optional[list[dict[str, Any]]]:  # noqa: A002
        path = self._path(id)
        return await asyncio.to_thread(self._read, id, path)

    @staticmethod
    def _read(id: str, path: str) -> Optional[list[dict[str, Any]]]:  # noqa: A002
        try:
            with open(path, "r", encoding="utf-8") as f:
                raw = f.read()
        except FileNotFoundError:
            return None
        try:
            body = json.loads(raw)
        except json.JSONDecodeError as e:
            raise ValueError(f"conversation {id!r}: corrupt file {path}: {e}") from e
        if not isinstance(body, dict) or body.get("version") != _CONV_VERSION:
            ver = body.get("version") if isinstance(body, dict) else None
            raise ValueError(f"conversation {id!r}: unsupported version {ver!r} in {path}")
        msgs = body.get("messages")
        if not isinstance(msgs, list):
            raise ValueError(f"conversation {id!r}: corrupt file {path}: messages is not a list")
        return msgs

    async def save(self, id: str, messages: list[dict[str, Any]]) -> None:  # noqa: A002
        path = self._path(id)
        data = json.dumps({"version": _CONV_VERSION, "messages": list(messages)})
        await asyncio.to_thread(self._write, id, path, data)

    def _write(self, id: str, path: str, data: str) -> None:  # noqa: A002
        with self._lock(id):
            os.makedirs(self.root, mode=0o700, exist_ok=True)
            tmp = os.path.join(self.root, f".{id}.{os.urandom(8).hex()}.tmp")
            fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            try:
                with os.fdopen(fd, "w", encoding="utf-8") as f:
                    f.write(data)
                    f.flush()
                    if self.sync == "full":
                        _full_fsync(f.fileno())
                    elif self.sync == "fsync":
                        os.fsync(f.fileno())
                os.replace(tmp, path)
            except BaseException:
                try:
                    os.unlink(tmp)
                except OSError:
                    pass
                raise
            if self.sync != "full":
                return
            try:  # best-effort: make the rename itself durable
                dfd = os.open(self.root, os.O_RDONLY)
                try:
                    os.fsync(dfd)
                finally:
                    os.close(dfd)
            except OSError:
                pass

    async def list(self) -> list[ConversationEntry]:
        """Every ``<id>.json`` with a valid id, by file mtime newest first (ties by id).
        Temp files and invalid names are skipped; bodies are not parsed."""
        return await asyncio.to_thread(self._list)

    def _list(self) -> list[ConversationEntry]:
        out: list[ConversationEntry] = []
        try:
            it = os.scandir(self.root)
        except FileNotFoundError:
            return []
        with it:
            for de in it:
                n = de.name
                if not n.endswith(".json"):
                    continue
                cid = n[: -len(".json")]
                if not _CONV_ID_RE.match(cid) or cid in (".", ".."):
                    continue
                try:
                    if not de.is_file():
                        continue
                    mt = de.stat().st_mtime
                except FileNotFoundError:
                    continue
                out.append(ConversationEntry(cid, datetime.fromtimestamp(mt, timezone.utc)))
        return _sort_entries(out)

    async def delete(self, id: str) -> None:  # noqa: A002
        path = self._path(id)

        def _rm() -> None:
            with self._lock(id):
                try:
                    os.unlink(path)
                except FileNotFoundError:
                    pass

        await asyncio.to_thread(_rm)


class Client:
    def __init__(
        self,
        *,
        base_url: str,
        style: ClientStyle,
        model: str,
        api_key: Optional[str] = None,
        headers: Optional[dict[str, str]] = None,
        system_prompt: Optional[str] = None,
        max_turns: Optional[int] = None,
        hooks: Hooks = None,
        retries: int = 2,
        retry_base_ms: int = 500,
        retryable_statuses: Optional[Iterable[int]] = None,
        timeout_ms: Optional[int] = None,
        store: Optional[ConversationStore] = None,
        on_metric: Optional[OnMetric] = None,
        wait_for: Optional[WaitFor] = None,
        request_params: Optional[dict[str, Any]] = None,
        body_transform: Optional[Callable[[dict[str, Any]], Optional[dict[str, Any]]]] = None,
        http_transport: Optional[HttpTransport] = None,
        on_error: Optional[ErrorClassifier] = None,
        on_unsupported_part: Optional[Literal["error", "text"]] = None,
        max_part_bytes: Optional[int] = None,
        api_key_env: Optional[str] = None,
        wait_for_ctx: Optional[Callable[[asyncio.Event, Request], Any]] = None,
        prompt_cache: Optional[PromptCacheOptions] = None,
        tool_tiers: Optional[ToolTierOptions] = None,
        max_tool_concurrency: Optional[int] = None,
        stop_recovery: bool = False,
        compact_on_overflow: Optional[Callable[[dict[str, Any]], Any]] = None,
        fallback_models: Optional[list[str]] = None,
        verify: Optional[Callable[[dict[str, Any]], Any]] = None,
        max_verify_retries: int = 3,
        harness: Any = None,
        harness_name: Optional[str] = None,
        harness_config: Any = None,
    ) -> None:
        self.base_url = base_url
        # §8E verify-and-retry: ``verify({text, messages, turn}) -> {ok, output}`` runs when the
        # model finishes without tool calls; ok False appends ``output`` as a user message and
        # continues (up to ``max_verify_retries``). None ⇒ the loop is byte-identical.
        self.verify = verify
        self.max_verify_retries = max_verify_retries
        # §8 stop-reason recovery: answer a malformed tool call, a truncated response and
        # an empty answer with one pinned user message and another turn. False ⇒ the loop
        # is byte-identical to before.
        self.stop_recovery = stop_recovery
        # §7F.1: a before_llm-shaped hook run when the provider rejects the prompt as too
        # long; its shorter transcript replaces the working one and the SAME turn is re-sent.
        # None ⇒ byte-identical: the overflow surfaces as ProviderError.
        self.compact_on_overflow = compact_on_overflow
        # §8 Resilience: opt-in model fallback chain on overload (503/529 after the retry
        # budget is spent). None/[] ⇒ byte-identical. Kill switch:
        # TOOLNEXUS_DISABLE_MODEL_FALLBACK=1|true, read at each model call.
        self.fallback_models = list(fallback_models) if fallback_models else None
        # §8 tool scheduling: cap on concurrency-safe calls of one response running at once.
        # None ⇒ env TOOLNEXUS_MAX_TOOL_CONCURRENCY when a positive integer, else 10. Unsafe
        # calls (anything not read-only) always run alone.
        self.max_tool_concurrency = max_tool_concurrency
        self.style = style
        self.model = model
        # The key: ``api_key``; else the env var NAMED by ``api_key_env``; else ONLY the
        # env var that belongs to the base_url host (https api.openai.com →
        # OPENAI_API_KEY, api.anthropic.com → ANTHROPIC_API_KEY, openrouter.ai →
        # OPENROUTER_API_KEY). Any other host needs one of the two. Never printed.
        self.api_key = api_key
        self.api_key_env = api_key_env
        # §4C: wait_for that also receives the turn's cancel token (an asyncio.Event,
        # always an Event — a fresh one when the run has none), so a pending ask ends
        # with the turn. Wins over ``wait_for`` when both are set. When the turn is
        # cancelled while it waits, its task is cancelled and the run raises RunCancelled.
        self.wait_for_ctx = wait_for_ctx
        # §8 prompt caching: mark the stable prefix for the provider. None ⇒ the body
        # is byte-identical. Applied before request_params and body_transform.
        self.prompt_cache = prompt_cache
        # §8 tool tiers: send only core schemas plus tool_search/call_tool. None ⇒
        # every tool is sent, as before. One frozen plan per toolkit.
        self.tool_tiers = tool_tiers
        self._tier_plans: "weakref.WeakKeyDictionary[Toolkit, ToolPlan]" = weakref.WeakKeyDictionary()
        self._tier_lock = threading.Lock()
        self.headers = headers or {}
        self.system_prompt = system_prompt
        # None ⇒ the default (10); remembered so a harness's suggested cap applies ONLY when
        # the host left it unset (SPEC 8D.1).
        self._max_turns_set = max_turns is not None
        self.max_turns = max_turns if max_turns is not None else 10
        self.hooks = hooks
        # §8D.1: the host's own hooks, before any harness's were chained on; every run carries
        # them in `RunInfo.host_hooks`.
        self._host_hooks = hooks
        # The harnesses' `ClientOverrides.on_rejected`, merged by `_apply_harness`.
        self._on_rejected: Optional[Callable[[RejectedEvent], Any]] = None
        self.retries = retries
        self.retry_base_ms = retry_base_ms
        # Extra HTTP statuses to treat as retryable, ADDED to the default set
        # (429/500/502/503/504/529). It can only widen: a host cannot remove 429 and lose
        # ``Retry-After`` handling with it. This sets the DEFAULT classification; ``on_error``
        # still runs per attempt and has the final say, so ``on_error`` returning "fail"
        # overrides a status listed here. Example: a Cloudflare-fronted origin answering 520–527.
        self.retryable_statuses = frozenset(retryable_statuses) if retryable_statuses is not None else None
        self.timeout_ms = timeout_ms
        # Gap 1: extra top-level body keys shallow-merged into EVERY LLM body (caller
        # wins); messages/tools/stream forbidden here. body_transform runs LAST.
        self.request_params = request_params
        self.body_transform = body_transform
        # Gap 2: injectable HTTP transport for the LLM path; None ⇒ default urllib.
        self._transport: HttpTransport = http_transport if http_transport is not None else UrllibTransport()
        # §8 Resilience: host-classified retry-vs-fail for each failed LLM attempt.
        # None ⇒ the default classifier (retryable ⇒ "retry", else "fail"), byte-identical
        # to prior behavior. A "retry" is always capped by ``retries`` in _llm_fetch.
        self.on_error: Optional[ErrorClassifier] = on_error
        # §8A: how a part the provider style cannot represent is handled. None ⇒ by
        # provenance (an ATTACHED part errors, a TOOL/MCP-DERIVED one degrades to a text
        # placeholder + warn-once); "error"/"text" force one behavior for both.
        self.on_unsupported_part = on_unsupported_part
        # §1B: the per-request maxPartBytes ceiling (decoded bytes), enforced at
        # assembly in _encode_part over EVERY part regardless of provenance. None
        # ⇒ fall back to the process-wide default (content.set_max_part_bytes).
        self.max_part_bytes = max_part_bytes
        self._warned_parts: set[str] = set()
        # Conversation provider for ask() — from the `store` arg, else in-memory.
        self.store: ConversationStore = store if store is not None else InMemoryConversationStore()
        # §10 Suspension resolver — when a tool returns Pending, the client calls
        # this then retries the tool with ctx.answer set. None ⇒ durable halt.
        #
        # IDEMPOTENCY CONTRACT (D3, #90.2 — read before suspending inside a
        # side-effecting tool): resolving a suspension RE-EXECUTES the same tool, and
        # on the §7D durable path the resumed turn is REWOUND to its checkpoint, so
        # that leaf's own tools run again from the start of the turn. Reattachment by
        # task key protects `task` delegations only, never a leaf's own tools. Make a
        # tool that may suspend idempotent (an idempotency key, a read-before-write),
        # or suspend BEFORE the irreversible step. Replaying the checkpointed
        # transcript instead is DEFERRED to its own change: §0 pins
        # rewind-to-checkpoint by name, so that is a spec decision, not a bugfix.
        self.wait_for = wait_for
        # Observability sink — receives semantic metric events as the loop runs (§8).
        self.on_metric = on_metric
        # Cumulative Prometheus registry fed by the same events on_metric sees.
        self._registry = MetricsRegistry()
        # SPEC 8D.1 harness seam: opt-in. No harness ⇒ nothing below runs and the client is
        # byte-identical to one built before the seam existed.
        self._harnesses: list[Any] = []
        if harness is None and harness_name:
            harness = lookup_harness(harness_name, harness_config)
        if harness is not None:
            self._apply_harness(harness)

    def _apply_harness(self, h: Any) -> None:
        """Merge h into this client without overwriting anything the host set: its hooks
        chain after the host's, its prompt is applied to the host's, and its overrides never
        beat a host budget."""
        self.hooks = chain_hooks(self.hooks, h.hooks())
        self.system_prompt = h.prompt(self.system_prompt or "")
        ov: Optional[ClientOverrides] = h.client_overrides()
        if ov is not None:
            if ov.disable_compaction:
                self.compact_on_overflow = None
            if ov.disable_stop_recovery:
                self.stop_recovery = False
            if not self._max_turns_set and ov.max_turns and ov.max_turns > 0:
                self.max_turns = ov.max_turns
                self._max_turns_set = True
            if ov.on_rejected is not None:
                prev, mine_r = self._on_rejected, ov.on_rejected

                async def first_answer(ev: RejectedEvent, _prev: Any = prev, _mine: Any = mine_r) -> Any:
                    if _prev is not None:
                        o = _prev(ev)
                        if inspect.isawaitable(o):
                            o = await o
                        if o is not None:
                            return o
                    o = _mine(ev)
                    if inspect.isawaitable(o):
                        o = await o
                    return o

                self._on_rejected = first_answer if prev is not None else mine_r
            if ov.on_metric is not None:
                host, mine = self.on_metric, ov.on_metric

                def both(ev: MetricEvent, _host: Any = host, _mine: Any = mine) -> None:
                    if _host is not None:
                        _host(ev)
                    _mine(ev)

                self.on_metric = both
        self._harnesses = [*self._harnesses, h]

    def with_harness(self, h: Any) -> "Client":
        """A client that runs ``h`` over this one: same transport, store and metrics, host
        options intact, h's hooks chained after the host's, its prompt applied and its tools
        added. The receiver is not modified. Layering several harnesses applies them in call
        order."""
        if h is None:
            return self
        c = copy.copy(self)
        if not self._harnesses:
            c._host_hooks = self.hooks
        c._harnesses = list(self._harnesses)
        c._apply_harness(h)
        return c

    @property
    def harnesses(self) -> list[Any]:
        """The harnesses layered on this client, in application order."""
        return list(self._harnesses)

    def _harness_tools(self, toolkit: Optional[Toolkit]) -> Optional[Toolkit]:
        for h in self._harnesses:
            # §8D.1: a harness that keys state to the run implements `tools_for_run` (the run's
            # `run_info()` is set), which the client calls in place of `tools`.
            fn = getattr(h, "tools_for_run", None)
            out = fn(toolkit) if callable(fn) else h.tools(toolkit)
            if out is not None:
                toolkit = out
        return toolkit

    def _begin_run(self, conversation_id: Optional[str] = None) -> tuple[RunInfo, Any]:
        """Start a run: a fresh :class:`RunInfo` (an outer one is replaced) on the context."""
        info = RunInfo(id="run-%d-%d" % (time.time_ns(), next(_RUN_SEQ)), conversation_id=conversation_id or "",
                       style=self.style or "openai", host_hooks=self._host_hooks)
        return info, _RUN_INFO.set(info)

    def _finish_run(self, info: RunInfo, token: Any) -> None:
        """End a run (or stream) before control returns to the caller: each harness's optional
        `end_run(info)` is called synchronously, then `info.ended` is set (the run context
        ended)."""
        try:
            for h in self._harnesses:
                fn = getattr(h, "end_run", None)
                if callable(fn):
                    try:
                        fn(info)
                    except Exception:  # noqa: BLE001 - a harness cannot fail a finished run
                        pass
        finally:
            info.ended.set()
            try:
                _RUN_INFO.reset(token)
            except ValueError:  # finalised from another context (an abandoned generator)
                pass

    async def close(self) -> None:
        """Close every harness layered on this client (idempotent harnesses make this
        idempotent). It does not close toolkits. The first failure is raised after all
        harnesses have been closed."""
        first: Optional[BaseException] = None
        for h in self._harnesses:
            try:
                r = h.close()
                if inspect.isawaitable(r):
                    await r
            except Exception as e:  # noqa: BLE001
                first = first or e
        if first is not None:
            raise first

    def metrics(self) -> str:
        """Prometheus text exposition of cumulative metrics (§8). Always valid, and
        empty-but-valid (HELP/TYPE only) before any activity."""
        return self._registry.render()

    @property
    def conversation_store(self) -> ConversationStore:
        """The client's conversation provider (§8 Gap 4) — the exact instance passed as
        ``store``, else the default in-memory store the client created. Read (``get``)
        and write (``save``) it directly to share state with :meth:`ask` /
        :meth:`stream`, so no consumer needs a shadow copy. Mirrors Go
        ``Client.ConversationStore()``."""
        return self.store

    # ----------------------------------------------------------------------- #
    # §1B/§8A content parts: loop input, provider emission, relocation.
    # ----------------------------------------------------------------------- #
    def _enforce_max_part_bytes(self, part: Any, attached: bool, style: ClientStyle) -> Optional[dict[str, Any]]:
        """§1B: ``maxPartBytes`` is enforced HERE, at request assembly, over every part
        regardless of provenance — an MCP-derived part never passed through an edge
        constructor, so a limit only checked there is not a limit. ``None`` means the
        part is within bounds (or no limit is set); a TOOL/MCP-DERIVED part over the
        limit returns its placeholder block (degrade + warn-once) instead of raising,
        so a remote server still cannot fail the run. An ATTACHED part over the limit
        raises :class:`ContentPartError` before any HTTP call. The edge-constructor
        check (``set_max_part_bytes`` at construction) is a fast-fail convenience —
        this is the guarantee."""
        eff = self.max_part_bytes if self.max_part_bytes is not None else get_max_part_bytes()
        if eff is None:
            return None
        info = summarize(part)
        if info["bytes"] <= eff:
            return None
        message = (
            f"content part is {info['bytes']} decoded bytes, over the maxPartBytes limit of {eff}"
        )
        if attached:
            raise ContentPartError(message)
        key = f"toolarge:{info['type']}:{info['mimeType']}"
        if key not in self._warned_parts:
            self._warned_parts.add(key)
            print(f"[toolnexus] {message} — sent as a text placeholder", file=sys.stderr)
        return encode_part({"type": "text", "text": placeholder_text(part, style)}, style)

    def _encode_part(self, part: Any, style: ClientStyle, attached: bool) -> dict[str, Any]:
        """One part -> its provider block, applying the §8A provenance rule when the
        style has no shape for it, and the §1B ``maxPartBytes`` rule when it is over
        size: an ATTACHED part (the caller asked for it) is a typed error before any
        HTTP call; a TOOL/MCP-DERIVED part degrades to a text placeholder and warns
        once, because failing a run over a part the caller never chose would be a
        regression. ``on_unsupported_part`` overrides the shape rule for both."""
        oversize_block = self._enforce_max_part_bytes(part, attached, style)
        if oversize_block is not None:
            return oversize_block
        try:
            return encode_part(part, style)
        except UnsupportedPartError as e:
            mode = self.on_unsupported_part or ("error" if attached else "text")
            if mode == "error":
                raise
            key = f"{e.part_type}:{e.style}"
            if key not in self._warned_parts:
                self._warned_parts.add(key)
                print(f"[toolnexus] {e} — sent as a text placeholder", file=sys.stderr)
            return encode_part({"type": "text", "text": placeholder_text(part, style)}, style)

    def _tool_result_content(
        self, output: str, parts: list[Any], style: ClientStyle
    ) -> list[dict[str, Any]]:
        """A native tool-result body: the ``output`` text first, then each part."""
        blocks: list[dict[str, Any]] = [{"type": "text", "text": output}]
        for part in parts:
            blocks.append(self._encode_part(part, style, attached=False))
        return blocks

    def _wire_messages(self, messages: list[Any], style: ClientStyle) -> list[Any]:
        """Canonical transcript -> the provider's message list (§8A).

        The transcript holds §1B parts (portable across styles); this maps them to the
        style's blocks at the last moment. For ``anthropic`` a tool result's parts are
        emitted NATIVELY inside ``tool_result.content``, keyed to their ``tool_use_id``.
        The ``openai`` style rejects an image in a ``tool`` message (a hard 400), so
        there every non-text part from every tool result answering one assistant turn is
        RELOCATED, in tool-call order, into a single synthetic ``user`` message emitted
        immediately after the last tool message. That synthetic message is an adapter
        artifact only: it never enters the transcript, the ConversationStore, or
        ``translate`` output, so switching provider mid-conversation leaves no residue.
        """
        out: list[Any] = []
        relocated: list[dict[str, Any]] = []

        def flush() -> None:
            if relocated:
                out.append({"role": "user", "content": list(relocated)})
                relocated.clear()

        for m in messages:
            if not isinstance(m, dict):
                flush()
                out.append(m)
                continue
            role = m.get("role")
            content = m.get("content")
            if role == "tool":
                parts = m.get("parts") or []
                msg = {k: v for k, v in m.items() if k not in ("parts", "name")}
                if parts:
                    texts = [p for p in parts if p.get("type") == "text"]
                    if texts:
                        msg["content"] = [
                            {"type": "text", "text": m.get("content") or ""},
                            *(self._encode_part(p, style, attached=False) for p in texts),
                        ]
                    for p in parts:
                        if p.get("type") == "text":
                            continue
                        label = f"Output of tool {m.get('name')} ({m.get('tool_call_id')}):"
                        relocated.append({"type": "text", "text": label})
                        relocated.append(self._encode_part(p, style, attached=False))
                out.append(msg)
                continue
            flush()
            if isinstance(content, list):
                attached = role == "user"
                blocks: list[Any] = []
                for b in content:
                    if isinstance(b, dict) and b.get("type") == "tool_result" and b.get("parts"):
                        nb = {k: v for k, v in b.items() if k != "parts"}
                        nb["content"] = self._tool_result_content(
                            b.get("content") or "", b["parts"], style
                        )
                        blocks.append(nb)
                    elif is_part_dict(b) and b.get("type") != "text":
                        blocks.append(self._encode_part(b, style, attached=attached))
                    else:
                        blocks.append(b)
                out.append({**m, "content": blocks})
            else:
                out.append(m)
        flush()
        return out

    def _part_summaries(self, messages: list[Any]) -> list[dict[str, Any]]:
        """Every §1B part in a transcript, rendered as ``{type, mimeType, bytes}`` for a
        §9 event or a log line. A part's ``data`` is NEVER rendered."""
        found: list[dict[str, Any]] = []

        def scan(parts: Any) -> None:
            for p in parts or []:
                if isinstance(p, dict) and p.get("type") != "text":
                    found.append(summarize(p))

        for m in messages:
            if not isinstance(m, dict):
                continue
            scan(m.get("parts"))
            content = m.get("content")
            if isinstance(content, list):
                scan([b for b in content if is_part_dict(b)])
                for b in content:
                    if isinstance(b, dict) and b.get("type") == "tool_result":
                        scan(b.get("parts"))
        return found

    def _finalize_body(self, body: dict[str, Any]) -> dict[str, Any]:
        """Apply the Gap 1 request-shaping contract to an assembled body: strip
        forbidden keys from ``request_params``, shallow-merge ``request_params`` (caller
        wins), then run ``body_transform`` last (its return replaces the body; None ⇒
        unchanged). Called at every LLM body-build site. Mirrors Go ``finalizeBody``."""
        if self.prompt_cache is not None:
            apply_prompt_cache(body, self.style, self.prompt_cache)
        if self.request_params:
            for k, v in self.request_params.items():
                if k in ("messages", "tools", "stream"):
                    print(
                        f'[toolnexus] request_params key "{k}" is not allowed — ignored (use body_transform)',
                        file=sys.stderr,
                    )
                    continue
                body[k] = v
        if self.body_transform is not None:
            out = self.body_transform(body)
            if out is not None:
                return out
        return body

    def _emit(self, ev: MetricEvent) -> None:
        """Feed a semantic metric event to the built-in registry + the optional sink."""
        self._registry.record(ev)
        if self.on_metric is not None:
            self.on_metric(ev)

    def _end_run(
        self,
        run_start: float,
        text: str,
        messages: list[dict[str, Any]],
        tool_calls: list[dict[str, Any]],
        turns: int,
        usage: dict[str, int],
        at_limit: bool = False,
        model: Optional[str] = None,
        verify: Optional[_VerifyState] = None,
        verify_stop: bool = False,
    ) -> RunResult:
        """Emit the terminal ``run`` metric event and build the RunResult.

        ``at_limit`` marks a run that ended by exhausting ``max_turns`` while the
        model was still emitting tool calls; with no final assistant text that is a
        loud ``status="incomplete"`` (§7D limit stop), never a silent ``"done"``.
        """
        self._emit(
            {
                "event": "run",
                "model": model or self.model,
                "turns": turns,
                "tool_calls": len(tool_calls),
                "total_tokens": usage["total_tokens"],
                "ms": _ms_since(run_start),
            }
        )
        return self._result(text, messages, tool_calls, turns, usage, at_limit=at_limit, model=model, verify=verify, verify_stop=verify_stop)

    def _emit_run_error(
        self,
        run_start: float,
        tool_calls: list[dict[str, Any]],
        turns: int,
        usage: dict[str, int],
        e: BaseException,
        model: Optional[str] = None,
    ) -> None:
        """Emit a ``run`` error metric event (once, on a thrown run)."""
        self._emit(
            {
                "event": "run",
                "model": model or self.model,
                "turns": turns,
                "tool_calls": len(tool_calls),
                "total_tokens": usage["total_tokens"],
                "ms": _ms_since(run_start),
                "error": str(e),
            }
        )

    def _system(self, toolkit: Optional[Toolkit]) -> str:
        # D1 (#86, ADR 0023): the §0.10 system message dereferences the toolkit for
        # skills_prompt() BEFORE anything touches tools. Null-guard is the whole fix —
        # a toolkit-less run is a plain completion, and its request body carries no
        # `tools` and no `tool_choice` key (not an empty array).
        fn = toolkit.system_prompt_fn() if toolkit is not None else None
        if fn is not None:
            # §8D.1: a harness's toolkit builds the run's system prompt from the client's.
            return fn(self.system_prompt or "")
        parts = [self.system_prompt or "", toolkit.skills_prompt() if toolkit is not None else ""]
        return "\n\n".join(p for p in parts if p)

    def _result(
        self,
        text: str,
        messages: list[dict[str, Any]],
        tool_calls: list[dict[str, Any]],
        turns: int,
        usage: dict[str, int],
        at_limit: bool = False,
        model: Optional[str] = None,
        verify: Optional[_VerifyState] = None,
        verify_stop: bool = False,
    ) -> RunResult:
        incomplete = verify_stop or (at_limit and not text)
        return RunResult(
            text=text,
            messages=messages,
            tool_calls=tool_calls,
            tool_call_count=len(tool_calls),
            turns=turns,
            usage=usage,
            model=model or self.model,
            status="incomplete" if incomplete else "done",
            limit=(LIMIT_VERIFY if verify_stop else "maxTurns") if incomplete else None,
            files=_run_files(tool_calls),
            verify=verify.as_dict() if verify is not None else None,
            resumable=incomplete,
        )

    async def _verify_gate(
        self, vs: Optional[_VerifyState], messages: list[dict[str, Any]], text: str, turn: int
    ) -> str:
        """§8E: run the caller's ``verify`` once the model finished without tool calls.
        Returns "done" (no verify, or it passed), "retry" (the failure was appended as a
        user message; loop again) or "stop" (retries exhausted or no turn remains)."""
        if vs is None or self.verify is None:
            return "done"
        try:
            r = self.verify({"text": text, "messages": messages, "turn": turn})
            if inspect.isawaitable(r):
                r = await r
            ok = bool(r.get("ok") if isinstance(r, Mapping) else getattr(r, "ok", False))
            out = r.get("output") if isinstance(r, Mapping) else getattr(r, "output", "")
        except Exception as e:  # noqa: BLE001 - a throwing verify is a failed verify
            ok, out = False, str(e)
        vs.output = out if isinstance(out, str) else ("" if out is None else str(out))
        if ok:
            vs.passed = True
            return "done"
        vs.passed = False
        if vs.retries >= self.max_verify_retries or turn + 1 >= self.max_turns:
            return "stop"
        vs.retries += 1
        messages.append({"role": "user", "content": vs.output})
        return "retry"

    # ----------------------------------------------------------------------- #
    # §10 Suspension — Pending / wait_for
    # ----------------------------------------------------------------------- #
    async def _round_end(self, messages: list[dict[str, Any]], turn: int, final: bool, text: str) -> bool:
        """§8 ``after_round`` (#192): fire the round-boundary hook and append its injections
        as user messages. Returns True when something was appended. A final round fires
        only when a turn remains."""
        hook = _get_hook(self.hooks, "after_round")
        if hook is None:
            return False
        if final and turn + 1 >= self.max_turns:
            return False
        out = await _call_hook(hook, {"turn": turn, "final": final, "text": text, "messages": messages})
        inject = (out.get("inject") if isinstance(out, Mapping) else getattr(out, "inject", None)) if out else None
        added = False
        for m in inject or []:
            if isinstance(m, str) and m != "":
                messages.append({"role": "user", "content": m})
                added = True
        return added

    def _pending_run(
        self,
        run_start: float,
        request: Request,
        messages: list[dict[str, Any]],
        tool_calls: list[dict[str, Any]],
        turns: int,
        usage: dict[str, int],
        model: Optional[str] = None,
    ) -> RunResult:
        """A run halted because a tool suspended and no ``wait_for`` was configured.
        Emits the terminal ``run`` event and returns status="pending". Mirrors JS
        ``pendingRun``."""
        self._emit(
            {
                "event": "run",
                "model": model or self.model,
                "turns": turns,
                "tool_calls": len(tool_calls),
                "total_tokens": usage["total_tokens"],
                "ms": _ms_since(run_start),
            }
        )
        return RunResult(
            text=request.prompt,
            messages=messages,
            tool_calls=tool_calls,
            tool_call_count=len(tool_calls),
            turns=turns,
            usage=usage,
            model=model or self.model,
            status="pending",
            pending=request,
            files=_run_files(tool_calls),
        )

    async def _resolve_pending(
        self,
        toolkit: Optional[Toolkit],
        name: str,
        args: dict[str, Any],
        request: Request,
        call_id: Optional[str],
        turn: int,
        cancel: Optional[asyncio.Event] = None,
    ) -> tuple[ToolResult, Optional[Request]]:
        """Resolve a suspended tool result (§10). Calls ``wait_for(request)`` (or
        ``wait_for_ctx(cancel, request)``), and on ``ok`` re-executes the SAME tool
        once with ``ctx.answer`` set. Returns ``(result, halted)`` — ``halted`` is the
        request when no resolver is configured (the run should stop and surface it).
        Mirrors JS ``resolvePending``.
        """
        name, args, _ = self._unwrap_call(name, args)
        if (self.wait_for is None and self.wait_for_ctx is None) or toolkit is None:
            return ToolResult(output=request.prompt, is_error=True), request
        if self.wait_for_ctx is not None:
            answer: Optional[Answer] = await self._wait_with_turn(request, cancel)
        else:
            r = self.wait_for(request)  # type: ignore[misc]
            if inspect.isawaitable(r):
                r = await r
            answer = r
        if answer is None or not answer.ok:
            return ToolResult(output=f"declined/expired: {request.prompt}", is_error=True), None
        t0 = _now()
        result = await toolkit.execute(
            name, args, ToolContext(answer=answer, call_id=call_id, signal=cancel)
        )
        after = _get_hook(self.hooks, "after_tool")
        if after is not None:
            ov = await _call_hook(
                after, {"name": name, "args": args, "result": result, "id": call_id, "turn": turn}
            )
            if ov and ov.get("result") is not None:
                result = ov["result"]
        source = toolkit.get(name).source if toolkit.get(name) is not None else "custom"
        self._emit_tool(name, source, result, t0)
        if pending_of(result) is not None:
            # never loop forever on the same request
            result = ToolResult(output=f"unresolved: {request.prompt}", is_error=True)
        return result, None

    async def _wait_with_turn(self, request: Request, cancel: Optional[asyncio.Event]) -> Optional[Answer]:
        """Run ``wait_for_ctx`` against the turn's cancel token (§4C). A cancel that
        fires while it waits cancels its task and raises :class:`RunCancelled`."""
        token = cancel if cancel is not None else asyncio.Event()
        assert self.wait_for_ctx is not None
        self._check_cancelled(token)

        async def call() -> Any:
            r = self.wait_for_ctx(token, request)  # type: ignore[misc]
            if inspect.isawaitable(r):
                r = await r
            return r

        waiter = asyncio.ensure_future(call())
        watcher = asyncio.ensure_future(token.wait())
        try:
            await asyncio.wait({waiter, watcher}, return_when=asyncio.FIRST_COMPLETED)
        finally:
            watcher.cancel()
        if not waiter.done():
            waiter.cancel()
            try:
                await waiter
            except BaseException:  # noqa: BLE001 - the turn's cancel wins
                pass
            raise RunCancelled("run cancelled")
        answer = waiter.result()  # a resolver error propagates as-is
        self._check_cancelled(token)  # answered after the cancel: interrupted, not a result
        return answer

    # ----------------------------------------------------------------------- #
    # Tool tiers (§8 prompt caching, phase 2)
    # ----------------------------------------------------------------------- #
    def _plan(self, toolkit: Optional[Toolkit]) -> Optional[ToolPlan]:
        if self.tool_tiers is None or toolkit is None:
            return None
        with self._tier_lock:
            p = self._tier_plans.get(toolkit)
            if p is None:
                p = build_plan(self.tool_tiers, toolkit.tools())
                self._tier_plans[toolkit] = p
            return p

    def tool_tier_plan(self, toolkit: Toolkit) -> Optional[dict[str, ToolTier]]:
        """The frozen plan for ``toolkit`` (built on first use): tool name → tier,
        for a host UI or log. None when ``tool_tiers`` is not set."""
        p = self._plan(toolkit)
        return dict(p.tier) if p is not None else None

    def reset_tool_tiers(self, toolkit: Toolkit) -> None:
        """Forget ``toolkit``'s plan so the next request rebuilds it — call it at a
        new session start (e.g. after updating usage stats). Mid-session it breaks
        the cached prefix."""
        with self._tier_lock:
            self._tier_plans.pop(toolkit, None)

    def _request_tools(self, toolkit: Optional[Toolkit]) -> list[Tool]:
        """The tools for a request: core tools (sorted) then tool_search and
        call_tool. Without tiers it is every tool, as before."""
        if toolkit is None:
            return []
        p = self._plan(toolkit)
        if p is None:
            return toolkit.tools()
        out = [t for t in (toolkit.get(n) for n in p.core) if t is not None]
        return out + [p.search, p.call]

    def _tool_call_record(
        self, name: str, args: dict[str, Any], result: ToolResult, call_id: Any = None
    ) -> dict[str, Any]:
        """The ``RunResult.tool_calls`` entry. A ``call_tool`` call is recorded as the real
        tool with its inner arguments, the name hooks and stream events see (the
        transcript keeps the wrapper)."""
        real, inner, _ = self._unwrap_call(name, args)
        rec = _CallRecord(
            name=real,
            args=inner,
            output=result.output,
            is_error=result.is_error,
            metadata=result.metadata,
        )
        if result.parts:
            rec["parts"] = list(result.parts)
            rec.part_paths = getattr(result, "part_paths", None)
        rec.call_id = call_id
        return rec

    def _call_safe(self, toolkit: Any, name: str, args: dict[str, Any]) -> bool:
        """One call's safety; looks through ``call_tool`` to the tool it names. Unknown ⇒ unsafe."""
        if self.tool_tiers is not None and name == "tool_search":
            return True
        real, inner, _ = self._unwrap_call(name, args if isinstance(args, dict) else {})
        tool = toolkit.get(real) if toolkit is not None else None
        return tool is not None and is_concurrency_safe(tool, inner if isinstance(inner, dict) else {})

    async def _schedule(self, toolkit: Any, calls: list[tuple[str, dict[str, Any]]], fn: Any) -> list[Any]:
        """Run one response's calls under the tool schedule; ``fn(i)`` runs call i."""
        return await schedule_calls(
            list(range(len(calls))),
            lambda i: self._call_safe(toolkit, calls[i][0], calls[i][1]),
            resolve_max_tool_concurrency(self.max_tool_concurrency),
            fn,
        )

    def _unwrap_call(self, name: str, args: dict[str, Any]) -> tuple[str, dict[str, Any], bool]:
        """Map ``call_tool {name, arguments}`` to the real call; ``wrapped`` False when
        tiers are off or ``name`` is not call_tool."""
        if self.tool_tiers is None or name != "call_tool":
            return name, args, False
        real = args.get("name") if isinstance(args, dict) else None
        inner = args.get("arguments") if isinstance(args, dict) else None
        return (real if isinstance(real, str) else ""), (inner if isinstance(inner, dict) else {}), True

    def _call_event(self, call_id: Any, name: str, args: dict[str, Any]) -> dict[str, Any]:
        real, inner, wrapped = self._unwrap_call(name, args)
        ev: dict[str, Any] = {"type": "tool_call", "id": call_id, "name": real, "args": inner}
        if wrapped:
            ev["via"] = "call_tool"
        return ev

    def _result_event(self, call_id: Any, name: str, args: dict[str, Any], result: ToolResult) -> dict[str, Any]:
        real, _, wrapped = self._unwrap_call(name, args)
        ev: dict[str, Any] = {
            "type": "tool_result",
            "id": call_id,
            "name": real,
            "output": result.output,
            "is_error": result.is_error,
            "metadata": result.metadata,
        }
        if wrapped:
            ev["via"] = "call_tool"
        return ev

    # ----------------------------------------------------------------------- #
    # Resilience helpers
    # ----------------------------------------------------------------------- #
    def _deadline(self) -> Optional[float]:
        """Monotonic deadline for the whole run, or None when no ``timeout_ms``."""
        if self.timeout_ms is None:
            return None
        return time.monotonic() + self.timeout_ms / 1000.0

    @staticmethod
    def _check_cancelled(cancel: Optional[asyncio.Event]) -> None:
        if cancel is not None and cancel.is_set():
            raise RunCancelled("run cancelled")

    def _remaining(self, deadline: Optional[float], cancel: Optional[asyncio.Event]) -> float:
        """Seconds left before the deadline (used as the per-request urllib timeout).

        Raises :class:`RunTimeout` if already past the deadline, or
        :class:`RunCancelled` if the external token fired.
        """
        self._check_cancelled(cancel)
        if deadline is None:
            return 120.0  # default per-request timeout when no run deadline
        left = deadline - time.monotonic()
        if left <= 0:
            raise RunTimeout(f"run timeout after {self.timeout_ms}ms (client timeout_ms budget)")
        return left

    async def _sleep(self, seconds: float, deadline: Optional[float], cancel: Optional[asyncio.Event]) -> None:
        """Backoff sleep that respects the deadline and cancel token."""
        if deadline is not None:
            seconds = min(seconds, max(0.0, deadline - time.monotonic()))
        # Poll the cancel token in small slices so a cancel interrupts a long backoff.
        end = time.monotonic() + seconds
        while True:
            self._check_cancelled(cancel)
            if deadline is not None and time.monotonic() >= deadline:
                raise RunTimeout(f"run timeout after {self.timeout_ms}ms (client timeout_ms budget)")
            remaining = end - time.monotonic()
            if remaining <= 0:
                return
            await asyncio.sleep(min(0.1, remaining))

    @staticmethod
    async def _fetch_once(
        worker,
        url: str,
        headers: dict[str, str],
        payload: dict[str, Any],
        per_req: float,
        cancel: Optional[asyncio.Event],
    ):
        """One transport call in a worker thread, raced against the cancel token.

        Cooperative-cancel contract (SPEC §7D, python row): urllib offers no way to
        abort a blocked request, so when ``cancel`` fires mid-request the *run*
        aborts immediately (:class:`RunCancelled`) while the worker thread finishes
        in the background and its result is discarded. Observable outcome matches
        the mid-request-abort ports; only the background thread's lifetime differs.
        """
        if cancel is None:
            return await asyncio.to_thread(worker, url, headers, payload, per_req)
        fetch = asyncio.ensure_future(asyncio.to_thread(worker, url, headers, payload, per_req))
        watcher = asyncio.ensure_future(cancel.wait())
        try:
            done, _ = await asyncio.wait({fetch, watcher}, return_when=asyncio.FIRST_COMPLETED)
            if fetch in done:
                return fetch.result()
            # Cancel fired first: abandon the in-flight request (see docstring).
            # Retrieve any eventual exception so it is never logged as unhandled.
            fetch.add_done_callback(lambda t: None if t.cancelled() else t.exception())
            raise RunCancelled("run cancelled")
        finally:
            watcher.cancel()

    async def _llm_fetch(
        self,
        worker,
        url: str,
        headers: dict[str, str],
        payload: dict[str, Any],
        deadline: Optional[float],
        cancel: Optional[asyncio.Event],
    ):
        """Run ``worker(url, headers, payload, per_request_timeout)`` in a thread with
        retry + exponential backoff on 429/500/502/503/504/529 + network errors and
        anything ``retryable_statuses`` added, honoring
        ``Retry-After``. Aborts (timeout/cancel) are not retried.

        ``worker`` returns whatever it produces (a parsed dict for non-streaming, or
        a live response for streaming). Mirrors JS ``llmFetch``. Retry events from
        :meth:`_llm_fetch_events` are dropped here: only streaming surfaces them.
        """
        result: Any = None
        async for kind, value in self._llm_fetch_events(worker, url, headers, payload, deadline, cancel):
            if kind == "result":
                result = value
        return result

    async def _llm_fetch_events(
        self,
        worker,
        url: str,
        headers: dict[str, str],
        payload: dict[str, Any],
        deadline: Optional[float],
        cancel: Optional[asyncio.Event],
    ) -> AsyncGenerator[tuple[str, Any], None]:
        """The retry loop behind :meth:`_llm_fetch`. Yields ``("retry", event)``
        immediately before each retry wait (the §8 streaming ``retry`` event, whose
        ``delay_ms`` is the exact wait about to be slept) and finally
        ``("result", value)``."""
        base = self.retry_base_ms / 1000.0
        # Default classifier = today's behavior, expressed as an on_error. A "retry" is
        # always capped by the budget below (attempt == retries stops regardless).
        classify: ErrorClassifier = self.on_error or (
            lambda info: "retry" if info.get("retryable") else "fail"
        )
        last_err: Optional[Exception] = None
        for attempt in range(self.retries + 1):
            per_req = self._remaining(deadline, cancel)
            try:
                result = await self._fetch_once(worker, url, headers, payload, per_req, cancel)
            except _HttpError as e:
                last_err = e
                retryable = _is_retryable_status(e.status, self.retryable_statuses)
                # The provider's own verdict wins over the status set (§8 x-should-retry).
                override = _should_retry_override(getattr(e, "should_retry", None))
                if override is not None:
                    retryable = override
                tier = classify({"status": e.status, "attempt": attempt, "retryable": retryable})
                if tier == "fail" or attempt == self.retries:
                    # §8 fallbackModels: only a spent budget (never an on_error "fail")
                    # may advance the model chain.
                    e._tn_budget_spent = tier != "fail"  # type: ignore[attr-defined]
                    raise
                # The field carries the RAW header; the waiting rule parses it here and
                # is unchanged. `is not None`, not truthiness: `Retry-After: 0` means
                # retry now.
                delay = _parse_retry_after(e.retry_after)
                wait = (
                    delay
                    if delay is not None
                    else base * (2 ** attempt) + random.random() * 0.1
                )
                yield "retry", {
                    "type": "retry",
                    "attempt": attempt + 1,
                    "max": self.retries,
                    "delay_ms": int(round(wait * 1000)),
                    "status": e.status,
                    "reason": f"HTTP {e.status}",
                }
                await self._sleep(wait, deadline, cancel)
                continue
            except (RunTimeout, RunCancelled):
                raise  # never retry an abort
            except (urllib.error.URLError, OSError, TimeoutError) as e:
                # urllib raises socket.timeout (subclass of OSError/TimeoutError) on
                # the per-request timeout; treat as the deadline if one is set.
                if deadline is not None and time.monotonic() >= deadline:
                    raise RunTimeout(f"run timeout after {self.timeout_ms}ms (client timeout_ms budget)") from None
                self._check_cancelled(cancel)
                last_err = e
                tier = classify({"error": e, "attempt": attempt, "retryable": True})
                if tier == "fail" or attempt == self.retries:
                    raise
                wait = base * (2 ** attempt) + random.random() * 0.1
                yield "retry", {
                    "type": "retry",
                    "attempt": attempt + 1,
                    "max": self.retries,
                    "delay_ms": int(round(wait * 1000)),
                    "reason": "network",
                }
                await self._sleep(wait, deadline, cancel)
                continue
            yield "result", result
            return
        assert last_err is not None
        raise last_err

    async def _compact_on_overflow(
        self,
        err: Exception,
        state: _OverflowState,
        messages: list[dict[str, Any]],
        tools: Any,
        model: str,
        turn: int,
    ) -> list[dict[str, Any]]:
        """§7F.1 reaction + breaker for one failed LLM call. Returns the compacted
        transcript to re-send the same turn with, or raises (the original error when
        it is not an overflow / no hook is set, else :class:`ContextOverflowError`)."""
        hook = self.compact_on_overflow
        if (
            hook is None
            or not isinstance(err, ProviderError)
            or isinstance(err, ContextOverflowError)
            or not is_context_overflow(err.status, err.body)
        ):
            raise err
        if not (state.streak > 0 and state.ok_since < 2):
            state.streak = 0
        if state.streak == 3:
            raise ContextOverflowError(3, err.status, err.body) from err
        ov = await _call_hook(hook, {"messages": messages, "tools": tools, "model": model, "turn": turn})
        new = ov.get("messages") if isinstance(ov, dict) else None
        if new is None or len(new) >= len(messages):
            raise ContextOverflowError(state.streak, err.status, err.body) from err
        state.streak += 1
        state.ok_since = 0
        return list(new)

    async def _llm_json_compacting(
        self,
        url: str,
        headers: dict[str, str],
        build: Callable[[list[dict[str, Any]]], dict[str, Any]],
        box: dict[str, Any],
        state: _OverflowState,
        tools: Any,
        model: str,
        turn: int,
        deadline: Optional[float],
        cancel: Optional[asyncio.Event],
        style: ClientStyle,
        log: Optional["_TurnLog"],
        served_out: Optional[list[str]] = None,
    ) -> dict[str, Any]:
        """One non-streaming LLM call of a turn, re-sent after a §7F.1 reactive
        compaction. ``box["messages"]`` is the working transcript, replaced in place."""
        while True:
            msgs = box["messages"]
            sent = box["send"] if box.get("send") is not None else msgs
            try:
                data = await self._llm_call_json(url, headers, build(sent), deadline, cancel, style, self._part_summaries(sent), model=model, served_out=served_out)
            except ProviderError as e:
                if await self._harness_rejected(e, box, turn, sent, log):
                    continue
                box["messages"] = await self._compact_on_overflow(e, state, msgs, tools, model, turn)
                box["send"] = None  # a reactive compaction drops the harness's `send`
                if log is not None:
                    log.messages = box["messages"]
                continue
            state.ok_since += 1
            return data

    async def _harness_rejected(
        self, err: Exception, box: dict[str, Any], turn: int, sent: list[Any], log: Optional["_TurnLog"]
    ) -> bool:
        """§8D.1 `ClientOverrides.on_rejected`: offer a refused request to the harnesses at most
        once per turn (never a context overflow, which stays with `compact_on_overflow`). An
        override carrying `messages` and/or `send` is applied to `box` and True says to retry
        the call; otherwise the error takes its usual path."""
        hook = self._on_rejected
        if (
            hook is None
            or box.get("asked")
            or not isinstance(err, ProviderError)
            or isinstance(err, ContextOverflowError)
            or is_context_overflow(err.status, err.body)
        ):
            return False
        box["asked"] = True
        ov = hook(RejectedEvent(turn=turn, status=err.status, body=err.body or "", messages=sent))
        if inspect.isawaitable(ov):
            ov = await ov
        if not ov:
            return False
        new_messages = ov.get("messages") if isinstance(ov, Mapping) else getattr(ov, "messages", None)
        new_send = ov.get("send") if isinstance(ov, Mapping) else getattr(ov, "send", None)
        if new_messages is None and new_send is None:
            return False
        if new_messages is not None:
            box["messages"] = list(new_messages)
            if log is not None:
                log.messages = box["messages"]
        if new_send is not None:
            box["send"] = new_send
        return True

    async def _sse_compacting(
        self,
        url: str,
        headers: dict[str, str],
        build: Callable[[list[dict[str, Any]]], dict[str, Any]],
        box: dict[str, Any],
        state: _OverflowState,
        tools: Any,
        model: str,
        turn: int,
        deadline: Optional[float],
        cancel: Optional[asyncio.Event],
        log: Optional["_TurnLog"],
    ) -> AsyncGenerator[Any, None]:
        """:meth:`_sse_lines` for one streamed turn, re-opened after a §7F.1 reactive
        compaction. The overflow is an HTTP error at connect, before any line, so
        nothing is yielded for the failed attempt. The caller counts the success
        (``state.ok_since``) once the turn's stream is fully read — the consumer may
        stop early at ``[DONE]``, so this generator cannot."""
        while True:
            msgs = box["messages"]
            sent = box["send"] if box.get("send") is not None else msgs
            gen = self._sse_lines(url, headers, build(sent), deadline, cancel)
            try:
                first = await gen.__anext__()
            except StopAsyncIteration:
                return
            except ProviderError as e:
                if await self._harness_rejected(e, box, turn, sent, log):
                    continue
                box["messages"] = await self._compact_on_overflow(e, state, msgs, tools, model, turn)
                box["send"] = None  # a reactive compaction drops the harness's `send`
                if log is not None:
                    log.messages = box["messages"]
                continue
            yield first
            async for line in gen:
                yield line
            return
    def _model_chain(self, payload: dict[str, Any]) -> list[str]:
        """§8 fallbackModels: ``[turnModel, ...fallback_models]`` (empty/duplicate entries
        skipped), or just ``[turnModel]`` when the option is absent, the kill switch is
        set, or the model source is in-process (no wire, no HTTP status)."""
        turn_model = payload.get("model") or ""
        if (
            not self.fallback_models
            or isinstance(self._transport, InProcessTransport)
            or os.environ.get("TOOLNEXUS_DISABLE_MODEL_FALLBACK", "").lower() in ("1", "true")
        ):
            return [turn_model]
        chain: list[str] = [turn_model]
        for m in self.fallback_models:
            if m and m not in chain:
                chain.append(m)
        return chain

    @staticmethod
    def _advances(e: BaseException) -> bool:
        """Overload after a spent budget — exactly 503/529 — advances the chain."""
        return (
            isinstance(e, _HttpError)
            and e.status in (503, 529)
            and getattr(e, "_tn_budget_spent", False)
        )

    async def _llm_fetch_chain(
        self,
        worker,
        url: str,
        headers: dict[str, str],
        payload: dict[str, Any],
        deadline: Optional[float],
        cancel: Optional[asyncio.Event],
    ) -> tuple[Any, str]:
        """:meth:`_llm_fetch` over the model chain; returns ``(result, served_model)``."""
        chain = self._model_chain(payload)
        for i, m in enumerate(chain):
            body = payload if i == 0 else {**payload, "model": m}
            try:
                return await self._llm_fetch(worker, url, headers, body, deadline, cancel), m
            except _HttpError as e:
                if i + 1 < len(chain) and self._advances(e):
                    continue
                raise
        raise AssertionError("unreachable")

    async def _run_tool(
        self,
        toolkit: Optional[Toolkit],
        name: str,
        args: dict[str, Any],
        call_id: Optional[str],
        turn: int,
        log: Optional["_TurnLog"] = None,
        cancel: Optional[asyncio.Event] = None,
    ) -> tuple[dict[str, Any], ToolResult]:
        """Run one tool through before_tool/after_tool hooks: rewrite args,
        short-circuit, or transform the result. Mirrors JS ``runTool``.

        With a ``log`` (a stateful turn), the finished result is recorded by call
        id, so a turn interrupted while a SIBLING call still runs keeps it.

        Under ``tool_tiers``, ``tool_search`` is engine-internal (no hooks) and
        ``call_tool`` is unwrapped HERE, so hooks, hints and permission gates see the
        real tool; the returned args keep the wrapper shape so a §10 re-run unwraps
        the same way."""
        if self.tool_tiers is not None and name == "tool_search" and toolkit is not None:
            t0 = _now()
            result = tool_search(toolkit.tools(), toolkit.get, args)
            self._emit_tool(name, "builtin", result, t0)
            if log is not None and call_id is not None:
                log.done[call_id] = result
            return args, result
        real, inner, wrapped = self._unwrap_call(name, args)
        a, result = await self._run_tool_inner(toolkit, real, inner, call_id, turn, cancel)
        if wrapped:
            a = {"name": real, "arguments": a}
        if log is not None and call_id is not None and pending_of(result) is None:
            log.done[call_id] = result
        return a, result

    async def _run_tool_inner(
        self,
        toolkit: Optional[Toolkit],
        name: str,
        args: dict[str, Any],
        call_id: Optional[str],
        turn: int,
        cancel: Optional[asyncio.Event] = None,
    ) -> tuple[dict[str, Any], ToolResult]:
        a = args
        if toolkit is None:
            # D1: a toolkit-less run declares no tools; a model that calls one anyway
            # gets a tool error, never an AttributeError.
            return a, ToolResult(output=f"unknown tool: {name}", is_error=True)
        found = toolkit.get(name)
        source = found.source if found is not None else "custom"
        t0 = _now()
        before = _get_hook(self.hooks, "before_tool")
        if before is not None:
            # ``hints`` (§4C): the called tool's ToolHints, None = unknown / no such tool.
            ov = await _call_hook(
                before,
                {
                    "name": name,
                    "args": a,
                    "id": call_id,
                    "turn": turn,
                    "hints": found.hints if found is not None else None,
                },
            )
            if ov:
                if ov.get("result") is not None:
                    # short-circuit (deny / cache hit / dry-run, or a guard-raised suspension —
                    # path B) — real tool never runs, but it still counts as a tool call for
                    # metrics; a suspension is classified pending, never an error.
                    self._emit_tool(name, source, ov["result"], t0)
                    return a, ov["result"]
                if ov.get("args") is not None:
                    a = ov["args"]
        # The tool sees its call id (§4C) and the turn's cancel token (ctx.signal).
        result = await toolkit.execute(name, a, ToolContext(call_id=call_id, signal=cancel))
        # A suspension (§10) is not a real result: skip after_tool's failure path on it — the
        # resolved result (post-wait_for) still flows through after_tool in _resolve_pending — and
        # never count it as a tool error.
        after = _get_hook(self.hooks, "after_tool")
        if after is not None and pending_of(result) is None:
            ov = await _call_hook(
                after, {"name": name, "args": a, "result": result, "id": call_id, "turn": turn}
            )
            if ov and ov.get("result") is not None:
                result = ov["result"]
        self._emit_tool(name, source, result, t0)
        return a, result

    def _emit_tool(self, name: str, source: str, result: ToolResult, t0: float) -> None:
        """Emit the ``tool`` metric, classifying a §10 suspension as ``pending``
        (``is_error`` False), never a failure. Mirrors JS ``emitTool``."""
        req = pending_of(result)
        ev: dict[str, Any] = {
            "event": "tool",
            "tool": name,
            "source": source,
            "is_error": False if req is not None else result.is_error,
            "ms": _ms_since(t0),
        }
        if req is not None:
            ev["pending"] = True
        self._emit(ev)

    async def _llm_call_json(
        self,
        url: str,
        headers: dict[str, str],
        payload: dict[str, Any],
        deadline: Optional[float],
        cancel: Optional[asyncio.Event],
        style: ClientStyle,
        parts: Optional[list[dict[str, Any]]] = None,
        model: Optional[str] = None,
        served_out: Optional[list[str]] = None,
    ) -> dict[str, Any]:
        """One non-streaming LLM call, with an ``llm`` metric event (ok/error + per-call
        tokens + ms). Mirrors JS ``llmCallJson``. ``parts`` describes the §1B content the
        request carries as ``{type, mimeType, bytes}`` — never the bytes themselves."""
        t0 = _now()
        model = model or self.model
        try:
            data, served = await self._llm_fetch_chain(self._transport.post, url, headers, payload, deadline, cancel)
            if served != payload.get("model"):
                model = served  # §8: the serving model is "the model transmitted"
            if served_out is not None:
                served_out.append(served)
            prompt, completion = _per_call(data.get("usage"), style)
            cache_read, cache_write = _per_call_cache(data.get("usage"), style)
            # prompt_tokens is provider-reported: anthropic EXCLUDES cache tokens, openai
            # INCLUDES the cached part. cache_read_tokens / cache_write_tokens are 0 when none.
            ev: dict[str, Any] = {"event": "llm", "model": model, "status": "ok", "ms": _ms_since(t0), "prompt_tokens": prompt, "completion_tokens": completion, "cache_read_tokens": cache_read, "cache_write_tokens": cache_write, "cache_hit_share": _cache_hit_share(style, prompt, cache_read, cache_write)}
            if parts:
                ev["parts"] = parts
            self._emit(ev)
            return data
        except Exception:
            self._emit({"event": "llm", "model": model, "status": "error", "ms": _ms_since(t0), "prompt_tokens": 0, "completion_tokens": 0})
            raise

    async def translate(
        self,
        messages: list[Any],
        *,
        tools: Optional[list[Any]] = None,
        toolkit: Optional[Toolkit] = None,
        tool_choice: Any = None,
        system: Optional[str] = None,
        max_tokens: int = 0,
        cancel: Optional[asyncio.Event] = None,
    ) -> TranslateResult:
        """Single-turn translation (§11): exactly ONE provider call, returned in OpenAI
        shape. No agent loop, no tool execution, no conversation state — every call is
        self-contained, so this may be run statelessly and concurrently.

        The inbound half of the adapters: ``to_anthropic``/``to_gemini`` send declarations
        out, this reads the provider's tool calls back in. A ``toolkit`` passed here is
        DECLARED and never executed.

        ``messages``/``tools``/``tool_choice`` are the OpenAI shapes, taken verbatim.
        Retries/backoff, request-param merging and the ``llm`` metric are shared with the
        loop; ``before_llm``/``after_llm`` fire once and tool hooks never fire.
        """
        if self.style == "anthropic":
            return await self._translate_anthropic(messages, tools, toolkit, tool_choice, system, max_tokens, cancel)
        return await self._translate_openai(messages, tools, toolkit, tool_choice, system, max_tokens, cancel)

    async def _translate_openai(
        self,
        messages: list[Any],
        tools: Optional[list[Any]],
        toolkit: Optional[Toolkit],
        tool_choice: Any,
        system: Optional[str],
        max_tokens: int,
        cancel: Optional[asyncio.Event],
    ) -> TranslateResult:
        """OpenAI-style upstream: near-passthrough."""
        key = _resolve_key(self.api_key, self.base_url, self.api_key_env)
        base = self.base_url.rstrip("/")
        endpoint = f"{base}/chat/completions" if base.endswith("/v1") or "/chat/" in base else f"{base}/v1/chat/completions"
        req_headers = {"content-type": "application/json", "authorization": f"Bearer {key}", **self.headers}

        msgs = [m for m in (messages or [])]
        sys_prompt = system if system is not None else (self.system_prompt or "")
        if sys_prompt and not has_system_message(msgs):
            msgs = [{"role": "system", "content": sys_prompt}, *msgs]

        declared = list(toolkit.to_openai()) if toolkit is not None else []
        declared.extend(tools or [])

        msgs, declared, turn_model = await self._translate_before_llm(msgs, declared)

        payload: dict[str, Any] = {"model": turn_model, "messages": msgs}
        if declared:
            payload["tools"] = declared
        if tool_choice is not None:
            payload["tool_choice"] = tool_choice
        if max_tokens > 0:
            payload["max_tokens"] = max_tokens
        payload = self._finalize_body(payload)

        _served: list[str] = []
        data = await self._llm_call_json(endpoint, req_headers, payload, self._deadline(), cancel, "openai", model=turn_model, served_out=_served)
        turn_model = _served[-1] if _served else turn_model
        await self._translate_after_llm(data, turn_model)

        usage = {"prompt_tokens": 0, "completion_tokens": 0, "total_tokens": 0}
        _add_usage(usage, data.get("usage"), "openai")
        choices = data.get("choices") or []
        if not choices:
            return TranslateResult(finish_reason="stop", usage=usage, model=turn_model, raw=data)
        message = (choices[0].get("message") or {}) if isinstance(choices[0], dict) else {}
        calls = [
            TranslatedToolCall(
                id=str(tc.get("id") or ""),
                name=str((tc.get("function") or {}).get("name") or ""),
                arguments=args_string((tc.get("function") or {}).get("arguments")),
            )
            for tc in (message.get("tool_calls") or [])
            if isinstance(tc, dict)
        ]
        return TranslateResult(
            text=message.get("content") or "",
            tool_calls=calls,
            finish_reason=choices[0].get("finish_reason") or finish_reason_for(bool(calls)),
            usage=usage,
            model=turn_model,
            raw=data,
        )

    async def _translate_anthropic(
        self,
        messages: list[Any],
        tools: Optional[list[Any]],
        toolkit: Optional[Toolkit],
        tool_choice: Any,
        system: Optional[str],
        max_tokens: int,
        cancel: Optional[asyncio.Event],
    ) -> TranslateResult:
        """Anthropic-style upstream: the real translation."""
        key = _resolve_key(self.api_key, self.base_url, self.api_key_env)
        base = self.base_url.rstrip("/")
        endpoint = f"{base}/messages" if base.endswith("/v1") else f"{base}/v1/messages"
        req_headers = {
            "content-type": "application/json",
            "x-api-key": key,
            "anthropic-version": "2023-06-01",
            **self.headers,
        }

        msgs, extracted_system = openai_messages_to_anthropic(messages or [])
        sys_prompt = system if system is not None else (self.system_prompt or extracted_system)

        declared = list(toolkit.to_anthropic()) if toolkit is not None else []
        declared.extend(openai_tools_to_anthropic(tools))

        msgs, declared, turn_model = await self._translate_before_llm(msgs, declared)

        payload: dict[str, Any] = {
            "model": turn_model,
            "max_tokens": max_tokens if max_tokens > 0 else 4096,
            "messages": msgs,
        }
        if sys_prompt:
            payload["system"] = sys_prompt
        if declared:
            payload["tools"] = declared
        native_choice = openai_tool_choice_to_anthropic(tool_choice)
        if native_choice is not None:
            payload["tool_choice"] = native_choice
        payload = self._finalize_body(payload)

        _served: list[str] = []
        data = await self._llm_call_json(endpoint, req_headers, payload, self._deadline(), cancel, "anthropic", model=turn_model, served_out=_served)
        turn_model = _served[-1] if _served else turn_model
        await self._translate_after_llm(data, turn_model)

        usage = {"prompt_tokens": 0, "completion_tokens": 0, "total_tokens": 0}
        _add_usage(usage, data.get("usage"), "anthropic")
        text_parts: list[str] = []
        calls: list[TranslatedToolCall] = []
        for b in data.get("content") or []:
            if not isinstance(b, dict):
                continue
            if b.get("type") == "text":
                text_parts.append(b.get("text") or "")
            elif b.get("type") == "tool_use":
                calls.append(
                    TranslatedToolCall(
                        id=str(b.get("id") or ""),
                        name=str(b.get("name") or ""),
                        arguments=json.dumps(b.get("input") or {}, separators=(",", ":")),
                    )
                )
        return TranslateResult(
            text="".join(text_parts),
            tool_calls=calls,
            finish_reason=finish_reason_for(bool(calls), data.get("stop_reason")),
            usage=usage,
            model=turn_model,
            raw=data,
        )

    async def _translate_before_llm(
        self, messages: list[Any], tools: list[Any]
    ) -> tuple[list[Any], list[Any], str]:
        """Run ``before_llm`` for the single translate call, honoring overrides
        (a non-empty ``model`` applies to this call only)."""
        model = self.model
        before = _get_hook(self.hooks, "before_llm")
        if before is None:
            return messages, tools, model
        ov = await _call_hook(before, {"messages": messages, "tools": tools, "model": self.model, "turn": 0})
        if ov:
            if ov.get("messages") is not None:
                messages = ov["messages"]
            if ov.get("tools") is not None:
                tools = ov["tools"]
            if ov.get("model"):
                model = ov["model"]
        return messages, tools, model

    async def _translate_after_llm(self, data: dict[str, Any], model: str) -> None:
        """Run ``after_llm`` for the single translate call."""
        after = _get_hook(self.hooks, "after_llm")
        if after is not None:
            await _call_hook(after, {"response": data, "model": model, "turn": 0})

    async def run(
        self,
        prompt: Union[str, list[Any]],
        toolkit: Optional[Toolkit] = None,
        history: Optional[list[dict[str, Any]]] = None,
        cancel: Optional[asyncio.Event] = None,
    ) -> RunResult:
        """Run the agent loop. ``history`` continues a prior transcript (the system
        prompt is NOT re-added); ``cancel`` is an optional external abort token.

        ``toolkit`` is OPTIONAL (D1, #86): omit it (or pass ``None``) for a plain
        completion. No toolkit ⇒ no skills block in the §0.10 system message and no
        ``tools``/``tool_choice`` key on the wire at all — absent, never an empty
        array, which several providers reject.

        Cancellation contract (SPEC §7D, python row — cooperative cancel):
        ``cancel`` is an :class:`asyncio.Event`. Guaranteed observation points are
        *between attempts*: before each LLM attempt, during retry backoff, and
        between streamed SSE events. Additionally, transport-level abort where the
        stack allows: the in-flight worker-thread request is raced against the
        token (a fired cancel aborts the run immediately; the blocked ``urllib``
        call itself cannot be interrupted, so its thread finishes in the background
        and the result is discarded), and a live streaming response is closed. A
        fired cancel raises :class:`RunCancelled` and is never retried. Only abort
        *latency* differs from the mid-request-abort ports (JS/Go/C#/Elixir); the
        observable outcome is identical.
        """
        info, rtok = self._begin_run()
        try:
            toolkit = self._harness_tools(toolkit)
            token = _AGENT_FILES.set([])
            try:
                if self.style == "anthropic":
                    return await self._run_anthropic(prompt, toolkit, history, cancel)
                return await self._run_openai(prompt, toolkit, history, cancel)
            finally:
                _AGENT_FILES.reset(token)
        finally:
            self._finish_run(info, rtok)

    async def ask(
        self,
        prompt: Union[str, list[Any]],
        toolkit: Optional[Toolkit] = None,
        *,
        id: Optional[str] = None,  # noqa: A002 — mirrors JS `ask(prompt, { id })`
        on_text: Optional[Callable[[str], Any]] = None,
        cancel: Optional[asyncio.Event] = None,
    ) -> RunResult:
        """Stateful ask. With an ``id``, the client's ``store`` remembers the
        conversation: it loads that id's transcript, runs, saves the updated
        transcript, and returns the answer — so the next ``ask`` with the same
        ``id`` continues it. Without an ``id`` it is a stateless one-shot
        (identical to :meth:`run`). Mirrors the JS ``ask``.

        With ``on_text`` (a sync- or async-callable ``(delta: str) -> None``), the
        streaming loop runs and each assistant text delta is forwarded to it; ``ask``
        still returns the final :class:`RunResult`. Memory (id load/save) is handled by
        :meth:`stream`, so there is no duplication. Omit it ⇒ the non-streaming path.

        ``cancel`` follows the cooperative-cancel contract documented on :meth:`run`
        (SPEC §7D python row): between-attempts minimum, plus transport-level abort
        where urllib allows; a fired cancel raises :class:`RunCancelled`.
        """
        if on_text is not None:
            result: Optional[RunResult] = None
            async for ev in self.stream(prompt, toolkit, id=id, cancel=cancel):
                if ev["type"] == "text":
                    r = on_text(ev["delta"])
                    if inspect.isawaitable(r):
                        await r
                elif ev["type"] == "done":
                    result = ev["result"]
            assert result is not None
            return result
        if not id:
            return await self.run(prompt, toolkit, cancel=cancel)
        info, rtok = self._begin_run(id)
        try:
            toolkit = self._harness_tools(toolkit)
            history = await self.store.get(id) or []
            log = _TurnLog()
            token = _AGENT_FILES.set([])
            try:
                if self.style == "anthropic":
                    result = await self._run_anthropic(prompt, toolkit, history, cancel, log)
                else:
                    result = await self._run_openai(prompt, toolkit, history, cancel, log)
            except BaseException:
                # Interrupted turns are saved (SPEC §7): the prompt and every finished
                # message survive a failure or a cancel; the original error still raises.
                await self._save_interrupted(id, log, prompt, toolkit, history)
                raise
            finally:
                _AGENT_FILES.reset(token)
            await self.store.save(id, result.messages)
            result.conversation_id = id
            return result
        finally:
            self._finish_run(info, rtok)

    async def _save_interrupted(
        self,
        id: str,  # noqa: A002
        log: "_TurnLog",
        prompt: Union[str, list[Any]],
        toolkit: Optional[Toolkit],
        history: list[dict[str, Any]],
    ) -> None:
        """Save the transcript of a turn that ended in an error or a cancel. A
        failure before the loop built any message still saves prior + prompt."""
        messages = log.messages
        if messages is None:
            messages = list(history)
            if self.style != "anthropic" and not messages:
                system = self._system(toolkit)
                if system:
                    messages.append({"role": "system", "content": system})
            messages.append({"role": "user", "content": _prompt_content(prompt)})
        await self.store.save(id, _close_tool_calls(messages, log.done, self.style))

    def conversation(self, toolkit: Optional[Toolkit] = None, cancel: Optional[asyncio.Event] = None) -> "Conversation":
        """A stateful multi-turn conversation that retains history across sends."""
        return Conversation(self, toolkit, cancel)

    async def stream(
        self,
        prompt: Union[str, list[Any]],
        toolkit: Optional[Toolkit] = None,
        *,
        id: Optional[str] = None,  # noqa: A002 — mirrors JS `stream(prompt, { id })`
        cancel: Optional[asyncio.Event] = None,
    ) -> AsyncGenerator[dict[str, Any], None]:
        """Streaming variant: async-iterate live event dicts (text deltas,
        tool_call/tool_result, usage, done, and ``retry`` — ``{type, attempt, max,
        delay_ms, status?, reason}`` emitted just before each LLM retry wait). With an ``id`` it is stateful (like
        :meth:`ask`): the thread's transcript is loaded as history before streaming,
        and saved back to the ConversationStore on the terminal ``done`` event.
        No ``id`` ⇒ stateless. Mirrors the JS ``stream``.
        """
        info, rtok = self._begin_run(id)
        try:
            toolkit = self._harness_tools(toolkit)
            history = (await self.store.get(id) or []) if id else None
            log = _TurnLog() if id else None
        except BaseException:
            self._finish_run(info, rtok)
            raise
        if self.style == "anthropic":
            gen = self._stream_anthropic(prompt, toolkit, cancel, history, log)
        else:
            gen = self._stream_openai(prompt, toolkit, cancel, history, log)
        saved = False
        token = _AGENT_FILES.set([])
        try:
            async for ev in gen:
                if ev["type"] == "done" and id:
                    await self.store.save(id, ev["result"].messages)
                    ev["result"].conversation_id = id
                    saved = True
                yield ev
        except BaseException:
            # An error, a cancel, or the consumer abandoning the stream mid-turn
            # (GeneratorExit): the interrupted turn is still saved, then re-raised.
            if id and not saved and log is not None:
                await gen.aclose()
                await self._save_interrupted(id, log, prompt, toolkit, history or [])
            raise
        finally:
            try:
                _AGENT_FILES.reset(token)
            except ValueError:  # finalised from another context (an abandoned generator)
                pass
            self._finish_run(info, rtok)

    # ----------------------------------------------------------------------- #
    # OpenAI-style: POST {base_url}/chat/completions
    # ----------------------------------------------------------------------- #
    async def _run_openai(
        self,
        prompt: Union[str, list[Any]],
        toolkit: Optional[Toolkit],
        history: Optional[list[dict[str, Any]]],
        cancel: Optional[asyncio.Event],
        log: Optional["_TurnLog"] = None,
    ) -> RunResult:
        key = _resolve_key(self.api_key, self.base_url, self.api_key_env)
        url = self.base_url.rstrip("/") + "/chat/completions"
        req_headers = {
            "Authorization": f"Bearer {key}",  # value never logged
            "Content-Type": "application/json",
            **self.headers,
        }
        deadline = self._deadline()
        messages: list[dict[str, Any]] = list(history) if history else []
        if not messages:
            system = self._system(toolkit)
            if system:
                messages.append({"role": "system", "content": system})
        messages.append({"role": "user", "content": _prompt_content(prompt)})
        tools = _to_openai(self._request_tools(toolkit)) if toolkit is not None else []
        if log is not None:
            log.messages = messages
        tool_calls: list[dict[str, Any]] = []
        usage = _empty_usage()
        turns = 0
        run_start = _now()
        last_model = self.model
        rec = _Recovery(self.stop_recovery, self.max_turns)
        vs = _VerifyState() if self.verify is not None else None
        overflow = _OverflowState()

        try:
            for turn in range(self.max_turns):
                turns += 1
                turn_model = self.model
                send: Optional[list[Any]] = None  # LLM override `send`: this call's messages, not kept
                before = _get_hook(self.hooks, "before_llm")
                if before is not None:
                    ov = await _call_hook(
                        before,
                        {"messages": messages, "tools": tools, "model": self.model, "turn": turn},
                    )
                    if ov:
                        if ov.get("messages") is not None:
                            messages = ov["messages"]
                            if log is not None:
                                log.messages = messages
                        if ov.get("tools") is not None:
                            tools = ov["tools"]
                        # §8D.1 `send`: the messages for THIS call only; the working transcript
                        # (and so the conversation store) keeps its own.
                        if ov.get("send") is not None:
                            send = ov["send"]
                        # SPEC §8: a non-empty ``model`` applies to THIS turn only.
                        if ov.get("model"):
                            turn_model = ov["model"]
                def build(msgs: list[dict[str, Any]], turn_model: str = turn_model, tools: Any = tools) -> dict[str, Any]:
                    payload: dict[str, Any] = {
                        "model": turn_model,
                        "messages": self._wire_messages(msgs, "openai"),
                    }
                    # Gap 5: omit tools/tool_choice entirely when the effective list is empty
                    # (including after a before_llm override) — many providers 400 on [].
                    if tools:
                        payload["tools"] = tools
                        payload["tool_choice"] = "auto"
                    return self._finalize_body(payload)

                last_model = turn_model
                _served: list[str] = []
                box = {"messages": messages, "send": send}
                try:
                    data = await self._llm_json_compacting(url, req_headers, build, box, overflow, tools, turn_model, turn, deadline, cancel, "openai", log, served_out=_served)
                finally:
                    messages = box["messages"]
                if _served:
                    turn_model = last_model = _served[-1]
                _add_usage(usage, data.get("usage"), "openai")
                after = _get_hook(self.hooks, "after_llm")
                if after is not None:
                    await _call_hook(after, {"response": data, "model": turn_model, "turn": turn, "usage": _call_usage(data.get("usage"), "openai")})
                msg = data["choices"][0]["message"]
                messages.append(msg)
                calls = msg.get("tool_calls") or []
                fix = rec.decide(
                    turn,
                    bool(calls),
                    any(_malformed_json_args((c.get("function") or {}).get("arguments")) for c in calls),
                    data["choices"][0].get("finish_reason") == "length",
                    msg.get("content") or "",
                )
                if fix is not None:
                    if fix == RECOVERY_CONTINUE:
                        rec.carry += msg.get("content") or ""
                    else:
                        messages.pop()
                    messages.append({"role": "user", "content": fix})
                    continue
                if not calls:
                    if await self._round_end(messages, turn, True, rec.carry + (msg.get("content") or "")):
                        rec.carry = ""
                        continue
                    vres = await self._verify_gate(vs, messages, rec.carry + (msg.get("content") or ""), turn)
                    if vres == "retry":
                        rec.carry = ""
                        continue
                    return self._end_run(
                        run_start, rec.carry + (msg.get("content") or ""), messages, tool_calls, turns, usage, model=last_model, verify=vs, verify_stop=vres == "stop"
                    )
                rec.carry = ""

                # Parse the tool calls in order, then execute them concurrently (true
                # parallel tool calling). Each result is mapped back to its originating
                # call by index so tool_call_id ↔ output stays correct. We record the
                # tool_calls entry AFTER execute so it carries output/is_error/metadata.
                parsed = []
                for call in calls:
                    fn = call["function"]
                    args = _safe_json(fn.get("arguments"))
                    parsed.append((call["id"], fn["name"], args))

                results = await self._schedule(
                    toolkit,
                    [(name, args) for (_cid, name, args) in parsed],
                    lambda i: self._run_tool(toolkit, parsed[i][1], parsed[i][2], parsed[i][0], turn, log, cancel),
                )
                # Record in tool-call order; on the FIRST durable halt, surface it and stop —
                # deterministic, and the later suspensions' placeholder results never enter the
                # transcript (they re-suspend on resume). Mirrors the streaming path.
                for (call_id, name, _orig_args), (args, result) in zip(parsed, results):
                    halted: Optional[Request] = None
                    req = pending_of(result)
                    if req is not None:
                        result, halted = await self._resolve_pending(toolkit, name, args, req, call_id, turn, cancel)
                    tool_calls.append(self._tool_call_record(name, args, result, call_id))
                    messages.append(_tool_message(call_id, name, result))
                    if halted is not None:
                        return self._pending_run(run_start, halted, messages, tool_calls, turns, usage, model=last_model)
                await self._round_end(messages, turn, False, "")

            return self._end_run(
                run_start, _last_text(messages), messages, tool_calls, turns, usage, at_limit=True, model=last_model, verify=vs
            )
        except Exception as e:
            self._emit_run_error(run_start, tool_calls, turns, usage, e, model=last_model)
            raise

    # ----------------------------------------------------------------------- #
    # Anthropic-style: POST {base_url}/messages
    # ----------------------------------------------------------------------- #
    async def _run_anthropic(
        self,
        prompt: Union[str, list[Any]],
        toolkit: Optional[Toolkit],
        history: Optional[list[dict[str, Any]]],
        cancel: Optional[asyncio.Event],
        log: Optional["_TurnLog"] = None,
    ) -> RunResult:
        key = _resolve_key(self.api_key, self.base_url, self.api_key_env)
        base = self.base_url.rstrip("/")
        endpoint = f"{base}/messages" if base.endswith("/v1") else f"{base}/v1/messages"
        req_headers = {
            "x-api-key": key,  # value never logged
            "anthropic-version": "2023-06-01",
            "Content-Type": "application/json",
            **self.headers,
        }
        deadline = self._deadline()
        system = self._system(toolkit)
        seed = _prompt_content(prompt)
        if history:
            messages: list[dict[str, Any]] = list(history) + [{"role": "user", "content": seed}]
        else:
            messages = [{"role": "user", "content": seed}]
        tools = _to_anthropic(self._request_tools(toolkit)) if toolkit is not None else []
        if log is not None:
            log.messages = messages
        tool_calls: list[dict[str, Any]] = []
        usage = _empty_usage()
        turns = 0
        run_start = _now()
        last_model = self.model
        rec = _Recovery(self.stop_recovery, self.max_turns)
        vs = _VerifyState() if self.verify is not None else None
        overflow = _OverflowState()

        try:
            for turn in range(self.max_turns):
                turns += 1
                turn_model = self.model
                send: Optional[list[Any]] = None  # LLM override `send`: this call's messages, not kept
                before = _get_hook(self.hooks, "before_llm")
                if before is not None:
                    ov = await _call_hook(
                        before,
                        {"messages": messages, "tools": tools, "model": self.model, "turn": turn},
                    )
                    if ov:
                        if ov.get("messages") is not None:
                            messages = ov["messages"]
                            if log is not None:
                                log.messages = messages
                        if ov.get("tools") is not None:
                            tools = ov["tools"]
                        # §8D.1 `send`: the messages for THIS call only; the working transcript
                        # (and so the conversation store) keeps its own.
                        if ov.get("send") is not None:
                            send = ov["send"]
                        # SPEC §8: a non-empty ``model`` applies to THIS turn only.
                        if ov.get("model"):
                            turn_model = ov["model"]
                def build(msgs: list[dict[str, Any]], turn_model: str = turn_model, tools: Any = tools) -> dict[str, Any]:
                    payload: dict[str, Any] = {
                        "model": turn_model,
                        "max_tokens": 4096,
                        "system": system,
                        "messages": self._wire_messages(msgs, "anthropic"),
                    }
                    # Gap 5: omit tools when the effective list is empty.
                    if tools:
                        payload["tools"] = tools
                    return self._finalize_body(payload)

                last_model = turn_model
                _served: list[str] = []
                box = {"messages": messages, "send": send}
                try:
                    data = await self._llm_json_compacting(endpoint, req_headers, build, box, overflow, tools, turn_model, turn, deadline, cancel, "anthropic", log, served_out=_served)
                finally:
                    messages = box["messages"]
                if _served:
                    turn_model = last_model = _served[-1]
                _add_usage(usage, data.get("usage"), "anthropic")
                after = _get_hook(self.hooks, "after_llm")
                if after is not None:
                    await _call_hook(after, {"response": data, "model": turn_model, "turn": turn, "usage": _call_usage(data.get("usage"), "anthropic")})
                content = data.get("content") or []
                # §8.x: Anthropic rejects empty text blocks in history; an all-empty reply is not stored
                kept = [b for b in content if not (b.get("type") == "text" and b.get("text") == "")]
                appended = bool(kept)
                if appended:
                    messages.append({"role": "assistant", "content": kept})
                uses = [b for b in content if b.get("type") == "tool_use"]
                text = "".join(b.get("text", "") for b in content if b.get("type") == "text")
                fix = rec.decide(
                    turn,
                    bool(uses),
                    any("input" in u and not isinstance(u["input"], dict) for u in uses),
                    data.get("stop_reason") == "max_tokens",
                    text,
                )
                if fix is not None:
                    if fix == RECOVERY_CONTINUE:
                        rec.carry += text
                    else:
                        if appended:
                            messages.pop()
                    messages.append({"role": "user", "content": fix})
                    continue
                if not uses:
                    if await self._round_end(messages, turn, True, rec.carry + text):
                        rec.carry = ""
                        continue
                    vres = await self._verify_gate(vs, messages, rec.carry + text, turn)
                    if vres == "retry":
                        rec.carry = ""
                        continue
                    return self._end_run(run_start, rec.carry + text, messages, tool_calls, turns, usage, model=last_model, verify=vs, verify_stop=vres == "stop")
                rec.carry = ""

                # Execute the tool_use blocks concurrently (true parallel tool calling).
                # Each result is mapped back to its originating block by index so
                # tool_use_id ↔ output stays correct. We record the tool_calls entry
                # AFTER execute so it carries output/is_error/metadata.
                outputs = await self._schedule(
                    toolkit,
                    [(use["name"], _object_input(use.get("input"))) for use in uses],
                    lambda i: self._run_tool(
                        toolkit, uses[i]["name"], _object_input(uses[i].get("input")), uses[i].get("id"), turn, log, cancel
                    ),
                )
                # Record in tool-call order; on the FIRST durable halt, include that tool_result
                # block, stop building the content, and surface it — deterministic (G3), later
                # suspensions re-suspend on resume. Mirrors the OpenAI path and the streaming loops.
                results: list[dict[str, Any]] = []
                halted: Optional[Request] = None
                for use, (args, result) in zip(uses, outputs):
                    req = pending_of(result)
                    if req is not None:
                        result, halted = await self._resolve_pending(toolkit, use["name"], args, req, use.get("id"), turn, cancel)
                    tool_calls.append(self._tool_call_record(use["name"], args, result, use.get("id")))
                    results.append(_tool_result_block(use["id"], result))
                    if halted is not None:
                        break
                messages.append({"role": "user", "content": results})
                if halted is not None:
                    return self._pending_run(run_start, halted, messages, tool_calls, turns, usage, model=last_model)
                await self._round_end(messages, turn, False, "")

            return self._end_run(run_start, "", messages, tool_calls, turns, usage, at_limit=True, model=last_model, verify=vs)
        except Exception as e:
            self._emit_run_error(run_start, tool_calls, turns, usage, e, model=last_model)
            raise

    # ----------------------------------------------------------------------- #
    # Streaming: OpenAI-style
    # ----------------------------------------------------------------------- #
    async def _stream_openai(
        self,
        prompt: Union[str, list[Any]],
        toolkit: Optional[Toolkit],
        cancel: Optional[asyncio.Event],
        history: Optional[list[dict[str, Any]]] = None,
        log: Optional["_TurnLog"] = None,
    ) -> AsyncGenerator[dict[str, Any], None]:
        key = _resolve_key(self.api_key, self.base_url, self.api_key_env)
        url = self.base_url.rstrip("/") + "/chat/completions"
        req_headers = {
            "Authorization": f"Bearer {key}",  # value never logged
            "Content-Type": "application/json",
            **self.headers,
        }
        deadline = self._deadline()
        messages: list[dict[str, Any]] = list(history) if history else []
        if not messages:
            system = self._system(toolkit)
            if system:
                messages.append({"role": "system", "content": system})
        messages.append({"role": "user", "content": _prompt_content(prompt)})
        tools = _to_openai(self._request_tools(toolkit)) if toolkit is not None else []
        if log is not None:
            log.messages = messages
        tool_calls: list[dict[str, Any]] = []
        usage = _empty_usage()
        turns = 0
        run_start = _now()
        last_model = self.model
        rec = _Recovery(self.stop_recovery, self.max_turns)
        vs = _VerifyState() if self.verify is not None else None
        overflow = _OverflowState()

        try:
            for turn in range(self.max_turns):
                turns += 1
                turn_model = self.model
                send: Optional[list[Any]] = None  # LLM override `send`: this call's messages, not kept
                before = _get_hook(self.hooks, "before_llm")
                if before is not None:
                    ov = await _call_hook(
                        before,
                        {"messages": messages, "tools": tools, "model": self.model, "turn": turn},
                    )
                    if ov:
                        if ov.get("messages") is not None:
                            messages = ov["messages"]
                            if log is not None:
                                log.messages = messages
                        if ov.get("tools") is not None:
                            tools = ov["tools"]
                        # §8D.1 `send`: the messages for THIS call only; the working transcript
                        # (and so the conversation store) keeps its own.
                        if ov.get("send") is not None:
                            send = ov["send"]
                        # SPEC §8: a non-empty ``model`` applies to THIS turn only.
                        if ov.get("model"):
                            turn_model = ov["model"]
                def build(msgs: list[dict[str, Any]], turn_model: str = turn_model, tools: Any = tools) -> dict[str, Any]:
                    payload: dict[str, Any] = {
                        "model": turn_model,
                        "messages": self._wire_messages(msgs, "openai"),
                        "stream": True,
                        "stream_options": {"include_usage": True},
                    }
                    # Gap 5: omit tools/tool_choice when the effective list is empty.
                    if tools:
                        payload["tools"] = tools
                        payload["tool_choice"] = "auto"
                    return self._finalize_body(payload)

                box = {"messages": messages, "send": send}

                model = last_model = turn_model
                t0 = _now()
                before_p, before_c = usage["prompt_tokens"], usage["completion_tokens"]
                before_cr, before_cw = usage.get("cache_read_tokens", 0), usage.get("cache_write_tokens", 0)
                content = ""
                finish = ""
                acc: dict[int, dict[str, str]] = {}
                try:
                    async for line in self._sse_compacting(url, req_headers, build, box, overflow, tools, turn_model, turn, deadline, cancel, log):
                        if isinstance(line, dict):  # an in-process side-channel event
                            if line.get("type") == "fallback":
                                model = last_model = turn_model = line["to"]
                            yield line
                            continue
                        if not line.startswith("data:"):
                            continue
                        data_str = line[5:].strip()
                        if data_str == "[DONE]":
                            break
                        j = _safe_parse(data_str)
                        if not j:
                            continue
                        if j.get("usage"):
                            _add_usage(usage, j["usage"], "openai")
                        choices = j.get("choices") or []
                        if not choices:
                            continue
                        finish = choices[0].get("finish_reason") or finish
                        d = choices[0].get("delta") or {}
                        if d.get("content"):
                            content += d["content"]
                            yield {"type": "text", "delta": d["content"]}
                        for tc in d.get("tool_calls") or []:
                            idx = tc.get("index", 0)
                            slot = acc.setdefault(idx, {"id": "", "name": "", "args": ""})
                            if tc.get("id"):
                                slot["id"] = tc["id"]
                            fn = tc.get("function") or {}
                            if fn.get("name"):
                                slot["name"] += fn["name"]
                            if fn.get("arguments"):
                                slot["args"] += fn["arguments"]
                except Exception:
                    messages = box["messages"]
                    self._emit({"event": "llm", "model": model, "status": "error", "ms": _ms_since(t0), "prompt_tokens": 0, "completion_tokens": 0})
                    raise
                messages = box["messages"]
                overflow.ok_since += 1
                _ev: dict[str, Any] = {"event": "llm", "model": model, "status": "ok", "ms": _ms_since(t0), "prompt_tokens": usage["prompt_tokens"] - before_p, "completion_tokens": usage["completion_tokens"] - before_c, "cache_read_tokens": usage.get("cache_read_tokens", 0) - before_cr, "cache_write_tokens": usage.get("cache_write_tokens", 0) - before_cw, "cache_hit_share": _cache_hit_share("openai", usage["prompt_tokens"] - before_p, usage.get("cache_read_tokens", 0) - before_cr, usage.get("cache_write_tokens", 0) - before_cw)}
                _parts = self._part_summaries(box["send"] if box.get("send") is not None else messages)
                if _parts:
                    _ev["parts"] = _parts
                self._emit(_ev)

                after = _get_hook(self.hooks, "after_llm")
                if after is not None:
                    await _call_hook(
                        after, {"response": {"streamed": True, "usage": usage}, "model": turn_model, "turn": turn,
                               "usage": _stream_usage(usage, before_p, before_c, before_cr, before_cw)}
                    )

                calls = [acc[i] for i in sorted(acc)]
                fix = rec.decide(
                    turn, bool(calls), any(_malformed_json_args(c["args"]) for c in calls), finish == "length", content
                )
                if fix is not None:
                    if fix == RECOVERY_CONTINUE:
                        messages.append({"role": "assistant", "content": content})
                        rec.carry += content
                    messages.append({"role": "user", "content": fix})
                    continue
                if not calls:
                    messages.append({"role": "assistant", "content": content})
                    if await self._round_end(messages, turn, True, rec.carry + content):
                        rec.carry = ""
                        continue
                    vres = await self._verify_gate(vs, messages, rec.carry + content, turn)
                    if vres == "retry":
                        rec.carry = ""
                        continue
                    yield {"type": "usage", "usage": usage}
                    yield {"type": "done", "result": self._end_run(run_start, rec.carry + content, messages, tool_calls, turns, usage, model=last_model, verify=vs, verify_stop=vres == "stop")}
                    return
                rec.carry = ""

                messages.append(
                    {
                        "role": "assistant",
                        "content": content or None,
                        "tool_calls": [
                            {
                                "id": c["id"],
                                "type": "function",
                                "function": {"name": c["name"], "arguments": c["args"]},
                            }
                            for c in calls
                        ],
                    }
                )
                for c in calls:
                    yield self._call_event(c["id"], c["name"], _safe_json(c["args"]))
                settled = await self._schedule(
                    toolkit,
                    [(c["name"], _safe_json(c["args"])) for c in calls],
                    lambda i: self._run_tool(
                        toolkit, calls[i]["name"], _safe_json(calls[i]["args"]), calls[i]["id"], turn, log, cancel
                    ),
                )
                for c, (args, result) in zip(calls, settled):
                    req = pending_of(result)
                    if req is not None:
                        yield {"type": "pending", "request": req}  # surface BEFORE wait_for so a channel can push the link
                        result, halted = await self._resolve_pending(toolkit, c["name"], args, req, c["id"], turn, cancel)
                        if halted is not None:
                            tool_calls.append(self._tool_call_record(c["name"], args, result, c["id"]))
                            messages.append(_tool_message(c["id"], c["name"], result))
                            yield {"type": "done", "result": self._pending_run(run_start, halted, messages, tool_calls, turns, usage, model=last_model)}
                            return
                    tool_calls.append(self._tool_call_record(c["name"], args, result, c["id"]))
                    messages.append(_tool_message(c["id"], c["name"], result))
                    yield self._result_event(c["id"], c["name"], _safe_json(c["args"]), result)
                await self._round_end(messages, turn, False, "")

            yield {"type": "done", "result": self._end_run(run_start, _last_text(messages), messages, tool_calls, turns, usage, at_limit=True, model=last_model, verify=vs)}
        except Exception as e:
            self._emit_run_error(run_start, tool_calls, turns, usage, e, model=last_model)
            raise

    # ----------------------------------------------------------------------- #
    # Streaming: Anthropic-style
    # ----------------------------------------------------------------------- #
    async def _stream_anthropic(
        self,
        prompt: Union[str, list[Any]],
        toolkit: Optional[Toolkit],
        cancel: Optional[asyncio.Event],
        history: Optional[list[dict[str, Any]]] = None,
        log: Optional["_TurnLog"] = None,
    ) -> AsyncGenerator[dict[str, Any], None]:
        key = _resolve_key(self.api_key, self.base_url, self.api_key_env)
        base = self.base_url.rstrip("/")
        endpoint = f"{base}/messages" if base.endswith("/v1") else f"{base}/v1/messages"
        req_headers = {
            "x-api-key": key,  # value never logged
            "anthropic-version": "2023-06-01",
            "Content-Type": "application/json",
            **self.headers,
        }
        deadline = self._deadline()
        system = self._system(toolkit)
        seed = _prompt_content(prompt)
        if history:
            messages: list[dict[str, Any]] = list(history) + [{"role": "user", "content": seed}]
        else:
            messages = [{"role": "user", "content": seed}]
        tools = _to_anthropic(self._request_tools(toolkit)) if toolkit is not None else []
        if log is not None:
            log.messages = messages
        tool_calls: list[dict[str, Any]] = []
        usage = _empty_usage()
        turns = 0
        run_start = _now()
        last_model = self.model
        rec = _Recovery(self.stop_recovery, self.max_turns)
        vs = _VerifyState() if self.verify is not None else None
        overflow = _OverflowState()

        try:
            for turn in range(self.max_turns):
                turns += 1
                turn_model = self.model
                send: Optional[list[Any]] = None  # LLM override `send`: this call's messages, not kept
                before = _get_hook(self.hooks, "before_llm")
                if before is not None:
                    ov = await _call_hook(
                        before,
                        {"messages": messages, "tools": tools, "model": self.model, "turn": turn},
                    )
                    if ov:
                        if ov.get("messages") is not None:
                            messages = ov["messages"]
                            if log is not None:
                                log.messages = messages
                        if ov.get("tools") is not None:
                            tools = ov["tools"]
                        # §8D.1 `send`: the messages for THIS call only; the working transcript
                        # (and so the conversation store) keeps its own.
                        if ov.get("send") is not None:
                            send = ov["send"]
                        # SPEC §8: a non-empty ``model`` applies to THIS turn only.
                        if ov.get("model"):
                            turn_model = ov["model"]
                def build(msgs: list[dict[str, Any]], turn_model: str = turn_model, tools: Any = tools) -> dict[str, Any]:
                    payload: dict[str, Any] = {
                        "model": turn_model,
                        "max_tokens": 4096,
                        "system": system,
                        "messages": self._wire_messages(msgs, "anthropic"),
                        "stream": True,
                    }
                    # Gap 5: omit tools when the effective list is empty.
                    if tools:
                        payload["tools"] = tools
                    return self._finalize_body(payload)

                box = {"messages": messages, "send": send}

                model = last_model = turn_model
                t0 = _now()
                before_p, before_c = usage["prompt_tokens"], usage["completion_tokens"]
                before_cr, before_cw = usage.get("cache_read_tokens", 0), usage.get("cache_write_tokens", 0)
                blocks: dict[int, dict[str, Any]] = {}
                stop_reason = ""
                try:
                    async for line in self._sse_compacting(endpoint, req_headers, build, box, overflow, tools, turn_model, turn, deadline, cancel, log):
                        if isinstance(line, dict):  # a retry / fallback event (§8)
                            if line.get("type") == "fallback":
                                model = last_model = turn_model = line["to"]
                            yield line
                            continue
                        if not line.startswith("data:"):
                            continue
                        j = _safe_parse(line[5:].strip())
                        if not j:
                            continue
                        t = j.get("type")
                        if t == "message_start":
                            _add_usage(usage, (j.get("message") or {}).get("usage"), "anthropic")
                        elif t == "content_block_start":
                            cb = j.get("content_block") or {}
                            blocks[j["index"]] = {
                                "type": cb.get("type"),
                                "id": cb.get("id"),
                                "name": cb.get("name"),
                                "text": "",
                                "json": "",
                            }
                        elif t == "content_block_delta":
                            b = blocks.get(j["index"])
                            if b is None:
                                continue
                            delta = j.get("delta") or {}
                            if delta.get("type") == "text_delta":
                                b["text"] += delta.get("text", "")
                                yield {"type": "text", "delta": delta.get("text", "")}
                            elif delta.get("type") == "input_json_delta":
                                b["json"] += delta.get("partial_json", "")
                        elif t == "message_delta":
                            stop_reason = (j.get("delta") or {}).get("stop_reason") or stop_reason
                            _add_usage(usage, j.get("usage"), "anthropic")
                except Exception:
                    messages = box["messages"]
                    self._emit({"event": "llm", "model": model, "status": "error", "ms": _ms_since(t0), "prompt_tokens": 0, "completion_tokens": 0})
                    raise
                messages = box["messages"]
                overflow.ok_since += 1
                _ev: dict[str, Any] = {"event": "llm", "model": model, "status": "ok", "ms": _ms_since(t0), "prompt_tokens": usage["prompt_tokens"] - before_p, "completion_tokens": usage["completion_tokens"] - before_c, "cache_read_tokens": usage.get("cache_read_tokens", 0) - before_cr, "cache_write_tokens": usage.get("cache_write_tokens", 0) - before_cw, "cache_hit_share": _cache_hit_share("anthropic", usage["prompt_tokens"] - before_p, usage.get("cache_read_tokens", 0) - before_cr, usage.get("cache_write_tokens", 0) - before_cw)}
                _parts = self._part_summaries(box["send"] if box.get("send") is not None else messages)
                if _parts:
                    _ev["parts"] = _parts
                self._emit(_ev)

                after = _get_hook(self.hooks, "after_llm")
                if after is not None:
                    await _call_hook(
                        after, {"response": {"streamed": True, "usage": usage}, "model": turn_model, "turn": turn,
                               "usage": _stream_usage(usage, before_p, before_c, before_cr, before_cw)}
                    )

                content = [
                    {"type": "tool_use", "id": b["id"], "name": b["name"], "input": _safe_json(b["json"] or "{}")}
                    if b["type"] == "tool_use"
                    else {"type": "text", "text": b["text"]}
                    for b in (blocks[i] for i in sorted(blocks))
                    if b["type"] == "tool_use" or b["text"] != ""  # §8.x: no empty text blocks in history
                ]
                appended = bool(content)  # §8.x: an all-empty reply is not stored
                if appended:
                    messages.append({"role": "assistant", "content": content})
                uses = [b for b in content if b["type"] == "tool_use"]
                text = "".join(b["text"] for b in content if b["type"] == "text")
                fix = rec.decide(
                    turn,
                    bool(uses),
                    any(_malformed_json_args(b["json"]) for b in blocks.values() if b["type"] == "tool_use"),
                    stop_reason == "max_tokens",
                    text,
                )
                if fix is not None:
                    if fix == RECOVERY_CONTINUE:
                        rec.carry += text
                    else:
                        if appended:
                            messages.pop()
                    messages.append({"role": "user", "content": fix})
                    continue
                if stop_reason != "tool_use" or not uses:
                    if await self._round_end(messages, turn, True, rec.carry + text):
                        rec.carry = ""
                        continue
                    vres = await self._verify_gate(vs, messages, rec.carry + text, turn)
                    if vres == "retry":
                        rec.carry = ""
                        continue
                    yield {"type": "usage", "usage": usage}
                    yield {"type": "done", "result": self._end_run(run_start, rec.carry + text, messages, tool_calls, turns, usage, model=last_model, verify=vs, verify_stop=vres == "stop")}
                    return
                rec.carry = ""

                for u in uses:
                    yield self._call_event(u["id"], u["name"], u["input"])
                settled = await self._schedule(
                    toolkit,
                    [(u["name"], u.get("input") or {}) for u in uses],
                    lambda i: self._run_tool(toolkit, uses[i]["name"], uses[i].get("input") or {}, uses[i]["id"], turn, log, cancel),
                )
                results: list[dict[str, Any]] = []
                halted: Optional[Request] = None
                for u, (args, result) in zip(uses, settled):
                    req = pending_of(result)
                    if req is not None:
                        yield {"type": "pending", "request": req}  # surface BEFORE wait_for
                        result, halted = await self._resolve_pending(toolkit, u["name"], args, req, u["id"], turn, cancel)
                    tool_calls.append(self._tool_call_record(u["name"], args, result, u["id"]))
                    results.append(_tool_result_block(u["id"], result))
                    yield self._result_event(u["id"], u["name"], u["input"], result)
                    if halted is not None:
                        messages.append({"role": "user", "content": results})
                        yield {"type": "done", "result": self._pending_run(run_start, halted, messages, tool_calls, turns, usage, model=last_model)}
                        return
                messages.append({"role": "user", "content": results})
                await self._round_end(messages, turn, False, "")

            yield {"type": "done", "result": self._end_run(run_start, "", messages, tool_calls, turns, usage, at_limit=True, model=last_model, verify=vs)}
        except Exception as e:
            self._emit_run_error(run_start, tool_calls, turns, usage, e, model=last_model)
            raise

    # ----------------------------------------------------------------------- #
    # SSE plumbing: blocking urllib read in a worker thread -> asyncio.Queue
    # ----------------------------------------------------------------------- #
    async def _sse_lines(
        self,
        url: str,
        headers: dict[str, str],
        payload: dict[str, Any],
        deadline: Optional[float],
        cancel: Optional[asyncio.Event],
    ) -> AsyncGenerator[Union[str, dict[str, Any]], None]:
        """Open the streaming POST (with retry on the initial connect) and yield SSE
        lines. Since urllib is blocking, a worker thread reads the response and feeds
        an :class:`asyncio.Queue`; this async generator awaits items from the queue.
        """
        loop = asyncio.get_running_loop()
        # Initial connection uses the retrying fetch (retries transient connect errors).
        # Each retry surfaces to the consumer as a §8 ``retry`` stream event (a dict,
        # like the in-process side channel) before its wait.
        # §8 fallbackModels: on overload after a spent budget, announce and switch model —
        # always before the first delta (overload is an HTTP status, received pre-token).
        chain = self._model_chain(payload)
        resp: Any = None
        for i, m in enumerate(chain):
            body = payload if i == 0 else {**payload, "model": m}
            try:
                async for kind, value in self._llm_fetch_events(self._transport.open, url, headers, body, deadline, cancel):
                    if kind == "retry":
                        yield value
                    else:
                        resp = value
                break
            except _HttpError as e:
                if i + 1 < len(chain) and self._advances(e):
                    yield {"type": "fallback", "from": m, "to": chain[i + 1]}
                    continue
                raise

        queue: asyncio.Queue = asyncio.Queue(maxsize=256)
        _SENTINEL = object()
        stop = threading.Event()
        # An in-process streaming generate reports non-text events (thought,
        # tool_call, tool_result) on a side channel — never through the SSE wire, so
        # the loop never executes them; they reach the consumer as-is, in order.
        bind = getattr(resp, "bind_events", None)
        if callable(bind):
            bind(lambda ev: loop.call_soon_threadsafe(queue.put_nowait, ev))

        # Transport-level abort (SPEC §7D python row): once the response is live we DO
        # hold something closeable, so an external cancel closes the streaming response
        # — the reader thread unblocks and the loop below raises RunCancelled.
        canceller: Optional[asyncio.Task] = None
        if cancel is not None:

            async def _abort_on_cancel() -> None:
                await cancel.wait()
                try:
                    resp.close()
                except Exception:
                    pass

            canceller = asyncio.ensure_future(_abort_on_cancel())

        def reader() -> None:
            buf = b""
            try:
                # read1() returns as soon as ANY data is available (true incremental
                # streaming) instead of blocking for a full buffer like read(n).
                read = getattr(resp, "read1", None) or resp.read
                while not stop.is_set():
                    chunk = read(8192)  # resp carries its own socket timeout
                    if not chunk:
                        break
                    buf += chunk
                    while b"\n" in buf:
                        idx = buf.index(b"\n")
                        line = buf[:idx].rstrip(b"\r")
                        buf = buf[idx + 1 :]
                        loop.call_soon_threadsafe(queue.put_nowait, line.decode("utf-8", "replace"))
                if buf:
                    loop.call_soon_threadsafe(queue.put_nowait, buf.rstrip(b"\r").decode("utf-8", "replace"))
            except Exception as e:  # noqa: BLE001 — surface to the consumer
                loop.call_soon_threadsafe(queue.put_nowait, e)
            finally:
                loop.call_soon_threadsafe(queue.put_nowait, _SENTINEL)

        worker = loop.run_in_executor(None, reader)
        try:
            while True:
                # Honor the run deadline / cancel even while blocked on the queue.
                timeout = None
                if deadline is not None:
                    timeout = deadline - time.monotonic()
                    if timeout <= 0:
                        raise RunTimeout(f"run timeout after {self.timeout_ms}ms (client timeout_ms budget)")
                try:
                    item = await asyncio.wait_for(queue.get(), timeout=timeout)
                except asyncio.TimeoutError:
                    raise RunTimeout(f"run timeout after {self.timeout_ms}ms (client timeout_ms budget)") from None
                self._check_cancelled(cancel)
                if item is _SENTINEL:
                    break
                if isinstance(item, Exception):
                    raise item
                yield item
        finally:
            if canceller is not None:
                canceller.cancel()
            stop.set()
            try:
                resp.close()
            except Exception:
                pass
            # Let the reader thread observe `stop` / the closed socket and exit.
            try:
                await asyncio.wait_for(asyncio.shield(worker), timeout=1.0)
            except Exception:
                pass


def _safe_parse(s: str) -> Optional[dict[str, Any]]:
    try:
        return json.loads(s)
    except Exception:
        return None


class Conversation:
    """Stateful multi-turn conversation: each :meth:`send` continues the same
    transcript (memory). Mirrors the JS ``Conversation``."""

    def __init__(self, client: Client, toolkit: Optional[Toolkit] = None, cancel: Optional[asyncio.Event] = None) -> None:
        self._client = client
        self._toolkit = toolkit
        self._cancel = cancel
        # Full running transcript (system + user + assistant + tool messages).
        self.messages: list[dict[str, Any]] = []

    async def send(self, prompt: Union[str, list[Any]]) -> RunResult:
        """Send the next user turn; prior history is retained automatically."""
        result = await self._client.run(
            prompt, self._toolkit, history=self.messages, cancel=self._cancel
        )
        self.messages = result.messages
        return result

    def reset(self) -> None:
        """Reset the conversation memory."""
        self.messages = []


def create_client(
    *,
    base_url: str,
    style: ClientStyle,
    model: str,
    api_key: Optional[str] = None,
    headers: Optional[dict[str, str]] = None,
    system_prompt: Optional[str] = None,
    max_turns: Optional[int] = None,
    hooks: Hooks = None,
    retries: int = 2,
    retry_base_ms: int = 500,
    retryable_statuses: Optional[Iterable[int]] = None,
    timeout_ms: Optional[int] = None,
    store: Optional[ConversationStore] = None,
    on_metric: Optional[OnMetric] = None,
    wait_for: Optional[WaitFor] = None,
    request_params: Optional[dict[str, Any]] = None,
    body_transform: Optional[Callable[[dict[str, Any]], Optional[dict[str, Any]]]] = None,
    http_transport: Optional[HttpTransport] = None,
    on_error: Optional[ErrorClassifier] = None,
    on_unsupported_part: Optional[Literal["error", "text"]] = None,
    max_part_bytes: Optional[int] = None,
    api_key_env: Optional[str] = None,
    wait_for_ctx: Optional[Callable[[asyncio.Event, Request], Any]] = None,
    prompt_cache: Optional[PromptCacheOptions] = None,
    tool_tiers: Optional[ToolTierOptions] = None,
    max_tool_concurrency: Optional[int] = None,
    stop_recovery: bool = False,
    compact_on_overflow: Optional[Callable[[dict[str, Any]], Any]] = None,
    fallback_models: Optional[list[str]] = None,
    verify: Optional[Callable[[dict[str, Any]], Any]] = None,
    max_verify_retries: int = 3,
    harness: Any = None,
    harness_name: Optional[str] = None,
    harness_config: Any = None,
) -> Client:
    return Client(
        harness=harness,
        harness_name=harness_name,
        harness_config=harness_config,
        verify=verify,
        max_verify_retries=max_verify_retries,
        max_tool_concurrency=max_tool_concurrency,
        stop_recovery=stop_recovery,
        compact_on_overflow=compact_on_overflow,
        fallback_models=fallback_models,
        api_key_env=api_key_env,
        wait_for_ctx=wait_for_ctx,
        prompt_cache=prompt_cache,
        tool_tiers=tool_tiers,
        base_url=base_url,
        style=style,
        model=model,
        api_key=api_key,
        headers=headers,
        system_prompt=system_prompt,
        max_turns=max_turns,
        hooks=hooks,
        retries=retries,
        retry_base_ms=retry_base_ms,
        retryable_statuses=retryable_statuses,
        timeout_ms=timeout_ms,
        store=store,
        on_metric=on_metric,
        wait_for=wait_for,
        request_params=request_params,
        body_transform=body_transform,
        http_transport=http_transport,
        on_error=on_error,
        on_unsupported_part=on_unsupported_part,
        max_part_bytes=max_part_bytes,
    )


# --------------------------------------------------------------------------- #
# list_models (§4C): the models a provider offers, for model switching.
# --------------------------------------------------------------------------- #
@dataclass
class ModelInfo:
    id: str
    # The provider's display name, when it gives one.
    name: str = ""
    # Context window in tokens when the provider reports it (OpenRouter does;
    # OpenAI and Anthropic do not) — 0 = unknown.
    context_length: int = 0


def _get_json(url: str, headers: dict[str, str], timeout: float) -> Any:
    req = urllib.request.Request(url, headers=headers, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:  # noqa: S310 - caller's base_url
            raw = resp.read(32 << 20)
    except urllib.error.HTTPError as e:
        body = e.read().decode("utf-8", "replace")[:300]
        raise RuntimeError(f"list models: HTTP {e.code}: {body}") from None
    return json.loads(raw)


async def list_models(
    *,
    base_url: str,
    style: ClientStyle = "openai",
    api_key: Optional[str] = None,
    api_key_env: Optional[str] = None,
    timeout_ms: int = 30_000,
) -> list[ModelInfo]:
    """List the models at ``base_url`` (§4C), sorted by id, with the same key rules as
    the client (``api_key``, ``api_key_env``, or the host's own env var). openai
    style: ``GET {base}/models`` (OpenRouter's ``context_length`` read when present);
    anthropic: ``GET {base}/v1/models`` following ``has_more``/``last_id``. One GET per
    page, no retries."""
    key = _resolve_key(api_key, base_url, api_key_env)
    base = base_url.rstrip("/")
    timeout = timeout_ms / 1000
    out: list[ModelInfo] = []
    if style == "anthropic":
        endpoint = f"{base}/models" if base.endswith("/v1") else f"{base}/v1/models"
        headers = {"x-api-key": key, "anthropic-version": "2023-06-01"}
        after = ""
        for _ in range(100):
            u = endpoint + "?limit=1000" + (f"&after_id={urllib.parse.quote(after)}" if after else "")
            body = await asyncio.to_thread(_get_json, u, headers, timeout)
            for m in body.get("data") or []:
                out.append(ModelInfo(id=str(m.get("id", "")), name=str(m.get("display_name") or "")))
            if not body.get("has_more") or not body.get("last_id"):
                break
            after = str(body["last_id"])
    else:
        body = await asyncio.to_thread(_get_json, base + "/models", {"Authorization": f"Bearer {key}"}, timeout)
        for m in body.get("data") or []:
            out.append(
                ModelInfo(
                    id=str(m.get("id", "")),
                    name=str(m.get("name") or ""),
                    context_length=int(m.get("context_length") or 0),
                )
            )
    out.sort(key=lambda m: m.id)
    return out


# --------------------------------------------------------------------------- #
# In-process models (SPEC §8 Gap 2, semantic form).
# --------------------------------------------------------------------------- #

# The sentinel base URL. Never dialled — the transport answers every request before
# the network is reached — but the client builds a URL string internally, so it must
# be syntactically valid. `.invalid` is reserved by RFC 2606 precisely so a name can
# never resolve.
_IN_PROCESS_BASE_URL = "http://in-process.invalid/v1"


class InProcessTransport:
    """Turns a semantic ``generate`` into the shipped ``HttpTransport`` seam.

    The host returns one assistant message; this builds the provider envelope
    (``choices``, ``finish_reason``, ``usage``) so a model author never has to.

    Public (ADR 0030 / issue #95): ``create_in_process_client`` builds one of these
    internally, and :class:`toolnexus.agents.AgentRuntime`'s own ``in_process``
    option calls this SAME class — the top-level client and the sub-agent runtime
    share one adapter, never two copies of the request/response assembly.
    """

    def __init__(
        self,
        generate: Optional[Callable[[dict[str, Any]], Any]] = None,
        generate_stream: Optional[Callable[[dict[str, Any], Callable[[dict[str, Any]], None]], Any]] = None,
    ) -> None:
        self._generate = generate
        self._generate_stream = generate_stream

    @staticmethod
    def _request(payload: dict[str, Any]) -> dict[str, Any]:
        return {
            "messages": payload.get("messages") or [],
            "tools": payload.get("tools"),
            "model": payload.get("model"),
            "body": payload,
        }

    @staticmethod
    def _checked(answer: Any) -> dict[str, Any]:
        if inspect.isawaitable(answer):  # pragma: no cover - a coroutine cannot be awaited here
            raise TypeError(
                "toolnexus: create_in_process_client's `generate` must be synchronous — it runs on "
                "the client's worker thread. Do async work before the call, or block inside it."
            )
        return answer or {}

    def post(self, url: str, headers: dict[str, str], payload: dict[str, Any], timeout: float) -> dict[str, Any]:
        request = self._request(payload)
        if self._generate is not None:
            answer = self._checked(self._generate(request))
        else:
            # Only a streaming generate: a non-stream request runs it with a no-op emit.
            answer = self._checked(self._generate_stream(request, lambda _ev: None))  # type: ignore[misc]
        _add_agent_files(answer, _AGENT_FILES.get())
        message = _in_process_message(answer)
        return {
            "choices": [{
                "index": 0,
                "message": message,
                "finish_reason": "tool_calls" if "tool_calls" in message else "stop",
            }],
            "usage": _in_process_usage(answer),
        }

    def open(self, url: str, headers: dict[str, str], payload: dict[str, Any], timeout: float):  # noqa: A003
        if self._generate_stream is None:
            # A generate() returns a whole answer, so a stream would be one chunk pretending
            # to be many. Content and delta-count assertions cannot tell that from a real
            # stream, so refuse instead of degrading silently.
            raise NotImplementedError(
                "toolnexus: create_in_process_client does not support streaming — `generate` returns a "
                "complete answer. Use the non-streaming run, supply `generate_stream`, or supply an "
                "http_transport that streams."
            )
        return _InProcessStream(self._generate_stream, self._request(payload))


def _in_process_message(answer: dict[str, Any]) -> dict[str, Any]:
    tool_calls = answer.get("tool_calls") or answer.get("toolCalls")
    message: dict[str, Any] = {"role": "assistant"}
    if tool_calls:
        message["tool_calls"] = [
            {
                "id": c.get("id") or f"call_{i}",
                "type": "function",
                "function": {
                    "name": c.get("name"),
                    # A string is already encoded; anything else is encoded here so
                    # a model author never has to think about the wire.
                    "arguments": c["arguments"] if isinstance(c.get("arguments"), str)
                    else json.dumps(c.get("arguments") or {}),
                },
            }
            for i, c in enumerate(tool_calls)
        ]
    else:
        message["content"] = answer.get("content") or ""
    return message


def _in_process_usage(answer: dict[str, Any]) -> dict[str, Any]:
    usage = answer.get("usage") or {}
    prompt = usage.get("prompt_tokens", usage.get("promptTokens", 0)) or 0
    completion = usage.get("completion_tokens", usage.get("completionTokens", 0)) or 0
    return {
        "prompt_tokens": prompt,
        "completion_tokens": completion,
        "total_tokens": usage.get("total_tokens", usage.get("totalTokens")) or prompt + completion,
    }


class _InProcessStream:
    """The live "response" of a streaming in-process generate (SPEC §8 'In-process
    models'). ``generate_stream`` runs on its own thread; each non-empty text event
    becomes one OpenAI ``delta.content`` SSE chunk the moment it is emitted. Non-text
    events (thought / tool_call / tool_result reported by the model) never touch the
    wire — the loop must never execute them — and go to the side sink bound by
    ``Client._sse_lines`` straight to the stream consumer, in emit order. After the
    generate returns: tool calls -> one ``tool_calls`` delta, else (when no text was
    emitted) the content as one delta; then finish_reason, usage and ``[DONE]``."""

    def __init__(self, generate_stream: Callable[..., Any], request: dict[str, Any]) -> None:
        self._q: "queue_mod.Queue[Any]" = queue_mod.Queue()
        self._sink: Optional[Callable[[dict[str, Any]], None]] = None
        self._closed = threading.Event()
        self._gs = generate_stream
        self._request = request
        self._agent_files = _AGENT_FILES.get()  # the run's sink; the stream thread has no context
        threading.Thread(target=self._run, name="in-process-stream", daemon=True).start()

    @staticmethod
    def _sse(chunk: dict[str, Any]) -> bytes:
        return ("data: " + json.dumps(chunk) + "\n\n").encode("utf-8")

    def _chunk(self, delta: dict[str, Any], finish: Optional[str] = None) -> bytes:
        return self._sse({"choices": [{"index": 0, "delta": delta, "finish_reason": finish}]})

    def _run(self) -> None:
        texted = False

        def emit(ev: dict[str, Any]) -> None:
            nonlocal texted
            if self._closed.is_set() or not isinstance(ev, dict):
                return
            if ev.get("type") == "text":
                delta = ev.get("delta")
                if delta:
                    texted = True
                    self._q.put(self._chunk({"content": str(delta)}))
                return
            if ev.get("type"):
                self._q.put(dict(ev))

        try:
            answer = InProcessTransport._checked(self._gs(self._request, emit))
            _add_agent_files(answer, self._agent_files)
            message = _in_process_message(answer)
            finish = "stop"
            if message.get("tool_calls"):
                finish = "tool_calls"
                self._q.put(self._chunk(
                    {"role": "assistant", "tool_calls": [{"index": i, **tc} for i, tc in enumerate(message["tool_calls"])]}
                ))
            elif not texted and message.get("content"):
                self._q.put(self._chunk({"role": "assistant", "content": message["content"]}))
            self._q.put(self._chunk({}, finish))
            self._q.put(self._sse({"choices": [], "usage": _in_process_usage(answer)}))
            self._q.put(b"data: [DONE]\n\n")
            self._q.put(None)
        except BaseException as e:  # noqa: BLE001 — surfaced to the reader
            self._q.put(e)

    def bind_events(self, sink: Callable[[dict[str, Any]], None]) -> None:
        """Route non-text events to ``sink`` (called on the reading thread, in order)."""
        self._sink = sink

    def read1(self, n: int = -1) -> bytes:
        while True:
            if self._closed.is_set():
                return b""
            item = self._q.get()
            if item is None:
                return b""
            if isinstance(item, BaseException):
                raise item
            if isinstance(item, dict):
                if self._sink is not None:
                    self._sink(item)
                continue
            return item

    read = read1

    def close(self) -> None:
        self._closed.set()
        self._q.put(None)


def create_in_process_client(
    *,
    model: str,
    generate: Optional[Callable[[dict[str, Any]], Any]] = None,
    generate_stream: Optional[Callable[[dict[str, Any], Callable[[dict[str, Any]], None]], Any]] = None,
    **options: Any,
) -> Client:
    """A client backed by a model running IN THIS PROCESS — no server, no socket, and
    no HTTP types to construct.

    This is a second constructor, not a second seam: it builds on the same injectable
    transport that ``http_transport`` uses, so the tool-calling loop, MCP servers,
    skills, sub-agents, hooks, metrics and the completion gate behave identically.

    ``generate(request) -> {"content": ...}`` finishes the run;
    ``-> {"tool_calls": [{"name": ..., "arguments": {...}}]}`` asks for tools.
    ``usage`` is optional. No ``base_url``, ``api_key`` or ``style`` — there is no wire.

    ``generate_stream(request, emit) -> answer`` is the streaming form: ``emit`` takes
    ``{"type": "text", "delta": ...}`` events, each delivered to :meth:`Client.stream`
    as it is emitted, and any other event (``thought``, ``tool_call``,
    ``tool_result``) passed straight through to the consumer, never executed. With
    both set, ``generate`` serves non-stream calls; with only ``generate_stream``, a
    non-stream call runs it with a no-op ``emit``. With only ``generate``,
    :meth:`Client.stream` refuses.
    """
    if generate is not None and not callable(generate):
        raise TypeError("toolnexus: create_in_process_client requires a callable `generate`")
    if generate_stream is not None and not callable(generate_stream):
        raise TypeError("toolnexus: create_in_process_client's `generate_stream` must be callable")
    if generate is None and generate_stream is None:
        raise TypeError("toolnexus: create_in_process_client requires a callable `generate` or `generate_stream`")
    for reserved in ("base_url", "api_key", "style", "http_transport"):
        if reserved in options:
            raise TypeError(
                f"toolnexus: create_in_process_client does not take `{reserved}` — an in-process "
                "model has no wire to configure. Use create_client for a network-backed model."
            )
    # Retries default to ZERO here, unlike a network client. There is no wire, so there is no transient failure to ride out: whatever `generate` throws will throw again. Retrying only buys backoff before the host sees their own bug — measured at 3.7s for the streaming refusal. A host whose model really is flaky can still set retries explicitly.
    options.setdefault("retries", 0)
    return create_client(
        base_url=_IN_PROCESS_BASE_URL,
        style="openai",
        # An in-process model has no endpoint to authenticate to, so the host must never need a key — but the client resolves one from the environment and fails when it finds none. A sentinel keeps that resolution from ever running. Caught by CI, which has no OPENROUTER_API_KEY; every local run passed because a developer shell has one.
        api_key="in-process",
        model=model,
        http_transport=InProcessTransport(generate, generate_stream),
        **options,
    )
