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

## Verification results

[CI run 52850538934](https://github.com/SimplyFahimOfficial/TuckCue-android/actions/runs/52850538934), commit `6c27233`, GitHub x86_64 emulators.

| Check | Result |
|---|---|
| Unit tests | 68 run, no failures, 2 live-provider tests skipped |
| Android lint | No errors |
| Instrumentation | 134 of 134 on API 28 and on API 36 (16 KB pages) |
| Process death during import, reboot, release-build smoke | Passed on both. The smoke test covers sharing, OCR, a PDF, search, a reminder with its buttons, backup and restore into a wiped app |
| Screenshots | API 36 only. Android 9 has no night mode outside car mode and failed to run the screenshot test |
| APK | Release, arm64, unsigned: 19.5 MB. Debug: 67.6 MB. No `INTERNET` permission |
| Search at 10,000 records, p95 | At most 187 ms (API 28) and 185 ms (API 36). Date and amount filters took about 180 ms against 66–112 ms in the M0 run; cause not investigated |

An independent code review of the finished change found seven defects (swipe Undo, permanent deletion of failed captures, share-sheet filing of duplicates, restore of trashed items, double save, lock grace period, lost keystrokes on navigation). All were fixed. Later small fixes (restore result dialog, ticked checklist lines in suggestions, screenshot test) were not reviewed again.

Not reviewed or measured: scrolling frame times, animation smoothness, memory and battery. Rotation is covered by saved state but has no test of the new screens.

## Screenshots

Synthetic content.

![Home, library, tasks and note, light](screenshots/light-1.png)
![Image, editor and settings, light; home at large text](screenshots/light-2-large-text.png)
![Home, library, tasks and note, dark](screenshots/dark-1.png)
![Image, editor and settings, dark](screenshots/dark-2.png)
