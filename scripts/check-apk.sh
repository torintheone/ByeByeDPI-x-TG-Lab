#!/usr/bin/env bash
# Usage: check-apk.sh file.apk — identity, ABIs and permissions of a built APK.
set -euo pipefail
cd "$(dirname "$0")/.."
tools=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
info=$("$tools/aapt2" dump badging "$1")
name=$(sed -n 's/^versionName=//p' version.properties)
code=$(sed -n 's/^versionCode=//p' version.properties)
grep -q "package: name='io.github.torintheone.byebyedpitglab' versionCode='$code' versionName='$name'" <<<"$info" \
  || { echo "Unexpected identity:"; head -1 <<<"$info"; exit 1; }
for abi in arm64-v8a armeabi-v7a x86 x86_64; do
  for library in libbyedpi.so libhev-socks5-tunnel.so; do
    unzip -l "$1" "lib/$abi/$library" >/dev/null || { echo "No $library for $abi"; exit 1; }
  done
done
"$tools/aapt2" dump permissions "$1" | sed -n "s/^uses-permission: name='\(.*\)'.*/\1/p" | sort -u > /tmp/permissions.txt
diff -u scripts/permissions.txt /tmp/permissions.txt || { echo "Permissions changed. Review them and update scripts/permissions.txt"; exit 1; }
echo "APK is as expected"
