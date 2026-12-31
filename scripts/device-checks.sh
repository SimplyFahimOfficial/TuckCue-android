#!/usr/bin/env bash
# Runs on a booted emulator: instrumentation tests, then the reboot check. Writes evidence.txt
# containing only synthetic benchmark and verification lines.
set -uo pipefail
. "$(dirname "$0")/disposable-device.sh"

# Fresh images can report boot complete and then restart system_server. Wait until the framework
# has answered for 30 seconds in a row before installing anything.
steady=0
for _ in $(seq 200); do
    # An installed app has no data directory until the user is unlocked.
    if adb shell pm path android >/dev/null 2>&1 && adb shell settings put global window_animation_scale 0 >/dev/null 2>&1 &&
        adb shell am get-started-user-state 0 2>/dev/null | grep -q RUNNING_UNLOCKED; then
        steady=$((steady + 1))
    else
        steady=0
    fi
    [ "$steady" -ge 10 ] && break
    sleep 3
done
{
    echo "EVIDENCE page size $(adb shell getconf PAGE_SIZE 2>/dev/null | tr -d '\r')"
    echo "EVIDENCE framework steady checks: $steady"
} > evidence.txt
adb shell settings put global transition_animation_scale 0 >/dev/null 2>&1 || true
adb shell settings put global animator_duration_scale 0 >/dev/null 2>&1 || true
adb logcat -G 16M
adb logcat -c
status=0
# One module at a time: run together, the OCR benchmark skews the search timings and can starve
# system_server until its watchdog kills it.
# Screenshots empty the library, so they run alone and only here, on the disposable emulator. They go
# first so the reports left behind are the full suite's.
./gradlew :app:connectedDebugAndroidTest \
    -Pandroid.testInstrumentationRunnerArguments.class=dev.tuckcue.app.ScreenshotTest \
    -Pandroid.testInstrumentationRunnerArguments.notAnnotation=dev.tuckcue.app.NothingExcluded || status=1
mkdir -p screenshots
find app/build/outputs/connected_android_test_additional_output -name '*.png' -exec cp {} screenshots/ \;
./gradlew --no-parallel connectedDebugAndroidTest || status=1
adb logcat -d -s TuckCueEvidence:I >> evidence.txt
./scripts/recovery-check.sh 2>&1 | tee recovery.txt || status=1
grep EVIDENCE recovery.txt >> evidence.txt
./scripts/reboot-check.sh 2>&1 | tee reboot.txt || status=1
grep EVIDENCE reboot.txt >> evidence.txt
# Last: it moves the device clock forward, which a reboot would undo under the other checks.
./scripts/release-smoke.sh 2>&1 | tee smoke.txt || status=1
grep EVIDENCE smoke.txt >> evidence.txt
grep -E "EVIDENCE|BENCH" evidence.txt
if [ "$status" -ne 0 ]; then
    # Emulator crash buffer only; every input in these runs is synthetic.
    adb logcat -d -b crash | tail -200 | tee crash.txt
fi
exit $status
