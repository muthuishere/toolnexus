package coderuntime

import (
	"crypto/sha256"
	_ "embed"
	"encoding/hex"
	"os"
	"path/filepath"
)

// driverSource is the shared, dependency-free engine driver. Its canonical source is
// conformance/code-runtime/driver.mjs; scripts/sync-driver.sh copies it here and a
// test asserts the bytes are identical.
//
//go:embed driver.mjs
var driverSource []byte

// DriverSHA256 is the hex sha256 of the embedded driver.
func DriverSHA256() string {
	h := sha256.Sum256(driverSource)
	return hex.EncodeToString(h[:])
}

// DriverSource returns a copy of the embedded driver.
func DriverSource() []byte { return append([]byte(nil), driverSource...) }

// EnsureDriver writes the embedded driver to <stateDir>/driver-<sha256>.mjs
// (atomically, once) and returns its path. The engine is run by path so stdin stays
// free for the protocol.
func EnsureDriver(stateDir string) (string, error) {
	if stateDir == "" {
		stateDir = StateDir()
	}
	if err := os.MkdirAll(stateDir, 0o755); err != nil {
		return "", err
	}
	path := filepath.Join(stateDir, "driver-"+DriverSHA256()+".mjs")
	if b, err := os.ReadFile(path); err == nil {
		h := sha256.Sum256(b)
		if hex.EncodeToString(h[:]) == DriverSHA256() {
			return path, nil
		}
	}
	if err := atomicWrite(path, driverSource, 0o644); err != nil {
		return "", err
	}
	return path, nil
}

// atomicWrite writes data to a temp file in the same directory and renames it.
func atomicWrite(path string, data []byte, perm os.FileMode) error {
	f, err := os.CreateTemp(filepath.Dir(path), ".tmp-*")
	if err != nil {
		return err
	}
	tmp := f.Name()
	if _, err := f.Write(data); err != nil {
		f.Close()
		os.Remove(tmp)
		return err
	}
	if err := f.Close(); err != nil {
		os.Remove(tmp)
		return err
	}
	if err := os.Chmod(tmp, perm); err != nil {
		os.Remove(tmp)
		return err
	}
	if err := os.Rename(tmp, path); err != nil {
		os.Remove(tmp)
		return err
	}
	return nil
}
