package main

// STAGE 1 — Gemini writes the encoding.
//
// ADR 0021 measured that `criteria[id]` is the only thing that differentiates
// one option from another to a System One model: options described by
// consequence scored 17 apples, the same options named only by their own id
// scored 0. The sentences ARE the judgment.
//
// So this stage does not ask a chat model to play. It asks it to write the
// DESCRIBER — a pure JS function that turns a wave of obstacles into one
// sentence per legal plan. Gemini authors the vocabulary; Jev decides with it;
// code executes. Three models of computation, one game.
//
// The generated function runs inside the browser tab, never in this process.

import (
	"context"
	"fmt"
	"regexp"
	"strings"

	toolnexus "github.com/muthuishere/toolnexus/golang"
)

const strategyPrompt = `You are writing ONE JavaScript function for a Chrome-dinosaur player.

    function describe(wave) -> { [planId]: "sentence" }

` + "`wave`" + ` is: { speed:number, obstacles:[{type:"CACTUS_SMALL"|"CACTUS_LARGE"|"PTERODACTYL",
xPos:number, yPos:number, width:number}], msToImpact:number }

The plan ids you must describe are exactly: "leap", "crouch", "hold".
  leap   = jump over it
  crouch = duck under it
  hold   = do nothing and keep running

A downstream model picks ONE plan using ONLY your sentences. It never sees a
number, a coordinate or the raw wave — your sentence is all it gets.

RULES, and they decide whether this works:
- Describe the CONSEQUENCE of picking that plan in THIS wave, not the plan's name.
- A clause that is wrong about one option in one situation is the expensive
  failure. Say only what is true of this wave.
- A high bird (yPos below 75) must be run under: crouch or hold are safe, leap
  is death. A low bird or a cactus must be jumped.
- No digits anywhere in the output sentences.
- Plain declarative sentences, one or two each.

Return ONLY the function source, starting with "function describe(wave)". No
markdown fence, no commentary, no exports.`

var fenceRe = regexp.MustCompile("(?s)```(?:js|javascript)?\\s*(.*?)```")

// GenerateDescriber asks Gemini for the describer and returns its source.
func GenerateDescriber(ctx context.Context, model string) (string, error) {
	client := toolnexus.CreateClient(toolnexus.ClientOptions{
		BaseURL: "https://openrouter.ai/api/v1",
		Style:   "openai",
		Model:   model,
		// APIKey resolves from OPENROUTER_API_KEY at call time; never logged.
	})

	res, err := client.Ask(ctx, strategyPrompt, nil, "")
	if err != nil {
		return "", fmt.Errorf("gemini: %w", err)
	}
	src := strings.TrimSpace(res.Text)
	if m := fenceRe.FindStringSubmatch(src); m != nil {
		src = strings.TrimSpace(m[1])
	}
	if !strings.HasPrefix(src, "function describe") {
		return "", fmt.Errorf("gemini did not return a describe function, got: %.120s", src)
	}
	return src, nil
}
