import os from "node:os"
import path from "node:path"

/** The toolnexus state directory: TOOLNEXUS_STATE_DIR, else XDG_STATE_HOME/toolnexus, else
 * ~/Library/Application Support/toolnexus (macOS), %LOCALAPPDATA%\\toolnexus (Windows), ~/.local/state/toolnexus. */
export function stateDir(): string {
  const env = process.env
  if (env.TOOLNEXUS_STATE_DIR) return env.TOOLNEXUS_STATE_DIR
  if (process.platform === "win32") {
    if (env.LOCALAPPDATA) return path.join(env.LOCALAPPDATA, "toolnexus")
  } else if (env.XDG_STATE_HOME) {
    return path.join(env.XDG_STATE_HOME, "toolnexus")
  }
  let home = ""
  try {
    home = os.homedir()
  } catch {
    /* none */
  }
  if (!home) return path.join(os.tmpdir(), "toolnexus")
  switch (process.platform) {
    case "darwin":
      return path.join(home, "Library", "Application Support", "toolnexus")
    case "win32":
      return path.join(home, "AppData", "Local", "toolnexus")
  }
  return path.join(home, ".local", "state", "toolnexus")
}

/** Where the process ledger keeps one JSON file per engine child. */
export function procsDir(dir?: string): string {
  return path.join(dir || stateDir(), "procs")
}
