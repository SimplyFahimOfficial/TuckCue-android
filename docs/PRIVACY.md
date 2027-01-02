# Privacy and recovery

**Default to local analysis until cloud setup.** After setup recommend automatic analysis for approved public source types. Previews for screenshots and voice. Private for personal notes, tasks, messages, bills, identity documents, precise locations and private collections. To request remote help on a private item's text, create a separate reviewed redacted excerpt, with no inherited identifiers. A recording or picture of a private item cannot be redacted: after the owner reviews it on the send screen and ticks the box, the selected media is sent whole and unredacted. Keep the original private. Mixed groups inherit the strictest setting. No automatic provider switching.

| Mode | What can leave the device |
|---|---|
| Offline | No app-initiated networking. Offer a separate no-INTERNET build if hard isolation is wanted |
| Local analysis | User-approved source or catalog fetches. No AI request |
| Ask every time | Preview exact text, image crop or audio selection before each remote request |
| Protected cloud | Only previously approved public content classes after filtering. Anything uncertain returns to review |

- Use one policy check before each network operation, including thumbnails, redirects, map tiles and retries. No automatic fetch of sensitive signed links. Remove unnecessary tracking parameters. Separate sessions and never forward app cookies or auth headers to a different host.
- For public link previews use bounded HTTPS retrieval, validate destinations and redirects, reject private network targets and unsafe schemes, cap response size, time and decompression. Process untrusted documents with maintained parsers and resource limits. No arbitrary site script execution.
- Keep source data, search indexes and attachments encrypted in app-private storage. Protect keys with Android Keystore. Encrypt the owner's provider key separately, enter it at runtime, support revocation and never include it in source, CI, APK resources or backups. A compromised phone or running process remains a risk.
- Offer biometric app lock. Decide whether locked background workers can read content. In strict lock mode defer extraction until unlock and show generic alerts using minimal scheduling data. Hide sensitive content in recents, widgets and system previews.
- Exclude private files from Android Auto Backup and device-transfer rules. Disable third-party telemetry and redact logs. Clear temp files, image caches, thumbnails, search rows, segments, pending jobs and alarms on permanent deletion. Old exported backups remain separate copies.
- For portable recovery use a maintained authenticated encryption library with a separate recovery passphrase, a versioned manifest and integrity checks. Never depend on the original phone's Keystore to open an export. Include original attachments, structured content, reminders and manual edits. Omit keys, transient jobs and rebuildable caches. Provide optional readable JSON/CSV/Markdown export with an explicit unencrypted warning.
- Restore into staging, verify schema and files, report conflicts, then commit atomically. Rebuild search and reconcile future alarms. Test wrong password, tampered archive, interrupted restore, clean reinstall and key loss. Keep cloud disabled after restore until explicitly configured.
- Provider ZDR limits storage. It cannot prevent processing, disclosure of request metadata or all breach risks. Check the account's Data Controls manually before activation. If uncertain, use local mode. Do not describe a setting in the app as proof that ZDR is enabled remotely.

## What M8 adds

- Catalog lookup is the one new destination. Only when the owner taps it and confirms the words shown, the words go to openlibrary.org (books) or www.wikidata.org (films and series). For films and series, Wikidata is then asked, by its own identifier for each match (at most ten), what that match is, so that other things with the same name are left out. For a film, it is also asked the running time of each film kept (at most five), again by identifier only. It needs a mode other than Offline and passes the same network policy as page retrieval. Nothing else from the item is sent. A private item can be looked up too: the words the owner confirms, which may come from its title, are then sent to that catalog.
- "Open in maps" passes saved coordinates or a saved address to the maps app you choose.

## What M9 adds

- Assistant history is kept in the encrypted database and can be deleted. Permanently deleting an item also deletes the answers drawn from it.
- Resurfacing is off by default. Its notifications, and the daily briefing while resurfacing is on, name items only while app lock is off; turning app lock on removes a posted summary. This replaces the 0.3.0 statement that the briefing only shows counts.
- The home-screen widget has buttons only and reads nothing from the library.

## Library, import and notifications

- Earlier AI results stay on the phone, and in encrypted backups, until deleted. Those made from the owner's words or files go when those change, as the current result does.
- The study review reminder is off by default. It says how many cards are due and nothing from them.
- Files shared together are listed by name under Imports until the items are deleted or the record is removed.
- Reading positions for "Continue reading" are kept in app preferences, which are not encrypted. They hold item ids, line or page numbers and times, never titles or text, and are not in backups.
- Links saved out of a note are as private as the note, so a private note's links are not fetched.
- A selection can be exported as a readable copy. Like the full one it is unencrypted and warns first.
- Importing a CSV or JSON list reads it on the phone. The column choice and dry run save nothing.
- Reminders, the daily briefing, and the weekly summary and suggestions use separate notification channels. App lock hides reminder text and item names on all of them.

## What 0.2.0 enforces

- Still no `INTERNET` permission.
- A private folder or collection makes everything inside private for any future provider request.
- App lock (off by default) asks for a biometric or the screen-lock credential, blocks screenshots and the recent-apps preview, hides titles in the share sheet and replaces reminder text with a generic line. It is a screen lock only: keys are not bound to authentication, so background reading and reminders keep working while locked.
- Trash keeps items for 30 days. The readable export is unencrypted and warns first.

## What 0.3.0 adds

- Contacts and addresses read from items stay in the encrypted database. There is still no `INTERNET` permission.
- Turning app lock on replaces the text of reminders already on screen. The daily briefing only ever shows counts.
- "Add to calendar" passes a title and time to the calendar app you choose, which shows them before saving.

## What 0.4.0 enforces

TuckCue now declares `INTERNET`. Offline is the default, and nothing is requested until the owner picks another mode.

**Modes.** Offline: no request. Local analysis: public pages of saved links only. Protected cloud: also approved text to the one chosen provider. Every request passes one policy check first; redirects, preview pictures and AI calls are checked again. Changing to Offline cancels requests in flight. Wi-Fi only can be required.

**Page retrieval.**
- HTTPS only, on port 443, to DNS names. `http` links are tried as HTTPS. IP addresses, local names and names that resolve to private, loopback, link-local or carrier-grade NAT addresses are refused, on every redirect.
- No cookies, credentials or referrer are sent. At most 5 redirects, 30 seconds per request, 3 MB of HTML after decompression.
- Private items, including those in private folders or collections, are never fetched.
- Signed, secret-bearing or private-looking links (tokens, reset and confirmation pages, shared documents, meetings, chats) are not fetched unless the owner asks for that one link. This is a heuristic and can miss some.
- A link just shared waits 30 seconds. While the share sheet is on screen its links are held (up to 10 minutes, in case the process dies), so its Private switch and folder come before any request.

**AI requests.** A request exists only in three ways:
1. The owner reads the exact outgoing text on the review screen and sends it. For a private item this is a separate excerpt: redacted, without title, recipe name, links or file names, and sent only after ticking that every line was read. The item stays private.
2. Automatic analysis, off by default. It needs consent naming the provider and applies only to links saved afterwards, marked public, with a retrieved page in an approved category. It sends the public page's text, never the owner's notes. Pages with detected card, account, ID, one-time-code, key or coordinate patterns are skipped; emails and phone numbers are removed. It waits 60 seconds after saving. Imports and restored items are never sent this way.
3. A cloud answer in Ask. The owner opens the preview, reads the redacted question and excerpts with the provider and model, and presses Send. Private items are unticked; ticking one sends a redacted excerpt without its title, recipe name, links (any `scheme://`, `tel:`, `sms:`, `mailto:`, `geo:` or `msteams:` link, one starting `www.`, or a host followed by a path; a bare host name in the text stays) or file names. AI readings of pictures are not included unless the owner corrected them. History is never sent. Mode, key, provider, model, privacy and item content are checked again before sending and before the reply is shown. The reply is shown as plain text and may cite only the ids that were sent.

Every request (text, picture, recording, video frame, page, preview picture, catalog search, redirect, connection test and retry) is checked again once the connection is open and before anything is written: the item still exists and is not in the trash, its revision and inherited privacy, the exact content, the approval or consent, provider, model, key, mode, network and budget. The check reads the database inside a write transaction, so a change saved before it is seen; a setting, key or queue change made after it and before the first byte makes it run again. A request withdrawn or cancelled before then sends nothing and gives its reserved budget back. Replies are checked again before they are kept. Anything already sent cannot be recalled, and the host name of a page or provider is looked up and connected to before this last check.

**Redaction** finds common patterns. It misses names, addresses written in prose, unusual formats and anything identifying by context.

**Keys** are encrypted with their own Android Keystore key in a directory excluded from backup. They are not in the database, preferences, logs, backups or exports. A compromised or rooted phone, or TuckCue's running process, can still use them.

**Cloud processing is not end-to-end encryption.** The connection is encrypted; the provider reads what is sent in order to answer it. See [AI providers](AI_PROVIDERS.md) for retention.

An encrypted backup being written when the app is killed stays in the cache until the next start, which deletes it.

**Backups** include retrieved text and AI results, never keys, queued requests or import records. Restoring queues nothing. Editor text not yet saved to an item is left out, and the export message says how many drafts that was.

## What M7 adds

**Local by default.** Text in pictures, video frames (one at a time, or six spread through a video) and PDF pages is read on the phone. The first 20 pages of an imported PDF, and the paragraphs of a picture with where they are, are kept as located text, so a search can open that place. Recording, playing and page viewing use no network.

**Recordings and pictures leave only from the review screen.** It shows the picture, crop or frame that will be sent (or the recording, which can be played there), the provider, model and size. Nothing is sent until Send is pressed; a private item also needs a ticked confirmation. A whole video is never uploaded: only a chosen frame, or its sound track. File names are not sent. Nothing is redacted from a picture or a recording. An imported MP4 or AAC recording is rewritten with its sound alone, and an MP3 is sent without its ID3v1, ID3v2 and APE tags. Any other format, or MP4 or AAC that the phone cannot rewrite, is sent as stored, and the review screen says that tags inside it, such as title or place, go with it.

A recording longer than 10 minutes, or larger than one request may be, is sent in parts if its sound is AAC. Each part repeats 2 seconds of the one before. The review screen states the number of requests and minutes, and that approval covers exactly those parts: the request keeps each part's boundaries and hash, sends one at a time, and checks both again before each. Parts can be paused or cancelled, wait for a later day when the audio budget is used, and resume after a restart. A recording in another format that is too large is refused.

The request keeps a hash of what was approved. Mode, network, provider, model, key, trash, revision, privacy and that hash are checked before sending and again before the reply is kept. Withdrawing consent, leaving Protected cloud, removing the key or *Clear pending requests* cancels it. Replies are stored as marked, correctable text and never create records.

**Plaintext.** Stored files stay encrypted and are decrypted in memory as they are played or parsed. Three things need a plaintext file: a recording in progress, sound rewritten for sending or separated from a video, and the camera app's photo. Sound files are deleted after use or failure; unfinished recordings and sound files left by a killed process are deleted at the next start. A camera file that was never handed back is kept for up to an hour, so that a result arriving after a restart is not lost, then deleted at a later start.

**A finished recording or photo that cannot be saved stays as plaintext** in app-private storage, excluded from Android backup and not part of TuckCue's backups or exports. It is tried again each time TuckCue starts and deleted once saved. Settings shows how many are waiting, with Try again and Discard (which asks first, then deletes them), and the message after a backup export says how many it left out. Until then app lock and encryption at rest by TuckCue do not cover it; uninstalling or clearing the app's data removes it.

**Permissions.** `RECORD_AUDIO` is asked when recording first starts. Photos are taken by the camera app, so there is no camera permission.

## What M0 enforced

The M0 build declares no `INTERNET` permission, so it cannot send anything. Database, attachments and backups are encrypted as described in the [M0 report](M0_FEASIBILITY.md#5-database-and-encryption-results), which also lists what is not yet done: biometric app lock, strict locked mode and the optional readable export.

## Provider boundaries

Consent applies to a specific destination, input type and purpose. Check the most restrictive policy across the item, attachments, collection and retrieved assistant context. A provider failure never grants permission to send the same request elsewhere. See [AI providers](AI_PROVIDERS.md).

For private records, keep search and date extraction on the phone. When the user approves a redacted excerpt, transmit that excerpt alone. Warn that redaction can miss identifying context. The exceptions are the two the owner confirms each time: a private recording or picture reviewed and ticked on the send screen is sent as it is, and a catalog lookup sends the confirmed words. Withdrawing permission cancels pending work. It cannot recover data already transmitted.
