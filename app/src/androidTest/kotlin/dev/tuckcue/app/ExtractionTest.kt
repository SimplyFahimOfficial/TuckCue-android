package dev.tuckcue.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.analysis.AnalysisPipeline
import dev.tuckcue.app.extract.ContentExtractor
import dev.tuckcue.app.extract.Ocr
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

/** The shipped OCR and PDF path, end to end through encrypted storage, on generated samples. */
@RunWith(AndroidJUnit4::class)
class ExtractionTest {
    private val ocr = Ocr(targetContext)

    private fun page(vararg lines: String, width: Int = 1080, height: Int = 600): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 48f; color = Color.BLACK }
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            lines.forEachIndexed { i, line -> drawText(line, 40f, 100f + i * 120f, paint) }
        }
        return bitmap
    }

    @Test
    fun recognisesThreeScriptsAndACroppedScreenshot(): Unit = runBlocking {
        val bitmap = page("Registration closes Friday", "किताब खरीदनी है", "বই কিনতে হবে")
        val text = ocr.recognize(bitmap).text
        assertTrue(text, text.contains("Registration", ignoreCase = true))
        assertTrue(text, text.contains("किताब"))
        assertTrue(text, text.contains("বই"))
        // Cropping is a platform bitmap operation applied before recognition.
        val top = ocr.recognize(Bitmap.createBitmap(bitmap, 0, 0, 1080, 170)).text
        assertTrue(top, top.contains("Registration", ignoreCase = true))
        assertFalse(top, top.contains("किताब"))
    }

    @Test
    fun readsASidewaysDarkScreenshot(): Unit = runBlocking {
        val upright = page("Registration closes Friday", "Library fee 500 rupees", width = 900, height = 300)
        val dark = Bitmap.createBitmap(upright.width, upright.height, Bitmap.Config.ARGB_8888)
        Canvas(dark).drawBitmap(
            upright, 0f, 0f,
            Paint().apply {
                colorFilter = android.graphics.ColorMatrixColorFilter(
                    floatArrayOf(-1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f),
                )
            },
        )
        val sideways = Bitmap.createBitmap(dark, 0, 0, dark.width, dark.height, android.graphics.Matrix().apply { postRotate(90f) }, true)
        val text = ocr.recognize(sideways).text
        assertTrue(text, text.contains("Registration", ignoreCase = true))
    }

    private suspend fun extract(library: TestLibrary, bytes: ByteArray, kind: Kind, mime: String): String {
        val stored = library.repository.attachments.write(bytes.inputStream())
        val item = Item(kind = kind, title = "t", attachment = stored.name, sizeBytes = stored.size, mime = mime, createdAt = 0)
        return ContentExtractor(library.repository.attachments, ocr).extract(item).text
    }

    private fun pdfOf(draw: (android.graphics.Canvas) -> Unit): ByteArray {
        val pdf = PdfDocument()
        val page = pdf.startPage(PdfDocument.PageInfo.Builder(595, 842, 1).create())
        draw(page.canvas)
        pdf.finishPage(page)
        return ByteArrayOutputStream().also { pdf.writeTo(it) }.toByteArray().also { pdf.close() }
    }

    @Test
    fun aScannedPdfPageWithoutATextLayerIsRead(): Unit = runBlocking {
        // A picture of text, as a scanner produces: there are no characters to extract.
        val scan = page("Scanned invoice 450", width = 560, height = 200)
        val bytes = pdfOf { it.drawBitmap(scan, 10f, 40f, null) }
        TestLibrary().use {
            val text = extract(it, bytes, Kind.PDF, "application/pdf")
            assertTrue(text, text.contains("invoice", ignoreCase = true))
        }
    }

    @Test
    fun aHighBitDepthImageIsRead(): Unit = runBlocking {
        val deep = page("Sixteen bit sample", height = 300).copy(Bitmap.Config.RGBA_F16, false)
        val bytes = ByteArrayOutputStream().also { deep.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        TestLibrary().use {
            val text = extract(it, bytes, Kind.IMAGE, "image/png")
            assertTrue(text, text.contains("sample", ignoreCase = true))
        }
    }

    @Test
    fun wordsReadFromAnImageAreSearchable(): Unit = runBlocking {
        val bytes = ByteArrayOutputStream()
            .also { page("Chemistry timetable", height = 300).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        TestLibrary().use { library ->
            val stored = library.repository.attachments.write(bytes.inputStream())
            val saved = library.repository.insert(
                Item(kind = Kind.IMAGE, title = "Image", attachment = stored.name, sizeBytes = stored.size, mime = "image/png", createdAt = 0),
            )
            AnalysisPipeline(library.repository, ContentExtractor(library.repository.attachments, ocr)).analyze(saved.id)
            assertEquals(listOf(saved.id), library.repository.search("timetable").second.map { it.id })
        }
    }

    @Test
    fun exifRotationIsAppliedBeforeReading(): Unit = runBlocking {
        val upright = page("Receipt total 450", height = 300)
        val sideways = Bitmap.createBitmap(upright, 0, 0, upright.width, upright.height, Matrix().apply { postRotate(-90f) }, true)
        val file = File(targetContext.cacheDir, "rotated.jpg")
        file.outputStream().use { sideways.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        TestLibrary().use {
            val text = extract(it, file.readBytes(), Kind.IMAGE, "image/jpeg")
            assertTrue(text, text.contains("Receipt", ignoreCase = true) && text.contains("450"))
        }
        file.delete()
    }

    @Test
    fun readsPdfThroughAnEncryptedSeekableDescriptor(): Unit = runBlocking {
        val pdf = PdfDocument()
        repeat(2) { index ->
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(595, 842, index + 1).create())
            val paint = Paint().apply { textSize = 24f }
            page.canvas.drawText(if (index == 0) "Physics syllabus" else "Chemistry appendix", 60f, 100f, paint)
            pdf.finishPage(page)
        }
        val bytes = ByteArrayOutputStream().also { pdf.writeTo(it) }.toByteArray()
        pdf.close()
        TestLibrary().use {
            val text = extract(it, bytes, Kind.PDF, "application/pdf")
            assertTrue(text, text.contains("Physics", ignoreCase = true) && text.contains("Chemistry", ignoreCase = true))
        }
    }
}
