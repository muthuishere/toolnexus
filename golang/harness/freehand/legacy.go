package freehand

import (
	"context"

	tn "github.com/muthuishere/toolnexus/golang"
)

// Client is the old stand-alone freehand client.
//
// Deprecated: use New with tn.Client.WithHarness, which runs over the host's own
// client and toolkit. Kept one release as a thin wrapper over the adapter.
type Client struct {
	c  *tn.Client
	tk *tn.Toolkit
}

// NewClient builds the old stand-alone client over the adapter, on an empty toolkit.
//
// Deprecated: use New + tn.Client.WithHarness.
func NewClient(o Options) (*Client, error) {
	ho := o
	ho.PruneEveryTurns = 1    // the old prune took effect on the next call
	ho.KeepHistoryTool = true // the old client offered history
	a, err := New(ho)
	if err != nil {
		return nil, err
	}
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
	if err != nil {
		return nil, err
	}
	return &Client{c: tn.CreateClient(o.Client).WithHarness(a), tk: tk}, nil
}

// Run executes one prompt against the wrapper's toolkit.
func (c *Client) Run(ctx context.Context, prompt string) (tn.RunResult, error) {
	return c.c.Run(ctx, prompt, c.tk)
}

// Close releases the harness.
func (c *Client) Close() error { return c.c.Close() }
