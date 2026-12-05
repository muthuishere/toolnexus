// The SAME arm as `jev`, but the decision goes through the shipped toolnexus
// `Classifier` instead of this spike's hand-rolled client.
//
// That is the whole point of this file. `judge.mjs` is 81 lines of bespoke
// canonicalisation, validation and transport that predates the library; a
// reader could watch the dino play and still not have seen toolnexus. Here the
// wire, the canonical bytes, the retry policy and the validation are the
// library's — this file only says what to ask.
//
//   node run.mjs --arm toolnexus --runs 3
//
// OPENROUTER_API_KEY is read by the library at the point of use, never logged.
import { createClassifier, choice, noul } from "../../../js/dist/index.js"
import { codeRanker } from "./arms.mjs"
import { deck, describeWave, timeToCommit } from "./encode.mjs"

const runnerUp = (probs, chosen) => {
  const rest = Object.entries(probs || {}).filter(([k]) => k !== chosen)
  if (!rest.length) return null
  const [id, p] = rest.reduce((a, b) => (a[1] >= b[1] ? a : b))
  return { id, p }
}

export function toolnexusArm({ model = "typesafe/jev-1.13" } = {}) {
  // One classifier for the whole run: the connection is reused, and the
  // credential is resolved per call from the NAMED env var, not captured here.
  const classifier = createClassifier({
    style: "systemone",
    baseUrl: "https://openrouter.ai/api/v1",
    model,
    apiKeyEnv: "OPENROUTER_API_KEY",
    timeout: 4000,
    retries: 0,          // a retry past the commit point is a crash, not a retry
  })

  return {
    name: "toolnexus",
    async decide(group, speed, { deadlineMs }) {
      const { ids, criteria } = deck(group, speed)
      const state = describeWave(group, speed)

      // The questions, in the library's own constructors. One choice for the
      // plan; two nouls that ride the SAME round trip and cost nothing extra.
      const questions = {
        plan: choice(
          "You are the dinosaur. Pick the plan that gets you past this wave alive.",
          criteria,
        ),
        is_urgent: noul("You must act on this wave right now or you will hit it.", {
          true: "The obstacle is nearly on top of you.",
          false: "There is still room before you must commit.",
        }),
        is_crowded: noul("This wave is several obstacles close together, not a single one.", {
          true: "They arrive close enough to need one plan across them.",
          false: "They are far enough apart to take one at a time.",
        }),
      }

      const t0 = performance.now()
      try {
        const d = await classifier.evaluate(state, questions)
        const latency = performance.now() - t0
        const pick = d.choice("plan")                    // library-validated
        if (!ids.includes(pick.choice)) throw new Error(`illegal plan ${pick.choice}`)
        return {
          arm: "toolnexus", chosen: pick.choice, outcome: "applied", latency,
          probabilities: pick.probabilities, confidence: pick.confidence,
          runnerUp: runnerUp(pick.probabilities, pick.choice),
          nouls: { is_urgent: d.noul("is_urgent")?.noul ?? null,
                   is_crowded: d.noul("is_crowded")?.noul ?? null },
          cost: d.usage?.cost ?? 0, calibrated: d.calibrated, state,
        }
      } catch (err) {
        // Fail open to the code ranker, and LABEL it — an unmentioned omission
        // is indistinguishable from something that worked.
        return {
          arm: "toolnexus", chosen: codeRanker(group, speed),
          outcome: /timeout|abort/i.test(String(err?.message)) ? "late" : "error",
          latency: performance.now() - t0,
          error: String(err?.message).slice(0, 120), state,
        }
      }
    },
  }
}
