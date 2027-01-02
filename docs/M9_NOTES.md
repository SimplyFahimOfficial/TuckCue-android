# M9: personal assistant and search

Status: implemented, unit tested and run on emulators in CI. Nothing has run on a phone, and no live AI provider has been called.

## What is implemented

**Ask tab.** Questions are read by fixed rules (`assistant/Interpreter.kt`), offline: type, entry type, finished or not, saved date, due date, deadline, date a task was finished, amount, excluded words ("without onion"), newest first ("latest"), tags, collection, count, random pick and summary. It knows English, common Hindi and Bengali words and a few romanised Hindi ones. Every filter is shown as a chip that can be removed. A follow-up containing words such as "those" or "only" narrows the previous question.

It also reads running times of films and series ("under two hours", from the entry field in minutes), wanted places, recipes and products ("places I want to visit"), "what do I have to do today", and Hindi and Bengali words for bills, music and guides.

Questions can be limited to chosen items ("Ask about these" in a Library selection, "Ask about this" on an item). "Save answer as note" makes a private note with the headline, quotes and summary, linked to each cited item; the note keeps those quotes if a source is later deleted.

Answers list retrieved items with their own words and a link to each. Counts, earliest dates and random picks are computed on the phone. When nothing matches, the answer says so, and when only some of the words match it says the answer is not certain. Items without an entry type can still match "recipe" or "film" if their text says so; finished or unfinished questions count only items marked with a type and status (tasks go by when they were completed). An excluded word leaves out every item that mentions it as a whole word, including "no onion". The date typed on an event or project, and the due date of an unpaid bill, count as its date, also in resurfacing.

**Summaries** of one result or a collection are extractive: sentences copied from the item. An AI reading of a picture is left out of them and of cloud excerpts unless the owner corrected it. A summary of a partly read or very long item says it is incomplete.

**Cloud answers** start from "Preview a cloud answer". The preview shows the redacted question, up to 8 redacted excerpts with ids, and the provider and model. Private items are unticked. Send makes at most one request through the gated transport, reserves and settles the shared daily budget, and honours pause and cooldown. Mode, key, provider, model, privacy and item content are checked before sending and before showing the reply. A reply citing an id that was not sent is discarded.

**History** is stored in `chat_turns`, can be deleted one by one or all at once, and is never sent. A local answer stores only its headline and item ids. Permanently deleting an item deletes the turns that used it.

**Multilingual search** (`search/Multilingual.kt`). Each Devanagari or Bengali word is also indexed as a folded romanised key, marked with a private-use character. Queries are expanded with that key (a key of three letters or fewer must match the whole sound), other spellings and a small synonym table. Dotted Devanagari words are also indexed without the dot.

**Finding by other words** (`search/Lexicon.kt`, `search/QueryPlan.kt`), in Library search and Ask:

1. Words that carry nothing are dropped. Known phrases ("washing machine", "income tax return") are one unit.
2. Each word also finds its English endings, translations, synonyms, abbreviations and other names.
3. Items with every word come first. Then items where a narrower word stands in ("pet" finds "dog", never the reverse). Words such as "supplies" or "schedule" only improve the order.
4. Only if that finds nothing: spelling correction, then items with most of the words, weighted by rarity. A word found nowhere weighs the most, so "sushi recipe" does not return every recipe. The screen says these are the closest.

The vocabulary is in `Lexicon.kt` and, by everyday domain, `LexiconData.kt`. One word searches at most 24 synonyms and 64 narrower words. `LexiconTest` covers examples and negatives and times query planning on the JVM. The measurements below were taken before the vocabulary was widened.

Counting ("how many") and link suggestions use the literal words. Study cards and plan notes are indexed with their item; plan lines with no item are listed separately. The index version is 3, so existing items are indexed again once.

**Library search** reads the same filters from ordinary words ("films I haven't watched") and shows each as a removable chip. It also has a site filter (`site:example.com`, or "Saved from site" in the filter dialog). Typed prices count for amount filters, and typed entry dates for date filters.

**Resurfacing** is off by default (Settings, Resurfacing). It picks deadlines in the next 7 days, started or never-opened saved pages, older notes sharing a tag with recent items, and items not opened for 30 days. A dismissed item is not suggested again. It adds one suggestion to the daily briefing and an optional weekly summary, with quiet hours (22:00 to 07:00), at most one notification a day and no item named in a notification twice within 30 days. Names appear only while app lock is off. One inexact alarm serves both.

**Shortcuts and widget.** New note, New task, Record voice and Ask, as launcher shortcuts and a four-button widget that reads nothing from the library.

## Retrieval measurements

`RetrievalEvaluationTest` on the dev set (124 synthetic items, 123 queries), API 28 emulator:

| Category (queries) | Library before | Library after | Ask before | Ask after |
|---|---|---|---|---|
| keyword (12) | 1.00 | 1.00 | 1.00 | 1.00 |
| paraphrase (12) | 0.00 | 1.00 | 0.25 | 1.00 |
| conceptual (15) | 0.00 | 1.00 | 0.00 | 1.00 |
| synonym (9) | 0.00 | 1.00 | 0.00 | 1.00 |
| abbreviation (6) | 0.00 | 1.00 | 0.00 | 1.00 |
| typo (9) | 0.89 | 1.00 | 0.89 | 1.00 |
| romanised (12) | 0.42 | 1.00 | 0.50 | 1.00 |
| cross script (9) | 0.11 | 1.00 | 0.22 | 1.00 |
| mixed script (6) | 0.17 | 1.00 | 0.83 | 1.00 |
| date (9) | 0.00 | 1.00 | 0.89 | 1.00 |
| type (6) | 0.00 | 1.00 | 0.72 | 1.00 |
| follow-up (6) | 0.00 | 1.00 | 1.00 | 1.00 |
| ambiguous (3) | 1.00 | 1.00 | 1.00 | 1.00 |
| **overall recall@10** | **0.26** | **1.00** | **0.50** | **1.00** |
| overall precision@10 | 0.26 | 0.93 | 0.50 | 0.95 |
| negatives returning nothing | 9/9 | 9/9 | 9/9 | 9/9 |

The rules and lexicon were written by someone who could read the dev queries and their failures, so 1.00 says they cover this set, not that a real library will do as well. A held-out set is the better measure. The library harness gives no previous question for follow-ups, so its follow-up precision is 0.48.

## Semantic model: measured, not built

Measured on the dev set on a desktop x86 host, cosine similarity alone, without the date, type or state filters:

| | [potion-multilingual-128M](https://huggingface.co/minishlab/potion-multilingual-128M) | [multilingual-e5-small int8](https://huggingface.co/Xenova/multilingual-e5-small) |
|---|---|---|
| Licence | MIT | MIT |
| Download | 512 MB model + 19 MB tokenizer | 118 MB model + 17 MB tokenizer |
| Added to the APK | tokenizer code | tokenizer code + ONNX Runtime 1.32.0 (MIT), arm64 library 36 MB, 14 MB compressed |
| Hindi and Bengali | yes | yes |
| recall@10 overall | 0.80 | 0.82 |
| conceptual / cross script / romanised | 0.68 / 0.61 / 0.75 | 0.84 / 0.83 / 0.67 |
| Expected items kept at a threshold that returns nothing for all negatives | 5% | 22% |
| Time per document / query | not measured / under 0.1 ms | 3.5 ms / 1.9 ms |

**Decision:** do not add it. A similarity score did not separate "not saved" from "saved", so keeping the negatives would discard most of what the model finds. It would also need a large download from a new outbound host, a tokenizer, and for e5 a new runtime. An int8 copy of potion would be about 128 MB, but TuckCue has no server to host a converted file. Phone speed and a hybrid of the model with the rules were not measured. Revisit if the owner's own conceptual searches fail often.

## Tests

- JVM: query interpretation (the milestone examples, Hindi, Bengali, follow-ups, chip removal), word forms, phrases and partial matching, transliteration and highlighting, the transliteration evaluation set, citation validation, resurfacing selection, quiet hours and extractive summary.
- Instrumentation, in CI: `AssistantSearchTest` (broadened search, cards and plans, typed filters, chips, chosen items, saving an answer), `RetrievalEvaluationTest` (measures, does not gate), `AssistantTest` (retrieval), `AssistantCloudTest` (private exclusion, redaction, citations, rechecks, budget), `TransliteratedSearchTest` (FTS5), and a romanised query in `SearchBenchmarkTest`.
- `StorageTest` now expects the Hindi word for book to find the Bengali one too.

## Limits

- The 250 ms p95 target at 10,000 records is met on emulators ([report](M7_M10_REPORT.md#performance)), not yet measured on a phone. The one-time reindex runs in batches, so saves are not held up behind it.
- Sound keys ignore some vowel differences, so unrelated short words can collide. Words spelt by English convention in Indic script often do not match.
- Rules misread free phrasing. The lexicon is hand written, so a word it lacks is found only as written or as a close spelling.
- In a small library one unknown word is enough to return nothing.
- Narrower words can bring in loosely related items ("pet" finds a note about a cat meme).
- A follow-up's cloud preview sends the follow-up text, not the earlier question.
- Redaction misses names and prose addresses. Read the preview.
- Notifications, shortcuts, the widget and TalkBack have not been checked on a phone.
