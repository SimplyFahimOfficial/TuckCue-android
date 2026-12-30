# M1 and M2 report

TuckCue 0.2.0 (version code 2), branched from the M0 branch. **No result here comes from a physical phone.**

## Audit of the M0 prototype

Reused unchanged or extended: capture and import, the encrypted database and attachment store, OCR and extraction, search, reminders, backup and duplicate merge. Replaced: the single-screen UI. Debt found: no folders or added files, permanent delete only, editor text lost on Back, no lock, no signing, no licence notices.

## Requirements and implementation

| Requirement | Where | State |
|---|---|---|
| Release signing outside Git | `app/build.gradle.kts`, [Release signing](RELEASE_SIGNING.md) | Wiring done. No key exists yet, so no signed APK has been built |
| Biometric and credential lock | `security/AppLock.kt` | Gate tested on emulator. The real prompt is **untested** on every API level |
| Privacy classes and boundaries | Item, folder and collection privacy; `Repository.effectivePrivacy` | Tested. There is still no provider or network |
| Background processing | Unchanged workers and alarms; generic alert text when locked | Reminder text with lock on is untested |
| Encrypted backup, conflict report | `storage/Backup.kt`, format 2; reads format 1 | Tested, including the M0 fixture |
| Readable export with warning | `storage/ReadableExport.kt` | Tested; the picker dialog is not driven |
| Trash and recovery | 30 days, Undo, restore | Tested |
| Drafts and edit conflicts | `drafts` table, `storage/Merge.kt` | Logic tested; the conflict dialog itself is not driven |
| Storage full, revoked access | Import and attach report the reason; failed captures can be picked again | Injected faults only; a really full disk is untested |
| Migration | Room 2→3 (and 1→3) | Tested on generated old databases, not on a library written by the M0 APK |
| Attribution | `assets/notices.txt`, Settings | SQLCipher, Leptonica and Apache-2.0 texts |
| Design system and shell | `ui/Theme.kt`, `ui/Screens.kt`: tokens, bottom bar or rail, predictive back | Predictive back gesture and TalkBack are untested |
| Quick capture and share sheet | Home, `capture/ShareActivity.kt` | Synthetic shares only |
| Notes and editor | Headings, bold, italic, lists, checklists, links, undo, autosave | No tables or inline images |
| Tasks | Due dates, completion, groups | No subtasks, priorities or calendar (M4) |
| Folders, collections, attachments | Library, item screen | Tested at repository level |
| Previews | Images and first PDF page | No audio or video playback |

## Decisions

- No new dependency. The lock uses the platform `BiometricPrompt`, with the system credential screen on Android 9; navigation is a saved list of routes; icons are Material Symbols drawables.
- Added files have their own table so the M0 capture path did not change. They are searchable by text but not by the date and amount filters.
- A due date never schedules an alert. Reminders are still confirmed separately.

## Outstanding

Everything in the [M0 device checklist](M0_FEASIBILITY.md#14-physical-device-testing-checklist), including live Cloudflare and Groq calls, plus:

1. Create the release key and install a signed build.
2. App lock with a fingerprint and with a PIN only, including file pickers while locked and Android 9.
3. TalkBack over every screen, 200% font size, landscape and a tablet or foldable.
4. Predictive back on Android 14 or newer.
5. A nearly full phone during import, attach, save and export.
6. Upgrade path from the M0 debug APK: its signing key was temporary, so use backup, uninstall, install, restore.
7. Scrolling and battery use with a few thousand items. Lists still load the newest 200 with full text.

Other limits: no tags, favourites, archive, bulk actions, manual ordering or bookmark import; the share sheet cannot create a folder; audio and video cannot be opened from TuckCue.
