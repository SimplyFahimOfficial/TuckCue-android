package dev.tuckcue.app.extract

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Build
import dev.tuckcue.app.storage.AttachmentStore
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.SegmentKind
import dev.tuckcue.app.storage.putReading
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** An open PDF. The platform renderer allows one page at a time, so every call is serialised. */
class PdfPages(store: AttachmentStore, file: String, size: Long) : AutoCloseable {
    private val renderer: PdfRenderer
    private var closed = false

    init {
        if (!store.exists(file)) throw MediaProblem("The stored file is missing.")
        val descriptor = store.openSeekable(file, size)
        renderer = try {
            PdfRenderer(descriptor)
        } catch (e: Exception) {
            descriptor.close()
            throw MediaProblem(if (e is SecurityException) "Password-protected PDF." else "This PDF cannot be opened.")
        }
    }

    val count = renderer.pageCount

    /** Page [index] (0-based) on white, [width] pixels wide unless that would pass the side limit. */
    @Synchronized
    fun render(index: Int, width: Int): Bitmap {
        check(!closed) { "Closed" }
        return renderer.openPage(index).use { draw(it, width.toFloat() / it.width) }
    }

    /** The page's own text layer, which only Android 15 and later can read. Empty for a scan. */
    @Synchronized
    fun textLayer(index: Int): String {
        check(!closed) { "Closed" }
        if (Build.VERSION.SDK_INT < 35) return ""
        return renderer.openPage(index).use { page -> page.textContents.joinToString("\n") { it.text } }
    }

    private fun draw(page: PdfRenderer.Page, wanted: Float): Bitmap {
        val scale = minOf(wanted, ContentExtractor.MAX_SIDE.toFloat() / maxOf(page.width, page.height))
        val bitmap = Bitmap.createBitmap(
            (page.width * scale).toInt().coerceAtLeast(1), (page.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888,
        )
        bitmap.eraseColor(Color.WHITE)
        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        return bitmap
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        renderer.close()
    }

    companion object {
        /** Beyond this the rest of a document is not read. */
        const val MAX_READ = 200
    }
}

/**
 * Stores each page's text as a PAGE segment, through OCR where there is no text layer. Pages already
 * read or corrected are skipped, so a cancelled run resumes. Returns what could not be done, or null.
 */
suspend fun Repository.readPdfPages(file: MediaFile, ocr: Ocr, progress: (Int, Int) -> Unit = { _, _ -> }): String? =
    withContext(Dispatchers.IO) {
        PdfPages(attachments, file.file, file.size).use { pdf ->
            val read = knowledge.segments(file.itemId)
                .filter { it.kind == SegmentKind.PAGE && it.attachmentId == file.attachmentId }.mapNotNull { it.page }.toSet()
            val last = minOf(pdf.count, PdfPages.MAX_READ)
            for (index in 0 until last) {
                coroutineContext.ensureActive()
                progress(index, last)
                if (index + 1 in read) continue
                var text = pdf.textLayer(index).trim()
                var hard = false
                if (text.isEmpty()) {
                    val bitmap = pdf.render(index, 1600)
                    val result = try { ocr.recognize(bitmap) } finally { bitmap.recycle() }
                    text = result.text
                    hard = result.hardToRead
                }
                if (text.isEmpty()) continue
                val segment = ContentSegment(
                    itemId = file.itemId, attachmentId = file.attachmentId, kind = SegmentKind.PAGE, page = index + 1,
                    text = text.take(50_000), source = "On this phone", uncertain = hard, createdAt = System.currentTimeMillis(),
                )
                if (!putReading(segment)) break
            }
            progress(last, last)
            if (pdf.count > last) "Only the first $last of ${pdf.count} pages were read." else null
        }
    }
