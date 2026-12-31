# Privacy and recovery

**Default to local analysis until cloud setup.** After setup recommend automatic analysis for approved public source types. Previews for screenshots and voice. Private for personal notes, tasks, messages, bills, identity documents, precise locations and private collections. To request remote help on a private item, create a separate reviewed redacted excerpt, with no inherited identifiers. Keep the original private. Mixed groups inherit the strictest setting. No automatic provider switching.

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

## What 0.2.0 enforces

- Still no `INTERNET` permission.
- A private folder or collection makes everything inside private for any future provider request.
- App lock (off by default) asks for a biometric or the screen-lock credential, blocks screenshots and the recent-apps preview, hides titles in the share sheet and replaces reminder text with a generic line. It is a screen lock only: keys are not bound to authentication, so background reading and reminders keep working while locked.
- Trash keeps items for 30 days. The readable export is unencrypted and warns first.

## What 0.3.0 adds

- Contacts and addresses read from items stay in the encrypted database. There is still no `INTERNET` permission.
- Turning app lock on replaces the text of reminders already on screen. The daily briefing only ever shows counts.
- "Add to calendar" passes a title and time to the calendar app you choose, which shows them before saving.

## What M0 enforced

The M0 build declares no `INTERNET` permission, so it cannot send anything. Database, attachments and backups are encrypted as described in the [M0 report](M0_FEASIBILITY.md#5-database-and-encryption-results), which also lists what is not yet done: biometric app lock, strict locked mode and the optional readable export.

## Provider boundaries

Consent applies to a specific destination, input type and purpose. Check the most restrictive policy across the item, attachments, collection and retrieved assistant context. A provider failure never grants permission to send the same request elsewhere. See [AI providers](AI_PROVIDERS.md).

For private records, keep search and date extraction on the phone. When the user approves a redacted excerpt, transmit that excerpt alone. Warn that redaction can miss identifying context. Withdrawing permission cancels pending work. It cannot recover data already transmitted.
