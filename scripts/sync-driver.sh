#!/bin/sh
# Copies the canonical runtime driver (conformance/code-runtime/driver.mjs) into each
# port that embeds it. Go: golang/coderuntime/driver.mjs. A test in every port asserts
# the bytes are identical, so run this after touching the canonical file.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
src="$root/conformance/code-runtime/driver.mjs"
[ -f "$src" ] || { echo "missing $src" >&2; exit 1; }
cp "$src" "$root/golang/coderuntime/driver.mjs"
echo "synced golang/coderuntime/driver.mjs ($(shasum -a 256 "$src" | cut -d' ' -f1))"
