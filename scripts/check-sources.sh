#!/usr/bin/env bash
# Fails when licences are missing or the pinned base in UPSTREAM.md does not match the sources.
set -euo pipefail
cd "$(dirname "$0")/.."
for file in LICENSE NOTICE UPSTREAM.md third-party/licenses/Flowseal-tg-ws-proxy-MIT.txt \
            app/src/main/cpp/byedpi/LICENSE app/src/main/jni/hev-socks5-tunnel/LICENSE; do
  test -s "$file" || { echo "Missing $file"; exit 1; }
done
base=$(sed -n 's/^- Commit: `\([0-9a-f]\{40\}\)`.*/\1/p' UPSTREAM.md)
test -n "$base" || { echo "UPSTREAM.md names no base commit"; exit 1; }
git merge-base --is-ancestor "$base" HEAD || { echo "Base $base is not in the history"; exit 1; }
git submodule status --recursive | while read -r sha path _; do
  case "$sha" in [-+U]*) echo "Submodule $path is not at the recorded commit"; exit 1;; esac
  grep -q "$sha" UPSTREAM.md || { echo "Submodule $path at $sha is not listed in UPSTREAM.md"; exit 1; }
done
for abi in arm64-v8a armeabi-v7a; do
  sum=$(sha256sum "app/src/main/tglibs/$abi/libtgwsproxy.so" | cut -d' ' -f1)
  grep -q "$sum" UPSTREAM.md || { echo "libtgwsproxy.so for $abi changed: $sum"; exit 1; }
done
if git ls-files | grep -E '\.(keystore|jks|p12|pfx)$'; then echo "A signing key is in the repository"; exit 1; fi
echo "Sources are consistent"
