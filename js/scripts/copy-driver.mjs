// Copies the embedded runtime driver next to the compiled coderuntime module (tsc does not copy .mjs).
import { cpSync, mkdirSync } from "node:fs"
mkdirSync("dist/coderuntime", { recursive: true })
cpSync("src/coderuntime/driver.mjs", "dist/coderuntime/driver.mjs")
