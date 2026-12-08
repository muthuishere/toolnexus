package coderuntime

import (
	"os"
	"path/filepath"
	"runtime"
)

// StateDir is the toolnexus state directory: TOOLNEXUS_STATE_DIR, else
// XDG_STATE_HOME/toolnexus, else ~/Library/Application Support/toolnexus (macOS),
// %LOCALAPPDATA%\toolnexus (Windows), ~/.local/state/toolnexus.
func StateDir() string {
	if d := os.Getenv("TOOLNEXUS_STATE_DIR"); d != "" {
		return d
	}
	if runtime.GOOS == "windows" {
		if d := os.Getenv("LOCALAPPDATA"); d != "" {
			return filepath.Join(d, "toolnexus")
		}
	} else if d := os.Getenv("XDG_STATE_HOME"); d != "" {
		return filepath.Join(d, "toolnexus")
	}
	home, err := os.UserHomeDir()
	if err != nil || home == "" {
		return filepath.Join(os.TempDir(), "toolnexus")
	}
	switch runtime.GOOS {
	case "darwin":
		return filepath.Join(home, "Library", "Application Support", "toolnexus")
	case "windows":
		return filepath.Join(home, "AppData", "Local", "toolnexus")
	}
	return filepath.Join(home, ".local", "state", "toolnexus")
}

// ProcsDir is where the process ledger keeps one JSON file per engine child.
func ProcsDir(stateDir string) string {
	if stateDir == "" {
		stateDir = StateDir()
	}
	return filepath.Join(stateDir, "procs")
}
