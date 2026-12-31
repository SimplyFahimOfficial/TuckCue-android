#!/usr/bin/env bash
# Emulator check: a confirmed reminder survives force-stop (after relaunch) and a reboot, and fires
# while the device is forced into Doze. Needs a booted emulator and the debug + androidTest APKs.
set -euo pipefail
. "$(dirname "$0")/disposable-device.sh"

APP=dev.tuckcue.app
DELAY=${DELAY:-420}

# Counts pending reminder alarms only: not the history newer releases keep, and not WorkManager's alarms.
alarms() { adb shell dumpsys alarm | grep -A1 -E "_WAKEUP #[0-9]+: Alarm\{.* $APP\}" | grep -c "$APP.FIRE" || true; }
wait_for_boot() {
    adb wait-for-device
    until [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; do sleep 3; done
    sleep 20
}

adb uninstall "$APP" >/dev/null 2>&1 || true
adb uninstall "$APP.test" >/dev/null 2>&1 || true
adb install -r -g app/build/outputs/apk/debug/app-debug.apk >/dev/null
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk >/dev/null
# The permission does not exist before Android 12.
adb shell appops set "$APP" SCHEDULE_EXACT_ALARM allow >/dev/null 2>&1 || true
start=$(date +%s)
adb shell am instrument -w -e class "$APP.ReminderTest#seedReminderForRebootCheck" \
    -e rebootSeedSeconds "$DELAY" "$APP.test/androidx.test.runner.AndroidJUnitRunner" | tee seed.txt
grep -q "OK (1 test)" seed.txt

# A force-stop removes the app's alarms; opening it again must restore them.
adb shell am force-stop "$APP"
sleep 3
armed=$(alarms)
echo "EVIDENCE alarms after force-stop: $armed"
[ "$armed" -eq 0 ]
adb shell am start -W -n "$APP/.MainActivity" >/dev/null
sleep 10
armed=$(alarms)
echo "EVIDENCE alarms after relaunch: $armed"
[ "$armed" -gt 0 ]

adb reboot
sleep 10
wait_for_boot
# Recent releases deliver BOOT_COMPLETED to apps some time after boot.
booted=$(date +%s)
armed=$(alarms)
while [ "$armed" -eq 0 ] && [ $(($(date +%s) - booted)) -lt 240 ]; do
    sleep 10
    armed=$(alarms)
done
echo "EVIDENCE alarms after reboot, before opening the app: $armed (after $(($(date +%s) - booted))s more)"
[ "$armed" -gt 0 ]

# Output is captured before searching: `grep -q` in a pipe would fail it under pipefail.
posted() {
    local out
    out=$(adb shell dumpsys notification --noredact)
    grep -q REBOOTCHECK <<<"$out"
}

# Battery and idle overrides are undone however the check ends.
trap 'adb shell dumpsys deviceidle unforce >/dev/null 2>&1 || true; adb shell dumpsys battery reset >/dev/null 2>&1 || true' EXIT

# Deep Doze is disabled on some emulator images, and force-idle then only prints a complaint.
adb shell dumpsys deviceidle enable >/dev/null
adb shell dumpsys battery unplug
adb shell input keyevent KEYCODE_SLEEP
if posted; then
    echo "EVIDENCE reminder fired before Doze was forced, so the Doze check is void" >&2
    exit 1
fi
idle=$(adb shell dumpsys deviceidle force-idle | tr -d '\r')
echo "$idle"
grep -q "forced in to deep idle" <<<"$idle"
remaining=$((start + DELAY + 60 - $(date +%s)))
[ "$remaining" -gt 0 ] && sleep "$remaining"
# The fallback alarm is ten minutes later, so an alert now came from the primary one.
if posted; then
    echo "EVIDENCE reminder delivered after reboot in forced Doze"
else
    echo "EVIDENCE reminder NOT delivered" >&2
    exit 1
fi
