#!/usr/bin/env bash
# Runs on a booted emulator: instrumentation tests, then the reboot check. Writes evidence.txt
# containing only synthetic benchmark and verification lines.
set -uo pipefail

adb shell getconf PAGE_SIZE | tr -d '\r' | sed 's/^/EVIDENCE page size /' > evidence.txt
adb logcat -G 16M
adb logcat -c
status=0
./gradlew connectedDebugAndroidTest || status=1
adb logcat -d -s TuckCueEvidence:I >> evidence.txt
./scripts/reboot-check.sh 2>&1 | tee reboot.txt || status=1
grep EVIDENCE reboot.txt >> evidence.txt
grep -E "EVIDENCE|BENCH" evidence.txt
exit $status
