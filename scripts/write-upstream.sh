#!/usr/bin/env bash
# Usage: write-upstream.sh TAG COMMIT DATE — records the base release that is merged in.
set -euo pipefail
cd "$(dirname "$0")/.."
tag=$1 commit=$2 date=$3
history=$(sed -n '/^## Integrated releases/,$p' UPSTREAM.md 2>/dev/null | grep '^| `' | grep -v "$commit" || true)
gradle=$(sed -n 's/.*gradle-\([0-9.]*\)-bin.zip/\1/p' gradle/wrapper/gradle-wrapper.properties)
agp=$(sed -n 's/.*com.android.application") version "\([^"]*\)".*/\1/p' build.gradle.kts)
kotlin=$(sed -n 's/.*kotlin.android") version "\([^"]*\)".*/\1/p' build.gradle.kts)
sdk=$(sed -n 's/.*compileSdk = \([0-9]*\).*/\1/p' app/build.gradle.kts)
cmake=$(sed -n 's/.*version = "\(3\.[0-9.]*\)".*/\1/p' app/build.gradle.kts)
cat > UPSTREAM.md <<TEXT
# Base of this modification

This file is written by \`scripts/write-upstream.sh\` and checked in CI.

- Project: https://github.com/EwenLoy/ByeByeDPI-x-tg
- Release: https://github.com/EwenLoy/ByeByeDPI-x-tg/releases/tag/$tag
- Tag: \`$tag\`
- Commit: \`$commit\`
- Date: $date

EwenLoy's project is itself based on https://github.com/romanvht/ByeByeDPI. Changes are taken from EwenLoy only.

## Submodules

| Path | Commit |
|---|---|
$(git submodule status --recursive | sed 's/^[ +-]//' | awk '{print "| `" $2 "` | `" $1 "` |"}')

## Prebuilt library

The Telegram engine comes from the base project as a binary. Its Rust sources are in \`third-party/tg-ws-proxy-rs\`.

| File | SHA-256 |
|---|---|
$(sha256sum app/src/main/tglibs/*/*.so | awk '{print "| `" $2 "` | `" $1 "` |"}')

## Tools

JDK 17, Gradle $gradle, Android Gradle Plugin $agp, Kotlin $kotlin, compileSdk $sdk, CMake $cmake, NDK: default of the Android Gradle Plugin.
Rust is not needed for the app. The library is built separately, see \`third-party/tg-ws-proxy-rs\`.

## Integrated releases

| Tag | Commit | Date |
|---|---|---|
| \`$tag\` | \`$commit\` | $date |
${history}
TEXT
sed -i -e :a -e '/^\n*$/{$d;N;ba' -e '}' UPSTREAM.md
