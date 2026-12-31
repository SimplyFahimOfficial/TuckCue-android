package dev.tuckcue.app.extract

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import com.googlecode.tesseract.android.TessBaseAPI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** On-device Tesseract OCR for English, Hindi and Bengali. One recognition runs at a time. */
class Ocr(private val context: Context) {
    private val mutex = Mutex()

    data class Result(val text: String, val hardToRead: Boolean = false)

    /**
     * Reads the picture as it is. Only if that reads badly are a cleaned-up copy and the three other
     * orientations tried, and the most legible result is kept.
     */
    suspend fun recognize(bitmap: Bitmap): Result = mutex.withLock {
        withContext(Dispatchers.Default) {
            val data = installData()
            val tesseract = TessBaseAPI()
            try {
                check(tesseract.init(data.absolutePath, LANGUAGES)) { "OCR engine failed to start" }
                var best = read(tesseract, bitmap)
                // shortcut: a photo with no text costs every pass, add orientation detection (osd) if that matters.
                // A blank or flat picture has nothing that another pass could find.
                val retries = if (contrast(bitmap) < 40) emptyList() else listOf(0, 90, 270, 180)
                for (degrees in retries) {
                    if (best.confidence >= GOOD) break
                    coroutineContext.ensureActive()
                    val copy = enhanced(bitmap, degrees)
                    val next = try { read(tesseract, copy) } finally { copy.recycle() }
                    if (next.score > best.score) best = next
                }
                Result(best.text, hardToRead = best.text.isNotEmpty() && best.confidence < GOOD)
            } finally {
                tesseract.recycle()
            }
        }
    }

    private class Pass(val text: String, val confidence: Int) {
        /** Confidence alone would prefer two sure characters over a page read fairly well. */
        val score = confidence.toLong() * confidence * text.count { it.isLetterOrDigit() }
    }

    private fun read(tesseract: TessBaseAPI, bitmap: Bitmap): Pass {
        tesseract.setImage(bitmap)
        val text = tesseract.utF8Text.orEmpty().trim()
        return Pass(text, tesseract.meanConfidence())
    }

    /** Brightness of a sparse grid of pixels. */
    private fun samples(source: Bitmap): List<Int> = buildList {
        for (y in 0 until source.height step maxOf(1, source.height / 64)) {
            for (x in 0 until source.width step maxOf(1, source.width / 64)) {
                val c = source.getPixel(x, y)
                add((Color.red(c) + Color.green(c) + Color.blue(c)) / 3)
            }
        }
    }

    private fun contrast(source: Bitmap): Int = samples(source).let { it.max() - it.min() }

    /** Grey, dark-on-light, upscaled if small, and turned by [degrees]. */
    private fun enhanced(source: Bitmap, degrees: Int): Bitmap {
        val scale = if (maxOf(source.width, source.height) < 1500) 2f else 1f
        val matrix = ColorMatrix().apply { setSaturation(0f) }
        // Dark-mode screenshots are inverted.
        if (samples(source).average() < 110) {
            matrix.postConcat(ColorMatrix(floatArrayOf(-1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f)))
        }
        val turn = Matrix().apply {
            postScale(scale, scale)
            postRotate(degrees.toFloat())
        }
        val bounds = RectF(0f, 0f, source.width.toFloat(), source.height.toFloat()).also { turn.mapRect(it) }
        turn.postTranslate(-bounds.left, -bounds.top)
        val out = Bitmap.createBitmap(bounds.width().toInt(), bounds.height().toInt(), Bitmap.Config.ARGB_8888)
        out.eraseColor(Color.WHITE)
        Canvas(out).drawBitmap(source, turn, Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(matrix) })
        return out
    }

    private fun installData(): File {
        val root = File(context.noBackupFilesDir, "tesseract")
        val dir = File(root, "tessdata").apply { mkdirs() }
        for (language in LANGUAGES.split('+')) {
            val name = "$language.traineddata"
            val target = File(dir, name)
            val expected = context.assets.openFd("tessdata/$name").use { it.length }
            if (target.length() != expected) {
                val part = File(dir, "$name.part")
                context.assets.open("tessdata/$name").use { input -> part.outputStream().use { input.copyTo(it) } }
                check(part.renameTo(target)) { "Could not install OCR data" }
            }
        }
        return root
    }

    companion object {
        const val LANGUAGES = "eng+hin+ben"
        /** Mean confidence, out of 100, above which the first reading is trusted. */
        private const val GOOD = 70
    }
}
