// Package freehand is an OPT-IN client style modelled on Microsoft's FreeHand:
// a tiny prompt, one shell tool, and a tool that lets the model prune its own
// history. It is built only on the public toolnexus API; core is untouched.
package freehand

import (
	"context"
	"fmt"
	"os"
	"os/exec"
	"sync"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
)

// Prompt describes only how the runtime works.
const Prompt = `You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with prune=true to replace it with a stub. Work until the task is done, then answer briefly.`

type Options struct {
	Client tn.ClientOptions
	// Shell is the interpreter, default {"bash","-lc"}.
	Shell []string
	// Dir is the working directory for commands.
	Dir string
	// AcknowledgeTrusted silences the one-time trusted-mode warning.
	AcknowledgeTrusted bool
}

type Client struct {
	c  *tn.Client
	tk *tn.Toolkit
}

var warned sync.Once

func NewClient(o Options) (*Client, error) {
	if !o.AcknowledgeTrusted {
		warned.Do(func() {
			fmt.Fprintln(os.Stderr, "toolnexus/freehand: trusted mode - automatic compaction and stop-recovery are off; the model manages its own context. Set AcknowledgeTrusted to silence.")
		})
	}
	shell := o.Shell
	if len(shell) == 0 {
		shell = []string{"bash", "-lc"}
	}
	var mu sync.Mutex
	pruned := false
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
	if err != nil {
		return nil, err
	}
	tk.Register(
		tn.Tool{Name: "bash", Description: "Run a shell command; returns combined stdout/stderr.",
			InputSchema: tn.JSONSchema{"type": "object", "required": []string{"command"}, "properties": map[string]any{
				"command": map[string]any{"type": "string"}, "timeout_seconds": map[string]any{"type": "number"}}},
			Execute: func(a map[string]any, tc *tn.ToolContext) (tn.ToolResult, error) {
				secs := 120.0
				if v, ok := a["timeout_seconds"].(float64); ok && v > 0 {
					secs = v
				}
				ctx, cancel := context.WithTimeout(context.Background(), time.Duration(secs*float64(time.Second)))
				defer cancel()
				cmd := exec.CommandContext(ctx, shell[0], append(append([]string{}, shell[1:]...), fmt.Sprint(a["command"]))...)
				cmd.Dir = o.Dir
				out, err := cmd.CombinedOutput()
				if err != nil {
					return tn.ToolResult{Output: string(out) + "\n[exit: " + err.Error() + "]"}, nil
				}
				return tn.ToolResult{Output: string(out)}, nil
			}},
		tn.Tool{Name: "history", Description: "Prune stale tool output from your own context (prune=true).",
			InputSchema: tn.JSONSchema{"type": "object", "properties": map[string]any{"prune": map[string]any{"type": "boolean"}}},
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				mu.Lock()
				pruned = true
				mu.Unlock()
				return tn.ToolResult{Output: "ok: older tool output will be stubbed"}, nil
			}})
	co := o.Client
	co.SystemPrompt = Prompt
	co.Hooks = &tn.Hooks{BeforeLLM: func(_ context.Context, ev tn.BeforeLLMEvent) (*tn.LLMOverride, error) {
		mu.Lock()
		defer mu.Unlock()
		if !pruned {
			return nil, nil
		}
		out := make([]any, len(ev.Messages))
		for i, m := range ev.Messages {
			mm, _ := m.(map[string]any)
			if mm != nil && mm["role"] == "tool" && i < len(ev.Messages)-2 {
				cp := map[string]any{}
				for k, v := range mm {
					cp[k] = v
				}
				cp["content"] = "[pruned by model]"
				out[i] = cp
				continue
			}
			out[i] = m
		}
		return &tn.LLMOverride{Messages: out}, nil
	}}
	return &Client{c: tn.CreateClient(co), tk: tk}, nil
}

func (c *Client) Run(ctx context.Context, prompt string) (tn.RunResult, error) {
	return c.c.Run(ctx, prompt, c.tk)
}
