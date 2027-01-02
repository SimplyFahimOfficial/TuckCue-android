#!/usr/bin/env bash
# Fails if a tracked file holds something shaped like a credential, or is a signing key.
set -euo pipefail
cd "$(dirname "$0")/.."

# Real key shapes only: the synthetic ones in tests have underscores or are too short.
patterns='AKIA[0-9A-Z]{16}|-----BEGIN [A-Z ]*PRIVATE KEY-----|gsk_[A-Za-z0-9]{40,}|sk-(proj-)?[A-Za-z0-9]{32,}'
patterns+='|gh[pousr]_[A-Za-z0-9]{36}|github_pat_[A-Za-z0-9_]{60,}|AIza[0-9A-Za-z_-]{35}|xox[baprs]-[0-9A-Za-z-]{20,}'

printf 'AKIA%016d\ngsk_%040d\n' 0 0 | grep -cE -e "$patterns" | grep -qx 2 || { echo "the secret scan cannot find its own samples" >&2; exit 1; }

# Names and line numbers only, so a finding is not copied into the log.
found=$(git grep -nIE -e "$patterns" | cut -d: -f1,2 || true)
keys=$(git ls-files -- '*.jks' '*.keystore' '*.p12' '*.pfx' '*.pem' '*.key')
if [ -n "$found$keys" ]; then
    printf 'Possible secrets:\n%s\n%s\n' "$found" "$keys" >&2
    exit 1
fi
echo "No secrets found in tracked files."
