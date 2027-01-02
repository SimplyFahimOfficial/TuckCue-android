# Working on TuckCue

Read [the roadmap](docs/ROADMAP.md) and the relevant sections of [the product plan](docs/MASTER_PLAN.md) before changing a feature. [docs/M0_FEASIBILITY.md](docs/M0_FEASIBILITY.md) records the technical decisions and open checks; [docs/M1_M2_REPORT.md](docs/M1_M2_REPORT.md) records what M1 and M2 added and [docs/M3_M4_REPORT.md](docs/M3_M4_REPORT.md) what M3 and M4 added and [docs/M5_M6_REPORT.md](docs/M5_M6_REPORT.md) what M5 and M6 added and [docs/M7_M10_REPORT.md](docs/M7_M10_REPORT.md) what M7 to M10 added. Start with the requested milestone and preserve unrelated work.

## Product decisions

- Use Kotlin and Jetpack Compose. Keep application ID and namespace at `dev.tuckcue.app`.
- Design for one person. No accounts for local use, community features, ads or artificial limits.
- Save the original before analysis. Search and confirmed reminders must work offline.
- Respect user edits, item revisions and deletion. Confirm suggested actions before scheduling.
- Follow [privacy](docs/PRIVACY.md) and [provider](docs/AI_PROVIDERS.md) policies. Never silently switch providers or enable paid usage.
- Only `network/SourceClient.kt` and the provider transport may open connections, behind `network/NetworkPolicy.kt`; `scripts/check-network-policy.sh` enforces it.

## Public repository

Use synthetic fixtures. Never commit personal captures, API tokens, signing keys, raw prompts, logs or exports. Inspect staged files and CI artifacts. Keep provider integrations mocked in automated tests. Use only original or appropriately licensed assets.

## Verification

Check documentation links for docs-only changes. For code changes run `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`; CI also runs instrumentation tests on emulators. Add migration coverage for schema changes and regression tests for failed saves, consent and retries. Distinguish automated checks from real device testing. Report anything untested and update milestone status only with evidence.
