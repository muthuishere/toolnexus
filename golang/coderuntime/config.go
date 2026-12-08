package coderuntime

import (
	"context"
	"fmt"
	"os/exec"
	"regexp"
	"strconv"
	"strings"
	"time"
)

// MinVersions are the oldest engines the driver is supported on. Keep them in this
// one place. node: the driver header requires >=18. bun: 1.3.14 and 1.4.3 pass the 42 conformance cases (1.3.14 is the oldest run)
// against the conformance cases, so that is the floor until a lower one is tested.
var MinVersions = map[string]string{"node": "18.0.0", "bun": "1.3.14"}

// Config tunes runtime creation and sessions. The zero value is usable.
type Config struct {
	// StateDir holds the driver copy and the process ledger ("" = StateDir()).
	StateDir string
	// DefaultTimeout is a run's limit when RunOptions.Timeout is 0 (default 120s).
	DefaultTimeout time.Duration
	// WatchdogGrace is how long past a run's limit the host waits before probing the
	// child and killing it if silent (default 3s).
	WatchdogGrace time.Duration
	// ReplyTimeout bounds control requests (check, cancel, vars, ...); no reply means
	// the child is wedged and the session is lost (default 10s).
	ReplyTimeout time.Duration
	// Heartbeat is how often the ledger entry's lastSeenAt is refreshed (default 30s).
	Heartbeat time.Duration
	// Command overrides the engine binary (a name or path) for a "node" or "bun"
	// runtime; version checks still apply.
	Command string
	// LookPath and Exec are injectable for tests (defaults: exec.LookPath and running
	// the binary with its args and returning combined output).
	LookPath func(string) (string, error)
	Exec     func(ctx context.Context, name string, args ...string) ([]byte, error)
	// DriverPath runs this driver file instead of the embedded one (tests).
	DriverPath string
}

func (c Config) defaults() Config {
	if c.DefaultTimeout == 0 {
		c.DefaultTimeout = 120 * time.Second
	}
	if c.WatchdogGrace == 0 {
		c.WatchdogGrace = 3 * time.Second
	}
	if c.ReplyTimeout == 0 {
		c.ReplyTimeout = 10 * time.Second
	}
	if c.Heartbeat == 0 {
		c.Heartbeat = 30 * time.Second
	}
	if c.LookPath == nil {
		c.LookPath = exec.LookPath
	}
	if c.Exec == nil {
		c.Exec = func(ctx context.Context, name string, args ...string) ([]byte, error) {
			return exec.CommandContext(ctx, name, args...).CombinedOutput()
		}
	}
	return c
}

var semverRE = regexp.MustCompile(`(\d+)\.(\d+)(?:\.(\d+))?`)

// parseVersion extracts major.minor.patch from "v26.7.0", "1.4.3" or "bun 1.4.3 (x)".
func parseVersion(s string) ([3]int, bool) {
	m := semverRE.FindStringSubmatch(s)
	if m == nil {
		return [3]int{}, false
	}
	var v [3]int
	for i := 0; i < 3; i++ {
		if m[i+1] != "" {
			v[i], _ = strconv.Atoi(m[i+1])
		}
	}
	return v, true
}

func versionLess(a, b [3]int) bool {
	for i := 0; i < 3; i++ {
		if a[i] != b[i] {
			return a[i] < b[i]
		}
	}
	return false
}

type engine struct {
	Name    string
	Path    string
	Version string
}

// resolveEngine finds name on PATH (or cfg.Command) and checks its version.
func resolveEngine(name string, cfg Config) (*engine, error) {
	cfg = cfg.defaults()
	bin := name
	if cfg.Command != "" {
		bin = cfg.Command
	}
	path, err := cfg.LookPath(bin)
	if err != nil {
		return nil, &RuntimeUnavailableError{Runtime: name, Reason: "missing", Err: err}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	out, err := cfg.Exec(ctx, path, "--version")
	if err != nil {
		return nil, &RuntimeUnavailableError{Runtime: name, Reason: "broken", Err: fmt.Errorf("%s --version: %w", bin, err)}
	}
	text := strings.TrimSpace(string(out))
	v, ok := parseVersion(text)
	if !ok {
		return nil, &RuntimeUnavailableError{Runtime: name, Reason: "broken", Err: fmt.Errorf("%s --version printed %q", bin, text)}
	}
	min := MinVersions[name]
	if mv, ok := parseVersion(min); ok && versionLess(v, mv) {
		return nil, &RuntimeUnavailableError{Runtime: name, Reason: "too-old", Version: fmt.Sprintf("%d.%d.%d", v[0], v[1], v[2]), Min: min}
	}
	return &engine{Name: name, Path: path, Version: fmt.Sprintf("%d.%d.%d", v[0], v[1], v[2])}, nil
}

func init() {
	for _, n := range []string{"node", "bun"} {
		n := n
		Register(n, func(cfg Config) (CodeRuntime, error) {
			e, err := resolveEngine(n, cfg)
			if err != nil {
				return nil, err
			}
			return newEngineRuntime(e, cfg), nil
		})
	}
	Register("auto", func(cfg Config) (CodeRuntime, error) {
		var errs []string
		for _, n := range []string{"node", "bun"} {
			e, err := resolveEngine(n, cfg)
			if err == nil {
				return newEngineRuntime(e, cfg), nil
			}
			errs = append(errs, err.Error())
		}
		return nil, &RuntimeUnavailableError{Runtime: "auto", Reason: "missing", Err: fmt.Errorf("no usable engine: %s", strings.Join(errs, "; "))}
	})
}
