"""Runtime configuration, engine resolution and the minimum-version check."""
from __future__ import annotations

import re
import shutil
import subprocess
from dataclasses import dataclass
from typing import Callable, Optional

from .types import RuntimeUnavailableError

# The oldest engines the driver is supported on. Keep them in this one place. node: the
# driver header requires >=18. bun: 1.3.14 and 1.4.x pass the 42 conformance cases
# (1.3.14 is the oldest run), so that is the floor until a lower one is tested.
MIN_VERSIONS = {"node": "18.0.0", "bun": "1.3.14"}


def _which(name: str) -> str:
    p = shutil.which(name)
    if p is None:
        raise FileNotFoundError("executable file not found in $PATH: %s" % name)
    return p


def _exec(path: str, *args: str) -> bytes:
    return subprocess.run([path, *args], capture_output=True, timeout=10, check=True).stdout


@dataclass
class Config:
    """Tune runtime creation and sessions. The zero value is usable. Durations are seconds.

    state_dir: driver copy and process ledger ('' = the default state dir).
    default_timeout: a run's limit when RunOptions.timeout is 0.
    watchdog_grace: how long past a run's limit the host waits before probing the child
        and killing it if silent.
    reply_timeout: bounds control requests; no reply means the child is wedged.
    heartbeat: how often the ledger entry's lastSeenAt is refreshed.
    command: overrides the engine binary (name or path) for "node" or "bun".
    look_path / exec: injectable for tests.
    driver_path: run this driver file instead of the embedded one (tests).
    """

    state_dir: str = ""
    default_timeout: float = 120.0
    watchdog_grace: float = 3.0
    reply_timeout: float = 10.0
    heartbeat: float = 30.0
    command: str = ""
    look_path: Callable[[str], str] = _which
    exec: Callable[..., bytes] = _exec
    driver_path: str = ""


_SEMVER = re.compile(r"(\d+)\.(\d+)(?:\.(\d+))?")


def parse_version(s: str) -> Optional[tuple[int, int, int]]:
    """major.minor.patch from "v26.7.0", "1.4.3" or "bun 1.4.3 (x)"."""
    m = _SEMVER.search(s)
    if m is None:
        return None
    return (int(m.group(1)), int(m.group(2)), int(m.group(3) or 0))


@dataclass
class Engine:
    name: str
    path: str
    version: str


def resolve_engine(name: str, cfg: Config) -> Engine:
    """Find name on PATH (or cfg.command) and check its version (synchronous)."""
    binary = cfg.command or name
    try:
        path = cfg.look_path(binary)
    except Exception as e:  # noqa: BLE001
        raise RuntimeUnavailableError(name, "missing", err=e) from e
    try:
        out = cfg.exec(path, "--version")
    except Exception as e:  # noqa: BLE001
        raise RuntimeUnavailableError(name, "broken", err="%s --version: %s" % (binary, e)) from e
    text = (out.decode(errors="replace") if isinstance(out, (bytes, bytearray)) else str(out)).strip()
    v = parse_version(text)
    if v is None:
        raise RuntimeUnavailableError(name, "broken", err="%s --version printed %r" % (binary, text))
    minimum = MIN_VERSIONS.get(name, "")
    mv = parse_version(minimum)
    if mv is not None and v < mv:
        raise RuntimeUnavailableError(name, "too-old", version="%d.%d.%d" % v, min_version=minimum)
    return Engine(name=name, path=path, version="%d.%d.%d" % v)
