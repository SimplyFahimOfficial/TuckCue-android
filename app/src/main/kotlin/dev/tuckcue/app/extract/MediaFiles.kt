package dev.tuckcue.app.extract

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import dev.tuckcue.app.analysis.AudioParts
import dev.tuckcue.app.analysis.MediaModels
import dev.tuckcue.app.analysis.Part
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.analysis.Region
import dev.tuckcue.app.analysis.Selection
import dev.tuckcue.app.capture.Importer
import dev.tuckcue.app.storage.Attachment
import dev.tuckcue.app.storage.AttachmentStore
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.SegmentKind
import dev.tuckcue.app.storage.putReading
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest
import java.util.UUID

/** One picture, recording, video or PDF of an item. [attachmentId] 0 is the item's own file. */
data class MediaFile(
    val itemId: Long,
    val attachmentId: Long,
    val file: String,
    val name: String,
    val mime: String?,
    val size: Long,
    val kind: Kind,
)

/** The item's own file first, then its added files; anything that is not media or a PDF is left out. */
fun mediaFiles(item: Item, attachments: List<Attachment>): List<MediaFile> {
    val own = item.attachment?.let {
        val kind = if (item.kind in MEDIA_KINDS) item.kind else Importer.kindFor(item.mime, item.title)
        MediaFile(item.id, 0, it, item.title, item.mime, item.sizeBytes, kind)
    }
    val added = attachments.map {
        MediaFile(item.id, it.id, it.file, it.name, it.mime, it.sizeBytes, Importer.kindFor(it.mime, it.name))
    }
    return (listOfNotNull(own) + added).filter { it.kind in MEDIA_KINDS }
}

suspend fun Repository.mediaFiles(item: Item): List<MediaFile> = mediaFiles(item, library.attachments(item.id))

private val MEDIA_KINDS = setOf(Kind.IMAGE, Kind.AUDIO, Kind.VIDEO, Kind.PDF)

/** Serves a player or parser from encrypted storage, so no plaintext copy is ever written. */
class EncryptedMediaSource(private val channel: SeekableByteChannel, private val plainSize: Long) : MediaDataSource() {
    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= plainSize) return -1
        if (size == 0) return 0
        channel.position(position)
        val out = ByteBuffer.wrap(buffer, offset, size)
        while (out.hasRemaining()) if (channel.read(out) <= 0) break
        return (out.position() - offset).takeIf { it > 0 } ?: -1
    }

    override fun getSize() = plainSize

    @Synchronized
    override fun close() = channel.close()
}

fun AttachmentStore.mediaSource(file: String, size: Long) = EncryptedMediaSource(openChannel(file), size)

/** A reason the owner can be shown. */
class MediaProblem(message: String) : Exception(message)

/** The exact bytes a request would carry. [hash] identifies their content. */
class Payload(
    val bytes: ByteArray,
    val hash: String,
    val extension: String,
    val durationMs: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    /** The bytes are the stored file as it is, so tags inside it go along. */
    val tagged: Boolean = false,
    /**
     * For a recording sent in parts, as planned for review: where each part ends. [bytes] is then
     * empty, [hash] lists each part's hash and [size] is what they come to together.
     */
    val ends: List<Long> = emptyList(),
    val size: Long = bytes.size.toLong(),
)

object Pictures {
    const val SEND_SIDE = 1536

    /** Upright (EXIF applied), software ARGB, no larger than [maxSide]. */
    fun decode(store: AttachmentStore, file: String, size: Long, maxSide: Int): Bitmap {
        if (size > ContentExtractor.MAX_IMAGE_BYTES) throw MediaProblem("The picture is too large to read.")
        if (!store.exists(file)) throw MediaProblem("The stored file is missing.")
        val bytes = store.read(file).use { it.readBytes() }
        val decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            var sample = 1
            while (maxOf(info.size.width, info.size.height) / sample > maxSide) sample *= 2
            decoder.setTargetSampleSize(sample)
        }
        if (decoded.config == Bitmap.Config.ARGB_8888) return decoded
        return decoded.copy(Bitmap.Config.ARGB_8888, false).also { decoded.recycle() }
    }

    fun crop(bitmap: Bitmap, region: Region?): Bitmap {
        if (region == null) return bitmap
        val left = (region.left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
        val top = (region.top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        val width = ((region.right * bitmap.width).toInt() - left).coerceIn(1, bitmap.width - left)
        val height = ((region.bottom * bitmap.height).toInt() - top).coerceIn(1, bitmap.height - top)
        return Bitmap.createBitmap(bitmap, left, top, width, height)
    }

    /** JPEG on white, at most [SEND_SIDE] on a side. The same input gives the same bytes. */
    fun jpeg(bitmap: Bitmap): Payload {
        val scale = minOf(1f, SEND_SIDE.toFloat() / maxOf(bitmap.width, bitmap.height))
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        val flat = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        flat.eraseColor(Color.WHITE)
        Canvas(flat).drawBitmap(bitmap, Rect(0, 0, bitmap.width, bitmap.height), Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
        val out = ByteArrayOutputStream()
        flat.compress(Bitmap.CompressFormat.JPEG, 85, out)
        flat.recycle()
        val bytes = out.toByteArray()
        return Payload(bytes, sha256(bytes), "jpg", width = width, height = height)
    }
}

fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).hex()

private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

private fun stored(store: AttachmentStore, file: MediaFile): EncryptedMediaSource {
    if (!store.exists(file.file)) throw MediaProblem("The stored file is missing.")
    return store.mediaSource(file.file, file.size)
}

private fun <T> retrieving(store: AttachmentStore, file: MediaFile, block: (MediaMetadataRetriever) -> T): T =
    stored(store, file).use { source ->
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(source)
            block(retriever)
        } catch (e: MediaProblem) {
            throw e
        } catch (e: RuntimeException) {
            throw MediaProblem("This file cannot be read as audio or video.")
        } finally {
            retriever.release()
        }
    }

fun durationMs(store: AttachmentStore, file: MediaFile): Long = retrieving(store, file) {
    it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { ms -> ms > 0 }
        ?: throw MediaProblem("The length of this recording cannot be read.")
}

/** The picture shown at [atMs]. */
fun videoFrame(store: AttachmentStore, file: MediaFile, atMs: Long): Bitmap = retrieving(store, file) {
    val frame = it.getScaledFrameAtTime(atMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST, Pictures.SEND_SIDE, Pictures.SEND_SIDE)
        ?: throw MediaProblem("No picture could be read at this moment.")
    if (frame.config == Bitmap.Config.ARGB_8888) frame else frame.copy(Bitmap.Config.ARGB_8888, false)
}

/** [count] moments spread through [durationMs]: the middle of each equal slice. */
fun frameTimes(durationMs: Long, count: Int = 6): List<Long> =
    (0 until count).map { durationMs * (2 * it + 1) / (2 * count) }.distinct()

/**
 * Reads the text in a few frames on this phone and stores each non-empty one as a FRAME segment.
 * Moments already read are skipped. Returns how many readings were added.
 */
suspend fun Repository.readVideoFrames(file: MediaFile, ocr: Ocr, progress: (Int, Int) -> Unit = { _, _ -> }): Int =
    withContext(Dispatchers.IO) {
        val times = frameTimes(durationMs(attachments, file))
        val done = knowledge.segments(file.itemId)
            .filter { it.kind == SegmentKind.FRAME && it.attachmentId == file.attachmentId }.map { it.startMs }.toSet()
        var added = 0
        for ((index, atMs) in times.withIndex()) {
            ensureActive()
            progress(index, times.size)
            if (atMs in done) continue
            val bitmap = videoFrame(attachments, file, atMs)
            val read = try { ocr.recognize(bitmap) } finally { bitmap.recycle() }
            if (read.text.isEmpty()) continue
            val segment = ContentSegment(
                itemId = file.itemId, attachmentId = file.attachmentId, kind = SegmentKind.FRAME, startMs = atMs,
                text = read.text, source = "On this phone", uncertain = read.hardToRead, createdAt = System.currentTimeMillis(),
            )
            if (!putReading(segment)) break
            added++
        }
        added
    }

/** An MP3 without its ID3v2 header, ID3v1 trailer and APEv2 tag, which can name people and places. */
fun stripMp3Tags(bytes: ByteArray): ByteArray {
    fun at(offset: Int, mark: String) = offset >= 0 && offset + mark.length <= bytes.size &&
        mark.indices.all { bytes[offset + it] == mark[it].code.toByte() }
    var start = 0
    while (at(start, "ID3") && start + 10 <= bytes.size) {
        var size = 0
        for (i in 6..9) size = (size shl 7) or (bytes[start + i].toInt() and 0x7f)
        val footer = if (bytes[start + 5].toInt() and 0x10 != 0) 10 else 0
        start = minOf(bytes.size, start + 10 + size + footer)
    }
    var end = bytes.size
    fun number(offset: Int) = (0..3).sumOf { (bytes[offset + it].toInt() and 0xff).toLong() shl (8 * it) }
    // Tags are appended in no fixed order, so take them off until none is left at the end.
    while (true) {
        val before = end
        if (end - 128 >= start && at(end - 128, "TAG")) {
            end -= 128
            if (end - 227 >= start && at(end - 227, "TAG+")) end -= 227
        }
        if (end - 32 >= start && at(end - 32, "APETAGEX")) {
            // The stated size leaves out the header, which flag bit 31 says is there.
            val size = number(end - 20) + if (number(end - 12) and 0x80000000L != 0L) 32 else 0
            end = maxOf(start.toLong(), end - maxOf(32L, size)).toInt()
        }
        if (end - 10 >= start && at(end - 10, "3DI")) {
            // An ID3v2.4 tag at the end: header, body and this footer.
            var size = 0
            for (i in end - 4 until end) size = (size shl 7) or (bytes[i].toInt() and 0x7f)
            end = maxOf(start, end - size - 20)
        }
        if (end - 15 >= start && at(end - 9, "LYRICS200")) {
            val size = String(bytes, end - 15, 6, Charsets.US_ASCII).toIntOrNull() ?: 0
            end = maxOf(start, end - size - 15)
        }
        if (end == before) break
    }
    return bytes.copyOfRange(start, end)
}

/** Plaintext that has to exist for a while. All but [pending] is swept at the next start. */
object MediaTemp {
    fun tracks(context: android.content.Context) = File(context.cacheDir, "media-tmp")
    /** Shared with the camera app through the FileProvider; see res/xml/file_paths.xml. */
    fun captures(context: android.content.Context) = File(context.cacheDir, "capture")

    /**
     * Recordings and photos not yet saved. One still being recorded ends in [PART]; finishing it is a
     * rename within this directory, which needs no space. Only unfinished ones are ever swept: until
     * saved, a finished one is the only copy.
     */
    fun pending(context: android.content.Context) = File(context.noBackupFilesDir, "pending")

    const val PART = ".part"

    private val STAGED = Regex("(backup|snapshot)\\d*\\.(tcbk|bin)")

    /** The finished captures in [dir]. */
    fun finished(dir: File): List<File> = dir.listFiles().orEmpty().filterNot { it.name.endsWith(PART) }

    /** Moves a finished capture out of reach of [sweep]. Its new file name becomes the item's title. */
    fun keep(context: android.content.Context, file: File, title: String): File {
        val dir = pending(context).apply { mkdirs() }
        var target = File(dir, title)
        var n = 2
        while (target.exists()) target = File(dir, "${title.substringBeforeLast('.')} (${n++}).${title.substringAfterLast('.')}")
        return if (file.renameTo(target)) target else file
    }

    /**
     * At process start. A camera result can arrive after the process was recreated, so a photo less
     * than an hour old is left for it.
     */
    fun sweep(context: android.content.Context, now: Long = System.currentTimeMillis()) {
        pending(context).listFiles()?.filter { it.name.endsWith(PART) }?.forEach { it.delete() }
        // Where earlier builds recorded.
        File(context.noBackupFilesDir, "recording").deleteRecursively()
        tracks(context).deleteRecursively()
        // A backup being staged or restored when the process died: encrypted, but a whole library that
        // permanent deletion would otherwise never reach.
        context.cacheDir.listFiles()?.filter { STAGED.matches(it.name) && it.lastModified() < now }?.forEach { it.delete() }
        captures(context).listFiles()?.filter { it.lastModified() < now - 3_600_000L }?.forEach { it.delete() }
    }
}

private const val MAX_SAMPLE = 1 shl 20

/** The first sound track of a file, read from encrypted storage. */
private class Sound(store: AttachmentStore, file: MediaFile) : AutoCloseable {
    private val source = stored(store, file)
    private val extractor = MediaExtractor()
    val format: MediaFormat

    init {
        try {
            extractor.setDataSource(source)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw MediaProblem("This file has no sound.")
            format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    /** Only AAC can be cut into files that stand alone. */
    val splittable get() = format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC

    /** Each sample from [fromUs] up to [toUs]: its size, time and flags, read into [buffer] if given. */
    fun samples(fromUs: Long = 0, toUs: Long = Long.MAX_VALUE, buffer: ByteBuffer? = null, each: (Int, Long, Int) -> Unit) {
        if (fromUs > 0) extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        while (true) {
            val size = if (buffer != null) extractor.readSampleData(buffer, 0) else extractor.sampleSize.toInt()
            if (size < 0) break
            val time = extractor.sampleTime.coerceAtLeast(0)
            if (time >= toUs) break
            if (time >= fromUs) each(size, time, extractor.sampleFlags)
            extractor.advance()
        }
    }

    override fun close() {
        extractor.release()
        source.close()
    }
}

/** What one request's sound is identified by: the containers record when they were made, so not those. */
private class SoundHash {
    private val digest = MessageDigest.getInstance("SHA-256")
    private val stamp = ByteBuffer.allocate(8)

    fun add(buffer: ByteBuffer, size: Int, timeUs: Long) {
        digest.update(buffer.array(), 0, size)
        digest.update(stamp.putLong(0, timeUs).array())
    }

    fun hex() = digest.digest().hex()
}

private fun <T> separating(block: () -> T): T = try {
    block()
} catch (e: MediaProblem) {
    throw e
} catch (e: IOException) {
    throw e
} catch (e: RuntimeException) {
    throw MediaProblem("The sound of this file could not be separated.")
}

/**
 * Copies only the sound, or the part of it between [fromMs] and [toMs], into a bounded temporary m4a,
 * returns its bytes and deletes it. The hash covers the sound samples.
 */
fun audioTrack(
    store: AttachmentStore, file: MediaFile, dir: File, maxBytes: Int, fromMs: Long = 0, toMs: Long = Long.MAX_VALUE,
): Payload = separating {
    dir.mkdirs()
    val out = File(dir, "${UUID.randomUUID()}.m4a")
    val tooLarge = "The sound of this file is too large to send at once, and only AAC sound can be sent in parts."
    val whole = fromMs == 0L && toMs == Long.MAX_VALUE
    try {
        Sound(store, file).use { sound ->
            val digest = SoundHash()
            val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var written = 0L
            var first = -1L
            var last = 0L
            try {
                val target = try {
                    muxer.addTrack(sound.format)
                } catch (e: RuntimeException) {
                    throw MediaProblem("This sound is in a format that cannot be separated on this phone.")
                }
                muxer.start()
                val buffer = ByteBuffer.allocate(MAX_SAMPLE)
                val info = MediaCodec.BufferInfo()
                val to = if (toMs == Long.MAX_VALUE) toMs else toMs * 1000
                sound.samples(fromMs * 1000, to, buffer) { size, time, flags ->
                    written += size
                    if (written > maxBytes) throw MediaProblem(tooLarge)
                    if (first < 0) first = time
                    last = maxOf(last, time)
                    val key = if (flags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    // A later part starts at its own zero, or the file would open with silence.
                    info.set(0, size, if (whole) time else time - first, key)
                    muxer.writeSampleData(target, buffer, info)
                    digest.add(buffer, size, time)
                }
                if (written == 0L) throw MediaProblem("This file has no sound.")
                muxer.stop()
            } finally {
                // After a failure release() may itself fail; that must not replace the reason.
                runCatching { muxer.release() }
            }
            val format = sound.format
            val duration = if (whole && format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else last - first
            if (out.length() > maxBytes) throw MediaProblem(tooLarge)
            Payload(out.readBytes(), digest.hex(), "m4a", durationMs = (duration / 1000).coerceAtLeast(1))
        }
    } finally {
        out.delete()
    }
}

/** Where to cut a long recording and what each part holds. Null if its sound cannot be cut. */
private fun parts(store: AttachmentStore, file: MediaFile, provider: ProviderId, durationMs: Long): Payload? = separating {
    // Below the limit by enough for the container around the samples.
    val planner = AudioParts.Planner(MediaModels.maxAudioBytes(provider) * 9L / 10)
    Sound(store, file).use { sound ->
        if (!sound.splittable) return@separating null
        sound.samples { size, time, _ -> planner.add(time / 1000, size) }
    }
    val ends = planner.ends(durationMs)
    val hashes = List(ends.size) { SoundHash() }
    var total = 0L
    Sound(store, file).use { sound ->
        val buffer = ByteBuffer.allocate(MAX_SAMPLE)
        var part = 0
        sound.samples(buffer = buffer) { size, time, _ ->
            while (part < ends.lastIndex && time >= ends[part] * 1000) part++
            hashes[part].add(buffer, size, time)
            total += size
            // The end of a part is also the overlap of the next.
            if (part < ends.lastIndex && time >= AudioParts.from(ends, part + 1) * 1000) {
                hashes[part + 1].add(buffer, size, time)
                total += size
            }
        }
    }
    val sent = AudioParts.seconds(provider, ends).sum() * 1000
    Payload(ByteArray(0), hashes.joinToString(",") { it.hex() }, "m4a", durationMs = sent, ends = ends, size = total)
}

/** The one approved part of [selection] that is next to be sent. */
private fun part(store: AttachmentStore, file: MediaFile, selection: Selection, provider: ProviderId, tmp: File): Payload {
    val ends = selection.ends
    val from = AudioParts.from(ends, selection.done)
    val to = if (selection.done == ends.lastIndex) Long.MAX_VALUE else ends[selection.done]
    val sound = audioTrack(store, file, tmp, MediaModels.maxAudioBytes(provider), from, to)
    return Payload(sound.bytes, sound.hash, sound.extension, durationMs = ends[selection.done] - from)
}

/** Builds exactly what [selection] of [file] would send. Nothing here uses the network. */
fun payload(store: AttachmentStore, file: MediaFile, selection: Selection, provider: ProviderId, tmp: File): Payload =
    when (selection.part) {
        Part.IMAGE -> {
            if (file.kind != Kind.IMAGE) throw MediaProblem("This is not a picture.")
            val bitmap = Pictures.decode(store, file.file, file.size, 3000)
            val cut = Pictures.crop(bitmap, selection.region)
            try { Pictures.jpeg(cut) } finally {
                cut.recycle()
                bitmap.recycle()
            }
        }
        Part.FRAME -> {
            if (file.kind != Kind.VIDEO) throw MediaProblem("This is not a video.")
            val frame = videoFrame(store, file, selection.atMs ?: 0)
            val cut = Pictures.crop(frame, selection.region)
            try { Pictures.jpeg(cut) } finally {
                cut.recycle()
                frame.recycle()
            }
        }
        Part.AUDIO -> {
            if (file.kind != Kind.AUDIO) throw MediaProblem("This is not a recording.")
            if (selection.ends.isNotEmpty()) {
                part(store, file, selection, provider, tmp)
            } else {
                val extension = MediaModels.extensionFor(file.mime) ?: file.name.substringAfterLast('.', "").lowercase()
                val max = MediaModels.maxAudioBytes(provider)
                val duration = durationMs(store, file)
                val long = duration > AudioParts.PART_MS || file.size > max
                (if (long) parts(store, file, provider, duration) else null) ?: run {
                    if (file.size > max) {
                        throw MediaProblem(
                            "The recording is larger than the ${max / 1_000_000} MB that can be sent at once, and only " +
                                "AAC sound (m4a, mp4, aac) can be sent in parts.",
                        )
                    }
                    if (provider == ProviderId.GROQ && extension !in MediaModels.GROQ_FORMATS) {
                        throw MediaProblem("GroqCloud does not accept this audio format.")
                    }
                    recording(store, file, extension, max, duration, tmp)
                }
            }
        }
        Part.TRACK -> {
            if (file.kind != Kind.VIDEO) throw MediaProblem("This is not a video.")
            if (selection.ends.isNotEmpty()) {
                part(store, file, selection, provider, tmp)
            } else {
                val duration = durationMs(store, file)
                // A video's size is mostly its pictures, so a large one is measured part by part.
                val long = duration > AudioParts.PART_MS || file.size > MediaModels.maxAudioBytes(provider)
                (if (long) parts(store, file, provider, duration) else null)
                    ?: audioTrack(store, file, tmp, MediaModels.maxAudioBytes(provider))
            }
        }
    }

private fun recording(
    store: AttachmentStore, file: MediaFile, extension: String, maxBytes: Int, duration: Long, tmp: File,
): Payload {
    val original = store.read(file.file).use { it.readBytes() }
    val mp4 = original.size > 8 && String(original, 4, 4, Charsets.ISO_8859_1) == "ftyp"
    // MP4 and AAC are rewritten with the sound samples alone, as a video's sound is.
    if (mp4 || extension == "aac") {
        try {
            val sound = audioTrack(store, file, tmp, maxBytes)
            return Payload(sound.bytes, sound.hash, sound.extension, durationMs = duration)
        } catch (_: MediaProblem) {
            // Not a codec the MP4 writer takes: sent as stored, and the review screen says so.
        }
    }
    val mp3 = !mp4 && extension == "mp3"
    val bytes = if (mp3) stripMp3Tags(original) else original
    return Payload(bytes, sha256(bytes), extension, durationMs = duration, tagged = !mp3)
}
