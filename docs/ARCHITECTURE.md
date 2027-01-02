# Android implementation

Use `dev.tuckcue.app` for the application ID and namespace. One app module with clear Kotlin packages; the `ocrbench` module exists only to compare OCR engines in tests and ships nothing. Use Compose and Material 3, ViewModels with StateFlow, coroutines, Room migrations, WorkManager and AlarmManager.

M0 chose Room 3 on the SQLCipher `SQLiteDriver`, FTS5, Tesseract for OCR, Tink streaming AEAD for files and backups, platform `HttpURLConnection` for provider calls, OkHttp for page retrieval (its DNS hook lets every resolved address be checked), jsoup for parsing, and minSdk 28. Versions are pinned in `gradle/libs.versions.toml`; reasons and measurements are in the [M0 report](M0_FEASIBILITY.md). Coil, Media3, Navigation, DataStore and MapLibre are not dependencies of the app until a milestone needs them.

| Boundary | Responsibility |
|---|---|
| capture | Share intents, picker grants, drafts, durable copies, duplicates |
| storage | Encrypted records and files, migrations, backup, retention |
| extract | Text, OCR, media, HTML, structured fields, language and timestamps |
| policy | Privacy inheritance, permission decisions, outbound request preview and cancellation |
| network | Separate source retrieval, catalog lookup and AI clients. No implicit analytics |
| analysis | Revision-aware queue, provider adapters, schema validation, quota accounting |
| search | FTS, structured filters, aliases, relationships, optional embeddings |
| tasks | Suggestions, confirmed tasks, recurrence, scheduling and notification actions |
| planning | Meals, maps, lists, study and other views over the same records |
| ui | Navigation, editor, details, settings, accessibility and error recovery |

### Data model

| Records | Important fields and constraints |
|---|---|
| Item, Revision | UUID, kind, original title, edited title, body, privacy, saved time, source time, zone, revision, archive and trash state |
| Source, Attachment | Original locator, comparison key, MIME, file reference, size, digest, acquisition status. Never put credentials in logs |
| Segment | Item revision, block/page/start/end/region, text, language, extraction status |
| Entity, Field, Relationship | Type, structured value, unit, currency, evidence segment, confidence band, user override, link type |
| Collection, Folder, Membership, Tag | Unique relationships, ordering, custom fields and privacy inheritance |
| Suggestion, Task, Reminder, Occurrence | Source evidence, acceptance status, recurrence, next trigger, completion and deduplication key |
| Plan, PlanEntry | Type, date, order, item link, serving count or other typed fields |
| AnalysisJob, UsageLedger | Revision, stage, policy version, provider, model, attempt, next run, token/audio counts, status. No raw requests |
| SearchSegment, SavedQuery | Indexed projection, source reference, filters and rebuild version |
| Preferences, Consent | Network scopes, notification settings, language packs, budget, local retention. Keep API secrets outside Room |

Use a durable job table with unique keys for item, revision, stage and extractor version. WorkManager wakes the queue using IDs only. Use one heavy media task at a time. Persist results and next-stage work atomically. Reclaim abandoned jobs after process death. Bound retries, cancel on deletion and never resubmit an uncertain request indefinitely.

### Model response contract

Require a compact versioned object containing title, language, summary, tags, entities, suggested actions, unresolved fields and evidence references. Each entity or task refers to a real input segment. Dates include original wording and uncertainty. Unknown values are null. Validate locally. A response is data only. It cannot execute code, open links, set reminders or change privacy.

Example of a candidate before user confirmation

```json
{
  "version": 1,
  "title": "College registration",
  "tags": ["education"],
  "entities": [{"type": "amount", "currency": "INR", "value": 2500, "evidence": "b2"}],
  "actions": [{"text": "Pay registration fee", "dateText": "Friday", "time": null, "evidence": "b2"}],
  "unresolved": ["notification time"]
}
```

## As built in 0.2.0

- An item keeps its captured original on the item row; files added later are `Attachment` rows. This left M0's capture and duplicate paths unchanged.
- A folder is optional and nests; collections are many-to-many. Deleting either keeps the items.
- Editors write to a `drafts` table while typing and apply on leaving with a three-way merge. A change on both sides asks the owner.
- Navigation is a list of route strings in saved state. No navigation, image or biometric library is used.

## As built in 0.3.0

- `facts` holds everything read from an item with its source words. `FOUND` rows are rebuilt; corrected, dismissed and accepted rows are kept while their words remain.
- Suggestions are facts of type `ACTION`. Accepting one creates a task that keeps the source item's uuid.
- One analysis runs at a time. A single backlog job handles upgrades, restores and crashes.
- Lists read a light projection, not whole rows.
- The daily briefing uses an inexact alarm, not WorkManager, so reboot and clock handling is shared with reminders.

## As built in 0.4.0

| Package | Contents |
|---|---|
| `network` | `NetworkPolicy` (modes and gate), `UrlRules`, `SourceClient` (public pages only), settings, encrypted provider keys |
| `sources` | `WebExtractor`, `Retriever` (durable queue, 3 at a time), `BookmarkParser`, `BatchImport` |
| `analysis` | The provider adapter and validator, `Redactor`, `Outgoing` (exact payloads), `AiQueue` |
| `Online` | Wires the above and schedules one WorkManager job with a network constraint |

- Only `SourceClient` and the provider transport open connections; CI fails if another file does.
- Schema 5, auto-migrated from 4: `items.linkState`, `sources`, `ai_jobs`, `ai_results`, `usage`, `import_batches`, `import_entries`. Queues are these tables; WorkManager only wakes them.
- Local analysis never creates a network request. AI jobs come only from approval or consented automatic analysis.
- The response contract is version 2: title, short and detailed summaries, language, category, tags, unresolved points and a list of facts (key point, person, place, organization, date, deadline, amount, product, task, reminder, ingredient, step). Each fact quotes the sent text. A fact whose quote, name or number is not there is dropped; wrong types, formats or lengths reject the whole reply. A date or currency the quoted words do not state is removed, and a fact whose description states a number or currency its quote does not is shown as the quote.
- Each provider call is one request. Retries go through the queue, so every retry is rechecked.
- Backup format 4 adds retrieved pages and AI results and reads formats 1 to 3.

## As built in 0.5.0

| Package | Contents |
|---|---|
| `extract` | Also media files and temporary plaintext, video frames, PDF pages, EPUB and XLSX |
| `analysis` | Also `MediaProvider` and `MediaQueue` for approved recordings and pictures |
| `planning` | Entry types, grocery lists, study intervals, plans, places, catalog lookup |
| `assistant` | Fixed-rule question reading, local retrieval, extractive summaries, consented cloud answers |
| `search` | Sound keys and synonyms across Latin, Devanagari and Bengali |
| `tasks` | Also resurfacing and the weekly summary |
| `widget` | A four-button capture widget that reads nothing from the library |

- Schema 7, auto-migrated from 6: `entries`, `relations`, `saved_searches`, `study_cards`, `plan_entries`, `segments`, `media_jobs`, `chat_turns`, `resurfaced`; `items.lastOpenedAt` and `usage.audioSeconds`.
- Text located in a file (page, time or area) is a `segments` row. The owner's corrections are kept when the file is read again.
- One daily usage meter covers text, media and assistant requests, rechecked inside the write that reserves it.
- A recording is written as `*.part` in `noBackupFilesDir/pending`, renamed when finished, and deleted only once an item holds it.
- Backup format 5 adds the schema 7 tables and reads formats 1 to 4.
- Schema 8, auto-migrated from 7: `items.startDay`, `items.custom` (JSON name and value pairs, indexed for search, never sent to a provider), `items.cover`, `collections.cover` and `memberships.position`. A blocker is a `relations` row of kind `BLOCKED_BY`; cycles are refused when adding, merging and restoring. A start day is never after the due day.
- A cover is a downscaled JPEG without the original's metadata, encrypted in the attachment store and counted by `attachmentUses`.
- A manual merge cannot be undone. Before it, the app runs the merge in a transaction it rolls back and lists what is combined and what is lost.
- Backup format 6 adds the schema 8 data and reads formats 1 to 5. A restored item that a private folder or collection covered in the backup becomes private itself if the phone's copy of that folder or collection no longer is. A task already on the phone keeps its own blockers.
- Schema 9, auto-migrated from 8: `ai_history` (AI results a newer one replaced, deleted with their item; those not made from a public page alone also go when the owner's words or files change) and `aliases` (the owner's search words).
- Backup format 7 adds both tables and reads formats 1 to 6. Older versions of TuckCue refuse it.
- Files shared together are recorded in `import_batches` and `import_entries` with an empty address. Like other import records they are not in backups.

## Failure cases to preserve

| Situation | Expected outcome |
| --- | --- |
| A shared post contains a recipe | Store the post and recipe separately. Search by ingredient and retain a link to the original |
| A summary mentions a city without a precise destination | Index the city as text. Ask before placing a map pin |
| A video link has no transcript | Keep the bookmark and clearly indicate what is missing |
| Website preview works but analysis fails | Preserve all retrieved fields and retry only the failed stage |
| A screenshot suggests two films | Show candidates, retain the source and respect corrections |

See [privacy](PRIVACY.md) for storage boundaries and [AI providers](AI_PROVIDERS.md) for dispatch rules.
