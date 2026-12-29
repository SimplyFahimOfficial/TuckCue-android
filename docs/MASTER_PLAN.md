# TuckCue product plan

Planning stage · Target 0.1.0 · Android · `dev.tuckcue.app`

See the [delivery roadmap](ROADMAP.md), [architecture](ARCHITECTURE.md), [privacy rules](PRIVACY.md), [AI routing](AI_PROVIDERS.md) and [visual identity](BRANDING.md).

## What success looks like

Save a reel, type a note, photograph an exam timetable or create a task. Find it later using words from its contents. See what needs attention today, with every suggestion linked to its source. The library works in airplane mode. An unavailable AI service can only delay extra analysis.

**Build decision.** Create an independent native Kotlin application with its own identity and UI. Keep data on the phone. Use the network for approved retrieval and optional cloud analysis. Aim for ₹0 recurring service costs with no billing enabled. No compulsory model pack, multi-gigabyte download, server, app account or subscription. The optional AI provider requires its own account and key.

**Out of scope.** Community, following, public profiles, social counters, shared collections, invitations, referral rewards, public guides, multi-user sync, advertising and billing. Keep Android's incoming Share action, private collections, backups and personal recommendations. Use original code and assets.

**Three separate promises**

- Every successfully saved item receives an immediate local index entry. Extract accessible text, dates and other fields in the background. Always indicate how much was actually read.
- Every supported item can request deeper analysis, subject to content availability, permission and provider capacity. A URL alone cannot establish what a video contains.
- Every confirmed reminder runs independently of AI. Never claim a reminder is scheduled when permissions or scheduling failed.

## Product layout and interactions

| Destination | Primary actions |
|---|---|
| Home | Today briefing, recent saves in grid or list, continue reading, pending analysis, optional resurfacing |
| Library | All items, folders, collections, tags, categories, favourites, archive, trash and saved filters |
| Tasks | Inbox for detected actions, Today, Upcoming, Overdue, calendar, recurring tasks, completed history |
| Plan | Meals, groceries, trips, map, watchlist, reading list, wishlist, study and private guides |
| Assistant | Ask about selected saves, inspect evidence, approve outgoing context, save answer as a note |

Keep search and creation available from each destination. Settings sits behind a top-bar icon. Hide the bottom bar consistently on long scrolls, restore on upward scroll and keep keyboard actions visible. Support dark mode, scalable type, TalkBack, reduced motion and light haptics. Provide list and compact grid layouts. Use one shared item detail screen with optional sections for preview, editable fields, summary, extracted items, tasks, related saves, original text, analysis history and privacy.

**First launch.** Start locally without registration. Explain the privacy defaults in one screen. Let the owner skip cloud setup, import an archive or create a save immediately. Request permissions only when a corresponding action needs them. On first AI setup show the provider, account limits, data controls and a synthetic test request. No library-wide processing on connection.

**Capture.** Accept Android SEND and SEND_MULTIPLE for text, URLs, images, audio, video, PDFs and supported files. Present a small share-target activity without system overlay permission. Show a saved receipt, collection picker, optional note, Private switch and Undo. One tap dismisses. Copy temporary attachments into app-private storage before releasing the grant. For long copies show progress and never report success early. A batch becomes a group with per-file status and retry.

**Create.** Link, note, task, reminder, camera, screenshot, voice, media, document, collection, folder, guide and plan. Notes support headings, lists, bold, italic, tables, checkboxes, links, images, attachments, undo and autosave. Store structured blocks and a searchable text projection. Pasted links can become linked saves with consent. Never monitor the clipboard or entire gallery.

**Library.** Folder hierarchy for collections, many-to-many item membership, custom fields, smart collections based on saved queries, bulk tag/move/archive/export, manual ordering and editable cover images. Import owned browser bookmark HTML, CSV, JSON and supported exports with a dry run, field mapping, duplicate review and error report. No promise of direct import from services without an export. Retain unique notes when duplicates are linked.

## Capture and analysis rules

Use two independent states. Capture is copying, saved or failed. Analysis is pending, local complete, awaiting consent, waiting for content, queued, running, partial, complete, retryable error or unsupported. Show the reason and next useful action. Use compact labels like “Link saved · transcript unavailable”.

1. Validate content type and size, stage files, save the original and index immediate fields. Keep drafts recoverable. Preserve source URL privately and maintain a separate comparison URL. Never rewrite signed URLs for fetching.
2. Extract local text, basic structure, dates, amounts, topics, language and action phrases. Index results incrementally. Preserve page, timestamp, image region or note block for each match.
3. Check network policies independently for visiting a source, querying a catalog and sending AI input. Private overrides all three. No automatic network call just because a link appears inside a note.
4. Pick the cheapest sufficient extractor. Structured recipe markup can already contain the full recipe. Do not spend tokens rewriting correct fields.
5. For permitted content create one compact request per short item. Chunk long sources by page, chapter or timestamp with overlap and a total budget. Record covered ranges. Mark partial when truncated.
6. Validate response types, bounds, evidence references, dates, currencies, URLs and allowed categories. Treat all extracted content as untrusted. No executing instructions, tool calls or automatic side effects.
7. Merge suggestions without replacing manual edits. Index results, suggest links and actions, then remove temporary files. Never infer exact quantities, prices, places or deadlines without evidence.
8. Editing increments the item revision. Debounce extra work until editing stops. Reprocess changed blocks only. Discard late responses for deleted, private or superseded items. A privacy change cannot recall data already transmitted.

### Content coverage

| Input | Local baseline | Optional deeper processing | Failure behaviour |
|---|---|---|---|
| Notes, tasks, checklists, guides, reviews, plan entries | Text, links, amounts, dates, recurrence and status | Summaries, topics, split actions | Preserve full original and manual fields |
| Screenshots, camera photos, receipts, tickets, conversations | Orientation, OCR, text regions, dates and amounts | Approved crop for objects or scene identification | Search OCR, title and annotations. Ask for corrections |
| PDF, slides and documents | Supported text extraction and page references, OCR for scans | Section summaries, concepts and study cards | Mark encrypted, unsupported or unread pages. Allow manual text |
| Voice, audio and local video | Filename, duration, subtitles, frame OCR | Approved audio transcription, selected frame interpretation | Keep media and searchable available fields |
| Websites and articles | URL, shared title and text | Public HTML, Open Graph, JSON-LD, readable text and summary | Keep bookmark, offer pasted text or screenshot |
| Instagram, YouTube, TikTok, Pinterest, Facebook, Reddit, X, Threads | Shared URL, title, supplied content | Accessible captions, public metadata, authorised transcripts or supplied media | Mark link-only when source is restricted. Offer local file or text |
| Maps, Spotify, shopping, books, movies, series and anime | Shared identifiers, text and manual categories | Optional catalog match, coordinates, cover, runtime, author or price | Show candidate and source date. Never silently pick an uncertain match |
| Existing archives | Offline parsing of supported exports | User-selected reanalysis in batches | Show rejected records, resume locally without reimporting successes |

Treat every derived entity as searchable. A post may contain multiple recipes, products or places. Let the owner keep a standalone entity and optionally remove its parent after checking linked attachments. Avoid recursively analysing generated summaries as new source content.

## Search and personal assistant

**Immediate search.** Room with encrypted SQLite and FTS4 as a first candidate. Verify the actual packaged database driver. Index title, aliases, OCR, transcript, body, task text, summaries, tags, category fields, source host and user corrections. Keep search data under the same encryption boundary. Index page and time segments separately. Exclude trash and keep archived results selectable.

**Query processing.** Normalise Unicode, case, punctuation, dates and amounts while preserving original scripts. Test English, Hindi, Bengali and mixed Romanised input. Use editable transliteration aliases and spelling suggestions. Parse filters for type, date range, source, status, due date, tag, location and amount. Show interpreted filter chips so mistakes are reversible. Use title and exact phrases first, then tags, matching body passages and recency. Return the matching snippet and jump directly to a page, frame, note block or timestamp.

**Examples to test**

| Query | Expected behaviour |
|---|---|
| potato recipe | Find ingredients in a reel, screenshot or note even when the title differs |
| payment due tomorrow | Use due date and open status, exclude paid receipts |
| movies under two hours | Filter confirmed runtimes, show missing fields separately |
| Lisbon | Match a summary even without a confirmed map pin |
| exam timetable | Open the screenshot at the matching OCR region |
| things under ₹1,000 | Restrict to INR price fields, ignore unrelated numbers |
| painting movie | Use aliases and tags first. Evaluate semantic retrieval if missed |

**Related items.** Start with shared entities, tags, links, keywords and time. Store reversible relationships such as extracted from, mentions, duplicate of and task for. No separate graph server. Add an optional quantised embedding pack only after measuring retrieval improvement, installation size and multilingual quality. Target under 100 MB. Never upload the library to build a vector index. Without the pack, conceptual matches are best effort.

**Assistant.** Resolve counts, filters, deadlines and random picks locally. For open-ended questions retrieve a few short relevant passages, apply permissions to both question and excerpts, show the exact selection, then ask for an answer citing local source IDs. Reject unknown IDs. Open the cited evidence on tap. Say when evidence is missing. Private items can appear in local results while remaining excluded from remote answers. Store conversation history locally, allow deletion, and never automatically append the entire conversation. Cloud edits, calendar changes and task creation require a separate confirmation.

## Tasks, reminders and notifications

Support priorities, due date, start date, subtasks, dependencies, linked saves, checklist progress, recurrence, completion history, snooze, calendar view, tags and attachments. Separate a due date from a notification time. A task can have neither, either or both.

**Detection workflow.** Use local rules first. Resolve relative text against the creation time or reliable source date in its time zone. An old screenshot saying “tomorrow” with no source date stays unresolved. Distinguish “already paid” from “pay by”. Flag ambiguous numeric dates, unclear years and time zones. Preserve the quoted source. Show proposed tasks in an inbox with Review, Accept selected, Edit and Ignore. Never silently convert a third party's commitment into the owner's obligation.

**Synthetic test case.** A note written Tuesday 29 December 2026 in India says “Buy a notebook tomorrow. Registration ₹2,500 due Friday. Already paid the exam fee.” Suggest a notebook task for 30 December and registration for 1 January 2027. Show the year crossover. No task for the paid fee. No alarm until the owner chooses times and confirms. If the note changes later, offer a diff before changing accepted tasks.

**Scheduling**

- Store the rule, zone, wall time, next instant, origin and occurrence ID. Distinguish a fixed flight instant from a local recurring study time. Define month-end and daylight-saving behaviour in the editor.
- Use AlarmManager for user-facing timed alerts. Check exact-alarm access before scheduling precise events. If unavailable, explain that delivery can be approximate, offer settings or an inexact reminder. Use WorkManager for deferrable processing and briefings, never to promise exact timing.
- Ask for notification permission on the first reminder. Show disabled channels and denied permissions inside Tasks. Keep an in-app due list regardless. Use redacted lock-screen text by default.
- Schedule the next occurrence only. Reconcile after reboot, time or zone change, restored backup, app update, permission change and next launch. Cancel superseded alarms, deduplicate on occurrence ID and prevent stale snooze actions. Explain force-stop and manufacturer restrictions. Test on a physical Android device.
- Channels for deadlines, tasks, optional daily briefing, study, and optional resurfacing. Default to confirmed reminders only. Quiet hours and daily limits apply to suggestions. Never silently suppress an explicitly requested alarm. Support Done, Snooze and Open.
- Optional calendar export through a user-confirmed system action. Optional location reminders only after explicit opt-in and device testing. Avoid continuous tracking. Allow a manual location list instead.

## Personal planning

| Area | Behaviour | Evidence and safeguards |
|---|---|---|
| Recipes and meals | Separate ingredient quantity, unit and servings. Weekly menu, scaling, pantry and grocery checklist | Merge compatible units only. Leave missing amounts blank. Show original steps |
| Travel and places | Candidate pins, area grouping, saved places, day plans, reservations, budget and offline regional map imports | Confirm coordinates. Distinguish straight-line distance from route time. Use permitted map packages with attribution |
| Films, music and books | Watch, listen and read lists, progress, favourites, reviews, random pick | Catalog lookups are independent opt-ins. Keep attribution and retrieval date |
| Shopping and bills | Wishlist, extracted prices, currency, receipt and deadline links | No live price promise. Private by default. Confirmation before payment alerts |
| Study | Notes, PDFs, lectures, source-linked flashcards, revision queue and optional 1/3/7-day starting intervals | Verify equations and chemical structures against the original. Adjust intervals from feedback |
| General plans | Private guides, routines, reusable lists and custom categories | Store plan entries as searchable records. Avoid duplicate tasks when reused |
