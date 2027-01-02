package dev.tuckcue.app.extract

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.os.Build
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.AttachmentStore
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.SegmentKind
import dev.tuckcue.app.storage.putReading
import dev.tuckcue.app.ui.clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import kotlin.coroutines.coroutineContext

data class Extraction(
    val text: String = "",
    val meta: String = "",
    val status: AnalysisStatus = AnalysisStatus.LOCAL_COMPLETE,
    val note: String = "",
)

/** Reads what the saved copy actually contains. A URL is never treated as the page or video behind it. */
class ContentExtractor(
    private val attachments: AttachmentStore,
    private val ocr: Ocr,
    /** Where pages and areas of pictures are kept as they are read; null keeps only the running text. */
    private val repository: Repository? = null,
) {

    suspend fun extract(item: Item): Extraction = withContext(Dispatchers.IO) {
        val name = item.attachment
        when {
            name == null && item.kind == Kind.URL ->
                Extraction(note = "Link saved.")
            name == null -> Extraction()
            !attachments.exists(name) -> Extraction(status = AnalysisStatus.FAILED, note = "The stored file is missing.")
            item.kind == Kind.IMAGE -> image(item, name)
            item.kind == Kind.PDF -> pdf(item, name)
            Documents.isSubtitles(item.mime, item.title) -> attachments.read(name).bufferedReader().use { reader ->
                val raw = reader.readUpTo(MAX_XML)
                val text = Documents.subtitles(raw.toString())
                document(Documents.Text(text.take(MAX_TEXT), raw.length >= MAX_XML || text.length > MAX_TEXT))
            }
            item.mime?.startsWith("text/") == true -> Extraction(
                attachments.read(name).bufferedReader().use { it.readUpTo(MAX_TEXT) },
                status = if (item.sizeBytes > MAX_TEXT) AnalysisStatus.PARTIAL else AnalysisStatus.LOCAL_COMPLETE,
            )
            item.mime == PPTX -> document(Documents.pptx(attachments.read(name)))
            item.mime in OFFICE -> document(Documents.office(attachments.read(name), OFFICE.getValue(item.mime!!)))
            item.mime == EPUB -> document(Documents.epub(attachments.read(name)))
            item.mime == XLSX -> document(Documents.xlsx(attachments.read(name)))
            // A recording has no words until the owner asks for a transcript.
            item.kind == Kind.AUDIO || item.kind == Kind.VIDEO -> Extraction(meta = length(item, name))
            else -> Extraction(status = AnalysisStatus.UNSUPPORTED, note = "File saved. Its text cannot be read yet.")
        }
    }

    /** How long a recording or video plays, or "" if the phone cannot tell. */
    private fun length(item: Item, name: String): String = try {
        clock(durationMs(attachments, MediaFile(item.id, 0, name, item.title, item.mime, item.sizeBytes, item.kind)))
    } catch (e: MediaProblem) {
        ""
    }

    /**
     * Which of the item's files [name] is; 0 is its own, null if it is no longer either. Asked before the
     * file is read: one removed during a long reading would otherwise pass for the item's own.
     */
    private suspend fun attachmentId(item: Item, name: String): Long? {
        val repository = repository ?: return null
        return repository.library.attachments(item.id).find { it.file == name }?.id
            ?: 0L.takeIf { repository.items.get(item.id)?.attachment == name }
    }

    private suspend fun image(item: Item, name: String): Extraction {
        if (item.sizeBytes > MAX_IMAGE_BYTES) {
            return Extraction(status = AnalysisStatus.UNSUPPORTED, note = "Image is too large to read.")
        }
        val attachmentId = attachmentId(item, name)
        val bytes = attachments.read(name).use { it.readBytes() }
        var dimensions = ""
        // ImageDecoder applies EXIF orientation.
        val decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            dimensions = "${info.size.width}×${info.size.height} px"
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            var sample = 1
            while (maxOf(info.size.width, info.size.height) / sample > MAX_SIDE) sample *= 2
            decoder.setTargetSampleSize(sample)
        }
        // 16-bit and 10-bit sources decode to other formats, which Tesseract rejects.
        val bitmap = if (decoded.config == Bitmap.Config.ARGB_8888) {
            decoded
        } else {
            decoded.copy(Bitmap.Config.ARGB_8888, false).also { decoded.recycle() }
        }
        val read = try { ocr.recognize(bitmap) } finally { bitmap.recycle() }
        // Where on the picture each paragraph is, so that a search result can show it.
        if (repository != null && attachmentId != null) {
            for (block in read.blocks.take(MAX_REGIONS)) {
                repository.putReading(
                    ContentSegment(
                        itemId = item.id, attachmentId = attachmentId, kind = SegmentKind.REGION,
                        region = block.region.toString(), text = block.text, source = "On this phone",
                        uncertain = read.hardToRead, createdAt = System.currentTimeMillis(),
                    ),
                )
            }
        }
        val note = when {
            read.text.isEmpty() -> "No text found in the image."
            read.hardToRead -> LocalFacts.HARD_TO_READ
            else -> ""
        }
        return Extraction(read.text, dimensions, note = note)
    }

    /** A document with no words is not "ready": the owner is told why there are none. */
    private fun document(read: Documents.Text) = when {
        read.problem != null -> Extraction(status = AnalysisStatus.UNSUPPORTED, note = read.problem)
        read.text.isEmpty() && !read.cut ->
            Extraction(status = AnalysisStatus.UNSUPPORTED, note = "No text was found in this file. The original is saved.")
        else -> Extraction(
            read.text,
            status = if (read.cut) AnalysisStatus.PARTIAL else AnalysisStatus.LOCAL_COMPLETE,
            note = if (read.cut) "Only the start of this document was read." else "",
        )
    }

    /** Stores each page it reads as a PAGE segment, and reads none of those again after a restart. */
    private suspend fun pdf(item: Item, name: String): Extraction {
        val attachmentId = attachmentId(item, name)
        val descriptor = attachments.openSeekable(name, item.sizeBytes)
        val renderer = try {
            PdfRenderer(descriptor)
        } catch (e: Exception) {
            descriptor.close()
            val why = if (e is SecurityException) "Password-protected PDF." else "This PDF cannot be opened; it may be damaged."
            return Extraction(status = AnalysisStatus.UNSUPPORTED, note = why)
        }
        val known = repository?.knowledge?.segments(item.id).orEmpty()
            .filter { it.kind == SegmentKind.PAGE && it.attachmentId == attachmentId }
            .mapNotNull { segment -> segment.page?.let { it to segment.text } }.toMap()
        renderer.use { pdf ->
            val pages = minOf(pdf.pageCount, MAX_PAGES)
            val text = StringBuilder()
            for (index in 0 until pages) {
                coroutineContext.ensureActive()
                val stored = known[index + 1]
                if (stored != null) {
                    text.appendLine(stored)
                    continue
                }
                var hard = false
                val page = pdf.openPage(index).use { page ->
                    // Text layer extraction exists from Android 15; scans and older phones use OCR.
                    val layer = if (Build.VERSION.SDK_INT >= 35) page.textContents.joinToString("\n") { it.text } else ""
                    layer.ifBlank { ocr.recognize(page).also { hard = it.hardToRead }.text }
                }.trim()
                text.appendLine(page)
                if (page.isNotEmpty() && attachmentId != null) {
                    repository?.putReading(
                        ContentSegment(
                            itemId = item.id, attachmentId = attachmentId, kind = SegmentKind.PAGE, page = index + 1,
                            text = page.take(50_000), source = "On this phone", uncertain = hard,
                            createdAt = System.currentTimeMillis(),
                        ),
                    )
                }
            }
            val partial = pdf.pageCount > pages
            val words = text.toString().trim().take(MAX_TEXT)
            val note = when {
                partial -> "Only the first $pages pages were read."
                words.isEmpty() -> "No text was found in this PDF."
                else -> ""
            }
            val status = when {
                partial -> AnalysisStatus.PARTIAL
                words.isEmpty() -> AnalysisStatus.UNSUPPORTED
                else -> AnalysisStatus.LOCAL_COMPLETE
            }
            return Extraction(words, "${pdf.pageCount} pages", status, note)
        }
    }

    private suspend fun Ocr.recognize(page: PdfRenderer.Page): Ocr.Result {
        val scale = minOf(2f, MAX_SIDE.toFloat() / maxOf(page.width, page.height))
        val bitmap = Bitmap.createBitmap((page.width * scale).toInt(), (page.height * scale).toInt(), Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        return try { recognize(bitmap) } finally { bitmap.recycle() }
    }

    private fun java.io.Reader.readUpTo(limit: Int): String {
        val out = StringBuilder()
        val buffer = CharArray(8192)
        while (out.length < limit) {
            val read = read(buffer, 0, minOf(buffer.size, limit - out.length))
            if (read < 0) break
            out.appendRange(buffer, 0, read)
        }
        return out.toString()
    }

    companion object {
        private const val PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        private const val MAX_REGIONS = 40
        private val OFFICE = mapOf(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to Regex("word/document\\.xml"),
            "application/vnd.oasis.opendocument.text" to Regex("content\\.xml"),
            "application/vnd.oasis.opendocument.presentation" to Regex("content\\.xml"),
        )

        /** Paragraph ends become new lines, every other tag goes. */
        fun plainText(xml: String): String = xml
            .replace(Regex("</(w:p|a:p|text:p|text:h)>|<(w:br|w:tab|text:tab|text:line-break)\\s*/>"), "\n")
            .replace(Regex("<[^>]*>"), "")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()

        const val EPUB = "application/epub+zip"
        const val XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"

        private const val MAX_XML = 2_000_000
        const val MAX_TEXT = 200_000
        const val MAX_PAGES = 20
        const val MAX_SIDE = 3000
        const val MAX_IMAGE_BYTES = 40L shl 20
    }
}
