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
| Drafts and edit conflicts | `drafts` table, `storage/Merge.kt`, one session per editor | Logic, ordering and navigation tested; the conflict dialog itself is not driven |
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

Known edge cases:

- The draft in the database is what survives process death. If its last write failed, for example on a full disk, and Android then kills the app, the unwritten text is lost.
- A crash or force stop can lose up to the last 400 ms of typing.
- On a full disk, Done keeps the editor open with the text until space is freed.
- A file added to an item is not read again if Android stops the background job while reading it; the file stays saved but its text is not searchable.
- Notifications already on screen when app lock is turned on keep their text.
- Turning app lock off on Android 9 passed on an emulator only; its separate credential screen may behave differently on a phone.

Other limits: no tags, favourites, archive, bulk actions, manual ordering or bookmark import; the share sheet cannot create a folder; audio and video cannot be opened from TuckCue.

## Verification results

[CI run 52914524473](https://github.com/SimplyFahimOfficial/TuckCue-android/actions/runs/52914524473), commit `a6844c3`, GitHub x86_64 emulators.

| Check | Result |
|---|---|
| Unit tests | 68 run, no failures, 2 live-provider tests skipped |
| Android lint | No errors |
| Instrumentation, including migrations | 158 of 158 on API 28 and on API 36 (16 KB pages) |
| Process death during import, reboot, release-build smoke | Passed on both. The smoke test covers sharing, OCR, a PDF, search, a reminder with its buttons, backup and restore into a wiped app |
| Screenshots | API 36 only. The pictures below are from run 52850538934; the later fixes changed no layout |
| APK | Release, arm64, unsigned: 19.5 MB. Debug: 67.6 MB. No `INTERNET` permission |
| Search at 10,000 records, p95 | At most 151 ms on both. The previous run of the same search code measured up to 187 ms, so emulator timings vary by at least that much |

## Correctness review

A second review of commit `6c035b3` found the defects below. "Reproduced" means a test failed on that commit on a local API 28 emulator.

| Defect | Evidence |
|---|---|
| Emptying the trash or the 30-day cleanup could permanently delete an item restored after the list was made | Reproduced |
| Draft writes running out of order could delete or overwrite newer text | Reproduced |
| Switching notes dropped a pending draft; a late write could land on another note; a slow load could replace a newer one | Reproduced |
| Restoring a backup could revive a trashed item with an already-missed alert still due | Reproduced |
| A restore did not report attachments missing from the phone's copy | Reproduced |
| Replacing a failed capture could lose the private protection of its folder | Reproduced |
| A trashed item's draft was still listed under Unsaved edits | Reproduced |
| Text typed into a field was lost when app lock engaged | Reproduced |
| A full database was not reported as full storage | Reproduced |
| Returning to an editor could show fields saved before the item changed | Found by reading; its test fails with the fix reverted |
| Tasks or Settings, restored after process death, could read storage before it opened | Found by reading; not reproduced, no test |

The fixes' tests were run against a build with the fixes reverted: 10 of the storage, trash and lock tests and 9 of the editor tests failed. Tests for the later edge cases (typing while a note is created for attachments) were added afterwards and not run that way.

An independent review of the fixes found no way to delete a restored item or expose private content. It reported edge cases in editor text; typing while a note is created or saved is now kept.

Not reviewed or measured: scrolling frame times, animation smoothness, memory and battery.

## Screenshots

Synthetic content.

![Home, library, tasks and note, light](screenshots/light-1.png)
![Image, editor and settings, light; home at large text](screenshots/light-2-large-text.png)
![Home, library, tasks and note, dark](screenshots/dark-1.png)
![Image, editor and settings, dark](screenshots/dark-2.png)
