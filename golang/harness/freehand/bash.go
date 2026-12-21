package freehand

import (
	"bytes"
	"context"
	"fmt"
	"os"
	"os/exec"
	"path"
	"path/filepath"
	"strings"
	"syscall"
	"time"
	"unicode/utf8"

	tn "github.com/muthuishere/toolnexus/golang"
)

// BashDescription is the freehand bash tool's description.
const BashDescription = "Run a shell command; returns its combined stdout and stderr, then a line [exit N, S.Ss] (or [killed after Ts timeout]). Set timeout_s for a slow command; for a long job run nohup CMD > LOG 2>&1 & and read LOG later."

// bashTool is the freehand shell tool. With a bridge and a non-empty set, every
// command gets the tn-tool directory on PATH (prepended in the command itself too,
// since a login shell's profile may reset PATH) and TOOLNEXUS_BRIDGE/_CALL_ID/_RUN
// in its env. Its result is the combined output cut by the output cap, then a tail
// line; the full output is kept in <stateDir>/outputs/t<TTT>_c<K>.txt.
func (a *Adapter) bashTool(br *bridge, set *toolSet) tn.Tool {
	shell := a.shell
	return tn.Tool{Name: "bash", Source: tn.SourceCustom, Description: BashDescription,
		InputSchema: tn.JSONSchema{"type": "object", "required": []string{"command"}, "properties": map[string]any{
			"command":   map[string]any{"type": "string", "description": "the command line, run by bash -lc"},
			"timeout_s": map[string]any{"type": "integer", "description": "seconds before the command is killed (default 120)"}}},
		Execute: func(args map[string]any, tc *tn.ToolContext) (tn.ToolResult, error) {
			secs := a.o.DefaultTimeoutS
			if secs <= 0 {
				secs = DefaultTimeoutS
			}
			if v, ok := numberArg(args, "timeout_s"); ok && v > 0 {
				secs = int(v)
			} else if v, ok := numberArg(args, "timeout_seconds"); ok && v > 0 {
				secs = int(v)
			}
			parent := context.Background()
			if tc != nil && tc.Ctx != nil {
				parent = tc.Ctx
			}
			st := a.runFor(parent)
			ctx, cancel := context.WithTimeout(parent, time.Duration(secs)*time.Second)
			defer cancel()
			command, _ := args["command"].(string)
			if command == "" {
				command = fmt.Sprint(args["command"])
			}
			env := filterEnv(os.Environ(), a.o.ExcludeEnv)
			if br != nil && set != nil {
				callID := "bash"
				if tc != nil && tc.CallID != "" {
					callID = tc.CallID
				}
				var save func([]tn.ContentPart) []string
				if st != nil {
					save = st.saveToolParts
				}
				token, leave := br.enter(ctx, set, callID, save)
				defer leave()
				env = append(env, "TOOLNEXUS_BRIDGE="+br.dir, "TOOLNEXUS_CALL_ID="+callID, "TOOLNEXUS_RUN="+token,
					"PATH="+br.dir+string(os.PathListSeparator)+os.Getenv("PATH"))
				if posixShell(shell[0]) {
					command = `PATH="$TOOLNEXUS_BRIDGE:$PATH"; export PATH; ` + command
				}
			}
			cmd := exec.CommandContext(ctx, shell[0], append(append([]string{}, shell[1:]...), command)...)
			cmd.Dir = a.o.Dir
			cmd.Env = env
			confine(cmd)
			var buf bytes.Buffer
			cmd.Stdout, cmd.Stderr = &buf, &buf
			t0 := time.Now()
			err := cmd.Run()
			elapsed := time.Since(t0)
			out := buf.String()
			outFile := ""
			if st != nil {
				outFile = st.saveOutput(out)
			}
			if err != nil && parent.Err() != nil {
				return tn.ToolResult{Output: out + "\n[cancelled]", IsError: true}, nil
			}
			timedOut := err != nil && ctx.Err() == context.DeadlineExceeded
			return tn.ToolResult{Output: bashResult(out, a.maxChars(), outFile, timedOut, secs, exitCode(cmd, err), elapsed)}, nil
		}}
}

// bashResult is the bash tool's result text: the output cut by the cap, exactly
// one newline after a non-empty body (so everything before the last "\n" is the
// output byte for byte), then the tail line.
func bashResult(out string, limit int, outFile string, timedOut bool, secs, code int, elapsed time.Duration) string {
	tail := fmt.Sprintf("[exit %d, %.1fs]", code, elapsed.Seconds())
	if timedOut {
		tail = fmt.Sprintf("[killed after %ds timeout]", secs)
	}
	body := capOutput(out, limit, outFile)
	if body != "" {
		body += "\n"
	}
	return body + tail
}

func (a *Adapter) maxChars() int {
	switch n := a.o.ToolOutputMaxChars; {
	case n < 0:
		return 0
	case n == 0:
		return DefaultToolOutputMaxChars
	default:
		return n
	}
}

// capOutput keeps the first limit/2 and the last limit-limit/2 characters (code
// points) of an output longer than limit, with a marker naming the file that
// holds all of it. limit 0 = no cap.
func capOutput(out string, limit int, file string) string {
	if limit <= 0 {
		return out
	}
	n := utf8.RuneCountInString(out)
	if n <= limit {
		return out
	}
	r := []rune(out)
	head, tail := limit/2, limit-limit/2
	if file == "" {
		file = "(not saved)"
	}
	return string(r[:head]) + fmt.Sprintf("\n…[%d chars truncated; full output: %s]…\n", n-limit, file) + string(r[n-tail:])
}

// exitCode is the command's exit code; a shell ended by signal N is 128+N, as a shell
// reports a killed child, and -1 is an unknown end.
func exitCode(cmd *exec.Cmd, err error) int {
	if cmd.ProcessState != nil {
		if ws, ok := cmd.ProcessState.Sys().(syscall.WaitStatus); ok && ws.Signaled() {
			return 128 + int(ws.Signal())
		}
		if c := cmd.ProcessState.ExitCode(); c >= 0 {
			return c
		}
	}
	if err != nil {
		return -1
	}
	return 0
}

func numberArg(args map[string]any, key string) (float64, bool) {
	switch v := args[key].(type) {
	case float64:
		return v, true
	case int:
		return float64(v), true
	case int64:
		return float64(v), true
	case string:
		var f float64
		if _, err := fmt.Sscan(v, &f); err == nil {
			return f, true
		}
	}
	return 0, false
}

// filterEnv drops the variables whose name matches a pattern.
func filterEnv(env, patterns []string) []string {
	if len(patterns) == 0 {
		return env
	}
	out := env[:0:0]
	for _, kv := range env {
		name, _, _ := strings.Cut(kv, "=")
		drop := false
		for _, p := range patterns {
			if ok, _ := path.Match(p, name); ok {
				drop = true
				break
			}
		}
		if !drop {
			out = append(out, kv)
		}
	}
	return out
}

// legacyBashTool is the 0.32 shell tool (KeepTools and the Tools building block),
// unchanged.
func legacyBashTool(dir string, shell []string) tn.Tool {
	return tn.Tool{Name: "bash", Source: tn.SourceCustom, Description: "Run a shell command; returns combined stdout/stderr.",
		InputSchema: tn.JSONSchema{"type": "object", "required": []string{"command"}, "properties": map[string]any{
			"command": map[string]any{"type": "string"}, "timeout_seconds": map[string]any{"type": "number"}}},
		Execute: func(a map[string]any, tc *tn.ToolContext) (tn.ToolResult, error) {
			secs := 120.0
			if v, ok := a["timeout_seconds"].(float64); ok && v > 0 {
				secs = v
			}
			parent := context.Background()
			if tc != nil && tc.Ctx != nil {
				parent = tc.Ctx
			}
			ctx, cancel := context.WithTimeout(parent, time.Duration(secs*float64(time.Second)))
			defer cancel()
			cmd := exec.CommandContext(ctx, shell[0], append(append([]string{}, shell[1:]...), fmt.Sprint(a["command"]))...)
			cmd.Dir = dir
			confine(cmd)
			var buf bytes.Buffer
			cmd.Stdout, cmd.Stderr = &buf, &buf
			err := cmd.Run()
			out := buf.String()
			if err != nil {
				if parent.Err() != nil {
					return tn.ToolResult{Output: out + "\n[cancelled]", IsError: true}, nil
				}
				return tn.ToolResult{Output: out + "\n[exit: " + err.Error() + "]"}, nil
			}
			return tn.ToolResult{Output: out}, nil
		}}
}

// workDir is bash's working directory, absolute.
func (a *Adapter) workDir() string {
	d := a.o.Dir
	if d == "" {
		d, _ = os.Getwd()
	}
	if abs, err := filepath.Abs(d); err == nil {
		return abs
	}
	return d
}
