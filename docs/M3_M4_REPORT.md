# M3 and M4 report

TuckCue 0.3.0 (version code 3), branched from the M1/M2 branch at `0785366`. **No result here comes from a physical phone.**

## Integration

As checked for the merge pass: `main` is `6347cfa`, and #1 (`9f3a68d`), #2 (`0785366`) and #3 form one line of commits on top of it. None is merged. Both routes below were rehearsed locally, and each step produced the same files as the branch being merged.

**Merge commits (keeps every commit, no rewriting)**

1. Merge #1 with "Create a merge commit".
2. Change #2's base to `main`, mark it ready, and merge it the same way.
3. Change #3's base to `main`, mark it ready, and merge it.

**Squash merges (rewrites the dependent branches)**

```sh
# after squash-merging #1
git fetch origin && git switch m1-m2/foundation-and-library
git rebase --onto origin/main 9f3a68d && git push --force-with-lease
# change #2's base to main; after squash-merging it
git fetch origin && git switch m3-m4/intelligence-and-actions
git rebase --onto origin/main 0785366 && git push --force-with-lease
# change #3's base to main
```

Changing a base does not start CI by itself. A push does, and so does closing and reopening the PR.

## Audit and requirements

Reused and extended: capture, encrypted database, OCR, FTS5 search, reminders, backup, duplicate merge. State is what the code and tests show.

| Requirement | Where | State |
|---|---|---|
| Interrupted attachment reading recovers; status and retry | `AnalysisPipeline`, `attachments.status` | Done, tested. Two unfinished reads mark the file failed |
| Alerts already showing are redacted when app lock turns on | `ReminderScheduler.redactPosted` | Done, tested on emulator |
| Replace the 200-item limit | `ListEntry` projection, pages of 60 that double | Done |
| Draft persistence | Editor also saves on pause; unchanged composer text is not rewritten | Partial: the up-to-400 ms crash window remains |
| Local analysis of notes, tasks, links, images, PDFs, text, DOCX, PPTX, ODT, ODP, titles | `extract/` | Done. Spreadsheets and EPUB are not read. Links are not fetched |
| OCR: rotation, dark and small screenshots | `Ocr` retries only when the first pass reads badly | Partial, see limitations |
| Dates, times, amounts, email, phone, address, actions | `LocalAnalyzer`, `facts` | Done for supported wording. Addresses are a narrow heuristic |
| Evidence, confidence, corrections | `facts.quote`, `low`, `state` | Done, tested. No page or image-region evidence |
| Resumable, no repeated OCR | `extractorVersion`, one backlog worker, one item at a time | Done, tested |
| Full-text, typo-tolerant, three scripts, snippets, highlights | `search/` | Done. No transliteration (`kitab` does not find `किताब`) |
| Filters, sorting, date and amount ranges, search in folder or collection | `SearchQuery`, filter dialog | Done, tested |
| Duplicates and merge | Settings → Find duplicates | Same file, text or bare link. No near-duplicate images |
| Index repair and rebuild | Startup check and Settings | Done, tested |
| Tags, favourites, archive, bulk actions | Item screen, long press in Library | Done. No bulk export |
| Suggestions: review, accept selected, edit, ignore, source | Tasks → Review | Done, tested. Nothing is scheduled without both pickers |
| Make a task from an item | Item screen | Done |
| Today, upcoming, overdue, completed; repeating tasks; priority | Tasks | Done. Checklist lines count as subtasks. No dependencies or start dates |
| Repeating reminders (daily, weekdays, weekly, monthly, yearly, every N); custom snooze | `Reminders.kt` | Done |
| Calendar | Tasks → Calendar; "Add to calendar" opens the phone's calendar app to confirm | Done. One-way; a repeat rule is not passed on |
| Daily briefing | Settings, off by default | Done. Counts only, inexact time |
| Privacy | No new permission, dependency or `INTERNET` | Done |

## Data changes

- Room schema 4, auto-migrated from 3. Added files stored as "read, empty" are read once more, because version 3 used the same value for a crashed read.
- Backup format 3 adds corrections and dismissals. It reads formats 1 and 2. **Version 0.2.0 cannot restore a format 3 backup.**
- After upgrading, existing items get the new details from text already stored, with no new OCR.

## Independent review

A review in a clean context reported twelve defects by reading the code; all were fixed. They included merges dropping a due date, a past reminder time discarding its suggestion, repeated OCR after edits and bulk actions reaching hidden rows. Regression tests cover the merge, weekend, attachment-date and repeated-reading cases.

## Duplicate merge and reminder pass

A second pass found that a merge trusted the list made earlier, and that the screen rescheduled reminders even when nothing merged, which disabled Done and Snooze on alerts already showing.

- The merge re-reads every row in its own transaction. A group merges completely or not at all, and the message says why not.
- Refused: no longer the same file, text or link; different kind, due date, completion, repeat rule or repeat start; unsaved edits on either side; different folders; corrections that disagree or would lose their source words.
- A second link on the same file is kept in the text. Tags are no longer capped at 30, which had dropped some during a merge.
- Reminders move with their schedule and delivery identity unchanged. Alerts still showing are posted again silently so that they open the kept item. A failed capture replaced by a new pick is handled the same way.

Before the fix, 13 of the first 15 tests in `MergeSafetyTest` failed on commit `5bd7a36` on a local API 28 emulator. The other 2 check behaviour that already worked. Tests added after the review were not run that way.

If Android kills the app between the merge and the repost, an alert still showing points at the removed item.

## Measurements

Before is `0785366`, after is this branch, both on the same local API 28 emulator **without hardware virtualisation**. Its times are several times slower than the CI emulators, so only the comparison is meaningful.

| p95, 10,000 records | Before | After |
|---|---|---|
| Single word | 647 ms | 700–765 ms, snippets included in the second figure |
| Hindi word | 585 ms | 606–662 ms |
| Amount filter | 1432 ms | 1470–1529 ms |
| Typo | 1246 ms | 1235–1302 ms |
| Database size | 19.09 MB | 19.18 MB |
| List query | 62 ms (200 full rows) | 32 ms (first 60 light rows), 86 ms (960) |
| Heap for 200 rows | 79 KB | 30 KB |

### CI results

[Run 52984939392](https://github.com/SimplyFahimOfficial/TuckCue-android/actions/runs/52984939392), commit `288daef`, GitHub x86_64 emulators.

| Check | Result |
|---|---|
| Unit tests | 77 run, no failures, 2 live-provider tests skipped |
| Android lint | No errors |
| Instrumentation, including migrations and backup compatibility | 192 of 192 on API 28 and on API 36 (16 KB pages) |
| Process death, reboot in forced Doze, release-build smoke | Passed on both |
| Search at 10,000 records, p95, snippets included | At most 189 ms on API 28 and 115 ms on API 36, under the 250 ms target |
| APK | Release, arm64, unsigned: 19.7 MB (0.2.0: 19.5 MB). Debug: 68.2 MB |

The run before the merge pass measured at most 152 ms and 129 ms. The search code did not change between them, so runner speed accounts for the spread. The 0.2.0 run measured at most 151 ms, without snippets.

## Screenshots

API 36, synthetic content.

![Home, search, review and calendar, light](screenshots/m34-light-1.png)
![Tasks, library, extracted details and settings, light](screenshots/m34-light-2.png)
![Home, search, review and calendar, dark](screenshots/m34-dark-1.png)
![Tasks, library, extracted details and settings, dark](screenshots/m34-dark-2.png)

## Limitations

- Nothing has run on a phone: recognition on real screenshots, alarms under Doze and vendor restrictions, TalkBack and the biometric prompt are untested.
- OCR accuracy was not re-benchmarked. Rotation retry is tested on one synthetic English image. A misread `₹` is not repaired. There is no orientation model, so a picture with contrast and no text costs several passes.
- A correction is dropped when the words it came from are edited away.
- Editing a note does not update a task already made from it, and no difference is shown.
- No quiet hours. Merge cannot be undone.
- Lists reload their current length on every change. Scrolling frame times, battery and Compose recomposition were not profiled.
- As in M1/M2, a draft whose last write failed on a full disk is lost if Android then kills the app.
