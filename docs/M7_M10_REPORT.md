# M7 to M10 report

TuckCue 0.5.0 (version code 5). **Nothing here comes from a physical phone, no live AI provider call has been made, and no signed APK exists.**

Details per milestone: [M7](M7_NOTES.md), [M8](M8_NOTES.md), [M9](M9_NOTES.md). M10 is covered below.

## Coverage, M0 to M10

| Milestone | Implemented | Outstanding |
|---|---|---|
| M0 feasibility | Encrypted Room and FTS5, OCR comparison, reboot delivery on emulators | Real shares, OCR on real images, live provider limits, phone alarms |
| M1 storage and lock | Done | Real biometric prompt; release signed with the owner's key |
| M2 capture and organisation | Done | Real share sheet, pickers, a full phone disk |
| M3 extraction and search | Done | OCR on real screenshots |
| M4 tasks and reminders | Done | Alerts on a phone, including after force-stop and in Doze |
| M5 retrieval and import | Done | Real websites, YouTube and social links on a phone |
| M6 cloud text analysis | Done | Live Cloudflare and Groq calls |
| M7 multimedia | Pictures and areas, recording, playback, audio import, transcription, video frames (one or six) and sound track, PDF pages and search, EPUB and XLSX, review-before-send | Live vision and transcription; recording, camera, video and audio focus on a phone. Long recordings are not split. PDF reading stops at 200 pages and AI analysis uses the first 20 |
| M8 knowledge and planning | Typed entries, links, smart collections, grocery lists, study cards, tracking, plans, maps, catalog lookup | Plans cannot be renamed; Wikidata also returns non-films; ingredient units are English; tracking is a status, not page or episode progress |
| M9 assistant and resurfacing | Local questions in English, Hindi and Bengali, source links, follow-ups, summaries, consented cloud answers, resurfacing, shortcuts, widget | No semantic pack: measured recall 37 of 46, and 0 of 6 for conceptual queries. Free phrasing is often misread |
| M10 hardening | Backup and restore of all data, upgrades from schema 1 to 7, privacy review, accessibility fixes, search and startup figures, screenshots | Signed release; TalkBack; 2.0x font; frame, memory-over-time and battery measurements; anything on a phone |

## UI

A1 colours (Forest `#064E3B`, Ivory `#FFF7E6`, Lime `#C6F66B`) in light and dark. Predictive back, Compose motion that follows the system animation setting, haptics on swipe and long press. A navigation rail replaces the bottom bar from 600 dp.

CI captures every main screen on API 36, including empty, offline, failed and loading states, 1.3x font and landscape, and checks one expected text per screen.

![Light](screenshots/m710-light.png)
![Dark](screenshots/m710-dark.png)
![Empty, failed, offline, large text, landscape](screenshots/m710-states.png)

## Performance

Emulator figures from CI, for comparison between builds. They are not a phone's.

| Measure | API 28 | API 36, 16 KB pages |
|---|---|---|
| Search p95, 10,000 records (11 query kinds), [run 53130007593](https://github.com/SimplyFahimOfficial/TuckCue-android/actions/runs/53130007593) | at most 119 ms | at most 235 ms |
| Rebuild the index for 10,000 records, same run | 6.2 s | 11.9 s |
| Cold start of the release build, median of 5, same run | 0.90 s | 1.51 s |
| Memory after start (PSS), same run | 28 MB | 32 MB |

The API 36 runner varies: an earlier run on this branch measured at most 151 ms and about 1.0 s. The test fails above 750 ms; the product target is 250 ms. Release APK (unsigned) 21.1 MB, debug APK 73.5 MB.

Not measured: frame timing, recomposition, memory over time, battery, and Ask at 10,000 records.

## Privacy and cost audit

Every path that can send something:

| Path | When | What leaves | Mode needed |
|---|---|---|---|
| Page retrieval and preview pictures | A saved public link | The address | Local analysis or Protected cloud |
| Catalog lookup | A tap, after seeing the words | Those words, to openlibrary.org or www.wikidata.org | Not Offline |
| Text analysis | Approved on the review screen, or consented automatic analysis of public pages | The shown text, to the one chosen provider | Protected cloud |
| Recording or picture | Approved one at a time | The shown recording, picture, crop or frame | Protected cloud |
| Cloud answer in Ask | Preview, then Send | Redacted question and ticked excerpts | Protected cloud |
| Connection test | A tap | A synthetic sentence | Protected cloud |

There is no analytics, advertising or tracking library, and CI fails if one appears, if a permission changes, if another file opens a connection or if an AI client is not gated. The daily budgets are TuckCue's own counts. **On Cloudflare's Workers Paid plan, use above the free allowance is billed**; stay on the free plan. See [AI providers](AI_PROVIDERS.md).

## Reviews

Six independent reviews ran on this branch: privacy and network; database, concurrency and recovery; Android lifecycle and background; AI accuracy, media and search; UI, accessibility and performance; roadmap completeness and test quality. Their material findings were fixed, most with a regression test. The ones that could lose or expose data:

| Finding | Fix |
|---|---|
| Merging two items with typed details dropped one set | Merge is refused when they differ |
| A recording or photo was deleted when saving it failed | Kept in app storage and retried; listed in Settings |
| "Remove" deleted an attachment in one tap | Asks first |
| Imported recordings were sent with embedded tags | MP4 and AAC are rewritten, MP3 tags stripped; other formats say tags are sent |
| "Recipes without onion" searched for onion | Excluded words are removed from results |
| A bank "Cr" suffix was read as crore | Read as credit when written to the paisa or beside account words |

Fresh reviewers then checked the corrective commits in three rounds and found regressions in the fixes, among them private excerpts keeping bare links and exclusions swallowing the words after them. Those were fixed too. **The last of those fixes (`bbf7014`) has had tests but no further independent review.**

The pull request's bot reviewers (heydeer and greptile) raised further findings. Each has a reply naming its fix. The gateway used for this work blocks GraphQL, so threads could not be marked resolved.

## Tests

- JVM: 181 passed, 2 live-provider tests skipped.
- Instrumentation, lint, network-boundary check, process death, reboot in forced Doze and the release smoke test run in CI on API 28 and 36. The counts and result for the head commit are in the pull request description.
- Share sheet tests crash the system server of the software emulator used in development; they pass in CI.

Without automated tests: recording, camera hand-off, video playback, audio focus and headphone removal, the briefing's lock timing, the media screen's selected file, and the media queue's budget recheck.

## Free-tier setup

1. **Cloudflare:** Workers AI → *Use REST API* → create a Workers AI token and copy the account ID. Stay on Workers Free.
2. **Groq:** create an API key, turn on Zero Data Retention under Data Controls, and stay on the Free plan. Pictures are not offered with Groq.
3. **In TuckCue:** Settings → Intelligence settings → Protected cloud → choose the provider → *Save key* → *Test with a synthetic sentence*.

## Still to check on a phone

- Share from Instagram, YouTube and a browser; pick and photograph files.
- Record, play, pause, unplug headphones, take a call during playback; play a video and read frames.
- Reminders and the daily briefing after reboot and overnight; app lock with a real fingerprint; widget and shortcuts.
- TalkBack on the main screens, and the largest font size.
- A network capture in Offline mode.
- Speed with your own library, and battery over a few days.
- Back up, uninstall, reinstall, restore.

With your own keys and synthetic content only: one text analysis and one transcription with each provider, one picture reading with Cloudflare, and one cloud answer. Note the token counts and whether Cloudflare's prompted JSON is accepted.
