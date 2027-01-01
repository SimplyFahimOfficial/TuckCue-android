# TuckCue roadmap

**Current stage** · M1 to M10 implemented, M0 still open. None of M1 to M10 has run on a phone, no live provider call has been made and no signed release exists. Details are in the [M0 report](M0_FEASIBILITY.md), the [M1/M2 report](M1_M2_REPORT.md), the [M3/M4 report](M3_M4_REPORT.md), the [M5/M6 report](M5_M6_REPORT.md) and the [M7–M10 report](M7_M10_REPORT.md).

| Milestone | State |
|---|---|
| M0 | Open: phone and live-provider checks below |
| M1 | Implemented, emulator-checked. Real biometric prompt and a release signed with the owner's key are pending |
| M2 | Implemented, emulator-checked. Real shares, pickers and a full phone disk are pending |
| M3 | Implemented, emulator-checked. OCR on real screenshots is pending |
| M4 | Implemented, emulator-checked. Alerts on a phone are pending |
| M5 | Implemented, checked with mock servers and emulators. Real websites, YouTube and social links on a phone are pending |
| M6 | Implemented, checked with mocked providers. Live Cloudflare and Groq calls are pending |
| M7 | Implemented, checked with mocked providers and emulators. Live vision and transcription, and recording, camera and video on a phone, are pending |
| M8 | Implemented, emulator-checked. Live catalog lookups and maps on a phone are pending |
| M9 | Implemented, emulator-checked. No semantic pack (measured recall below). Notifications, widget and shortcuts on a phone are pending |
| M10 | Partly done: backup, restore, upgrade, accessibility and performance checks on emulators. The signed release, TalkBack, and phone measurements are pending |

| M0 exit check | State |
|---|---|
| Real shares from Instagram, YouTube and a browser | Pending, needs the owner's phone |
| OCR in three scripts | Partial: synthetic text only |
| Encrypted Room and FTS compatibility | Done on emulators: Room 3, SQLCipher, FTS5 |
| Cloudflare and Groq limits and retention settings | Partial: documentation checked and mocks tested; live calls and account settings need credentials |
| Alarm delivery after reboot | Partial: emulator; phone pending |
| Record failures and fallback choices | Done in the report |

## Build and release sequence

Treat each row as a demonstrable milestone. Keep related code, migrations and tests together. Use small reviewable changes within a milestone when needed. Do not build all screens before proving the capture, search and reminder paths.

| Order | Deliverable | Exit test |
|---|---|---|
| M0 | Feasibility checks and decision log | Test real shares from Instagram, YouTube and browser, OCR in three scripts, encrypted Room/FTS compatibility, Cloudflare and Groq limits and retention settings, reboot alarm delivery. Record failures and fallback choices |
| M1 | Kotlin project, local storage, app lock, basic recovery and privacy boundaries | Offline note survives process death. No credential in build or log. Restore a small encrypted sample |
| M2 | Share target, quick save, note editor, tasks, folders, collections and attachments | Share a link, edit a note and attach two screenshots. Reopen offline. Simulate full storage and revoked URI |
| M3 | Local extraction, OCR, indexing, filters and duplicate handling | Find content inside a note, task and screenshot. Edit, delete and rebuild without stale hits |
| M4 | Suggested actions, task inbox, recurring alerts, calendar and daily briefing | Confirm a deadline, snooze, restart, receive one alert, complete and cancel the next stale occurrence |
| M5 | Public link retrieval, article parsing, structured recipes, source adapters and batch import | Reproduce the failed website and YouTube paths without losing the original. Show link-only state accurately |
| M6 | Cloud settings, privacy preview, provider credentials, queue and text extraction | Run approved public text. Prove private records stay local. Test 429, invalid key, invalid JSON, revoked consent and offline retry |
| M7 | Screenshot vision, audio, selected video frames, PDFs and voice notes | Repeat the film screenshot and recipe examples, show evidence, partial coverage, correction and quota impact |
| M8 | Typed library, knowledge links, catalog lookups and personal planning | Build a grocery list, map a confirmed place, track a film, make a study card and open every source |
| M9 | Assistant, optional semantic pack, multilingual improvements, personal resurfacing and shortcuts | Evaluate a fixed question set, verify citations, exclude private context and compare retrieval with and without the pack |
| M10 | Full export and restore, accessibility, performance, privacy review and signed personal release | Clean reinstall and upgrade tests pass. Verify measured size, background behaviour and network traffic on the phone |

**First usable release after milestone 4.** Real offline capture, searchable notes, screenshots and tasks, confirmed notifications, local recovery. **First cloud release after milestone 6.** Text analysis for approved sources. **Full personal release after milestone 10.** No paid dependency. Optional features that fail quality tests can remain disabled with their limits documented.

For a solo developer, budget roughly 4–7 focused development weeks for the offline release and 12–22 weeks total for the broader scope. This is a planning estimate, including integration and device testing, with no existing project assumed. Re-estimate after milestone 0. Source availability, rich editing, media processing and multilingual accuracy create the most uncertainty. If time is short, defer semantic packs, location triggers, offline regional maps, custom layouts and advanced study features first.

### First engineering session

1. Initialize the native Android project in this repository with `dev.tuckcue.app` (done). Keep the release signing key and its backup outside Git (M1; no key exists yet).
2. Build an incoming-share inspector that displays only payload type and available fields locally. Test the owner's normal share paths. No payload logs or uploads.
3. Prove one complete vertical workflow with a note, a screenshot and a URL. Save, index, query, confirm a reminder, reboot and recover from backup.
4. Compare at least ten mixed-language OCR samples per requested script. Record missing or incorrect dates. If accuracy is weak, require corrections rather than silently scheduling.
5. Test cloud setup only with synthetic or explicitly approved public examples. Measure tokens, image cost, latency and rate-limit handling. Save no secrets in fixtures.
6. Record the accepted implementation choices, measured limits and blockers before expanding into more categories.

## Release checks

Use synthetic fixtures in automated tests. Keep the owner's real screenshots and recordings out of source control and CI. CI should run compilation, lint, unit tests, migration tests and release checks. Use an emulator for integration and the actual phone for share targets, OEM behaviour, performance, notifications, camera and file pickers. No cloud credential required for ordinary CI.

| Area | Required finding before a personal release |
|---|---|
| Durability | Acknowledged saves survive process death, lost network, invalid responses and duplicate retries. Failed file copies show a clear failure |
| Privacy | Controlled network inspection shows no app traffic in offline mode and no private payload to AI, previews, catalogs, analytics or logs. Rescind permission during a queued upload |
| Safety of generated actions | Web prompt injection, fabricated dates and stale responses cannot trigger actions. Generated values never replace manual corrections |
| Search | At 10,000 synthetic records aim for warm p95 under 250 ms for ordinary local searches. Test multilingual exact matches, dates, amount filtering, archive and trash |
| Capture | Aim for p95 under 500 ms to acknowledge short text or link saves on the target phone. Measure file copying separately |
| Reminder delivery | Test denial, permission revocation, notification channels, reboot, time changes, midnight, recurrence, snooze, duplicates, device idle and force-stop recovery |
| Costs | Exhaust a simulated daily allowance. Verify local search, capture and alerts keep working. Confirm no billable fallback or hidden model switching |
| Recovery | Restore on clean install without original Keystore. Compare item counts, attachment digests, links, due dates and search results. Test corrupt archive and interrupted migration |
| Battery and accessibility | No always-running AI service, repeated polling or stuck wake locks. Test font scaling, TalkBack, reduced motion and offline errors |
| Accuracy | Maintain a labelled set of notes, screenshots, tasks, receipts, posts and articles. Report extraction accuracy and missed suggestions by language and input type. Zero unconfirmed AI alarms |

Keep a signed personal APK, release notes, schema version and backup instructions. Before upgrades export a recoverable archive. Roll back using a compatible database or restored backup. Never downgrade a live database blindly.

## Reference links and decisions to revisit

- [Receive shared data](https://developer.android.com/training/sharing/receive), [Room entities and full-text search](https://developer.android.com/training/data-storage/room/defining-data), [WorkManager](https://developer.android.com/develop/background-work/background-tasks/persistent) and [Android alarms](https://developer.android.com/develop/background-work/services/alarms/schedule).
- [Notifications](https://developer.android.com/develop/ui/views/notifications/notification-permission), [Android Keystore](https://developer.android.com/privacy-and-security/keystore) and [Android backup controls](https://developer.android.com/identity/data/autobackup).
- [Cloudflare Workers AI pricing](https://developers.cloudflare.com/workers-ai/platform/pricing/) and [data usage](https://developers.cloudflare.com/workers-ai/platform/data-usage/).
- [Groq data controls](https://console.groq.com/docs/your-data), [published limits](https://console.groq.com/docs/rate-limits), [account limits](https://console.groq.com/settings/limits) and [vision](https://console.groq.com/docs/vision). Recheck before activation and model changes.
- [Tesseract language files](https://github.com/tesseract-ocr/tessdata_fast), [YouTube caption permissions](https://developers.google.com/youtube/v3/docs/captions/download), [TMDB attribution](https://developer.themoviedb.org/docs/faq) and [OpenStreetMap tile policy](https://operations.osmfoundation.org/policies/tiles/). Use offline map data whose licence and distribution terms permit the intended use.

The plan assumes one Android owner, no continuous cloud backup and no paid account. Real account quotas, phone benchmarks, notification delivery on a phone, recognition quality on real images and individual source coverage still require testing. CI builds a debug APK and no signed release, because no signing secrets exist; no provider has been configured.
