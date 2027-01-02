# M5 and M6 report

TuckCue 0.4.0 (version code 4), branched from `main` at `fc1205b`. **No result here comes from a physical phone, and no live AI provider call has been made.**

## Audit

- `main` is `fc1205b`, the merge of #3. PRs #1, #2 and #3 are merged.
- [Post-merge CI](https://github.com/SimplyFahimOfficial/TuckCue-android/actions/runs/52993124439) passed: unit tests, lint, API 28, API 36 and the signing job.
- **No signed APK exists.** The signing job passes without producing one, because the repository has none of the `TUCKCUE_*` secrets. The wiring is unchanged; see [release signing](RELEASE_SIGNING.md).
- Reused: the provider client, `Policy`, the response validator, encrypted database, Keystore vault, search, reminders, backup and the Markdown-free UI components. The M0 HTML extractor in test sources became `sources/WebExtractor`.

## Requirement coverage

"Tested" means automated tests with synthetic data, mock servers or fake providers.

| Requirement | Where | State |
|---|---|---|
| Offline, Local analysis and Protected cloud modes; offline by default | `network/NetworkPolicy`, Intelligence settings | Tested |
| One policy for pages, redirects, images, retries, background work and AI | `SourceClient`, `GatedTransport` | Tested. CI fails if another file opens connections |
| HTTPS, address checks, bounded redirects, size, decompression, time, cancellation | `network/` | Tested against a local server |
| Separate clients for sources and providers; no credential forwarding | OkHttp for pages, `HttpURLConnection` for AI, redirects refused for AI | Tested |
| No automatic fetch of signed, sensitive or private links | `UrlRules` | Tested. A heuristic |
| Titles, descriptions, canonical URL, Open Graph, JSON-LD, article, author, date, reading time, image | `WebExtractor` | Tested on synthetic pages |
| Structured recipes | JSON-LD ingredients, steps, servings, time | Tested |
| YouTube and social metadata | oEmbed for YouTube and TikTok; Open Graph elsewhere; login walls reported | Parsing tested. Real sites untested apart from a YouTube response shape check |
| Link states, nothing invented, original kept | `LinkState`, `Retriever` | Tested |
| Offline reading, refresh, retry, remove downloaded content | Reader screen, link card | Tested at repository level; screens in screenshots only |
| Batch import: pasted, text, bookmark HTML; preview, selection, duplicates, progress, pause, cancel, retry, report, folders | `sources/BatchImport`, Import screen | Tested. The file picker and screen controls are not driven |
| Imports never sent to AI automatically | `AiQueue.considerAuto` | Tested |
| Provider, keys, model, synthetic test, explanations, categories, automatic switch, Wi-Fi only, local only, usage, clear, revoke, remove | Intelligence settings | Logic tested; the screen is not driven |
| Keys Keystore-encrypted, never in database, logs or backups | `network/Credentials` | Tested on the emulator |
| Titles, summaries, language, category, tags, key points, people, places, organizations, dates, amounts, products, tasks, reminders, recipe details, evidence, unresolved | Response contract version 2 | Validation tested; model quality untested |
| Traceable facts, type, length, date, currency and number checks | `ResponseValidator` | Tested |
| Untrusted content cannot act | Facts are data; tasks and reminders need a tap and pickers | Tested with an injected page |
| User edits kept; local, AI and confirmed data distinct | Separate AI panel, "Use this title", "Add these tags" | Tested for title, body and own tags |
| Inherited privacy; private stays local; reviewed redacted excerpt | `AiQueue`, review screen | Tested |
| Redaction assistance | `Redactor` | Tested for the listed patterns only |
| Recheck before dispatch; cancel on change; discard stale replies | `AiQueue` | Tested |
| Budgets, estimates, rate limits, backoff with jitter, Retry-After, manual retry, offline recovery, invalid key, retired model, local cache | `AiQueue`, `Budget` | Tested with fake providers |
| Rich cards, reader, recipe view, AI summary, details, evidence, suggested actions, processing and privacy indicators, per-item menu, import and usage screens | `ui/` | Screenshots; not driven by UI tests |
| Room migration, backup compatibility, restore never transmits | Schema 5, backup format 4 | Tested |

Not done: chunking of long content, AI suggestions in the Tasks review inbox, facts and date filters from retrieved pages (their text is searchable).

## Data changes

- Room schema 6, auto-migrated from 4 through 5. Schema 6 adds a random `requestId` to `ai_jobs` and `sources`; requests queued by schema 5 get one during migration.
- Schema 5: column `items.linkState`; tables `sources`, `ai_jobs`, `ai_results`, `usage`, `import_batches`, `import_entries`. All inside the SQLCipher database. Preview pictures are in the encrypted attachment store.
- Backup format 4 adds retrieved text and AI results. It reads formats 1 to 3. **0.3.0 cannot restore a format 4 backup.** Keys, queued requests, import records and preview pictures are left out.
- A restore queues no retrieval and no AI request.

## Providers and cost

Verified capabilities, limits, retention, billing and deprecations with sources and dates are in [AI providers](AI_PROVIDERS.md). Both default to GPT-OSS 20B. The recurring cost is ₹0 on Cloudflare Workers Free or Groq Free. A Workers **Paid** account is billed beyond 10,000 neurons a day, which TuckCue cannot detect. At the assumed 2,000 input and 1,000 output tokens, the default 40 Cloudflare requests a day use about 2,500 neurons.

## Independent review

Two reviews in clean contexts, one on privacy, network and credentials and one on data loss, races and background work, reported these defects. All were fixed.

| Defect | Evidence before the fix |
|---|---|
| A shared link could be fetched and sent before the share sheet's Private switch was used | Read |
| A job cancelled or made private while dispatch was running could be written back and sent | Read |
| Password-reset, confirmation and hex-token links, and trailing-dot private hosts, were treated as ordinary | Reproduced |
| Settings screen could show the opposite of what was saved | Read in compiled code |
| Rotation or lock could restore removed lines in the review text and reselect unticked import links | Read |
| Merging duplicates could delete the only downloaded copy of a page | Read |
| A 429 without Retry-After retried every 15–45 s; a raised budget did not release held requests; approved requests waited behind a long retrieval queue | Read |
| A large paste in saved state, export holding every page in memory, and "Use this title" leaving the item unread until restart | Read |

Regression tests cover the share timing, the sensitive links and the merge. The screen and timing-window fixes have no test.

## Stabilization pass

Automated reviewers on the PR (heydeer, greptile) left 20 inline findings on `0d00a90`, and the follow-up reviews found more. Each was checked against the code. For each confirmed one, a deterministic test was written and run against the code **before** the fix. Races are made deterministic by holding the database's write transaction while the competing call starts, and by fixed clocks, so two requests are created in the same millisecond.

**Request identity.** Every AI request and every page request now carries a random `requestId` (schema 6). Retry, cancel, notes, giving up, keeping a reply and dropping a request all act only on the request they name, inside one transaction. A stale worker or a button left on screen cannot restore, overwrite or delete a newer request.

| Defect | Fix | Test (failed before the fix) |
|---|---|---|
| Retry could restore a request cancelled or revoked between its read and its write | Retry names the request and runs in one transaction | `retryRacingCancellationDoesNotRestoreTheJob`, `retryRacingConsentWithdrawalDoesNotRestoreTheJob` |
| A late reply could delete a replacement approved meanwhile and be kept in its place | Ownership by `requestId`, not timestamp | `anOldReplyAfterAReplacementApprovalNeitherWinsNorDeletesIt` |
| A reply was kept after the model changed | Reply discarded after a provider, model, key, consent or mode change | `aReplyFromAModelChangedMidRequestIsDiscarded` |
| Removing downloaded content or a file left an approved request holding that text | Both cancel the request; a result quoting a removed file goes too | `removingDownloadedContentOrAFileCancelsApprovedRequests`, `aResultIsRemovedWithTheWordsItCameFrom` |
| Connection test ignored budget and cooldown | Same checks, reserved atomically | `theSyntheticTestRespectsBudgetAndCooldown` |
| Budget reserved 1,000 output tokens for a 3,000-token allowance | Full allowance reserved; a request larger than a day's budget stops | `theBudgetReservesTheWholeOutputAllowance`, `aRequestLargerThanTheDailyBudgetStopsInsteadOfWaitingForever` |
| Spending was not counted if the worker died mid-request | Usage reserved before sending, settled after; timeouts keep the estimate | `spendingIsCountedEvenIfTheWorkerStopsMidRequest`, `aTimeoutOrUnreadableReplyStillCountsItsTokens` |
| Approved text over the limit was cut silently | Refused; the screen shows the count and disables Send | `anApprovedTextIsSentExactlyOrRefused` |
| A preview picture bypassed the sensitive-link check | Pictures never get the manual exemption | `previewImagesAreNeverLetPastTheSensitiveLinkCheck` |
| Picture and content were still fetched and written after trash or removal | One check before the page, every redirect, the picture and the write | `trashingWhileAPageLoadsStopsThePictureAndTheWrite`, `removingTheSourceWhileAPageLoadsStopsThePicture` |
| A refresh asked for during a fetch was swallowed by it | Page requests carry an identity | `aRefreshAskedForDuringAFetchIsNotSwallowedByIt` |
| Pausing an import let up to nine more pages start | Pause checked after the permit and per hop; paused requests stay queued | `pausingAnImportStopsPagesNotYetStarted` |
| A manual refresh of an imported link fell out of the import's Retry | Import requests found by their own id or their import record | `aManualRetryOfAnImportedLinkStaysPartOfTheImport` |
| A cancelled import's page could be picked up and skipped forever | Dropped; cancelled imports are not due | `aCancelledImportsQueuedPageIsDroppedNotSpunOn` |
| Merging lost the searchable AI summary | Summary, tags and AI revision move with the result | `mergingKeepsTheSearchableAiSummary` |
| Permanently deleted links stayed in import records | Deleted with the item | `deletingALinkForGoodRemovesItsImportRecord` |
| A date was kept if only its day number was quoted | Day, month and year must be stated | `AiProviderTest.aDateIsKeptOnlyWhenTheQuoteStatesTheWholeDate` |
| A cancelled AI request could still be opened | Checked on the network thread before connecting | Probe only: a reviewer's throwaway JVM test showed the request still going out after cancellation. No committed test |
| Private link notes could not form a reviewed excerpt | Notes option shown for private links and when nothing else can be sent | No UI test |
| A privacy test compared a constant with itself | Asserts the real title | — |
| A bulk import retry kept one link's manual permission, so a signed link could be fetched without being asked for | Bulk retries clear it | `aBulkImportRetryDoesNotInheritOneLinksManualPermission` |
| A quote cut out of a longer number ("5 January 2027" from "15 January 2027") counted as evidence | Quotes must not run into neighbouring digits in the source | `AiProviderTest.aDateIsKeptOnlyWhenTheQuoteStatesTheWholeDate` |

17 device tests failed on `0d00a90`. The four added after the second review failed on `da7f885`, and the two from the automated re-review failed on `31741d1`, each before its fix. `aStaleRetryOrCancelLeavesAReplacementAlone` needs the new API, so it cannot run on the old code.

## CI results

[Run 53051942755](https://github.com/SimplyFahimOfficial/TuckCue-android/actions/runs/53051942755), commit `836ecf7`, the last code change; later commits change only documentation. API 36 needed two reruns, both for infrastructure: first Maven Central answered HTTP 429 while dependencies downloaded, then the OCR benchmark module stalled in the emulator's graphics layer after all app tests had run. The third attempt passed.

| Check | Result |
|---|---|
| Unit tests | 98 run, no failures, 2 live-provider tests skipped |
| Android lint | No errors |
| Network boundary (`scripts/check-network-policy.sh`) | Passed: exact permission set, no clear text, connections only in the two clients, no tracking libraries |
| Instrumentation, including migrations 1→6 and backup formats 1–4 | 243 of 243 on API 28 and on API 36 (16 KB pages) |
| Process death, reboot in forced Doze, release-build smoke | Passed on both. The R8 release build retrieved `https://example.com/` ("details available") with no crash |
| Search at 10,000 records, p95 | At most 116 ms on API 28 and 174 ms on API 36, under 250 ms |
| APK | Release, arm64, unsigned: 20.4 MB (0.3.0: 19.7 MB). Debug: 71.2 MB |
| Signed release | Skipped: the repository has no signing secrets |

## Install

The debug APK is attached to [run 53051942755](https://github.com/SimplyFahimOfficial/TuckCue-android/actions/runs/53051942755) as `tuckcue-debug-apk`. Downloading it needs a GitHub login. There is no signed release until the owner adds the signing secrets described in [release signing](RELEASE_SIGNING.md).

The debug APK is signed with a key that changes between CI runs, so it cannot update an installed build. **Export an encrypted backup, uninstall, install, restore.**

## Enter credentials

1. **Cloudflare**: dashboard → Workers AI → *Use REST API* → create a Workers AI API token, and copy the account ID. Stay on Workers Free.
2. **Groq**: console → API Keys. Under Data Controls turn on Zero Data Retention. Stay on the Free plan.
3. In TuckCue: Settings → **Intelligence settings** → Protected cloud → choose the provider → enter the values → **Save key** → **Test with a synthetic sentence**.

Never put a key in an issue, a commit or a chat.

## Screenshots

API 36, synthetic content.

Link card, offline reader, review screen, Intelligence settings and an AI summary:

![Light](screenshots/m56-light.png)
![Dark](screenshots/m56-dark.png)

## Still unverified

**Live providers**
- Any real call to Cloudflare or Groq. Run *Test* for each provider and model you use.
- How often Cloudflare's prompted JSON is rejected, and whether it accepts `reasoning_effort`.
- Whether Groq counts the 3,000-token output ceiling against tokens a minute.

**Phone**
- Real links from a browser, YouTube, Instagram and others; most social sites will probably show link-only or sign-in.
- A browser's own bookmark export.
- Wi-Fi-only on a metered network, and a network inspection in Offline mode (for example with PCAPdroid).
- Process death during retrieval and AI requests. Tests restart the objects over the same database; they do not kill the process.
- TalkBack, 200% font size, landscape, battery, and app lock over the new screens.
- Everything still open in the [M0 checklist](M0_FEASIBILITY.md#14-physical-device-testing-checklist).

**Limits**
- Automatic analysis applies only to links marked public; turn on "New bare links start as public" for that.
- A share sheet left open more than 30 seconds can be overtaken by the page fetch.
- Sensitive-link detection and redaction miss things.
- Sites without HTTPS, on unusual ports, at IP addresses or reachable only through a proxy are not fetched.
- YouTube gives title, channel and picture only. Captions and video are not read.
- An AI suggestion added as a task is not marked as added, so it can be added twice.
