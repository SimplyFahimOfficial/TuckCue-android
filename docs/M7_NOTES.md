# M7: multimedia intelligence

No database schema change. Provider behaviour and privacy are described in [AI providers](AI_PROVIDERS.md) and [privacy](PRIVACY.md).

## Implemented

| Area | What there is | Code |
|---|---|---|
| Pictures | OCR retries with grey, stretched contrast, upscaling, dark-mode inversion and rotation. Area chosen by dragging or from fixed halves, read on the phone into a REGION segment; tapping such a segment shows its area on the picture. Segments can be corrected and removed | `extract/Ocr.kt`, `ui/MediaScreen.kt` |
| Cloud vision | Cloudflare Gemma only, from a review screen. Description, visible text, objects and film/product/place/recipe candidates with confidence, stored as VISION segments | `analysis/MediaProvider.kt`, `ui/SendMediaScreen.kt` |
| Audio | In-app AAC recording, encrypted import, play, pause, seek and delete, decrypting on demand. Playback pauses when another app takes audio focus or headphones are removed. A finished capture that cannot be saved is kept and retried at the next start | `ui/RecordScreen.kt`, `ui/Player.kt`, `extract/MediaFiles.kt` |
| Transcription | Cloudflare or Groq. TRANSCRIPT segments with times and uncertainty; tap to seek; corrections survive another transcription. The transcript is also the file's extracted text, so search, local facts and reviewed text analysis use it | `analysis/MediaQueue.kt`, `storage/Readings.kt` |
| Video | Play and seek, read a frame or six evenly spaced frames on the phone (FRAME segments), send a frame, transcribe the separated sound track | `ui/MediaScreen.kt`, `extract/MediaFiles.kt` |
| PDF | Lazy pages, zoom, page navigation, per-page PAGE segments (text layer on Android 15+, otherwise OCR), cancellable and resumable, search that jumps to pages | `ui/PdfScreen.kt`, `extract/PdfPages.kt` |
| Documents | EPUB (spine order) and XLSX (cell values) text, with bounds on entries, part size and total decompressed size | `extract/Documents.kt` |
| Photo | *Take photo* on Home through the camera app, imported and deleted | `ui/Screens.kt`, `ui/MediaViewModel.kt` |

The media queue follows the AI queue: one job per item with a random request id, attempt counted before sending, at most three attempts with backoff, shared cooldown and pause, usage reserved before sending and settled after. A rate-limited or refused request gives its audio seconds back.

## How it was tested

- JVM unit tests (`MediaProviderTest`, `DocumentsTest`): request bodies, both transcript shapes, malformed and oversized replies, instructions injected into replies, status mapping, the byte upload against a local server, EPUB and XLSX reading and expansion bounds.
- `testDebugUnitTest`, `assembleDebug`, `assembleDebugAndroidTest`, `lintDebug` and `scripts/check-network-policy.sh` pass.
- Instrumentation tests (`MediaQueueTest`, `MediaReadingTest`, `MediaPlaybackTest`, `CaptureSaveTest`) run in CI on API 28 and 36 emulators; results are in the [M7–M10 report](M7_M10_REPORT.md).

## Not verified

- No live provider request. Reply shapes, limits and prices come from the M7 brief. Picture requests turn Gemma's reasoning off so it does not use up the 2,000-token reply limit; that has not been tried live. It is unknown whether the 1,800 input tokens assumed for a picture are enough.
- The media, PDF, record and review screens are in the CI screenshots. TalkBack, drag selection, the video surface and PDF zoom have not been tried on a device.
- Recording, the recorder's error path, the camera hand-off, video playback, audio focus and headphone removal have no automated test.

## Limits

- A capture that keeps failing to save stays waiting, listed in Settings with *Try again* and *Discard*. It cannot be played from there.
- A recording stops and is saved when the app leaves the foreground or the screen is left. There is no background recording. Maximum three hours.
- Cloudflare uploads are capped at 10 MB (about 40 minutes of TuckCue's own recordings), Groq at just under 25 MB. There is no splitting of longer recordings.
- Sound is separated from a video only when the phone's MP4 writer accepts its format (AAC does). Other formats are refused with a message.
- PDF reading stops at 200 pages. Automatic reading at import still covers the first 20; AI analysis uses that text, not the later page segments.
- EPUB and XLSX are recognised by their MIME type. A provider that calls them `application/octet-stream` leaves them unread. XLSX cells styled as dates or times are shown as such; elapsed-time formats stay numbers.
- EPUB and XLSX files saved before this version are read after *Read again*.
- One media request waits per item; approving another replaces it.
- Audio formats that Groq does not list (for example AMR) can still be sent to Cloudflare; whether it decodes them is unknown.
