#!/usr/bin/env bash
# Installs an APK on the only connected device or emulator, opens it and checks that it stays open.
# Usage: scripts/smoke.sh APK
set -euo pipefail
apk="${1:?name the APK}"
app=dev.cloudtv.bridge

adb install -r "$apk"
adb logcat -b crash -c
started=$(adb shell am start -W -n $app/dev.cloudtv.app.MainActivity)
echo "$started"
sleep 10
crashes=$(adb logcat -b crash -d)
if [[ "$started" != *"Status: ok"* || "$crashes" == *"$app"* ]] || ! adb shell pidof $app; then
  echo "$crashes"
  echo "FAIL: the app did not stay open"
  exit 1
fi
echo "PASS"
