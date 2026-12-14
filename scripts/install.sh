#!/usr/bin/env bash
# Installs a platform-signed MG4Link APK on the car and checks it, in one command:
#
#   scripts/install.sh MG4Link_2.3.1-beta1.apk [screenshot.png]
#
# Same path as the built-in updater: session install with --dont-kill (a streamed
# `adb install` is refused on the car), wait for dexopt, restart MG4Link with the car's ACC-on
# signal and restart the car's media player so it binds to it again, then check: version installed, process running, no crash in the crash log, and a
# screenshot of the head unit. Mask any private data before sharing the screenshot.
#
# ADB_SERIAL selects the car when several devices are connected.
set -euo pipefail
export MSYS_NO_PATHCONV=1
APK="${1:?Usage: install.sh APK [screenshot.png]}"
SHOT="${2:-car-$(date +%Y%m%d-%H%M%S).png}"
PKG=com.allgo.app.androidauto
TMP=/data/local/tmp/mg4link-install.apk
adb_car() { adb ${ADB_SERIAL:+-s "$ADB_SERIAL"} "$@"; }

[[ -f "$APK" ]] || { echo "APK not found: $APK" >&2; exit 1; }
adb_car get-state >/dev/null
size=$(wc -c < "$APK" | tr -d ' ')
before=$(adb_car shell dumpsys package "$PKG" | sed -nE 's/^ *versionName=(.*)$/\1/p' | head -1 | tr -d '\r')
echo "Installed before: ${before:-none}"

adb_car push "$APK" "$TMP" >/dev/null
session=$(adb_car shell pm install-create -r -f --dont-kill -S "$size" | tr -d '\r' | sed -nE 's/.*\[([0-9]+)\].*/\1/p')
[[ -n "$session" ]] || { echo "No install session" >&2; exit 1; }
adb_car shell pm install-write -S "$size" "$session" base.apk "$TMP" >/dev/null
adb_car shell pm install-commit "$session"
adb_car shell rm -f "$TMP"

# dexopt first, or the car restarts MG4Link while its code is still being compiled.
for _ in $(seq 60); do
    adb_car shell dumpsys package "$PKG" | grep -q "status=speed-profile\|status=speed\b" && break
    sleep 2
done
adb_car logcat -b crash -c
adb_car shell am force-stop "$PKG"
adb_car shell am broadcast -a com.fyt.boot.ACCON \
    -n "$PKG/com.andrerinas.openheadunit.app.BootCompleteReceiver" >/dev/null
# The car's media player (rui) lost its link to MG4Link with the stop and never binds again by
# itself: Android Auto would be gone from the sources (MG4Dash's included) until the next car start.
sleep 3
adb_car shell am crash com.allgo.rui >/dev/null 2>&1 || true
sleep 5

fail=0
after=$(adb_car shell dumpsys package "$PKG" | sed -nE 's/^ *versionName=(.*)$/\1/p' | head -1 | tr -d '\r')
echo "Installed now: $after"
if adb_car shell pidof "$PKG" >/dev/null; then echo "MG4Link is running"; else echo "FAIL: MG4Link is not running"; fail=1; fi
crash=$(adb_car logcat -b crash -d | grep -A20 "$PKG" || true)
if [[ -n "$crash" ]]; then echo "FAIL: crash since the install:"; echo "$crash"; fail=1; else echo "No crash"; fi
echo "Foreground: $(adb_car shell dumpsys activity activities | grep -m1 'mResumedActivity\|topResumedActivity' | tr -d '\r' | sed 's/^ *//')"
adb_car exec-out screencap -p > "$SHOT" && echo "Screenshot: $SHOT (mask private data before sharing)"
exit $fail
