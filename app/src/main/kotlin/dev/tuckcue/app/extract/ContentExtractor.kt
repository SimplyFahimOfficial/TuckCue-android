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
                Extraction(note = "Link saved. Page content and media were not fetched.")
            name == null -> Extraction()
            item.kind == Kind.IMAGE -> image(name, item.sizeBytes)
            item.kind == Kind.PDF -> pdf(name, item.sizeBytes)
            item.mime?.startsWith("text/") == true -> Extraction(
                attachments.read(name).bufferedReader().use { it.readUpTo(MAX_TEXT) },
                status = if (item.sizeBytes > MAX_TEXT) AnalysisStatus.PARTIAL else AnalysisStatus.LOCAL_COMPLETE,
            )
            item.kind == Kind.AUDIO || item.kind == Kind.VIDEO -> Extraction(
                status = AnalysisStatus.UNSUPPORTED,
                note = "Media saved. Transcription is not available on this device.",
            )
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
        val text = try { ocr.recognize(bitmap) } finally { bitmap.recycle() }
        return Extraction(text, dimensions, note = if (text.isEmpty()) "No text found in the image." else "")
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
                    text.appendLine(layer.ifBlank { ocrPage(page) })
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

    private suspend fun ocrPage(page: PdfRenderer.Page): String {
        val scale = minOf(2f, MAX_SIDE.toFloat() / maxOf(page.width, page.height))
        val bitmap = Bitmap.createBitmap((page.width * scale).toInt(), (page.height * scale).toInt(), Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        return try { ocr.recognize(bitmap) } finally { bitmap.recycle() }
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

    private companion object {
        const val MAX_TEXT = 200_000
        const val MAX_PAGES = 20
        const val MAX_SIDE = 3000
        const val MAX_IMAGE_BYTES = 40L shl 20
    }
}
