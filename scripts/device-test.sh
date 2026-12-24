#!/usr/bin/env bash
# Installs the debug build on the connected device or emulator and runs the device tests.
set -uo pipefail
app=io.github.torintheone.byebyedpitglab
mkdir -p device-output
abi=$(adb shell getprop ro.product.cpu.abi | tr -d '\r')
adb install -r "app/build/outputs/apk/debug/app-$abi-debug.apk" || exit 1
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk || exit 1
# A fresh emulator moves from mobile data to Wi-Fi while the tests run, and a search must stop then.
case $(adb shell getprop ro.hardware | tr -d '\r') in
  ranchu|goldfish) adb shell svc wifi disable; sleep 5 ;;
esac
adb logcat -c
adb shell am instrument -w "$app.test/androidx.test.runner.AndroidJUnitRunner" | tee device-output/result.txt
# The same screens in the dark theme, with a large font and, where the system allows it, in Russian.
adb shell cmd uimode night yes || true
adb shell settings put system font_scale 1.3
adb shell cmd locale set-app-locales "$app" --locales ru || true
adb shell am instrument -w -e look -dark \
  -e class io.github.romanvht.byedpi.autotune.AutotuneFlowTest#bothButtonsAreUsableAndOpeningTheScreenStartsNothing,io.github.romanvht.byedpi.autotune.AutotuneFlowTest#completeSearchRestoresConnectionAndKeepsSettings \
  "$app.test/androidx.test.runner.AndroidJUnitRunner" | tee device-output/result-dark.txt
adb logcat -d > device-output/logcat.txt
adb pull "/sdcard/Android/data/$app/files/screenshots" device-output/ || true
if ! grep -q '^OK (' device-output/result.txt || ! grep -q '^OK (' device-output/result-dark.txt; then
  grep -E 'AndroidRuntime|AutotuneService|NativeSession|NativeEngine|AutotuneFlowTest' device-output/logcat.txt | tail -150
  exit 1
fi
grep AutotuneFlowTest device-output/logcat.txt | cut -c1-3000 | tail -20
