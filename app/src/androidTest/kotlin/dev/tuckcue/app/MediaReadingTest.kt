package dev.tuckcue.app

import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.analysis.AnalysisPipeline
import dev.tuckcue.app.analysis.Part
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.analysis.Selection
import dev.tuckcue.app.extract.frameTimes
import dev.tuckcue.app.extract.payload
import dev.tuckcue.app.extract.readVideoFrames
import dev.tuckcue.app.analysis.Region
import dev.tuckcue.app.extract.ContentExtractor
import dev.tuckcue.app.extract.MediaFile
import dev.tuckcue.app.extract.Ocr
import dev.tuckcue.app.extract.Pictures
import dev.tuckcue.app.extract.audioTrack
import dev.tuckcue.app.extract.durationMs
import dev.tuckcue.app.extract.mediaFiles
import dev.tuckcue.app.extract.mediaSource
import dev.tuckcue.app.extract.readPdfPages
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.SegmentKind
import dev.tuckcue.app.storage.editSegment
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class MediaReadingTest {
    private val ocr = Ocr(targetContext)

    private fun test(block: suspend TestLibrary.() -> Unit): Unit = runBlocking { TestLibrary().use { it.block() } }

    @Test
    fun theDataSourceReadsEncryptedBytesAtAnyPosition() = test {
        val plain = Random(1).nextBytes(200_000)
        val stored = repository.attachments.write(plain.inputStream())
        val onDisk = File(attachmentDir, stored.name).readBytes()
        assertFalse(onDisk.size == plain.size)
        assertFalse(String(onDisk, Charsets.ISO_8859_1).contains(String(plain, 100_000, 64, Charsets.ISO_8859_1)))
        repository.attachments.mediaSource(stored.name, stored.size).use { source ->
            assertEquals(plain.size.toLong(), source.size)
            // Across Tink's 64 KiB segments, backwards, and into a non-zero offset of the buffer.
            for ((position, size) in listOf(150_000L to 20_000, 10L to 5, 65_000L to 70_000, 199_990L to 50)) {
                val buffer = ByteArray(size + 3)
                val read = source.readAt(position, buffer, 3, size)
                assertEquals(minOf(size.toLong(), plain.size - position).toInt(), read)
                assertArrayEquals(
                    plain.copyOfRange(position.toInt(), position.toInt() + read), buffer.copyOfRange(3, 3 + read),
                )
            }
            assertEquals(-1, source.readAt(plain.size.toLong(), ByteArray(1), 0, 1))
        }
    }

    @Test
    fun theLengthOfAnEncryptedRecordingIsRead() = test {
        val item = repository.media(wav(3), Kind.AUDIO, "audio/wav")
        assertEquals(3_000L, durationMs(repository.attachments, repository.mediaFiles(item).single()))
    }

    /** One second of synthetic silence as AAC in MP4, standing in for the sound of a video. */
    private fun aac(tagged: Boolean = false): ByteArray {
        val out = File.createTempFile("synthetic", ".m4a", targetContext.cacheDir)
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 16_000, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        if (tagged) muxer.setLocation(12.5f, 76.25f)
        var track = -1
        var sent = 0
        var ended = false
        val info = MediaCodec.BufferInfo()
        while (true) {
            if (!ended) {
                val index = codec.dequeueInputBuffer(10_000)
                if (index >= 0) {
                    val buffer = codec.getInputBuffer(index)!!
                    val size = minOf(buffer.capacity(), 32_000 - sent, 2_048)
                    buffer.clear()
                    buffer.put(ByteArray(size))
                    ended = sent + size >= 32_000
                    codec.queueInputBuffer(index, 0, size, sent * 1_000_000L / 32_000, if (ended) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    sent += size
                }
            }
            val index = codec.dequeueOutputBuffer(info, 10_000)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(codec.outputFormat)
                muxer.start()
            } else if (index >= 0) {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    muxer.writeSampleData(track, codec.getOutputBuffer(index)!!, info)
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        }
        codec.stop()
        codec.release()
        muxer.stop()
        muxer.release()
        return out.readBytes().also { out.delete() }
    }

    @Test
    fun theSoundOfAVideoIsSeparatedRepeatablyAndLeavesNoCopy() = test {
        val stored = repository.attachments.write(aac().inputStream())
        val file = MediaFile(1, 0, stored.name, "clip.mp4", "video/mp4", stored.size, Kind.VIDEO)
        val dir = File(targetContext.cacheDir, "track-test-${System.nanoTime()}")
        val first = audioTrack(repository.attachments, file, dir, 1_000_000)
        Thread.sleep(1_100)
        // The container records the time it was made, so approval and sending must agree on the sound alone.
        assertEquals(first.hash, audioTrack(repository.attachments, file, dir, 1_000_000).hash)
        assertTrue(first.bytes.isNotEmpty())
        assertTrue("${first.durationMs}", first.durationMs in 900L..1_300L)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
        assertTrue(runCatching { audioTrack(repository.attachments, file, dir, 100) }.isFailure)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
        dir.delete()
        Unit
    }

    @Test
    fun anImportedRecordingIsSentWithoutThePlaceStoredInIt() = test {
        val original = aac(tagged = true)
        fun ByteArray.namesThePlace() = String(this, Charsets.ISO_8859_1).contains("+12.5000")
        assertTrue(original.namesThePlace())
        val stored = repository.attachments.write(original.inputStream())
        val file = MediaFile(1, 0, stored.name, "memo.m4a", "audio/mp4", stored.size, Kind.AUDIO)
        val dir = File(targetContext.cacheDir, "audio-test-${System.nanoTime()}")
        fun build() = payload(repository.attachments, file, Selection(0, Part.AUDIO), ProviderId.CLOUDFLARE, dir)
        val first = build()
        assertFalse(first.bytes.namesThePlace())
        assertFalse(first.tagged)
        assertEquals("m4a", first.extension)
        Thread.sleep(1_100)
        // What was approved still matches when it is built again to be sent.
        assertEquals(first.hash, build().hash)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
        dir.delete()
        Unit
    }

    @Test
    fun aFormatWhoseTagsStayIsMarked() = test {
        val item = repository.media(wav(1), Kind.AUDIO, "audio/wav")
        val file = repository.mediaFiles(item).single()
        assertTrue(payload(repository.attachments, file, Selection(0, Part.AUDIO), ProviderId.CLOUDFLARE, targetContext.cacheDir).tagged)
    }

    @Test
    fun textInAVideoIsReadFromSpacedFramesOnce() = test {
        val clip = video(words("Synthetic lecture", width = 640, height = 384), seconds = 3)
        val item = repository.media(clip, Kind.VIDEO, "video/mp4")
        val file = repository.mediaFiles(item).single()
        val added = repository.readVideoFrames(file, ocr)
        val frames = repository.knowledge.segments(item.id)
        assertTrue("$added", added in 1..6)
        assertEquals(added, frames.size)
        val times = frameTimes(durationMs(repository.attachments, file))
        assertTrue(frames.all { it.kind == SegmentKind.FRAME && it.startMs in times })
        assertTrue(frames.first().text, frames.first().text.contains("lecture", ignoreCase = true))
        assertEquals(0, repository.readVideoFrames(file, ocr))
        assertEquals(frames, repository.knowledge.segments(item.id))
    }

    @Test
    fun onlyTheChosenAreaIsRead(): Unit = runBlocking {
        val picture = words("Registration closes", "Library timetable")
        val text = ocr.recognize(Pictures.crop(picture, Region(0f, 0.4f, 1f, 1f))).text
        assertTrue(text, text.contains("timetable", ignoreCase = true))
        assertFalse(text, text.contains("Registration", ignoreCase = true))
    }

    @Test
    fun faintTextIsRead(): Unit = runBlocking {
        val faint = words("Faint synthetic receipt", height = 300)
        val pixels = IntArray(faint.width * faint.height)
        faint.getPixels(pixels, 0, faint.width, 0, 0, faint.width, faint.height)
        // Dark grey text on slightly lighter grey.
        for (i in pixels.indices) {
            val level = 150 + (pixels[i] and 0xff) * 30 / 255
            pixels[i] = android.graphics.Color.rgb(level, level, level)
        }
        faint.setPixels(pixels, 0, faint.width, 0, 0, faint.width, faint.height)
        val text = ocr.recognize(faint).text
        assertTrue(text, text.contains("receipt", ignoreCase = true))
    }

    private fun zip(vararg parts: Pair<String, String>) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            parts.forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
            }
        }
    }.toByteArray()

    @Test
    fun booksAndWorkbooksAreReadIntoSearch() = test {
        val book = repository.media(
            zip("c/one.xhtml" to "<html><body><p>A synthetic wombatron chapter.</p></body></html>"),
            Kind.FILE, ContentExtractor.EPUB,
        )
        val sheet = repository.media(
            zip("xl/worksheets/sheet1.xml" to """<worksheet><row><c t="inlineStr"><is><t>quibblefee</t></is></c></row></worksheet>"""),
            Kind.FILE, ContentExtractor.XLSX,
        )
        val pipeline = AnalysisPipeline(repository, ContentExtractor(repository.attachments, ocr))
        for (item in listOf(book, sheet)) {
            repository.requestReading(item.id)
            pipeline.analyze(item.id)
        }
        assertEquals(listOf(book.id), repository.search("wombatron").second.map { it.id })
        assertEquals(listOf(sheet.id), repository.search("quibblefee").second.map { it.id })
    }

    private fun pdf(vararg pages: String): ByteArray {
        val document = PdfDocument()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 36f }
        pages.forEachIndexed { index, text ->
            val page = document.startPage(PdfDocument.PageInfo.Builder(595, 842, index + 1).create())
            page.canvas.drawText(text, 40f, 100f, paint)
            document.finishPage(page)
        }
        return ByteArrayOutputStream().also { document.writeTo(it) }.toByteArray().also { document.close() }
    }

    @Test
    fun pdfPagesAreStoredWithTheirNumbersAndCorrectionsKept() = test {
        val item = repository.media(pdf("Alpha chapter", "Bravo appendix"), Kind.PDF, "application/pdf")
        val file = repository.mediaFiles(item).single()
        assertEquals(null, repository.readPdfPages(file, ocr))
        var pages = repository.knowledge.segments(item.id)
        assertEquals(listOf(SegmentKind.PAGE, SegmentKind.PAGE), pages.map(ContentSegment::kind))
        assertEquals(listOf(1, 2), pages.map { it.page })
        assertTrue(pages[1].text, pages[1].text.contains("appendix", ignoreCase = true))
        assertEquals(listOf(item.id), repository.search("appendix").second.map { it.id })
        repository.editSegment(pages[0].id, "Alpha chapter corrected")
        repository.readPdfPages(file, ocr)
        pages = repository.knowledge.segments(item.id)
        assertEquals(2, pages.size)
        assertEquals("Alpha chapter corrected", pages[0].text)
    }

    @Test
    fun anImportedPdfKeepsItsPagesWithoutBeingAsked() = test {
        val item = repository.media(pdf("Alpha chapter", "Bravo appendix"), Kind.PDF, "application/pdf")
        repository.requestReading(item.id)
        AnalysisPipeline(repository, ContentExtractor(repository.attachments, ocr, repository)).analyze(item.id)
        assertEquals(listOf(1, 2), repository.knowledge.segments(item.id).map { it.page })
    }

    @Test
    fun readingARecordingAgainKeepsItsTranscript() = test {
        val item = repository.media(wav(1), Kind.AUDIO, "audio/wav")
        repository.knowledge.insert(
            ContentSegment(
                itemId = item.id, kind = SegmentKind.TRANSCRIPT, startMs = 0, endMs = 1_000,
                text = "kept words", source = "synthetic", createdAt = 1,
            ),
        )
        repository.requestReading(item.id)
        AnalysisPipeline(repository, ContentExtractor(repository.attachments, ocr)).analyze(item.id)
        assertEquals("kept words", repository.items.get(item.id)!!.extractedText)
    }
}
