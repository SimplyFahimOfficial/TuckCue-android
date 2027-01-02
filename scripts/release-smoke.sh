#!/usr/bin/env bash
# Installs the R8-shrunk release build (signed with a throwaway key) and drives it through the screen:
# sharing, OCR, PDF reading, search, reminder, encrypted backup, restore into a wiped app, and the
# restored reminder's notification with its Snooze and Done buttons. Missing keep rules fail here.
set -euo pipefail
. "$(dirname "$0")/disposable-device.sh"

APP=dev.tuckcue.app
tools="$ANDROID_HOME/build-tools/36.0.0"
work=$(mktemp -d)
# Every file this run creates on the device has this run's name and is listed in $work/created.
run="tuckcue-smoke-$(date +%s)-$RANDOM"
dir="/sdcard/Download/$run"
: > "$work/created"
created() { echo "$1" >> "$work/created"; }
# Backups anywhere in shared storage, as "sha256  path" lines. Read only.
backups() {
    # The trailing slash makes find enter /sdcard, which is a symlink.
    adb shell "find /sdcard/ -name '*.tcbk' -type f 2>/dev/null | while read -r f; do sha256sum \"\$f\"; done" |
        tr -d '\r' | sed 's#/sdcard//#/sdcard/#' | sort
}
ui() { python3 scripts/ui.py "$@"; }
say() { echo "EVIDENCE release smoke: $*"; }

cleanup() {
    status=$?
    if [ "$status" -ne 0 ]; then
        adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
        adb shell cat /sdcard/ui.xml | grep -o 'text="[^"]\+"' | head -40 || true
    fi
    adb shell settings put global auto_time 1 >/dev/null 2>&1 || true
    for ime in $(cat "$work/keyboards" 2>/dev/null); do adb shell ime enable "$ime" >/dev/null 2>&1 || true; done
    # Exact paths this run created, never a pattern.
    while read -r path; do
        [ -n "$path" ] && adb shell "rm -f -- \"$path\"" < /dev/null >/dev/null 2>&1 || true
    done < "$work/created"
    adb shell "rmdir -- \"$dir\"" >/dev/null 2>&1 || true
    # The throwaway signature would block later debug installs.
    adb uninstall "$APP" >/dev/null 2>&1 || true
    rm -rf "$work"
    exit "$status"
}
trap cleanup EXIT

allow_alerts() {
    # Both only exist on newer releases.
    adb shell pm grant "$APP" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
    adb shell appops set "$APP" SCHEDULE_EXACT_ALARM allow >/dev/null 2>&1 || true
}
open_app() {
    adb shell am force-stop "$APP"
    adb shell am start -W -n "$APP/.MainActivity" >/dev/null
}
# Puts a file in this run's directory and prints its MediaStore URI.
publish() { # local-path name
    adb shell mkdir -p "$dir"
    [ -z "$1" ] || adb push "$1" "$dir/$2" >/dev/null
    created "$dir/$2"
    adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file://$dir/$2" >/dev/null
    adb shell content call --uri content://media --method scan_file --arg "$dir/$2" >/dev/null 2>&1 || true
    sleep 5
    local id
    # Matched by path: Android 9 leaves the display name of a document empty.
    id=$(adb shell content query --uri content://media/external/file --projection _id:_data |
        grep "/$2\s*$" | sed -n 's/.*_id=\([0-9]*\).*/\1/p' | head -1)
    [ -n "$id" ] || { echo "MediaStore does not list $2" >&2; return 1; }
    echo "content://media/external/file/$id"
}
share_file() { # uri mime
    # `am` grants the data URI, not EXTRA_STREAM, so the same URI is passed as both.
    adb shell am start -W -a android.intent.action.SEND -d "$1" -t "$2" -n "$APP/.capture.ShareActivity" \
        --eu android.intent.extra.STREAM "$1" --grant-read-uri-permission >/dev/null
    ui wait 'Done' 90
    ui tap 'Done'
}
# The second status line must drop out, so the check cannot pass on the unfiltered list. Status
# lines are used because a document's title depends on what the Android release reports.
search_finds() { # word expected-status excluded-status
    open_app
    ui tap 'Library'
    ui wait "$3"
    ui tap 'Search'
    adb shell input text "$1"
    # A focused Compose field blinks its cursor, which keeps uiautomator from dumping the screen.
    adb shell input keyevent KEYCODE_TAB
    ui gone "$3"
    ui wait "$2"
}

./gradlew -q :app:assembleRelease -PreleaseAbi=x86_64
keytool -genkeypair -keystore "$work/smoke.jks" -storepass smokepass -keypass smokepass -alias smoke \
    -keyalg RSA -keysize 2048 -validity 2 -dname CN=smoke >/dev/null 2>&1
"$tools/apksigner" sign --ks "$work/smoke.jks" --ks-pass pass:smokepass --out "$work/smoke.apk" \
    app/build/outputs/apk/release/app-release-unsigned.apk

# Typed passphrases need no keyboard covering the dialogs; the keyboards come back at the end.
adb shell ime list -s | tr -d '\r' > "$work/keyboards"
for ime in $(cat "$work/keyboards"); do adb shell ime disable "$ime" >/dev/null; done
# The reboot check leaves the screen off.
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard >/dev/null 2>&1 || true
adb uninstall "$APP" >/dev/null 2>&1 || true
# Stand-ins for backups the owner already has, one under the name the export will suggest, so the
# check below proves the export neither deletes nor overwrites any of them.
today=$(adb shell date +%Y-%m-%d | tr -d '\r')
for decoy in "/sdcard/Download/tuckcue-$today.tcbk" "/sdcard/Download/$run-existing.tcbk"; do
    if adb shell "[ -e \"$decoy\" ]"; then continue; fi
    adb shell "echo 'not a backup: $run' > \"$decoy\""
    created "$decoy"
done
backups > "$work/before"
adb install -r "$work/smoke.apk" >/dev/null
allow_alerts
adb logcat -c

open_app
# The first-launch screen of a fresh install.
ui tap 'Skip'
adb shell am start -W -a android.intent.action.SEND -t text/plain -n "$APP/.capture.ShareActivity" \
    --es android.intent.extra.TEXT "SMOKETEXT" >/dev/null
ui wait 'Done' 90
ui tap 'Done'

# A screenshot of the running app, shared back: only OCR can connect it to the word on screen.
adb shell mkdir -p "$dir"
adb shell screencap -p "$dir/$run.png"
uri=$(publish '' "$run.png")
share_file "$uri" image/png

python3 - "$work/smoke.pdf" <<'PY'
import sys
stream = b"BT /F1 48 Tf 60 700 Td (QUARTZLANTERN invoice) Tj ET"
objects = [
    b"<< /Type /Catalog /Pages 2 0 R >>",
    b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
    b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>",
    b"<< /Length %d >>\nstream\n%s\nendstream" % (len(stream), stream),
    b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
]
pdf, offsets = b"%PDF-1.4\n", []
for number, body in enumerate(objects, 1):
    offsets.append(len(pdf))
    pdf += b"%d 0 obj\n%s\nendobj\n" % (number, body)
start = len(pdf)
pdf += b"xref\n0 %d\n0000000000 65535 f \n" % (len(objects) + 1)
pdf += b"".join(b"%010d 00000 n \n" % offset for offset in offsets)
pdf += b"trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n" % (len(objects) + 1, start)
open(sys.argv[1], "wb").write(pdf)
PY
uri=$(publish "$work/smoke.pdf" "$run.pdf")
share_file "$uri" application/pdf

search_finds SMOKETEXT 'Image · ready' 'PDF · ready'
say "the screenshot was found by a word read from it"
search_finds QUARTZLANTERN 'PDF · ready' 'Image · ready'
say "the PDF was found by a word read from it"

# A reminder for tomorrow 09:00, the pickers' default.
open_app
ui tap 'SMOKETEXT'
ui tap 'Add reminder'
ui tap 'OK'
ui tap 'OK'
# The reminder can be below the fold, and only a tap scrolls to it; tapping the line does nothing.
ui tap '.* none · scheduled'
say "reminder confirmed"

open_app
ui tap 'Settings'
ui tap 'Export encrypted backup'
ui form smokepass123 'Export' 'Passphrase' 2
ui tap 'Save'
# The snackbar can be gone before the next look, so wait for the line that stays.
ui wait 'Last encrypted backup: .*' 180
say "encrypted backup written"
# The new backup is the one file that was not there before.
new=$(comm -13 <(cut -d' ' -f3- "$work/before" | sort) <(backups | cut -d' ' -f3- | sort))
[ "$(printf '%s\n' "$new" | grep -c .)" -eq 1 ] || { echo "expected one new backup, found: $new" >&2; exit 1; }
created "$new"
say "backup saved as $(basename "$new")"

# Wiping the app removes the database, the files and the Keystore keys, as a reinstall would.
adb shell pm clear "$APP" >/dev/null
allow_alerts
open_app
ui tap 'Skip'
ui wait 'Nothing saved yet\.'
ui tap 'Settings'
ui tap 'Restore backup'
ui tap "$(python3 -c 'import re,sys; print(re.escape(sys.argv[1]))' "$(basename "$new")").*" 90
ui form smokepass123 'Restore' 'Passphrase' 1
ui wait 'Restored 3\. 0 already present\.' 180
say "restored 3 items into a wiped app"
search_finds QUARTZLANTERN 'PDF · ready' 'Image · ready'

# Emulator figures for comparison between builds, not a phone's.
starts=()
for _ in 1 2 3 4 5; do
    adb shell am force-stop "$APP"
    sleep 2
    starts+=("$(adb shell am start -W -n "$APP/.MainActivity" | tr -d '\r' | sed -n 's/^TotalTime: //p')")
done
say "cold start of the release build in ms: ${starts[*]}"
sleep 5
say "memory after start: $(adb shell dumpsys meminfo "$APP" | grep -m1 -E '^ +TOTAL' | tr -s ' ')"

# Retrieval in the shrunk build, against the reserved documentation domain. The state is recorded, not
# required, because it depends on the runner's network; a missing keep rule would show as a crash.
open_app
ui tap 'Settings'
ui tap 'Intelligence settings'
ui tap 'Local analysis'
adb shell am start -W -a android.intent.action.SEND -t text/plain -n "$APP/.capture.ShareActivity" \
    --es android.intent.extra.TEXT "https://example.com/" >/dev/null
ui wait 'Done' 90
ui tap 'Done'
sleep 30
open_app
ui tap 'Library'
ui wait 'Link · .*'
state=$(adb shell cat /sdcard/ui.xml | grep -o 'text="Link · [^"]*"' | head -1 || true)
say "retrieval in the release build: ${state:-unknown}"

# Move the clock to just before the restored reminder. Needs a rootable emulator image.
adb root >/dev/null
adb wait-for-device
adb shell settings put global auto_time 0
set_clock() { # python expression for the device time to set, given `now`
    local target
    target=$(python3 -c "
import datetime as d
now = d.datetime.strptime('$(adb shell date +%Y%m%d%H%M%S | tr -d '\r')', '%Y%m%d%H%M%S')
print(($1).strftime('%m%d%H%M%Y.%S'))")
    adb shell date "$target" >/dev/null
    adb shell am broadcast -a android.intent.action.TIME_SET >/dev/null 2>&1 || true
}
posted() {
    local out
    out=$(adb shell dumpsys notification --noredact)
    grep -q 'TuckCue reminder' <<<"$out" && grep -q SMOKETEXT <<<"$out"
}
wait_posted() {
    for _ in $(seq 45); do
        posted && return 0
        sleep 2
    done
    echo "no reminder notification appeared" >&2
    return 1
}
press() { # button label
    adb shell cmd statusbar expand-notifications
    sleep 3
    ui tap "$1" 30
    adb shell cmd statusbar collapse
}

set_clock "(now + d.timedelta(days=1)).replace(hour=8, minute=59, second=40)"
wait_posted
say "restored reminder delivered"
press 'Snooze 10 min'
for _ in $(seq 15); do posted || break; sleep 2; done
# `set -e` ignores a negated command, so the failure is explicit.
if posted; then
    echo "Snooze left the alert showing" >&2
    exit 1
fi
say "Snooze dismissed the alert"
set_clock "now + d.timedelta(minutes=11)"
wait_posted
say "snoozed reminder delivered again"
press 'Done'
open_app
ui tap 'SMOKETEXT'
# The reminder can be below the fold, and only a tap scrolls to it; tapping the line does nothing.
ui tap '.* none · done'
say "Done completed the reminder"

# Every backup that existed before the run is still there, byte for byte.
missing=$(comm -23 "$work/before" <(backups))
if [ -n "$missing" ]; then
    echo "existing backups were changed or removed: $missing" >&2
    exit 1
fi
say "$(grep -c . "$work/before") existing backup(s) untouched"

fatal=$(adb logcat -d -b crash | grep -c "$APP" || true)
say "crash lines=$fatal"
if [ "$fatal" -ne 0 ]; then
    exit 1
fi
