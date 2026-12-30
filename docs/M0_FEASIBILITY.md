# M0 feasibility report

29 December 2026 · TuckCue 0.1.0 (version code 1) · `dev.tuckcue.app`

**Verdict: M0 is not complete.** The prototype builds, and its unit tests, lint and emulator checks on API 28 and API 36 pass. The roadmap's exit test also needs real shares on the owner's phone, live Cloudflare and Groq calls with the account's retention settings, and reminder delivery after a reboot of that phone. None of those has happened.

Numbers below come from three places, always named: **unit** (JVM tests), **emulator** (GitHub Actions x86_64 emulators, KVM, software graphics) and **docs** (official documentation read on 29 December 2026). No number comes from a physical phone. Unless a row says otherwise, emulator results are from [run 52682893007](https://github.com/SimplyFahimOfficial/TuckCue-android/actions/runs/52682893007) (commit `469b83f`).

| Check | Result |
|---|---|
| Unit tests | 55 passed, 2 live-provider tests skipped |
| Android lint | No errors. Eight warnings: three deliberate version pins, three KTX style hints, no 32-bit x86 for ChromeOS, and a free-space API suggestion |
| Instrumentation, API 28 | 118 of 118 passed in [run 52726253431](https://github.com/SimplyFahimOfficial/TuckCue-android/actions/runs/52726253431) (commit `dfc6ca9`), plus the OCR benchmark, the process-death check, the reboot check and the release-build smoke test |
| Instrumentation, API 36, 16 KB pages | 118 of 118 passed in run 52726253431, the same four checks, and delivery with notification permission denied |
| Instrumentation, API 37.0, 16 KB pages | Not rerun since commit `56fa583`. That run passed 28 of 29 app tests and the reboot check; the UI test, the OCR benchmark and the release smoke test failed |

The API 37.0 emulator image aborts `system_server` or `surfaceflinger` with `Assertion failed: !rcEnc->featureInfo()->hasReadColorBufferDma` in its graphics mapper. Which step is running when that happens varies, so API 37 is not in CI. Test the target release on the phone.

## Status by requirement

| Requirement | Status | Evidence or gap |
|---|---|---|
| Project setup, debug and R8 release build | Verified | CI build job; release build installed and driven on emulator |
| Behaviour on Android 17 (targetSdk 37) | Partially verified | Emulator image is unstable |
| Share receiver: intent handling, durable copy, failure states, duplicate merge | Verified | Emulator tests with a synthetic provider app, including one real temporary URI grant and faults injected into each merge write |
| Share payloads from the listed real apps | Device testing pending | Only synthetic payloads |
| Temporary URI grant loss and process death during import | Partially verified | A real process kill while a provider was still opening; denied, missing, silent and never-answering providers; cancelled batches. A revoked grant and a real kill mid-copy were not tested |
| Encrypted database, key handling, index rebuild | Verified | Emulator. Keystore behaviour on the owner's phone is pending |
| Encrypted schema migration | Verified | A version 1 library upgrades to version 2 with its data |
| Encrypted attachments and portable backup | Verified | Emulator, including export and restore into a wiped release build through the system file picker |
| OCR in English, Hindi, Bengali | Partially verified | Rendered synthetic text only; no photos or real screenshots |
| PDF text and scanned-page OCR | Partially verified | Generated PDFs, including a picture-only page; no real scan or password-protected sample |
| Web page extraction | Partially verified | Parser tested on synthetic HTML in unit tests; the app fetches nothing |
| AI request, validation, retry, 429, auth, usage, consent, queue | Mock-tested | Unit and emulator tests with fake providers. Queued work is retried at the next app start only |
| Live Cloudflare and Groq inference, account retention settings | Credentials pending | Not run |
| Analysis pipeline and revision handling | Verified | Emulator |
| Search: prefix, typo, multilingual, date and amount filters | Verified | Emulator |
| Search latency at 10,000 records | Partially verified | Emulator, not a phone |
| Semantic search | Deferred | No measured need yet; see [search](#9-search-benchmarks) |
| Reminders: confirm, fire, snooze, cancel, reconcile | Verified | Emulator, pressing the real notification buttons |
| Reboot recovery and Doze delivery | Partially verified | Emulator reboot with confirmed deep Doze on API 28 and 36; phone pending |
| Manufacturer battery restrictions | Device testing pending | |
| Screens: save, search, inspect, confirm reminder | Verified | One Compose UI test that confirms a suggestion through the date and time dialogs |
| Screens: photo and file pickers, backup dialogs | Partially verified | The release smoke test uses the backup dialogs and the system file picker; the import pickers are not driven |
| Biometric app lock | Deferred | M1 |

## 1. Decisions and rationale

| Decision | Reason | Alternative and when to revisit |
|---|---|---|
| One `app` module, packages per boundary | Small codebase. `ocrbench` is separate only so ML Kit never enters the app | Split when build time or isolation needs it |
| minSdk 28 | `ImageDecoder` (applies EXIF orientation), modern Keystore. SQLCipher needs 23, Tesseract 21 | Raise if the owner's phone allows |
| targetSdk 37, compileSdk 37.2 | Current stable platform. Compose 1.13.1 refuses to build below 37.1 | |
| AGP 9.4.1 with Gradle 9.8.1, not AGP 9.5.3 with Gradle 9.9.4 | Kotlin 2.5.0 is documented as fully supported up to AGP 9.4.1 and Gradle 9.8.1. AGP 9.4 covers API 37.2 | Upgrade when Kotlin's table includes newer ones. Lint flags this on purpose |
| Room 3, not Room 2 | Current stable line; SQLCipher ships a `SQLiteDriver` for it | None needed |
| FTS5, not FTS4 | Only FTS5 lets unicode61 keep Indic vowel signs (below) | |
| Tesseract, not ML Kit | Documented Bengali support, Apache-2.0, no telemetry, no INTERNET permission | Re-test with real photos; see [OCR](#6-ocr-comparison) |
| Tink streaming AEAD | Maintained, chunked authenticated encryption for large files. `security-crypto` is deprecated | |
| `HttpURLConnection` | Two JSON POSTs do not justify OkHttp | Add OkHttp with M5 page fetching |
| Single chat-completions adapter | Both providers accept the OpenAI shape | Separate adapter if their features diverge |
| No INTERNET permission | M0 has no configured provider and fetches nothing, so the APK cannot transmit | M5 and M6 add it |
| No Navigation or DataStore | One screen plus a detail view; no settings yet | Add with the features that need them |

## 2. Verified dependency versions

All are the newest stable release on Google Maven or Maven Central on 29 December 2026 unless noted. Exact pins: [`libs.versions.toml`](../gradle/libs.versions.toml). The wrapper pins the Gradle distribution by SHA-256.

| Component | Version | Component | Version |
|---|---|---|---|
| Android Gradle plugin | 9.4.1 (see above) | Room 3 | 3.0.3 |
| Gradle | 9.8.1 (see above) | AndroidX SQLite | 2.7.1 |
| Kotlin and Compose compiler plugin | 2.5.0 | SQLCipher for Android | 4.22.0 (SQLite 3.55.0) |
| KSP | 2.3.16 | WorkManager | 2.12.0 |
| Java (build) | JDK 21, bytecode 17 | Tink | 1.24.0 |
| Compose BOM | 2026.12.00 (UI 1.13.1) | Tesseract4Android | 4.9.0 (Tesseract 5.5.1), JitPack only |
| Material 3 | 1.5.0, expressive theme | tessdata_fast | 4.1.0 |
| Activity, Lifecycle | 1.13.1, 2.11.1 | Serialization, coroutines | 1.13.0, 1.11.0 |
| Jsoup (tests only) | 1.24.1 | ML Kit text (bench only) | 16.0.1 |

AGP 9 has Kotlin built in and defaults to 2.2.10, so the root build script raises it to 2.5.0. JitPack is restricted to the Tesseract group. Gradle dependency verification is not enabled.

Licences: AndroidX, Kotlin, Tink, Tesseract4Android, Tesseract and tessdata are Apache-2.0; Leptonica is BSD-2-Clause; SQLCipher Community is BSD-style and requires its notice in the app, which M1 must add.

## 3. Architecture findings

Flow as built: capture → encrypted row and file → WorkManager job → local extraction → facts and search index → optional provider (none wired) → validated metadata.

- Room on SQLCipher's driver works, including an external `fts5vocab` table created in `onOpen`.
- SQLCipher's default error handler **deletes** a database it cannot open. TuckCue passes a handler that does nothing and tests that a wrong key leaves the file intact.
- A missing or unreadable wrapping key stops the app with a message. It never generates a new key over existing data.
- Every analysis write is conditional on the item revision it read, so late results are dropped. An edit resets the item to pending. When the body changes, the same transaction replaces its dates and amounts with ones read from the new text and clears the AI summary and tags, so search never matches the old wording, even if the new analysis fails or never runs. A title-only edit keeps them. Editing a failed capture keeps its failure reason. Unchanged revisions are not analysed again, and summaries are never fed back as input. Analysis starts on an explicit save, never per keystroke.
- A file that kills the process while being read is retried once, then marked failed.
- A second copy of a saved file is folded into it in one transaction: notes, a title you typed, reminders, privacy and the search entry move together or not at all.
- Relative words such as "tomorrow" are dated only in the owner's own notes and tasks. Shared text, screenshots and files stay unresolved.

### Content coverage in this prototype

| Kind | Local result | Not done |
|---|---|---|
| Note, task | Text, dates, amounts, suggested actions | Rich editor, subtasks |
| Image, screenshot | OCR, pixel size, then the same as text | Object or scene recognition |
| PDF | Text layer on Android 15+, OCR otherwise, first 20 pages | `PdfRendererPreV` text on Android 11–14 |
| `text/*` file | First 200,000 characters | |
| Audio, video | Stored; file name searchable | Duration, subtitles, transcription |
| URL | Bookmark, shared text, comparison key | No fetch, preview or transcript |
| Office and other files | Stored; file name searchable | Text extraction |

Titles come from the shared subject, first line or file name. Summaries, tags, categories, people, places, products and recipes appear only in the AI response schema; local rules do not extract them. JSON-LD recipe parsing exists in the test-only HTML experiment. Related-item links are not built.

## 4. Share payload support

Debug builds add one line to the share receipt with the action, type, whether a subject arrived, and the text and file counts. Nothing is logged.

What TuckCue does is verified with synthetic intents. The "typical payload" column is an expectation from common behaviour, **not captured from these apps**, and app updates change it.

| Source | Typical payload | What is saved | Original media? |
|---|---|---|---|
| Instagram | `text/plain` URL with `igsh` | Link | No |
| YouTube, Shorts | `text/plain` short URL, title as subject | Link, title | No, and no transcript |
| Pinterest | `text/plain` `pin.it` URL | Link | No |
| Reddit | `text/plain` title and URL | Link, text | No |
| Facebook | `text/plain` share URL | Link | No |
| X, Threads | `text/plain` URL, sometimes with text | Link, text | No |
| Google Maps | `text/plain` name, address, short URL | Link, place text | No coordinates |
| Spotify | `text/plain` URL | Link | No audio |
| Browsers | `text/plain` URL, page title as subject | Link, title | No page content |
| Gallery | `image/*` or `video/*` content URI, single or multiple | Encrypted copy | Yes |
| File managers | Content URI with any MIME type | Encrypted copy | Yes |

| Case | Behaviour (emulator-tested) |
|---|---|
| Several files, any number | Every file gets a row before any is opened, then its own saved or failed state. Files are opened and copied 50 at a time (tested with 49, 50, 51, 60 and 130 files, mixed failures and cancellation) |
| File that arrives shorter than its size | Not saved; the row says how much arrived and to share again. See below for which sizes are trusted |
| Empty file | Not saved; the row says the app sent an empty file |
| More than 50 files in one share | The first 50 are saved and the sheet says how many were refused. Files picked inside TuckCue have no limit |
| Denied or missing URI | Row marked "not saved" with the reason |
| `file://` URI or TuckCue's own provider | Refused |
| Wrong extra types, empty intent | "Nothing to save", no crash |
| Text over 100,000 characters | Start kept, and the receipt says so |
| Link shared with a preview thumbnail | Saved as a link, thumbnail ignored |
| File over 256 MB | Refused (tested with a lowered limit) |
| Item edited, hidden or deleted while copying | The change is kept; a deleted item leaves no file |
| Same file or link again | Not copied twice. Links count as the same only after changes that cannot point elsewhere: scheme and host case, an empty path written as `/`, and known tracking parameters removed (`utm_*`, `igsh`, `igshid`, `fbclid`, `gclid`, `mc_cid`, `mc_eid`, `ref_src`, and `si` only on YouTube and Spotify). Path case, trailing slashes, percent-encoding, parameter order and repeats, and fragments stay as written, so `/report` and `/report/` are kept apart. A new note is added, and a privacy choice made on the new copy applies if it is stricter |
| Process killed while opening or copying | On next start each unfinished row says to share again. A kill before the rows are written leaves no trace |
| App that never answers | Delete the stalled item in TuckCue: only that file is abandoned, its provider is told to cancel, and the rest of the batch carries on. Stop on the share sheet ends the whole share instead (below) |
| App that stops sending mid-copy | Given up on after two minutes without a byte. Deleting the item stops waiting sooner |

Rows are written first. Files are then opened in groups of 50, and each group is copied before the next is opened, which bounds the open descriptors; an open descriptor survives the end of the URI grant. A share carries at most 50 files, so it is always one group. Until its files are open the share sheet cannot be closed with Back or a tap outside.

The share sheet's buttons do different things:

- **Stop** is shown until the shared files are open. It cancels the whole share: files already saved stay saved, and every other row is marked "Copy was interrupted. Share it again." It does not skip a single file.
- **Hide** replaces Stop once they are. It only closes the sheet; copying carries on in the background.
- **Delete**, on an item in TuckCue, abandons that one file, whether it is opening or copying, and lets the others continue.

For files picked inside TuckCue, a persistable read grant is taken on each one for the length of the import, so later groups stay readable even if the activity that received the picker result is gone, and released at the end. A file picked again by a second import keeps its grant until both have finished; taking and releasing a grant happen together with the count of imports using it, so one import ending as another starts cannot drop it. Grants left behind by a process that died during an import or export are released at the next start, before the library is opened, so this happens even if it cannot be; TuckCue keeps no document access between runs. Android keeps at most 128 (Android 10 and older) or 512 persisted grants per app and drops the oldest, so very large selections rely on the picker's own grant for their first files. Not tested: a picker import whose activity is closed mid-import.

**Incomplete files.** A copy is saved only if it is complete by the best measure available. The length of the file descriptor itself, or the size of a regular file reported by `fstat`, is trusted, and a copy shorter than that fails. For a pipe, only the app's own reported size is available; a pipe that ends before it fails too. This means a pipe from an app that overstates the size is refused even when it sent everything; no such app is known, and it can be relaxed if one appears. A pipe with no reported size is saved as it arrives. A zero-byte file is always refused, so a genuinely empty file cannot be imported. The stored file is deleted before the row is marked failed. Streams are closed and unfinished rows marked failed however the batch ends. Leaving with Home or a system kill can still end the grant; grants from a share cannot be persisted. The copy runs in the application scope, so closing the sheet afterwards does not cancel it.

**Stalled providers.** Queries and opens get a `CancellationSignal` and run on a pool capped at 32 threads that queues nothing. A provider that ignores the signal keeps its thread until the app restarts; the import stops waiting and closes anything that arrives late. After 32 such calls, new imports fail at once with a message. Pipes are read through `poll()`, which lets a quiet copy be stopped. A file descriptor served by a proxy or network file system can still block inside one read, which cannot be interrupted; Delete removes the row and unblocks backup, but the rest of that batch waits. There is no time limit on opening, because a cloud app may download the whole file before answering. At most 50 streams are open at once, checked with synthetic batches of up to 130 files; a real gallery or cloud app has not been tried at that size.

Stop, Hide and Delete were tested with synthetic providers; no real cloud storage app was.

The share sheet's Private switch and the privacy chips on an item apply the latest choice even when writes finish out of order. The switch also covers duplicates and reports a failure on the main screen. Turning it off restores what the item had before. Items that are already private show it locked on.

## 5. Database and encryption results

| Data | Protection |
|---|---|
| Database, including the search index | SQLCipher 4 with a random 256-bit raw key |
| Attachments | Tink AES-256-GCM-HKDF streaming, file name authenticated |
| Both keys | Wrapped by a non-exportable Android Keystore AES-GCM key |
| Backup | Same streaming AEAD, key from a passphrase via PBKDF2-HMAC-SHA256, 600,000 iterations |

Emulator tests confirmed: no plaintext marker or SQLite header in database files; reopen works; wrong key fails without deleting; a key file is useless under another Keystore entry; tampered attachments fail; an encrypted database migrates; a file that cannot be decoded stays readable; PDF parsing reads through a decrypting file descriptor, so no plaintext copy is written.

**FTS4 and FTS5** are both compiled into the packaged SQLite, and FTS5 has the trigram tokenizer. With default unicode61 settings both split Hindi and Bengali words at vowel signs: searching the single consonant `क` matches `किताब`. FTS5 with `categories 'L* M* N* Co'` keeps words whole. Indexed text and queries are NFKC-normalised, zero-width joiners removed, and Indian digits converted to ASCII.

**Backup** holds items (including failed captures, with their notes), extracted text, reminders and original files. Export is refused while any file is still importing. It is also refused, with the reason, if one item's text or all reminders together exceed the 20 MiB that restore reads at once (estimated at roughly 28,000 reminders with the longest Indic text, over 100,000 short ones); the format is unchanged, and a backup made by an earlier build still restores (tested). Otherwise items and reminders are copied out in one transaction into a scratch file encrypted with a throwaway key, so the archive is one consistent state and size is not bounded by memory. Edits made while it runs are not in it; items added meanwhile are counted in the result. It omits keys, facts and the index, which are rebuilt. The archive is built in app cache (already encrypted) and copied out only when complete. A file that cannot be read is exported as a failed item and counted in the result. Restore runs in one transaction that commits after the whole archive authenticates, never overwrites an existing item, and recomputes each reminder in the restoring phone's zone: a reminder without a fixed zone keeps its wall time, a fixed-zone one keeps its instant, a snooze keeps its moment, missed occurrences of a repeating reminder move to the next one, and a one-off reminder that is already past is marked fired without an alert. A restore that fails because the phone cannot unlock TuckCue's key, storage is full, a file is too large or the backup file itself cannot be read says so. Only a failed authentication, a truncated archive or a broken ZIP or record is reported as a wrong passphrase or damaged backup; any other failure, such as a database or file write error, is reported as an unfinished restore with its error type. Wrong passphrase, truncation and tampering leave the library unchanged. Export asks for the passphrase twice.

**Recovery limits**

- Uninstalling, clearing data, a factory reset or a Keystore failure makes the on-device library unreadable. Only an exported backup recovers it.
- A forgotten backup passphrase cannot be recovered. PBKDF2 is weaker against GPU guessing than Argon2, so use a long one.
- Android backup and device transfer are disabled for all app data.
- There is no automatic backup, and no readable JSON/CSV export yet.
- Keys do not require user authentication, so alarms can read the database. Anyone who can run code as the app on an unlocked phone can too.
- WorkManager keeps an unencrypted database holding item row IDs only.
- Files left by a killed import or restore are deleted at the next start.

## 6. OCR comparison

Emulator, API 28 and API 36, run 52682893007. 13 rendered samples per set: ten contents (dates, currency, deadlines, tasks, timetable, receipt, education, mixed scripts) plus small, large and low-contrast variants. CER is character error rate, lower is better.

| Engine | English CER | Hindi CER | Bengali CER | Mixed CER | Median ms per image | Peak PSS |
|---|---|---|---|---|---|---|
| Tesseract, matching language only | 0.3% | 1.0% | 3.5% | – | 27–49 | 77–140 MB |
| Tesseract `eng+hin+ben` (shipped) | 0.3% | 0.6–1.0% | 0.0–1.0% | 0.9% | 45–114 | 92–102 MB |
| ML Kit Latin | 0.3% | – | – | – | 51–186 | 110–115 MB |
| ML Kit Devanagari | 0.2% | 0.8–1.3% | 2.9–3.3% | 2.4–2.7% | 38–290 | 129–151 MB |

PSS is for the whole test process and ML Kit ran after Tesseract, so its figure is inflated. Timings swing widely between runs (in earlier runs ML Kit took as long as 4.4 s per image), so this data does not rank speed. ML Kit used about 1.4 to 12 times the CPU time of the shipped Tesseract configuration.

| | Tesseract + tessdata_fast | ML Kit bundled |
|---|---|---|
| Documented scripts | English, Hindi, Bengali and many more | Latin, Devanagari, Chinese, Japanese, Korean. **Not Bengali** |
| arm64 size measured | about 7.5 MB libraries, 5.8 MB language data | 11 MB library, about 2.5 MB models for two scripts |
| Downloads | None | None |
| Network and telemetry | None | Adds INTERNET; Google documents diagnostics and usage analytics collection |
| Licence | Apache-2.0 | Google proprietary terms |

The ML Kit Devanagari package contains a `Beng_ctc` model and read Bengali in this test. Google does not list Bengali, so it could vanish without notice. PaddleOCR's PP-OCRv5 list has Devanagari but no Bengali recognizer and needs its own inference runtime; it was not benchmarked.

**Amounts read by OCR are not trustworthy.** The shipped configuration often misreads `₹` and `৳`: `₹850` came out as `2850` or `$850`, `৳400` as `6400`. Bengali and Hindi digits were also misread now and then (`२०२७` as `२०२१`, `१२` as `82`). A low character error rate hides this, because one wrong character changes a price or a year. Search results and suggestions from images must be checked against the original, and M3 should measure amount and date accuracy separately.

**Limit:** rendered text is far cleaner than a photo. Tesseract commonly does worse than ML Kit on photos, curved pages and coloured UI. Run at least ten real, permitted screenshots per script before relying on either.

EXIF rotation and 16-bit images are handled (tested). Cropping is not built; a test only shows that OCR reads a cropped bitmap.

**Web extraction experiment:** Jsoup reads Open Graph, `description`, JSON-LD (including `@graph`, recipe ingredients) and picks article text with a small heuristic. It lives in test sources. M5 needs HTTPS-only fetching with redirect, private-address, size and time limits before it can ship.

## 7. AI provider comparison

Docs only; no live call was made.

| | Cloudflare Workers AI | GroqCloud |
|---|---|---|
| Text model tested in mocks | `@cf/openai/gpt-oss-20b`, 128k context | `openai/gpt-oss-20b`, 131k context |
| Structured output | GPT-OSS is **not** on the JSON Mode list; prompt and validate | Strict JSON schema supported; no streaming or tools with it |
| Vision | `gemma-4-26b-a4b-it`, `qwen3.8-27b` | `qwen3.8-27b` only, listed as **Preview** |
| Transcription | `whisper-large-v3-turbo`, 46.63 neurons per audio minute | Same model, 25 MB upload limit on free tier, 10 s minimum billing |
| Embeddings | `bge-m3`, `embeddinggemma-2`, `qwen3-embedding-0.6b` | None listed |
| Free allowance | 10,000 neurons a day, then requests fail on the free plan | GPT-OSS: 10 requests a minute, 100 a day, 8,000 tokens a minute, 200,000 a day |
| Paid price for scale | $0.011 per 1,000 neurons | GPT-OSS 20B $0.17 in, $0.36 out per million tokens |
| Rate limit | 300 text requests a minute | As above; `retry-after` on 429 |
| Training on content | No | Services agreement restricts use of inputs to providing the service |
| Retention | Not retained for stateless inference; legal and safety exceptions; operational metadata kept | Not retained by default; up to 30 days for reliability or abuse review unless Zero Data Retention is on |
| ZDR setting | None to set; avoid AI Gateway logging and stateful features | Data Controls in the console; verify by hand |
| Auth | Account ID and API token with Workers AI permission | API key |
| Android use | Direct HTTPS REST, no proxy | Direct HTTPS REST, no proxy |

Recent changes that affect the plan: Cloudflare retired a set of older models on 20 November 2026; Groq moved its Llama 3.1 8B and 3.3 70B to enterprise, and retired Qwen 3.6 and the Compound systems between August and September 2026. Model IDs must stay replaceable.

**Is the pair still right?** For text, yes, with one change of emphasis: Groq is the better structured-output path, Cloudflare has the simpler retention position. Keep Cloudflare primary for privacy and validate its output locally; measure its JSON failure rate live before M6. For images, do not build on Groq's preview model; trial Gemma 4 on Workers AI.

**Sources:** Cloudflare [pricing](https://developers.cloudflare.com/workers-ai/platform/pricing/), [limits](https://developers.cloudflare.com/workers-ai/platform/limits/), [errors](https://developers.cloudflare.com/workers-ai/platform/errors/), [JSON mode](https://developers.cloudflare.com/workers-ai/features/json-mode/), [data usage](https://developers.cloudflare.com/workers-ai/platform/data-usage/), [OpenAI compatibility](https://developers.cloudflare.com/workers-ai/configuration/open-ai-compatibility/), [deprecations](https://developers.cloudflare.com/changelog/post/2026-11-05-planned-model-deprecations/). Groq [models](https://console.groq.com/docs/models), [rate limits](https://console.groq.com/docs/rate-limits), [structured outputs](https://console.groq.com/docs/structured-outputs), [your data](https://console.groq.com/docs/your-data), [deprecations](https://console.groq.com/docs/deprecations), [services agreement](https://console.groq.com/docs/legal/services-agreement).

**Prototype behaviour (mock-tested):** `PRIVATE` items are never dispatched; `PREVIEW` needs approval per item revision; `PUBLIC` needs standing consent for that provider. 401 and 403 pause the provider, except Cloudflare's paid-plan code. A 429 retries inline only for waits up to 20 s, otherwise queues; Cloudflare's daily-allowance code waits for 00:00 UTC. Network and 5xx errors retry twice. Redirects are refused so the key never reaches another host. Responses must match the schema and cite real segment IDs or are discarded whole. Replies to a strict-schema request must have exactly the schema's keys; prompt-only replies may leave out null keys and add others, but every value must have the declared type. Blocked, offline and rate-limited items stay queued and are picked up at the next app start; M6 needs a connectivity-triggered worker. Usage comes from the response; the daily ledger keeps 20% in reserve but is in memory only, and the app wires neither a provider nor a ledger yet.

To check live behaviour with your own keys and one synthetic sentence:

```sh
CLOUDFLARE_ACCOUNT_ID=… CLOUDFLARE_API_TOKEN=… GROQ_API_KEY=… \
  ./gradlew :app:testDebugUnitTest --tests '*LiveProviderTest' --rerun
```

The app has no screen for keys yet. `reasoning_effort` and the Cloudflare request shape are unconfirmed against the live API.

## 8. Free-tier cost estimates

Estimates, not measurements. A 2,000-token input and 500-token output request on Cloudflare GPT-OSS 20B costs about 50 neurons (18,182 per million in, 27,273 out); reasoning tokens count as output.

| Daily use | Cloudflare | Groq (GPT-OSS) |
|---|---|---|
| 20 short analyses | 1,000 neurons | 20 requests, 50,000 tokens |
| 75 analyses | 3,750 neurons | 75 requests, 187,500 tokens, near the token cap |
| Ceiling at this size | about 200 | about 80 (token cap) |
| Audio alone | about 214 minutes | 120 minutes |

Expected recurring cost is ₹0 while billing stays off. Free quotas can change or end; capture, search and reminders do not depend on them.

## 9. Search benchmarks

Emulator, run 52682893007, 10,000 synthetic notes of about 65 words in English, Hindi and Bengali, 25% with a date and amount. 40 warm runs per query through the app's repository on the encrypted database. The test fails if a query that should match returns nothing.

| Measure | API 28 | API 36, 16 KB |
|---|---|---|
| Insert and index 10,000 records | 9.2 s | 4.3 s |
| Database size | 18.9 MB | 18.9 MB |
| Index rebuild | 4.3 s | 2.6 s |
| Common word, prefix, two words (p95) | 113–116 ms | 81–83 ms |
| Hindi, Bengali (p95) | 113–117 ms | 82–84 ms |
| Rare term (p95) | 5 ms | 3 ms |
| Amount filter, date range (p95) | 76–112 ms | 66–70 ms |
| Typo (p95) | 178 ms | 134 ms |

Every query was under the 250 ms target in this run. Earlier runs of the same search code, kept as history, show how much emulator timings move:

| Earlier run | Typo p95, API 28 / API 36 |
|---|---|
| 52643778923 | 93.7 ms / 136.4 ms |
| 52639863077 | 168 ms / 191 ms |
| 52563055756 | 178 ms / **265 ms**, over the target |
| 52566874044 | 112.9 ms / 102.3 ms |
| Before numeric terms were excluded from candidates | **303 ms** on API 28 |

Measure on the phone.

Typo tolerance runs only when the exact prefix search finds nothing: it compares query words with index terms (edit distance 1, or 2 for long words). Filters: `type:`, `amount<`, `amount>` (INR unless suffixed, such as `amount<20usd`), `date:`, `before:`, `after:`. Amounts written with lakh, crore, cr, L or k are multiplied out; a decimal comma (`12,50`) records nothing.

**Semantic search:** not built. A multilingual embedding model under 100 MB would need an inference runtime, a vector index and a judged query set to show it helps. Collect queries that keyword search misses during real use, then evaluate in M9.

## 10. Reminder reliability findings

| Topic | Finding |
|---|---|
| Timed alerts | `AlarmManager.setExactAndAllowWhileIdle`; falls back to inexact without permission |
| Exact-alarm permission | `SCHEDULE_EXACT_ALARM` is denied by default for new installs on Android 14+; the app links to the setting. `USE_EXACT_ALARM` avoids the prompt and is worth considering for a sideloaded reminder app |
| Exact access revoked | Android cancels exact alarms without telling the app. Each reminder also has an inexact alarm 10 minutes later, which is ignored if the exact one delivered. Revocation itself was not tested |
| Notification permission | Requested at the first confirmed reminder; without it the reminder is listed but silent |
| WorkManager | Used for analysis only; its timing is not suitable for alerts |
| Reboot, clock, zone, app update, permission grant | Reconciled from the database |
| Missed while off or force-stopped | Delivered once, late, at the next reconcile; repeats skip to the next future time |
| Force stop | Removes alarms until the app is opened again. No app can avoid this |
| Duplicates and stale alarms | Ignored unless the alarm time matches the stored time |
| Done and Snooze buttons | Tied to the alert they were posted with. A second press, or a button of an earlier or cancelled alert, does nothing |
| Notification permission denied | The reminder is kept and marked fired, with no alert (API 36) |
| Recurrence | Daily, weekly, monthly; month end anchored on the first date; daylight-saving gaps move forward |
| Time zones | Reminders keep their wall time in the phone's current zone, also when restored from a backup made in another zone. Fixed-instant events need an editor option later |
| Deleting an item | Runs under the same lock as alarms, Done and Snooze. An alarm or button already handling one of its reminders finishes first and its alert and alarm are then removed; anything arriving later finds nothing |
| Lock screen | No reminder text |
| Doze check | Until commit `75b7ede` the API 28 check reported forced Doze although that image had it disabled. The script now enables it and fails unless the device confirms deep idle |
| Doze | Android limits `allow-while-idle` alarms to roughly one per nine minutes per app |
| Manufacturers | Some vendors (for example Xiaomi, Oppo, Vivo, Samsung) restrict background apps further; see [dontkillmyapp.com](https://dontkillmyapp.com). Untested |

No permanent service and no polling.

## 11. Privacy findings

- The APK has no `INTERNET` permission. Its permissions: `POST_NOTIFICATIONS`, `SCHEDULE_EXACT_ALARM`, `RECEIVE_BOOT_COMPLETED`, plus `WAKE_LOCK`, `ACCESS_NETWORK_STATE` and `FOREGROUND_SERVICE` merged in by WorkManager.
- No analytics or crash reporting. App log lines carry exception class names only; test evidence lines contain synthetic data.
- Only `content://` URIs from other apps are accepted.
- Backup and device transfer exclude everything. The recent-apps thumbnail is hidden on Android 13+.
- Not done: biometric lock, strict locked mode, `FLAG_SECURE` (screenshots stay allowed).
- Untrusted images and PDFs are parsed in the app process by platform and Tesseract native code.
- CI uses synthetic data, read-only permissions, no secrets, and actions pinned by commit.

## 12. APK size

| Build | Size | Contents |
|---|---|---|
| Release, arm64 only, R8, unsigned | **18.9 MB** | Native libraries 9.2 MB (Tesseract 4.2, Leptonica 2.9, SQLCipher 2.1), OCR data 5.8 MB, code and resources about 3.6 MB |
| Debug, arm64 and x86_64 | 66.6 MB | Unshrunk code 38 MB, two sets of libraries 19 MB, OCR data 5.8 MB |

Both are under the 150 MB target. All native libraries have 16 KB ELF alignment and `zipalign -P 16` passes in CI. There are no 32-bit ARM libraries, so a 32-bit-only phone cannot install these APKs.

## 13. Known limitations

- Unsaved edits are not reconciled with changes made underneath them. If a duplicate merge updates an item while you are typing, the editor reloads and the unsaved text is lost; an automatic title from analysis reloads the title field. In both cases the newer content is kept. M1 or M2 needs drafts and a conflict choice.
- Prototype UI: one list, one detail screen. No folders, tags editor, archive, trash or undo for delete. The composer's text survives rotation and the system killing the app in the background, but not swiping the app away; the item editor keeps nothing, and Back discards unsaved edits.
- Long extracted text is shown 4,000 characters at a time, with Earlier and Later buttons. Opened from a search, it starts 300 characters before the earliest literal occurrence, ignoring case, of a normalised search word (Indian digits in the query become ASCII, for example). If no word occurs literally, for instance a match found only through typo correction, it opens at the start.
- The list loads the newest 200 items with their full text; very large libraries of long documents need a lighter query.
- OCR misreads currency symbols and some Indic digits, so amounts and dates from images can be wrong ([section 6](#6-ocr-comparison)).
- No key entry, provider settings or consent screen, so no AI runs in the app.
- No link fetching, previews, transcripts, camera or voice capture.
- Analysis of a large PDF or many images runs one at a time and can take minutes.
- Debug APKs are signed with a CI debug key that differs between runs. Installing a newer build may require uninstalling, which **erases the library**; export a backup first. M1 needs a stable signing key kept outside Git.
- The release APK is unsigned. Its smoke test covers sharing, OCR, one text PDF, search, a reminder with its buttons and backup into a wiped app; not photos, the import pickers, recurrence or restore on a second device.
- After updating from an earlier build, Done and Snooze on a notification already on screen do nothing. An older build cannot open the upgraded library.
- Not tested: a real process kill during a copy, export or restore (transactions and startup recovery are tested without a kill), reminders with exact-alarm permission denied, and a real zone change.
- `rebuildIndex` has no caller in the app; a later tokenizer or normalisation change needs one.
- The SQLCipher attribution notice is not yet shown in the app.

## 14. Physical-device testing checklist

Install `app-debug.apk` from the latest CI run (artifact `tuckcue-debug-apk`). Use test content, not private data.

1. Note the phone model, Android version and whether it is 64-bit.
2. Save a note, restart the phone, find it in airplane mode.
3. Share into TuckCue from each app in [section 4](#4-share-payload-support). Record the "Received" line on each receipt and what was saved.
4. Share ten photos at once and one large video; close the sheet immediately. Check each row's status.
5. Share a large file from a cloud storage app with the network off; press Stop, then check the list and try an export. Then share a large video and swipe TuckCue away mid-copy. The row should ask you to share again. While another large copy runs, try an export: it should refuse.
6. Import ten real screenshots per script. Record wrong or missed dates and amounts.
7. Import a scanned PDF and a password-protected PDF.
8. Add a reminder with "Test: in 1 minute", both with and without exact-alarm access. Check sound, lock screen, Done and Snooze.
9. Set a reminder 15 minutes ahead, reboot, leave the phone locked and idle. Record the delay.
10. Repeat step 9 after a day idle, and after swiping the app from recents.
11. Change the time zone and check the reminder's time.
12. Export a backup, uninstall, reinstall, restore. Compare items, files and reminders.
13. Check font scaling, TalkBack, dark mode and the launcher icon in round and squircle masks.
14. In a Cloudflare free account and a Groq account with Zero Data Retention enabled, run the live test in [section 7](#7-ai-provider-comparison).

## 15. Recommended M1 scope

First close M0 with the checklist above; steps 3, 6, 9 and 14 can change the design. Then M1:

1. A stable release signing key, stored outside Git, and a signed release build in place of the debug APK.
2. Biometric app lock and the decision on locked background reading.
3. Backup polish: readable export with a warning, restore conflict report, a reminder to export.
4. Delete recovery (trash), drafts with a choice when the item changed underneath, storage-full handling and the SQLCipher notice.
5. Privacy boundaries as screens: privacy class defaults and what each allows.
