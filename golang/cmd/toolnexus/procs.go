package main

import (
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"strings"
	"time"

	"github.com/muthuishere/toolnexus/golang/coderuntime"
)

const procsUsage = `toolnexus procs - the code-runtime process ledger (node/bun children started by codemode hosts)

Usage:
  toolnexus procs list [--json] [--state-dir DIR]
  toolnexus procs reap [--older-than 1h] [--dry-run] [--json] [--state-dir DIR]

reap kills children whose host is dead (and, with --older-than, children whose host
has not refreshed its entry for that long). It never touches a live host's fresh
children, and it kills a process only when its start time matches the ledger, so a
reused pid is left alone.
`

func procsCmd(args []string, stdout, stderr io.Writer) int {
	if len(args) == 0 || strings.HasPrefix(args[0], "-") {
		fmt.Fprint(stderr, procsUsage)
		return 2
	}
	verb := args[0]
	fs := flag.NewFlagSet("procs "+verb, flag.ContinueOnError)
	fs.SetOutput(stderr)
	fs.Usage = func() { fmt.Fprint(stderr, procsUsage) }
	asJSON := fs.Bool("json", false, "")
	stateDir := fs.String("state-dir", "", "")
	older := fs.Duration("older-than", 0, "")
	dry := fs.Bool("dry-run", false, "")
	if err := fs.Parse(args[1:]); err != nil {
		return 2
	}
	switch verb {
	case "list":
		procs, err := coderuntime.ListProcs(*stateDir)
		if err != nil {
			fmt.Fprintln(stderr, "error:", err)
			return 1
		}
		if *asJSON {
			return printJSON(stdout, stderr, procs)
		}
		if len(procs) == 0 {
			fmt.Fprintln(stdout, "no tracked processes")
			return 0
		}
		fmt.Fprintf(stdout, "%-8s %-6s %-9s %-8s %-9s %s\n", "PID", "RUNTIME", "HOST", "CHILD", "AGE", "SESSION")
		for _, p := range procs {
			fmt.Fprintf(stdout, "%-8d %-6s %-9s %-8s %-9s %s\n", p.Pid, p.Runtime, state(p.HostAlive, p.Current, "host"), state(p.ChildAlive, false, "child"), age(p.StartedAt), p.SessionID)
		}
		return 0
	case "reap":
		res, err := coderuntime.ReapStale(*stateDir, *older, *dry)
		if err != nil {
			fmt.Fprintln(stderr, "error:", err)
			return 1
		}
		if *asJSON {
			return printJSON(stdout, stderr, res)
		}
		if len(res) == 0 {
			fmt.Fprintln(stdout, "nothing to reap")
			return 0
		}
		for _, r := range res {
			fmt.Fprintf(stdout, "%-12s pid %-7d %-5s %s (%s)\n", r.Action, r.Pid, r.Runtime, r.SessionID, r.Reason)
		}
		return 0
	}
	fmt.Fprintf(stderr, "unknown procs verb %q\n\n%s", verb, procsUsage)
	return 2
}

func state(alive, current bool, what string) string {
	switch {
	case current:
		return "this host"
	case alive:
		return "alive"
	case what == "host":
		return "dead"
	}
	return "gone"
}

func age(startedAt string) string {
	t, err := time.Parse(time.RFC3339, startedAt)
	if err != nil {
		return "?"
	}
	return time.Since(t).Round(time.Second).String()
}

func printJSON(stdout, stderr io.Writer, v any) int {
	b, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		fmt.Fprintln(stderr, "error:", err)
		return 1
	}
	fmt.Fprintln(stdout, string(b))
	return 0
}
