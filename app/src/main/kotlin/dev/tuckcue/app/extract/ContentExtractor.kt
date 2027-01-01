package dev.tuckcue.app.extract

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.os.Build
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.AttachmentStore
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

data class Extraction(
    val text: String = "",
    val meta: String = "",
    val status: AnalysisStatus = AnalysisStatus.LOCAL_COMPLETE,
    val note: String = "",
)

/** Reads what the saved copy actually contains. A URL is never treated as the page or video behind it. */
class ContentExtractor(private val attachments: AttachmentStore, private val ocr: Ocr) {

    suspend fun extract(item: Item): Extraction = withContext(Dispatchers.IO) {
        val name = item.attachment
        when {
            name == null && item.kind == Kind.URL ->
                Extraction(note = "Link saved.")
            name == null -> Extraction()
            item.kind == Kind.IMAGE -> image(name, item.sizeBytes)
            item.kind == Kind.PDF -> pdf(name, item.sizeBytes)
            item.mime?.startsWith("text/") == true -> Extraction(
                attachments.read(name).bufferedReader().use { it.readUpTo(MAX_TEXT) },
                status = if (item.sizeBytes > MAX_TEXT) AnalysisStatus.PARTIAL else AnalysisStatus.LOCAL_COMPLETE,
            )
            item.mime in OFFICE -> office(name, OFFICE.getValue(item.mime!!))
            item.mime == EPUB -> document(Documents.epub(attachments.read(name)))
            item.mime == XLSX -> document(Documents.xlsx(attachments.read(name)))
            // A recording has no words until the owner asks for a transcript.
            item.kind == Kind.AUDIO || item.kind == Kind.VIDEO -> Extraction()
            else -> Extraction(status = AnalysisStatus.UNSUPPORTED, note = "File saved. Its text cannot be read yet.")
        }
    }

    private suspend fun image(name: String, size: Long): Extraction {
        if (size > MAX_IMAGE_BYTES) {
            return Extraction(status = AnalysisStatus.UNSUPPORTED, note = "Image is too large to read.")
        }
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
        val note = when {
            read.text.isEmpty() -> "No text found in the image."
            read.hardToRead -> LocalFacts.HARD_TO_READ
            else -> ""
        }
        return Extraction(read.text, dimensions, note = note)
    }

    private fun document(read: Documents.Text) = Extraction(
        read.text,
        status = if (read.cut) AnalysisStatus.PARTIAL else AnalysisStatus.LOCAL_COMPLETE,
        note = if (read.cut) "Only the start of this document was read." else "",
    )

    /** Word, PowerPoint and OpenDocument files are ZIP archives of XML; only their text is read. */
    private fun office(name: String, parts: Regex): Extraction {
        val text = StringBuilder()
        var cut = false
        ZipInputStream(attachments.read(name)).use { zip ->
            while (text.length < MAX_TEXT) {
                val entry = zip.nextEntry ?: break
                if (!parts.matches(entry.name)) continue
                // Bounded, so a crafted archive cannot expand without limit.
                val reader = zip.reader()
                val xml = reader.readUpTo(MAX_XML)
                cut = cut || xml.length >= MAX_XML
                text.appendLine(plainText(xml))
            }
        }
        cut = cut || text.length > MAX_TEXT
        return Extraction(
            text.toString().trim().take(MAX_TEXT),
            status = if (cut) AnalysisStatus.PARTIAL else AnalysisStatus.LOCAL_COMPLETE,
            note = if (cut) "Only the start of this document was read." else "",
        )
    }

    private suspend fun pdf(name: String, size: Long): Extraction {
        val descriptor = attachments.openSeekable(name, size)
        val renderer = try {
            PdfRenderer(descriptor)
        } catch (e: Exception) {
            descriptor.close()
            if (e !is SecurityException) throw e
            return Extraction(status = AnalysisStatus.UNSUPPORTED, note = "Password-protected PDF.")
        }
        renderer.use { pdf ->
            val pages = minOf(pdf.pageCount, MAX_PAGES)
            val text = StringBuilder()
            for (index in 0 until pages) {
                coroutineContext.ensureActive()
                pdf.openPage(index).use { page ->
                    // Text layer extraction exists from Android 15; scans and older phones use OCR.
                    val layer = if (Build.VERSION.SDK_INT >= 35) page.textContents.joinToString("\n") { it.text } else ""
                    text.appendLine(layer.ifBlank { ocr.recognize(page) })
                }
            }
            val partial = pdf.pageCount > pages
            return Extraction(
                text.toString().trim().take(MAX_TEXT),
                "${pdf.pageCount} pages",
                if (partial) AnalysisStatus.PARTIAL else AnalysisStatus.LOCAL_COMPLETE,
                if (partial) "Only the first $pages pages were read." else "",
            )
        }
    }

    private suspend fun Ocr.recognize(page: PdfRenderer.Page): String {
        val scale = minOf(2f, MAX_SIDE.toFloat() / maxOf(page.width, page.height))
        val bitmap = Bitmap.createBitmap((page.width * scale).toInt(), (page.height * scale).toInt(), Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        return try { recognize(bitmap).text } finally { bitmap.recycle() }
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
        private val OFFICE = mapOf(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to Regex("word/document\\.xml"),
            "application/vnd.openxmlformats-officedocument.presentationml.presentation" to Regex("ppt/slides/slide\\d+\\.xml"),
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
