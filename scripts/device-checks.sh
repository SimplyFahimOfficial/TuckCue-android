#!/usr/bin/env bash
# Runs on a booted emulator: instrumentation tests, then the reboot check. Writes evidence.txt
# containing only synthetic benchmark and verification lines.
set -uo pipefail

# The API 37 emulator image aborts system_server in its graphics mapper while saving task snapshots.
if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 37 ]; then
    adb root >/dev/null
    adb wait-for-device
    adb shell setprop persist.enable_task_snapshots false
    adb shell stop
    adb shell start
fi

# Fresh images can report boot complete and then restart system_server. Wait until the framework
# has answered for 30 seconds in a row before installing anything.
steady=0
for _ in $(seq 200); do
    # The gesture handle makes SurfaceFlinger sample screen luminance, which aborts in the API 37
    # emulator image's graphics mapper. Three-button navigation avoids the sampling.
    adb shell cmd overlay enable-exclusive --category com.android.internal.systemui.navbar.threebutton >/dev/null 2>&1 || true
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
./gradlew --no-parallel connectedDebugAndroidTest || status=1
adb logcat -d -s TuckCueEvidence:I >> evidence.txt
./scripts/release-smoke.sh 2>&1 | tee smoke.txt || status=1
grep EVIDENCE smoke.txt >> evidence.txt
./scripts/reboot-check.sh 2>&1 | tee reboot.txt || status=1
grep EVIDENCE reboot.txt >> evidence.txt
grep -E "EVIDENCE|BENCH" evidence.txt
if [ "$status" -ne 0 ]; then
    # Emulator crash buffer only; every input in these runs is synthetic.
    adb logcat -d -b crash | tail -200 | tee crash.txt
fi
exit $status
