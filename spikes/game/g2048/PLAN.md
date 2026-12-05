# 2048 — toolnexus writes the driver, then plays with it

Three stages, one game, everything through toolnexus.

1. **WRITE** — `Client.Ask` (Gemini Flash) generates the **Playwright driver**: a
   JS module exporting `readBoard(page)` and `sendMove(page, dir)` for
   play2048.co. The model writes the automation, not the strategy.
2. **READ** — the generated source is read back, checked for the exports it
   promised and for anything it is not allowed to do (no network, no fs, no
   eval), then written to `driver.generated.mjs`. It is shown on screen before
   it is trusted.
3. **PLAY** — each turn, `Classifier.Evaluate` (Jev) ranks the legal moves,
   described as consequences. Code owns the arithmetic: which moves are legal,
   what each would merge, what the board becomes.

Why 2048 rather than the dinosaur: the dino has a hard commit point, so a
350 ms decision is always racing a deadline and the demo becomes a latency
story. 2048 is turn-based — the judgment is the only thing on screen.
