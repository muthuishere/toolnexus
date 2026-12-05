package main

// STAGE 2 — Jev decides, using the sentences Gemini wrote.
//
// One `choice` over the legal plans, plus two `noul`s that ride the same round
// trip and cost nothing extra. The judge never sees a number: code owns every
// piece of arithmetic (time to impact, which plans are even legal, when the key
// goes down) and hands over prose.

import (
	"context"
	"fmt"
	"time"

	toolnexus "github.com/muthuishere/toolnexus/golang"
)

type Verdict struct {
	Plan       string
	Probs      map[string]float64
	Confidence float64
	Urgent     float64
	Crowded    float64
	LatencyMs  float64
	Calibrated bool
	Cost       float64
	FailedOpen string // "" when the judge answered; otherwise why it did not
}

type Judge struct{ c *toolnexus.Classifier }

func NewJudge(model string, timeout time.Duration) (*Judge, error) {
	c, err := toolnexus.CreateClassifier(toolnexus.ClassifierOptions{
		Style:     "systemone",
		BaseURL:   "https://openrouter.ai/api/v1",
		Model:     model,
		APIKeyEnv: "OPENROUTER_API_KEY",
		Timeout:   timeout,
		// A retry past the commit point is a crash, not a retry.
		Retries: 0,
	})
	if err != nil {
		return nil, err
	}
	return &Judge{c: c}, nil
}

// Decide ranks the plans. `criteria` came from Gemini's describer; `state` is
// the same wave rendered as prose. `fallback` is the pure-code ranker, used
// when the judge is late or errors — and always LABELLED, because an omission
// that stops being mentioned is indistinguishable from something that worked.
func (j *Judge) Decide(ctx context.Context, state string, criteria map[string]string, deadline time.Duration, fallback string) Verdict {
	qs := map[string]toolnexus.Question{
		"plan": toolnexus.ChoiceQuestion{
			Instructions: "You are the dinosaur. Pick the plan that gets you past this wave alive.",
			Criteria:     criteria,
		},
		"is_urgent": toolnexus.NoulQuestion{
			Instructions: "You must act on this wave right now or you will hit it.",
			Criteria: &toolnexus.NoulCriteria{
				True:  "The obstacle is nearly on top of you.",
				False: "There is still room before you must commit.",
			},
		},
		"is_crowded": toolnexus.NoulQuestion{
			Instructions: "This wave is several obstacles close together, not a single one.",
			Criteria: &toolnexus.NoulCriteria{
				True:  "They arrive close enough to need one plan across them.",
				False: "They are far enough apart to take one at a time.",
			},
		},
	}

	cctx, cancel := context.WithTimeout(ctx, deadline)
	defer cancel()

	t0 := time.Now()
	d, err := j.c.Evaluate(cctx, state, qs)
	lat := float64(time.Since(t0).Microseconds()) / 1000

	if err != nil {
		return Verdict{Plan: fallback, LatencyMs: lat, FailedOpen: trunc(err.Error())}
	}
	pick, err := d.Choice("plan")
	if err != nil {
		return Verdict{Plan: fallback, LatencyMs: lat, FailedOpen: trunc(err.Error())}
	}
	if _, legal := criteria[pick.Choice]; !legal {
		return Verdict{Plan: fallback, LatencyMs: lat, FailedOpen: "illegal plan " + pick.Choice}
	}

	v := Verdict{
		Plan: pick.Choice, Probs: pick.Probabilities, Confidence: pick.Confidence,
		LatencyMs: lat, Calibrated: d.Calibrated,
	}
	if n, err := d.Noul("is_urgent"); err == nil {
		v.Urgent = n.Noul
	}
	if n, err := d.Noul("is_crowded"); err == nil {
		v.Crowded = n.Noul
	}
	if d.Usage.Cost != nil {
		v.Cost = *d.Usage.Cost
	}
	return v
}

func trunc(s string) string {
	if len(s) > 110 {
		return s[:110]
	}
	return s
}

var _ = fmt.Sprintf
