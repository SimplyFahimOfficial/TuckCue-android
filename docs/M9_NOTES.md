# M9: personal assistant and search

Status: implemented and unit tested. The instrumentation tests compile but have not been run on an emulator or a phone, and no live AI provider has been called.

## What is implemented

**Ask tab.** Questions are read by fixed rules (`assistant/Interpreter.kt`), offline: type, entry type, finished or not, saved date, due date, deadline, date a task was finished, amount, excluded words ("without onion"), newest first ("latest"), tags, collection, count, random pick and summary. It knows English, common Hindi and Bengali words and a few romanised Hindi ones. Every filter is shown as a chip that can be removed. A follow-up containing words such as "those" or "only" narrows the previous question.

Answers list retrieved items with their own words and a link to each. Counts, earliest dates and random picks are computed on the phone. When nothing matches, the answer says so. Items without an entry type can still match "recipe" or "film" if their text says so; finished or unfinished questions count only items marked with a type and status (tasks go by when they were completed). An excluded word leaves out every item that mentions it as a whole word, including "no onion". The date typed on an event or project counts as its date, also in resurfacing.

**Summaries** of one result or a collection are extractive: sentences copied from the item. An AI reading of a picture is left out of them and of cloud excerpts unless the owner corrected it. A summary of a partly read or very long item says it is incomplete.

**Cloud answers** start from "Preview a cloud answer". The preview shows the redacted question, up to 8 redacted excerpts with ids, and the provider and model. Private items are unticked. Send makes at most one request through the gated transport, reserves and settles the shared daily budget, and honours pause and cooldown. Mode, key, provider, model, privacy and item content are checked before sending and before showing the reply. A reply citing an id that was not sent is discarded.

**History** is stored in `chat_turns`, can be deleted one by one or all at once, and is never sent. A local answer stores only its headline and item ids. Permanently deleting an item deletes the turns that used it.

**Multilingual search** (`search/Multilingual.kt`). Each Devanagari or Bengali word is also indexed as a folded romanised key, marked with a private-use character. Queries are expanded with that key (a key of three letters or fewer must match the whole sound), other spellings and a hand-written synonym table of about 20 rows. Latin-only items add nothing to the index. Existing items are reindexed once at startup (`index` version 2 in the `search` preferences).

**Resurfacing** is off by default (Settings, Resurfacing). It picks deadlines in the next 7 days, started or never-opened saved pages, older notes sharing a tag with recent items, and items not opened for 30 days. A dismissed item is not suggested again. It adds one suggestion to the daily briefing and an optional weekly summary, with quiet hours (22:00 to 07:00), at most one notification a day and no item named in a notification twice within 30 days. Names appear only while app lock is off. One inexact alarm serves both.

**Shortcuts and widget.** New note, New task, Record voice and Ask, as launcher shortcuts and a four-button widget that reads nothing from the library.

## Semantic pack: not built

The evaluation set in `MultilingualSearchTest.measuredRecallWithoutASemanticPack` has 22 synthetic items and hand-written queries. It models FTS5 prefix matching on the JVM and does not include typo correction or ranking.

| Query kind | Expected items found |
|---|---|
| Keyword | 8/8 |
| Romanised query, Hindi or Bengali text | 8/8 |
| Native query, romanised text | 4/4 |
| Hindi and Bengali across scripts | 6/6 |
| Translation listed in the synonym table | 11/11 |
| Translation not in the table ("water" for पानी) | 0/1 |
| English loanword in Indic script ("station" for स्टेशन) | 0/2 |
| Conceptual ("painting" for a brush technique note) | 0/6 |
| **Total** | **37/46** |

4 of 41 results were outside the expected sets. One is a real false match ("book" also finds "booking", from prefix search); three are arguably right (a synonym or second mention).

These figures are optimistic. The same author wrote the items, the queries and the synonym table, so they show what the rules do by design and where they stop. They are not an estimate of recall on a real library.

**Decision:** do not add an embedding pack now. It would cost up to the planned 100 MB and a new runtime dependency, and there is no evidence yet of how often conceptual queries fail on the owner's library. Revisit if they do; no pack was measured, so the roadmap's with-and-without comparison is still open.

## Tests

- JVM: query interpretation (the milestone examples, Hindi, Bengali, follow-ups, chip removal), transliteration and highlighting, the evaluation set, citation validation, resurfacing selection, quiet hours and extractive summary.
- Instrumentation, not yet run: `AssistantTest` (retrieval), `AssistantCloudTest` (private exclusion, redaction, citations, rechecks, budget), `TransliteratedSearchTest` (FTS5), and a romanised query in `SearchBenchmarkTest`.
- `StorageTest` now expects the Hindi word for book to find the Bengali one too.

## Limits

- The 250 ms p95 target at 10,000 records has not been measured for this change. Run `SearchBenchmarkTest`; `rebuildIndexMs` also shows how long the one-time reindex blocks other writes.
- Sound keys ignore some vowel differences, so unrelated short words can collide. Words spelt by English convention in Indic script often do not match.
- Rules misread free phrasing. Unrecognised words become search words, all of which must match.
- A follow-up's cloud preview sends the follow-up text, not the earlier question.
- Redaction misses names and prose addresses. Read the preview.
- A summary can be opened from Ask results or a collection, not from the item screen.
- Notifications, shortcuts, the widget, TalkBack, dark mode and large text have not been checked on a device.
