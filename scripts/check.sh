#!/usr/bin/env bash
# Runs every repeatable check: build, lint, unit tests, device tests and a LAN pass from this host.
# Usage: scripts/check.sh --serial SERIAL      (or --host-only, without a phone)
# Installing asks for confirmation on phones where Play Protect prompts for unknown apps.
set -euo pipefail
source "$(dirname "$0")/env.sh"
cd "$ROOT"

serial="" host_only=0
while [ $# -gt 0 ]; do
  case "$1" in
    --serial) serial="${2:?--serial needs a value}"; shift 2 ;;
    --host-only) host_only=1; shift ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done
if [ $host_only = 0 ] && [ -z "$serial" ]; then
  echo "Name the phone with --serial (see 'adb devices'), or use --host-only." >&2
  exit 2
fi

app=dev.cloudtv.bridge
runner=$app.test/androidx.test.runner.AndroidJUnitRunner
step() { printf '\n== %s\n' "$1"; }

step "Build, lint and unit tests"
./gradlew --console=plain -q :core:test :app:testDebugUnitTest :app:lintDebug :app:lintRelease \
  :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease
echo "PASS"

step "Release build has no debug hooks"
manifest=app/build/intermediates/merged_manifests/release/processReleaseManifest/AndroidManifest.xml
release=$(find app/build/outputs/apk/release -name '*.apk' | head -1)
if grep -qE 'FixtureProvider|debuggable="true"|RECEIVE_BOOT|MANAGE_EXTERNAL|READ_EXTERNAL|READ_MEDIA|IGNORE_BATTERY' "$manifest"; then
  echo "FAIL: unexpected entry in the release manifest"; exit 1
fi
# Counts instead of using -q: grep would stop at the first match, which pipefail reports as a failed search.
if [ "$(unzip -p "$release" 'classes*.dex' | grep -acE 'dev/cloudtv/app/(FixtureProvider|Probe)|trace\.jsonl')" != 0 ]; then
  echo "FAIL: debug code in the release APK"; exit 1
fi
if [ "$(unzip -p "$release" 'classes*.dex' | grep -ac 'client_secret')" != 0 ]; then
  echo "FAIL: client_secret found in the release APK"; exit 1
fi
dropbox_key="${ORG_GRADLE_PROJECT_DROPBOX_APP_KEY:-}"
if [ -z "$dropbox_key" ] && [ -f local.properties ]; then
  dropbox_key=$(sed -n 's/^[[:space:]]*DROPBOX_APP_KEY[[:space:]]*=[[:space:]]*\([^[:space:]]*\).*/\1/p' local.properties | head -1)
fi
if [ -z "$dropbox_key" ]; then
  dropbox_key="${DROPBOX_APP_KEY:-}"
fi
if [ -n "$dropbox_key" ]; then
  if ! grep -q 'DropboxAuthCallbackActivity' "$manifest" || ! grep -q "android:scheme=\"db-$dropbox_key\"" "$manifest"; then
    echo "FAIL: Dropbox callback activity or scheme missing from the release manifest"; exit 1
  fi
  if [ "$(unzip -p "$release" 'classes*.dex' | grep -ac 'api\.dropboxapi\.com')" = 0 ]; then
    echo "FAIL: Dropbox API client missing from the release APK"; exit 1
  fi
else
  if grep -qE 'DropboxAuthCallbackActivity|android:scheme="db-' "$manifest"; then
    echo "FAIL: unexpected Dropbox callback entry in an unconfigured release manifest"; exit 1
  fi
fi
echo "PASS"
[ $host_only = 1 ] && exit 0

adb=(adb -s "$serial")
step "Install, keeping app data"
"${adb[@]}" install -r app/build/outputs/apk/debug/app-debug.apk | tail -1
"${adb[@]}" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk | tail -1

step "Device tests"
output=$("${adb[@]}" shell am instrument -w "$runner")
grep -E '^(OK|FAILURES|Tests run)|^[0-9]+\) ' <<<"$output" || true
grep -q '^OK' <<<"$output"

step "Launch"
"${adb[@]}" shell am start -W -n $app/dev.cloudtv.app.MainActivity | grep -E '^Status|^TotalTime'
sleep 2
"${adb[@]}" shell pidof $app >/dev/null && echo "PASS"

step "LAN pass against the deterministic fixture, including a file above 4 GiB"
"${adb[@]}" shell am instrument -w -e class dev.cloudtv.app.ServeFixtureTest -e serve 240 "$runner" >/dev/null &
serving=$!
sleep 4
status=0
python3 scripts/lan_check.py --fixture || status=$?
"${adb[@]}" shell run-as $app touch files/serve-done
wait $serving
python3 scripts/lan_check.py --absent || status=$?
[ $status = 0 ] && printf '\nALL CHECKS PASSED\n'
exit $status
