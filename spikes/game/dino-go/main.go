// dino-go — three models of computation playing one real game, all through
// toolnexus, in one Go binary.
//
//   STAGE 1  Gemini Flash (toolnexus Client)      writes the ENCODING — a JS
//                                                 describer turning a wave into
//                                                 one sentence per plan.
//   STAGE 2  Jev (toolnexus Classifier)           RANKS those sentences. It never
//                                                 sees a number.
//   STAGE 3  Go + chromedp                        EXECUTES the chosen plan against
//                                                 the real chromedino.com.
//
// Go because the dinosaur has a hard commit point: whatever the decision costs,
// it is spent before the obstacle arrives, so per-decision overhead is the
// budget. No Node in the loop.
//
//   OPENROUTER_API_KEY=… go run . --runs 3
//
// The credential is read by the library at the point of use and never logged.
package main

import (
	"context"
	"flag"
	"fmt"
	"os"
	"time"

	"github.com/chromedp/chromedp"
)

func main() {
	var (
		runs      = flag.Int("runs", 3, "how many games")
		genModel  = flag.String("gen", "google/gemini-3.8-flash", "model that writes the encoding")
		jevModel  = flag.String("jev", "typesafe/jev-1.13", "model that ranks the plans")
		headless  = flag.Bool("headless", false, "run without a visible window")
		budgetMs  = flag.Int("budget", 400, "per-decision deadline in ms")
	)
	flag.Parse()

	if os.Getenv("OPENROUTER_API_KEY") == "" {
		fmt.Fprintln(os.Stderr, "OPENROUTER_API_KEY is not set")
		os.Exit(1)
	}
	ctx := context.Background()

	// ---- STAGE 1 ------------------------------------------------------------
	fmt.Printf("stage 1 — %s is writing the encoding…\n", *genModel)
	describer, err := GenerateDescriber(ctx, *genModel)
	if err != nil {
		fmt.Fprintln(os.Stderr, "could not generate the describer:", err)
		os.Exit(1)
	}
	fmt.Printf("stage 1 — %d bytes of generated JS\n\n%s\n\n", len(describer), describer)

	// ---- STAGE 2 ------------------------------------------------------------
	judge, err := NewJudge(*jevModel, time.Duration(*budgetMs)*time.Millisecond)
	if err != nil {
		fmt.Fprintln(os.Stderr, "classifier:", err)
		os.Exit(1)
	}

	// ---- STAGE 3 ------------------------------------------------------------
	opts := append(chromedp.DefaultExecAllocatorOptions[:],
		chromedp.Flag("headless", *headless),
		chromedp.WindowSize(1600, 900),
	)
	alloc, cancelAlloc := chromedp.NewExecAllocator(ctx, opts...)
	defer cancelAlloc()
	bctx, cancelB := chromedp.NewContext(alloc)
	defer cancelB()

	total := Totals{}
	for r := 1; r <= *runs; r++ {
		res, err := PlayOne(bctx, judge, describer, time.Duration(*budgetMs)*time.Millisecond)
		if err != nil {
			fmt.Fprintln(os.Stderr, "run:", err)
			break
		}
		fmt.Printf("run %d: distance %d · %d waves · p50 %.0f ms · $%.5f · %d failed open\n",
			r, res.Distance, res.Waves, res.P50, res.Cost, res.FailedOpen)
		total.Add(res)
	}
	fmt.Printf("\n%d runs · best distance %d · %d waves · p50 %.0f ms · $%.5f\n",
		*runs, total.Best, total.Waves, total.P50(), total.Cost)
}
