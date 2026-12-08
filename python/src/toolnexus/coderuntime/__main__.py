"""`python -m toolnexus.coderuntime procs list|reap` - the code-runtime process ledger."""
from __future__ import annotations

import argparse
import json
import sys
from datetime import datetime, timezone

from . import ledger

USAGE = """toolnexus procs - the code-runtime process ledger (node/bun children started by codemode hosts)

Usage:
  python -m toolnexus.coderuntime procs list [--json] [--state-dir DIR]
  python -m toolnexus.coderuntime procs reap [--older-than 3600] [--dry-run] [--json] [--state-dir DIR]

reap kills children whose host is dead (and, with --older-than SECONDS, children whose host
has not refreshed its entry for that long). It never touches a live host's fresh children,
and it kills a process only when its start time matches the ledger, so a reused pid is
left alone.
"""


def _state(alive: bool, current: bool, what: str) -> str:
    if current:
        return "this host"
    if alive:
        return "alive"
    return "dead" if what == "host" else "gone"


def _age(started: str) -> str:
    t = ledger.parse_ts(started)
    if t is None:
        return "?"
    return "%ds" % round((datetime.now(timezone.utc) - t).total_seconds())


def main(argv: "list[str] | None" = None, out=None, err=None) -> int:
    out, err = out or sys.stdout, err or sys.stderr
    argv = list(sys.argv[1:] if argv is None else argv)
    if len(argv) < 2 or argv[0] != "procs":
        err.write(USAGE)
        return 2
    verb = argv[1]
    ap = argparse.ArgumentParser(prog="procs " + verb, add_help=False)
    ap.add_argument("--json", action="store_true", dest="as_json")
    ap.add_argument("--state-dir", default="")
    ap.add_argument("--older-than", type=float, default=0.0)
    ap.add_argument("--dry-run", action="store_true")
    try:
        a = ap.parse_args(argv[2:])
    except SystemExit:
        return 2
    if verb == "list":
        procs = ledger.list_procs(a.state_dir)
        if a.as_json:
            out.write(json.dumps([p.to_dict() for p in procs], indent=2) + "\n")
            return 0
        if not procs:
            out.write("no tracked processes\n")
            return 0
        out.write("%-8s %-7s %-9s %-8s %-9s %s\n" % ("PID", "RUNTIME", "HOST", "CHILD", "AGE", "SESSION"))
        for p in procs:
            out.write("%-8d %-7s %-9s %-8s %-9s %s\n" % (
                p.pid, p.runtime, _state(p.hostAlive, p.current, "host"), _state(p.childAlive, False, "child"),
                _age(p.startedAt), p.sessionId))
        return 0
    if verb == "reap":
        res = ledger.reap_stale(a.state_dir, a.older_than, a.dry_run)
        if a.as_json:
            out.write(json.dumps([r.to_dict() | {"action": r.action, "reason": r.reason} for r in res], indent=2) + "\n")
            return 0
        if not res:
            out.write("nothing to reap\n")
            return 0
        for r in res:
            out.write("%-12s pid %-7d %-5s %s (%s)\n" % (r.action, r.pid, r.runtime, r.sessionId, r.reason))
        return 0
    err.write("unknown procs verb %r\n\n%s" % (verb, USAGE))
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
