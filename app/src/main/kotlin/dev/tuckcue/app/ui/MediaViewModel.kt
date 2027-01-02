package dev.tuckcue.app.ui

import android.app.Application
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.tuckcue.app.App
import dev.tuckcue.app.analysis.Region
import dev.tuckcue.app.analysis.Selection
import dev.tuckcue.app.capture.Importer
import dev.tuckcue.app.extract.MediaFile
import dev.tuckcue.app.extract.MediaTemp
import dev.tuckcue.app.extract.Ocr
import dev.tuckcue.app.extract.Pictures
import dev.tuckcue.app.extract.readPdfPages
import dev.tuckcue.app.extract.readVideoFrames
import dev.tuckcue.app.extract.videoFrame
import dev.tuckcue.app.storage.Attachment
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.MediaJob
import dev.tuckcue.app.storage.SegmentKind
import dev.tuckcue.app.storage.deleteSegment
import dev.tuckcue.app.storage.editSegment
import dev.tuckcue.app.storage.putReading
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/** Recording, reading and viewing media. Work that must finish runs on the application scope. */
@OptIn(ExperimentalCoroutinesApi::class)
class MediaViewModel(application: Application, private val saved: SavedStateHandle) : AndroidViewModel(application) {
    private val app = application as App

    val ready = flow {
        runCatching { app.ready.await() }.onSuccess { emit(true) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val repository get() = app.repository

    private fun <T> whenReady(source: () -> Flow<T>): Flow<T> = flow { app.ready.await(); emit(Unit) }.flatMapLatest { source() }

    fun item(id: Long): Flow<Item?> = whenReady { app.repository.items.observe(id) }

    fun attachments(id: Long): Flow<List<Attachment>> = whenReady { app.repository.library.observeAttachments(id) }

    fun segments(id: Long): Flow<List<ContentSegment>> = whenReady { app.repository.knowledge.observeSegments(id) }

    fun job(id: Long): Flow<MediaJob?> = whenReady { app.repository.knowledge.observeMediaJob(id) }

    val jobs: Flow<List<MediaJob>> = whenReady { app.repository.knowledge.observeMediaJobs() }

    /** Which of an item's files the viewer shows; 0 is its own. */
    var shown: Long
        get() = saved["shown"] ?: 0L
        set(value) {
            saved["shown"] = value
        }

    /** What the review screen is about to show. */
    var sending: Selection?
        get() = saved.get<String>("sending")?.let(Selection::parse)
        set(value) {
            saved["sending"] = value?.encode()
        }

    private fun say(text: String) {
        app.message.value = text
    }

    /** Outlives the screen, so leaving does not abandon it. */
    private fun act(block: suspend () -> String?) {
        app.scope.launch {
            try {
                app.ready.await()
                block()?.let(::say)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say(e.message?.takeIf { e is dev.tuckcue.app.extract.MediaProblem } ?: "That did not work (${e.javaClass.simpleName}).")
            } catch (e: OutOfMemoryError) {
                say("There is not enough memory for that.")
            }
        }
    }

    // ---- Reading on the phone

    val reading = MutableStateFlow(false)

    /** On-device OCR of one part of a picture, or of a video frame, stored with where it was. */
    fun readRegion(file: MediaFile, region: Region) = readPicture {
        val bitmap = Pictures.decode(app.repository.attachments, file.file, file.size, 3000)
        val cut = Pictures.crop(bitmap, region)
        val read = try { app.ocr.recognize(cut) } finally {
            cut.recycle()
            bitmap.recycle()
        }
        read to ContentSegment(
            itemId = file.itemId, attachmentId = file.attachmentId, kind = SegmentKind.REGION, region = region.toString(),
            text = read.text, source = "On this phone", uncertain = read.hardToRead, createdAt = System.currentTimeMillis(),
        )
    }

    fun readFrame(file: MediaFile, atMs: Long) = readPicture {
        val bitmap = videoFrame(app.repository.attachments, file, atMs)
        val read = try { app.ocr.recognize(bitmap) } finally { bitmap.recycle() }
        read to ContentSegment(
            itemId = file.itemId, attachmentId = file.attachmentId, kind = SegmentKind.FRAME, startMs = atMs,
            text = read.text, source = "On this phone", uncertain = read.hardToRead, createdAt = System.currentTimeMillis(),
        )
    }

    /** Frame being read and how many, or null when frames are not being read. */
    val frameProgress = MutableStateFlow<Pair<Int, Int>?>(null)

    fun readFrames(file: MediaFile) {
        if (reading.value) return
        reading.value = true
        frameProgress.value = 0 to 0
        act {
            try {
                val added = app.repository.readVideoFrames(file, app.ocr) { done, total -> frameProgress.value = done to total }
                if (added == 0) "No new text found in those frames." else "Text read from $added frames."
            } finally {
                frameProgress.value = null
                reading.value = false
            }
        }
    }

    private fun readPicture(read: suspend () -> Pair<Ocr.Result, ContentSegment>) {
        if (reading.value) return
        reading.value = true
        act {
            try {
                val (result, segment) = withContext(Dispatchers.IO) { read() }
                when {
                    result.text.isEmpty() -> "No text found there."
                    !app.repository.putReading(segment) -> "This item no longer exists."
                    result.hardToRead -> "Read with low confidence (${result.confidence} of 100). Check it."
                    else -> "Text read (confidence ${result.confidence} of 100)."
                }
            } finally {
                reading.value = false
            }
        }
    }

    /** Page being read and how many, or null when no document is being read. */
    val pageProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    private var pageJob: Job? = null

    fun readPages(file: MediaFile) {
        if (pageJob?.isActive == true) return
        pageProgress.value = 0 to 0
        pageJob = app.scope.launch {
            try {
                app.ready.await()
                say(app.repository.readPdfPages(file, app.ocr) { done, total -> pageProgress.value = done to total } ?: "All pages read.")
            } catch (e: CancellationException) {
                say("Stopped. The pages already read are kept.")
                throw e
            } catch (e: Exception) {
                say("Reading stopped (${e.javaClass.simpleName}).")
            } catch (e: OutOfMemoryError) {
                say("There is not enough memory to read this page.")
            } finally {
                pageProgress.value = null
            }
        }
    }

    fun stopReadingPages() {
        pageJob?.cancel()
    }

    fun edit(segment: Long, text: String) = act { app.repository.editSegment(segment, text); null }

    fun delete(segment: Long) = act { app.repository.deleteSegment(segment); null }

    // ---- Recording and photos

    /** When the running recording started, on the monotonic clock; null when not recording. */
    val recordingSince = MutableStateFlow<Long?>(null)

    /** The item the last recording became. */
    val recorded = MutableStateFlow<Long?>(null)
    private var recorder: MediaRecorder? = null

    /** Counts departures from the recording screen, so a save that finishes after one opens nothing. */
    private var recordingVisit = 0

    fun leftRecording() {
        recordingVisit++
        recorded.value = null
    }
    private var recordingFile: File? = null

    /** Call only with the microphone permission granted. False if the microphone cannot be used. */
    fun startRecording(): Boolean {
        if (recorder != null) return true
        val file = File(MediaTemp.pending(app).apply { mkdirs() }, "${UUID.randomUUID()}.m4a${MediaTemp.PART}")
        @Suppress("DEPRECATION")
        val next = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(app) else MediaRecorder()
        return try {
            next.setAudioSource(MediaRecorder.AudioSource.MIC)
            next.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            next.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            next.setAudioSamplingRate(16_000)
            next.setAudioChannels(1)
            // About 14 MB an hour, which is enough for speech.
            next.setAudioEncodingBitRate(32_000)
            next.setMaxDuration(MAX_RECORDING_MS)
            next.setOnErrorListener { _, _, _ -> stopRecording(keep = true, failed = true) }
            next.setOnInfoListener { _, what, _ -> if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) stopRecording(keep = true) }
            next.setOutputFile(file.path)
            next.prepare()
            next.start()
            recorder = next
            recordingFile = file
            recorded.value = null
            recordingSince.value = SystemClock.elapsedRealtime()
            true
        } catch (e: Exception) {
            next.release()
            file.delete()
            false
        }
    }

    /**
     * A kept recording is moved aside and deleted only once saved. [open] asks for the new item to be
     * shown then. [failed] means the recorder broke: what it wrote is kept even if it cannot be closed.
     */
    fun stopRecording(keep: Boolean, open: Boolean = false, failed: Boolean = false) {
        val active = recorder ?: return
        val file = recordingFile!!
        recorder = null
        recordingFile = null
        recordingSince.value = null
        // stop() throws when nothing was captured.
        val complete = runCatching { active.stop() }.isSuccess
        active.release()
        if (!keep || !(complete || failed) || file.length() == 0L) {
            file.delete()
            if (keep) say("Nothing was recorded.")
            return
        }
        if (failed) say("Recording stopped by a microphone error. What was recorded is kept, but may not play.")
        saveRecording(file, open)
    }

    /** Apart from [stopRecording] so a test can save a finished file on a device with no microphone. */
    internal fun saveRecording(file: File, open: Boolean) {
        val visit = recordingVisit
        save(MediaTemp.keep(app, file, "Recording ${stamp()}.m4a"), "Recording") { if (open && visit == recordingVisit) recorded.value = it }
    }

    private fun stamp() = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm.ss"))

    /** A new file for the camera app to write, and the address it may write it through. */
    fun newCapture(): Pair<String, Uri> {
        MediaTemp.pending(app).mkdirs()
        val file = File(MediaTemp.captures(app).apply { mkdirs() }, "${UUID.randomUUID()}.jpg")
        return file.name to FileProvider.getUriForFile(app, "${app.packageName}.capture", file)
    }

    fun photoTaken(name: String, taken: Boolean) {
        if (name.isEmpty()) return
        val file = File(MediaTemp.captures(app), File(name).name)
        if (!taken || file.length() == 0L) {
            file.delete()
            return
        }
        save(MediaTemp.keep(app, file, "Photo ${stamp()}.jpg"), "Photo") {}
    }

    private fun save(file: File, what: String, done: (Long) -> Unit) {
        app.scope.launch {
            try {
                app.ready.await()
                val item = app.importer.saveCapture(file) ?: return@launch
                say("$what saved.")
                done(item.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say(Importer.captureNotSaved(what, e))
            }
        }
    }

    override fun onCleared() {
        stopRecording(keep = true)
    }

    private companion object {
        const val MAX_RECORDING_MS = 3 * 60 * 60 * 1000
    }
}
