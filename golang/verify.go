package toolnexus

import (
	"context"
	"fmt"
)

// Long autonomous runs (SPEC §8E): verify-and-retry and the cache-hit share.

// VerifyEvent is passed to ClientOptions.Verify when the model finished without
// tool calls. Messages is the working transcript (read-only by contract) and
// already ends with the model's answer.
type VerifyEvent struct {
	Text     string
	Messages []any
	Turn     int
}

// VerifyOutcome is what ClientOptions.Verify returns. When OK is false, Output
// is appended to the transcript as one plain user message.
type VerifyOutcome struct {
	OK     bool
	Output string
}

// VerifyReport is RunResult.Verify: present iff ClientOptions.Verify was
// configured. Retries counts the failed checks that were fed back to the model.
type VerifyReport struct {
	Passed  bool   `json:"passed"`
	Retries int    `json:"retries"`
	Output  string `json:"output"`
}

const defaultMaxVerifyRetries = 3

// verifyState is the per-run verify bookkeeping (nil when Verify is unset).
type verifyState struct {
	retries   int
	passed    bool
	output    string
	exhausted bool
}

func (c *Client) newVerify() *verifyState {
	if c.opts.Verify == nil {
		return nil
	}
	return &verifyState{}
}

// runVerify calls the caller's function; an error or a panic counts as a failed
// check whose output is the error text.
func (c *Client) runVerify(ctx context.Context, ev VerifyEvent) (out VerifyOutcome) {
	defer func() {
		if r := recover(); r != nil {
			out = VerifyOutcome{OK: false, Output: fmt.Sprint(r)}
		}
	}()
	o, err := c.opts.Verify(ctx, ev)
	if err != nil {
		return VerifyOutcome{OK: false, Output: err.Error()}
	}
	return o
}

// verifyTurn runs the check for a no-tool-call answer. It returns the (possibly
// extended) transcript and cont=true when the loop must run another turn. When
// cont is false the run ends: passed, or exhausted (vs.exhausted).
func (c *Client) verifyTurn(ctx context.Context, vs *verifyState, messages []any, turn int, text string) ([]any, bool) {
	o := c.runVerify(ctx, VerifyEvent{Text: text, Messages: messages, Turn: turn})
	vs.output = o.Output
	if o.OK {
		vs.passed = true
		return messages, false
	}
	max := c.opts.MaxVerifyRetries
	if max <= 0 {
		max = defaultMaxVerifyRetries
	}
	if vs.retries >= max || turn+1 >= c.maxTurns() {
		vs.exhausted = true
		return messages, false
	}
	vs.retries++
	return append(messages, map[string]any{"role": "user", "content": o.Output}), true
}

// endRunVerified stamps the verify outcome onto a finished result. No-op when
// Verify is unset.
func (c *Client) endRunVerified(vs *verifyState, res RunResult) RunResult {
	if vs == nil {
		return res
	}
	res.Verify = &VerifyReport{Passed: vs.passed, Retries: vs.retries, Output: vs.output}
	if vs.exhausted {
		res.Status = "incomplete"
		res.Limit = "verify"
		res.Resumable = true
	}
	return res
}

// cacheHitShare is cacheRead over the call's total input (§8E): anthropic
// excludes cache tokens from prompt, openai already includes them.
func (c *Client) cacheHitShare(prompt, cacheRead, cacheWrite int) float64 {
	total := prompt
	if c.opts.Style == StyleAnthropic {
		total = prompt + cacheRead + cacheWrite
	}
	if total <= 0 || cacheRead <= 0 {
		return 0
	}
	return float64(cacheRead) / float64(total)
}
