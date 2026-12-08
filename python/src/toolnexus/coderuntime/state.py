"""The toolnexus state directory and the process-ledger directory (SPEC 8D.2)."""
from __future__ import annotations

import os
import sys
import tempfile
from pathlib import Path


def state_dir() -> str:
    """TOOLNEXUS_STATE_DIR, else XDG_STATE_HOME/toolnexus, else ~/Library/Application
    Support/toolnexus (macOS), %LOCALAPPDATA%\\toolnexus (Windows), ~/.local/state/toolnexus."""
    d = os.environ.get("TOOLNEXUS_STATE_DIR")
    if d:
        return d
    if sys.platform == "win32":
        d = os.environ.get("LOCALAPPDATA")
        if d:
            return str(Path(d) / "toolnexus")
    else:
        d = os.environ.get("XDG_STATE_HOME")
        if d:
            return str(Path(d) / "toolnexus")
    try:
        home = str(Path.home())
    except RuntimeError:
        home = ""
    if not home:
        return str(Path(tempfile.gettempdir()) / "toolnexus")
    if sys.platform == "darwin":
        return str(Path(home) / "Library" / "Application Support" / "toolnexus")
    if sys.platform == "win32":
        return str(Path(home) / "AppData" / "Local" / "toolnexus")
    return str(Path(home) / ".local" / "state" / "toolnexus")


def procs_dir(state: str = "") -> str:
    """Where the ledger keeps one JSON file per engine child."""
    return str(Path(state or state_dir()) / "procs")
