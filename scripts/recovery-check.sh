#!/usr/bin/env bash
# Real process death during an import, and reminder delivery with notifications denied. Needs the
# debug and androidTest APKs; the test APK provides a file that never finishes opening.
set -euo pipefail
. "$(dirname "$0")/disposable-device.sh"

APP=dev.tuckcue.app
ui() { python3 scripts/ui.py "$@"; }

adb uninstall "$APP" >/dev/null 2>&1 || true
adb uninstall "$APP.test" >/dev/null 2>&1 || true
adb install -r app/build/outputs/apk/debug/app-debug.apk >/dev/null
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk >/dev/null

adb shell am start -W -n "$APP/.MainActivity" >/dev/null
# The first-launch screen of a fresh install.
ui tap 'Skip'
adb shell am start -a android.intent.action.SEND -t video/mp4 -n "$APP/.capture.ShareActivity" \
    --eu android.intent.extra.STREAM "content://dev.tuckcue.testshare/stall/killed.mp4" >/dev/null
# The sheet is still waiting for the provider when the process is killed.
ui wait 'Saving 1 of 1.*' 60
adb shell am force-stop "$APP"
adb shell am force-stop "$APP.test"
adb shell am start -W -n "$APP/.MainActivity" >/dev/null
ui wait 'Video · not saved: Copy was interrupted\. Share it again\.' 60
echo "EVIDENCE process death while opening: the file is listed as interrupted"

# Android 13 introduced the permission; before that there is nothing to deny.
if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 33 ]; then
    adb uninstall "$APP" >/dev/null
    adb install -r app/build/outputs/apk/debug/app-debug.apk >/dev/null
    adb shell appops set "$APP" SCHEDULE_EXACT_ALARM allow
    adb shell am instrument -w -e class "$APP.ReminderTest#deliveryWithoutNotificationPermission" \
        "$APP.test/androidx.test.runner.AndroidJUnitRunner" | tee denied.txt
    grep -q "OK (1 test)" denied.txt
    echo "EVIDENCE notification permission denied: reminder kept, no alert, no crash"
fi
