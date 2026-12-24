#!/usr/bin/env bash
# Usage: patch-engine.sh TARGET — copies the bundled ByeDPI to TARGET and adds the options of this app.
# The submodule itself stays at the commit named in UPSTREAM.md.
set -euo pipefail
here=$(cd "$(dirname "$0")/../app/src/main/cpp" && pwd)
target=$1
rm -rf "$target"
mkdir -p "$target"
cp "$here"/byedpi/*.c "$here"/byedpi/*.h "$here"/byedpi/Makefile "$target"
for file in "$here"/patches/*.patch; do
  patch --silent -p1 -d "$target" < "$file"
done
