#!/usr/bin/env bash
# Installs the R8-shrunk release build (signed with a throwaway key) and exercises storage, sharing,
# WorkManager, OCR and search. It does not exercise backup, PDF reading or reminders.
set -euo pipefail

APP=dev.tuckcue.app
tools="$ANDROID_HOME/build-tools/36.0.0"
work=$(mktemp -d)
# The throwaway signature would block later debug installs.
trap 'adb uninstall "$APP" >/dev/null 2>&1 || true; rm -rf "$work"' EXIT

./gradlew -q :app:assembleRelease -PreleaseAbi=x86_64
keytool -genkeypair -keystore "$work/smoke.jks" -storepass smokepass -keypass smokepass -alias smoke \
    -keyalg RSA -keysize 2048 -validity 2 -dname CN=smoke >/dev/null 2>&1
"$tools/apksigner" sign --ks "$work/smoke.jks" --ks-pass pass:smokepass --out "$work/smoke.apk" \
    app/build/outputs/apk/release/app-release-unsigned.apk

adb uninstall "$APP" >/dev/null 2>&1 || true
adb install -r "$work/smoke.apk" >/dev/null
adb logcat -c
adb shell am start -W -n "$APP/.MainActivity" >/dev/null
adb shell am start -W -a android.intent.action.SEND -t text/plain -n "$APP/.capture.ShareActivity" \
    --es android.intent.extra.TEXT "SMOKETEXT" >/dev/null
sleep 5

# A generated screenshot from the system image: capture the running app and share it back.
adb shell mkdir -p /sdcard/Pictures
adb shell screencap -p /sdcard/Pictures/smoke.png
# Register the file with MediaStore: the broadcast works on old releases, the provider call on new ones.
adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Pictures/smoke.png >/dev/null
adb shell content call --uri content://media --method scan_file --arg /sdcard/Pictures/smoke.png >/dev/null 2>&1 || true
sleep 5
id=$(adb shell content query --uri content://media/external/images/media --projection _id:_display_name |
    grep smoke.png | sed -n 's/.*_id=\([0-9]*\).*/\1/p' | head -1)
uri="content://media/external/images/media/$id"
# `am` grants the data URI, not EXTRA_STREAM, so the same URI is passed as both.
adb shell am start -W -a android.intent.action.SEND -d "$uri" -t image/png -n "$APP/.capture.ShareActivity" \
    --eu android.intent.extra.STREAM "$uri" --grant-read-uri-permission >/dev/null
sleep 20
adb shell am start -W --activity-clear-top -n "$APP/.MainActivity" >/dev/null
sleep 5
adb shell uiautomator dump /sdcard/ui.xml >/dev/null
ui=$(adb shell cat /sdcard/ui.xml)

fatal=$(adb logcat -d -b crash | grep -c "$APP" || true)
echo "EVIDENCE release smoke: crash lines=$fatal"
grep -o 'text="[^"]*\(SMOKETEXT\|Image\|Text ·\)[^"]*"' <<<"$ui" | sed 's/^/EVIDENCE release smoke ui: /'
[ "$fatal" -eq 0 ]
grep -q 'SMOKETEXT' <<<"$ui"
grep -q 'Image · local complete' <<<"$ui"

# The image is named smoke.png and has no caption, so only OCR can make it match this search.
read -r x1 y1 x2 y2 <<<"$(grep -o 'text="Search"[^>]*' <<<"$ui" | head -1 |
    sed -n 's/.*bounds="\[\([0-9]*\),\([0-9]*\)\]\[\([0-9]*\),\([0-9]*\)\]".*/\1 \2 \3 \4/p')"
adb shell input tap $(((x1 + x2) / 2)) $(((y1 + y2) / 2))
adb shell input text SMOKETEXT
adb shell input keyevent KEYCODE_ESCAPE
sleep 5
adb shell uiautomator dump /sdcard/ui.xml >/dev/null
found=$(adb shell cat /sdcard/ui.xml)
grep -q 'text="smoke.png"' <<<"$found"
echo "EVIDENCE release smoke: the screenshot was found by a word read from it"
