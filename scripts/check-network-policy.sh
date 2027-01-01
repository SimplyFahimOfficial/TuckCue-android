#!/usr/bin/env bash
# Replaces the M0-M4 "no INTERNET permission" assertion. TuckCue may now network, but only through
# its policy, so this fails the build when any part of that boundary changes. Offline behaviour itself
# is asserted on a device by RetrievalTest.
set -euo pipefail
cd "$(dirname "$0")/.."
tools="$ANDROID_HOME/build-tools/36.0.0"
fail() {
    echo "::error::$1"
    exit 1
}

# Exactly these permissions: a new one has to be added here on purpose.
expected=$(sort <<'LIST'
android.permission.ACCESS_NETWORK_STATE
android.permission.FOREGROUND_SERVICE
android.permission.INTERNET
android.permission.POST_NOTIFICATIONS
android.permission.RECORD_AUDIO
android.permission.RECEIVE_BOOT_COMPLETED
android.permission.SCHEDULE_EXACT_ALARM
android.permission.USE_BIOMETRIC
android.permission.WAKE_LOCK
dev.tuckcue.app.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION
LIST
)
for apk in "$@"; do
    echo "$apk $(stat -c %s "$apk") bytes"
    actual=$("$tools/aapt2" dump permissions "$apk" | sed -n "s/^uses-permission: name='\([^']*\)'.*/\1/p" | sort)
    diff <(echo "$expected") <(echo "$actual") || fail "$apk requests a different set of permissions"
    manifest=$("$tools/aapt2" dump xmltree "$apk" --file AndroidManifest.xml)
    grep -q 'usesCleartextTraffic.*=false' <<<"$manifest" || fail "$apk allows clear-text traffic"
done

# Only these two files may open a connection; both ask the network policy first.
boundary=$(grep -rlE 'openConnection|OkHttpClient|java\.net\.Socket|HttpsURLConnection|DatagramSocket|WebView|DownloadManager' app/src/main/kotlin | sort)
allowed=$(printf '%s\n' app/src/main/kotlin/dev/tuckcue/app/analysis/AiProvider.kt app/src/main/kotlin/dev/tuckcue/app/network/SourceClient.kt)
[ "$boundary" = "$allowed" ] || fail "networking outside the two clients: $boundary"
# Every client that is handed the transport must get the gated one.
online=app/src/main/kotlin/dev/tuckcue/app/Online.kt
grep -q 'GatedTransport(transport)' "$online" || fail "the AI clients are no longer gated"
ungated=$(grep -nw transport "$online" | grep -vE 'GatedTransport\(transport\)|transport: HttpTransport|^[0-9]+: *(\*|//|import )' || true)
[ -z "$ungated" ] || fail "an AI client gets the transport without the gate: $ungated"

# No analytics, advertising or tracking libraries in what ships.
libraries=$(./gradlew -q :app:dependencies --configuration releaseRuntimeClasspath)
if grep -iE 'firebase|crashlytics|play-services|analytics|sentry|amplitude|mixpanel|appsflyer|adjust\.sdk|posthog|matomo|facebook|admob' <<<"$libraries"; then
    fail "a tracking or advertising library is in the release"
fi
echo "network policy checks passed"
