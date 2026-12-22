#!/usr/bin/env bash
# Installs the debug build on the connected device or emulator and runs the device tests.
set -uo pipefail
app=io.github.torintheone.byebyedpitglab
mkdir -p device-output
abi=$(adb shell getprop ro.product.cpu.abi | tr -d '\r')
adb install -r "app/build/outputs/apk/debug/app-$abi-debug.apk" || exit 1
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk || exit 1
adb logcat -c
adb shell am instrument -w "$app.test/androidx.test.runner.AndroidJUnitRunner" | tee device-output/result.txt
adb logcat -d > device-output/logcat.txt
adb pull "/sdcard/Android/data/$app/files/screenshots" device-output/ || true
if ! grep -q '^OK (' device-output/result.txt; then
  grep -E 'AndroidRuntime|AutotuneService|NativeSession|NativeEngine|AutotuneFlowTest' device-output/logcat.txt | tail -150
  exit 1
fi
grep AutotuneFlowTest device-output/logcat.txt | cut -c1-3000 | tail -20
