// STAGE 1 + 2 — toolnexus asks Gemini for the Playwright driver, then READS it
// back and refuses it unless it is what was asked for.
//
//   node generate.mjs            # writes driver.generated.mjs
//
// The model writes the AUTOMATION (how to read a board out of a live page, how
// to send a move). It does not write the strategy — that is Jev's job, one turn
// at a time, in stage 3.
import { writeFileSync } from "node:fs"
import { createClient } from "../../../js/dist/index.js"

const MODEL = process.argv.includes("--model")
  ? process.argv[process.argv.indexOf("--model") + 1]
  : "google/gemini-3.8-flash"

const PROMPT = `Write ONE JavaScript ES module that drives the game 2048 on https://play2048.co
using an already-open Playwright \`page\`.

Export exactly two async functions and nothing else:

  export async function readBoard(page)  -> number[4][4]
  export async function sendMove(page, dir) -> void     // dir: "up"|"down"|"left"|"right"

How the page works, use this and do not invent selectors:
- Tiles are elements matching \`.tile\`. Each carries classes of the form
  \`tile-<value>\` and \`tile-position-<col>-<row>\`, where col and row are 1-based
  and col is the X axis. A merged tile may briefly have two elements in the same
  cell; the one with class \`tile-merged\` wins, otherwise take the LARGEST value.
- Empty cells are simply absent. Return 0 for them.
- Moves are arrow keys on the body: ArrowUp, ArrowDown, ArrowLeft, ArrowRight.

Requirements:
- readBoard must use page.evaluate and return a 4x4 array of numbers, row 0 at
  the TOP, column 0 at the LEFT.
- sendMove must press the key and then wait ~180ms for the animation.
- No imports. No network. No filesystem. No eval. No dependencies at all.
- No comments about what you cannot do; just the module.

Return ONLY the module source. No markdown fence, no commentary.`

const client = createClient({
  baseUrl: "https://openrouter.ai/api/v1",
  style: "openai",
  model: MODEL,
})

console.log(`stage 1 — asking ${MODEL} for the Playwright driver…`)
const res = await client.ask(PROMPT)
let src = (res.text || "").trim()
const fence = src.match(/```(?:js|javascript|mjs)?\s*([\s\S]*?)```/)
if (fence) src = fence[1].trim()

// ---- STAGE 2: read it back before trusting it -------------------------------
const problems = []
if (!/export\s+async\s+function\s+readBoard\s*\(/.test(src)) problems.push("no exported readBoard")
if (!/export\s+async\s+function\s+sendMove\s*\(/.test(src)) problems.push("no exported sendMove")
if (/\bimport\b|\brequire\s*\(/.test(src)) problems.push("it imports something")
if (/\beval\s*\(|new\s+Function\s*\(/.test(src)) problems.push("it evals")
if (/fetch\s*\(|XMLHttpRequest|node:fs|child_process/.test(src)) problems.push("it reaches the network or disk")

console.log(`stage 2 — ${src.split("\n").length} lines generated; checking what it promised…`)
if (problems.length) {
  console.error("REFUSED — the generated driver is not what was asked for:")
  for (const p of problems) console.error("  ·", p)
  writeFileSync("driver.rejected.mjs", src)
  console.error("written to driver.rejected.mjs for inspection; nothing will run")
  process.exit(1)
}

writeFileSync("driver.generated.mjs", src + "\n")
console.log("stage 2 — accepted -> driver.generated.mjs\n")
console.log(src)
