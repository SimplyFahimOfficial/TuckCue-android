# TuckCue

**Save anything. Remember what matters.**

TuckCue is a personal Android organizer for links, notes, screenshots, files and tasks. The goal is to find something again using words from its contents and turn dates or commitments into reminders you control.

**Status** · 0.5.0: M1 to M10 are implemented and checked on emulators and mock servers. TuckCue has **not run on a physical phone** and has **made no live provider call**, and there is no signed release. See the [M7–M10 report](docs/M7_M10_REPORT.md) and the [release notes](docs/RELEASE_NOTES.md). Each CI run attaches a debug APK (`tuckcue-debug-apk`), signed with a key that changes between runs: export a backup before replacing one.

## How it should work

Imagine saving a screenshot of an exam timetable. TuckCue reads the visible text, makes the subjects searchable and suggests dates to review. Tap a result to see the original screenshot. Confirm a time to schedule a reminder.

The same workflow applies to notes, articles, recipes, videos and documents. When a shared link provides only a URL, TuckCue keeps the bookmark and shows what information is missing.

## What it does

- Save from the Share menu, the camera app, a file picker, a voice recording or a quick note.
- Search notes, tasks, screenshot text, document pages and transcripts in one place, across English, Hindi and Bengali.
- Organise with folders, collections, tags, smart collections and typed entries such as recipes, films, books and places.
- Review suggested deadlines, set recurring reminders and snooze them.
- Build meal plans, grocery lists, study cards and watchlists from saved material.
- Ask questions about your saves, answered on the phone with links to the sources.
- Export and restore an encrypted archive.

## Privacy and offline use

The design keeps the library on the device. Saving, local search and confirmed reminders should work without an AI account or a network connection. Public link previews and catalog lookups need network access.

Cloud analysis is optional. Cloudflare Workers AI and GroqCloud are candidates for approved requests. A provider can process the content it receives. Private items stay local by default. If a quota runs out, the original save remains available and pending analysis can wait.

TuckCue is designed for one person, with no social feed, collaboration, advertising or subscription.

## Android development

| Setting | Planned value |
| --- | --- |
| Application ID and Kotlin namespace | `dev.tuckcue.app` |
| Version | `0.5.0` |
| Interface | Kotlin and Jetpack Compose |
| Storage and search | Room and SQLite full-text search |
| Background work | WorkManager and AlarmManager |

Build with JDK 17 or newer and Android SDK platform 37.2:

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
./gradlew connectedDebugAndroidTest   # needs an emulator or device; uses synthetic data
```

The scripts in `scripts/` uninstall TuckCue, clear its data, change the clock, disable keyboards and reboot. They run only on an emulator and only with `TUCKCUE_DISPOSABLE_DEVICE=1` set. The release smoke test deletes only the files it created, by exact path, and fails if any `.tcbk` file that existed before it ran was changed or removed.

## Project documentation

- [Master plan](docs/MASTER_PLAN.md) covers the product and workflows.
- [Roadmap](docs/ROADMAP.md) lists M0–M10 and release checks.
- [M0 report](docs/M0_FEASIBILITY.md) records decisions, measurements, limits and the device checklist.
- [M1/M2 report](docs/M1_M2_REPORT.md) maps requirements to the implementation and lists what is unverified.
- [M3/M4 report](docs/M3_M4_REPORT.md) covers extraction, search, actions and reminders.
- [M5/M6 report](docs/M5_M6_REPORT.md) covers retrieval, import, cloud analysis and what is unverified.
- [M7–M10 report](docs/M7_M10_REPORT.md) covers multimedia, knowledge, the assistant, UI, performance, reviews and what is unverified.
- [Release notes](docs/RELEASE_NOTES.md).
- [Release signing](docs/RELEASE_SIGNING.md) explains how to create and keep the signing key.
- [Android architecture](docs/ARCHITECTURE.md) defines the data model and processing queue.
- [AI providers](docs/AI_PROVIDERS.md) compares routing, quotas and costs.
- [Privacy](docs/PRIVACY.md) describes consent, encryption and recovery.
- [Branding](docs/BRANDING.md) specifies the Forest Ribbon identity.
- [Development instructions](AGENTS.md) cover scope and verification.

## Repository hygiene

Use synthetic fixtures. Keep personal media, database exports, credentials, signing files and private logs out of commits, issues and CI artifacts. Provider keys belong in device settings. Never embed them in an APK.

## Copyright

Copyright © 2026 SimplyFahimOfficial. All rights reserved. See [LICENSE](LICENSE).
