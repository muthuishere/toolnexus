package main

// STAGE 3 — execute. Go owns every piece of arithmetic: which plans are legal,
// how long until impact, when the key goes down. The models only choose words
// and rank them.

import (
	"context"
	"encoding/json"
	"fmt"
	"sort"
	"time"

	"github.com/chromedp/chromedp"
)

type Wave struct {
	Speed       float64      `json:"speed"`
	Distance    int          `json:"distance"`
	Crashed     bool         `json:"crashed"`
	Obstacles   []Obstacle   `json:"obstacles"`
	MsToImpact  float64      `json:"msToImpact"`
}

type Obstacle struct {
	Type  string  `json:"type"`
	XPos  float64 `json:"xPos"`
	YPos  float64 `json:"yPos"`
	Width float64 `json:"width"`
}

type RunResult struct {
	Distance   int
	Waves      int
	P50        float64
	Cost       float64
	FailedOpen int
}

type Totals struct {
	Best, Waves, FailedOpen int
	Cost                    float64
	lats                    []float64
}

func (t *Totals) Add(r RunResult) {
	if r.Distance > t.Best {
		t.Best = r.Distance
	}
	t.Waves += r.Waves
	t.Cost += r.Cost
	t.FailedOpen += r.FailedOpen
	t.lats = append(t.lats, r.P50)
}

func (t *Totals) P50() float64 { return pct(t.lats, 0.5) }

func pct(xs []float64, q float64) float64 {
	if len(xs) == 0 {
		return 0
	}
	s := append([]float64(nil), xs...)
	sort.Float64s(s)
	i := int(float64(len(s)) * q)
	if i >= len(s) {
		i = len(s) - 1
	}
	return s[i]
}

// readWave pulls the live game state straight out of the page's Runner.
const readWave = `(() => {
  const R = window.Runner?.instance_;
  if (!R) return null;
  const speed = R.currentSpeed;
  const obs = (R.horizon?.obstacles || []).map(o => ({
    type: o.typeConfig?.type || "CACTUS_SMALL",
    xPos: o.xPos, yPos: o.yPos, width: o.width,
  }));
  const first = obs[0];
  // The dino runs at 60fps and an obstacle closes speed px per frame, so the
  // time to the commit point is frames x 16.67ms — not a fudge factor.
  const msToImpact = first ? Math.max(0, ((first.xPos - 45) / speed) * 16.67) : 9999;
  return { speed, distance: Math.round(R.distanceRan * 0.025),
           crashed: !!R.crashed, obstacles: obs, msToImpact };
})()`

func PlayOne(ctx context.Context, judge *Judge, describer string, budget time.Duration) (RunResult, error) {
	res := RunResult{}
	var lats []float64

	// Load the real game, strip the host page's ads, install the generated
	// describer and the HUD, then start.
	if err := chromedp.Run(ctx,
		chromedp.Navigate("https://chromedino.com/"),
		chromedp.Sleep(2500*time.Millisecond),
		chromedp.Evaluate(`document.querySelectorAll('iframe,[id*="ad" i],[class*="ad-" i]').forEach(e=>e.remove())`, nil),
		chromedp.Evaluate(describer+`; window.__describe = describe; "ok"`, nil),
		chromedp.Evaluate(hudSource, nil),
		chromedp.KeyEvent(" "),
		chromedp.Sleep(800*time.Millisecond),
	); err != nil {
		return res, err
	}

	seen := map[float64]bool{}
	deadline := time.Now().Add(90 * time.Second)

	for time.Now().Before(deadline) {
		var raw []byte
		if err := chromedp.Run(ctx, chromedp.Evaluate(readWave, &raw)); err != nil {
			break
		}
		var w Wave
		if len(raw) == 0 || string(raw) == "null" || json.Unmarshal(raw, &w) != nil {
			time.Sleep(10 * time.Millisecond)
			continue
		}
		if w.Crashed {
			break
		}
		res.Distance = w.Distance

		if len(w.Obstacles) == 0 || seen[w.Obstacles[0].XPos] {
			time.Sleep(8 * time.Millisecond)
			continue
		}
		// Only decide once we are close enough for the answer to still matter,
		// but before the commit point.
		if w.MsToImpact > 1800 || w.MsToImpact < float64(budget/time.Millisecond) {
			time.Sleep(8 * time.Millisecond)
			continue
		}
		seen[w.Obstacles[0].XPos] = true

		// Gemini's generated describer turns the wave into sentences, INSIDE the
		// page — model-written code never runs in this process.
		var criteria map[string]string
		if err := chromedp.Run(ctx, chromedp.Evaluate(
			fmt.Sprintf(`window.__describe(%s)`, mustJSON(w)), &criteria)); err != nil || len(criteria) == 0 {
			continue
		}

		state := describeWave(w)
		chromedp.Run(ctx, chromedp.Evaluate(hudBegin(state, criteria, w.MsToImpact), nil))

		v := judge.Decide(ctx, state, criteria, budget, codeRanker(w))
		lats = append(lats, v.LatencyMs)
		res.Cost += v.Cost
		res.Waves++
		if v.FailedOpen != "" {
			res.FailedOpen++
		}
		chromedp.Run(ctx, chromedp.Evaluate(hudAnswer(v), nil))

		// EXECUTE — at the commit point, not when the answer arrived. The whole
		// reason to decide early is that the round trip overlaps the run-up; if
		// the key went down here the dino would jump a second too soon.
		for {
			var r2 []byte
			if err := chromedp.Run(ctx, chromedp.Evaluate(readWave, &r2)); err != nil {
				break
			}
			var w2 Wave
			if len(r2) == 0 || json.Unmarshal(r2, &w2) != nil || w2.Crashed || len(w2.Obstacles) == 0 {
				break
			}
			if w2.MsToImpact <= 380 {
				break
			}
			time.Sleep(8 * time.Millisecond)
		}

		// Drive the Runner directly rather than dispatching a key: the canvas may
		// not hold focus, and a dropped keystroke would be recorded as the judge
		// choosing wrongly when it chose correctly.
		switch v.Plan {
		case "leap":
			chromedp.Run(ctx, chromedp.Evaluate(
				`(()=>{const R=window.Runner.instance_;R.tRex.startJump(R.currentSpeed);return 1})()`, nil))
		case "crouch":
			chromedp.Run(ctx,
				chromedp.Evaluate(`(()=>{window.Runner.instance_.tRex.setDuck(true);return 1})()`, nil),
				chromedp.Sleep(340*time.Millisecond),
				chromedp.Evaluate(`(()=>{window.Runner.instance_.tRex.setDuck(false);return 1})()`, nil))
		}
	}

	res.P50 = pct(lats, 0.5)
	return res, nil
}

func mustJSON(v any) string { b, _ := json.Marshal(v); return string(b) }

// describeWave is the STATE, in prose. No digits: the judge is told what is
// coming, never how far away it is.
func describeWave(w Wave) string {
	if len(w.Obstacles) == 0 {
		return "The track ahead is clear."
	}
	o := w.Obstacles[0]
	what := "a cactus standing in your path"
	switch {
	case o.Type == "PTERODACTYL" && o.YPos < 75:
		what = "a bird gliding past well above your head"
	case o.Type == "PTERODACTYL":
		what = "a bird skimming along at about your own height"
	case o.Type == "CACTUS_LARGE":
		what = "a tall cactus standing in your path"
	}
	pace := "the ground is moving briskly"
	if w.Speed > 11 {
		pace = "the ground is racing past"
	}
	more := "Behind it the track is clear for a while."
	if len(w.Obstacles) > 1 {
		more = "Another obstacle follows close behind it."
	}
	return fmt.Sprintf("Ahead of you is %s, and it is closing fast. %s %s.", what, more, pace)
}

// codeRanker is the pure-code baseline AND the fail-open path.
func codeRanker(w Wave) string {
	if len(w.Obstacles) == 0 {
		return "hold"
	}
	o := w.Obstacles[0]
	if o.Type == "PTERODACTYL" && o.YPos < 75 {
		return "hold"
	}
	if o.Type == "PTERODACTYL" && o.YPos < 95 {
		return "crouch"
	}
	return "leap"
}

var _ = context.Background
