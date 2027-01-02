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
import dev.tuckcue.app.analysis.Region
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

    /** Lets a test keep a recognition waiting while it changes what is being read. */
    internal suspend fun <T> holding(block: suspend () -> T): T = mutex.withLock { block() }

    /** [confidence] is the engine's own estimate out of 100, not a measured accuracy. */
    data class Result(
        val text: String, val hardToRead: Boolean = false, val confidence: Int = 0,
        /** Paragraphs and where they are. Empty when the picture had to be turned to be read. */
        val blocks: List<Block> = emptyList(),
    )

    data class Block(val region: Region, val text: String)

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
                // A blank or flat picture has nothing that another pass could find. Faint text is stretched first.
                val retries = if (contrast(bitmap) < 12) emptyList() else listOf(0, 90, 270, 180)
                for (degrees in retries) {
                    if (best.confidence >= GOOD) break
                    coroutineContext.ensureActive()
                    val copy = enhanced(bitmap, degrees)
                    val next = try { read(tesseract, copy) } finally { copy.recycle() }
                    if (next.score > best.score) best = if (degrees == 0) next else Pass(next.text, next.confidence)
                }
                Result(
                    best.text, hardToRead = best.text.isNotEmpty() && best.confidence < GOOD, confidence = best.confidence,
                    blocks = best.blocks,
                )
            } finally {
                tesseract.recycle()
            }
        }
    }

    private class Pass(val text: String, val confidence: Int, val blocks: List<Block> = emptyList()) {
        /** Confidence alone would prefer two sure characters over a page read fairly well. */
        val score = confidence.toLong() * confidence * text.count { it.isLetterOrDigit() }
    }

    private fun read(tesseract: TessBaseAPI, bitmap: Bitmap): Pass {
        tesseract.setImage(bitmap)
        val text = tesseract.utF8Text.orEmpty().trim()
        return Pass(text, tesseract.meanConfidence(), if (text.isEmpty()) emptyList() else blocks(tesseract, bitmap))
    }

    private fun blocks(tesseract: TessBaseAPI, bitmap: Bitmap): List<Block> {
        val iterator = tesseract.resultIterator ?: return emptyList()
        val level = TessBaseAPI.PageIteratorLevel.RIL_PARA
        try {
            iterator.begin()
            return buildList {
                do {
                    val text = iterator.getUTF8Text(level)?.trim().orEmpty()
                    val box = iterator.getBoundingRect(level)
                    if (text.isEmpty() || box == null) continue
                    // One line of a tall screenshot can be thinner than the smallest selectable area.
                    fun span(from: Int, to: Int, size: Int): Pair<Float, Float> {
                        val start = (from.toFloat() / size).coerceIn(0f, 1f - 2 * Region.MIN)
                        return start to (to.toFloat() / size).coerceIn(start + 1.5f * Region.MIN, 1f)
                    }
                    val across = span(box.left, box.right, bitmap.width)
                    val down = span(box.top, box.bottom, bitmap.height)
                    Region.between(across.first, down.first, across.second, down.second)?.let { add(Block(it, text)) }
                } while (iterator.next(level))
            }
        } finally {
            iterator.delete()
        }
    }

    /** Brightness of a grid of pixels. */
    private fun samples(source: Bitmap): IntArray {
        val columns = minOf(source.width, SAMPLE)
        val rows = minOf(source.height, SAMPLE)
        return IntArray(columns * rows) { i ->
            val c = source.getPixel(i % columns * source.width / columns, i / columns * source.height / rows)
            (Color.red(c) + Color.green(c) + Color.blue(c)) / 3
        }
    }

    private fun contrast(source: Bitmap): Int = samples(source).let { it.max() - it.min() }

    /** Grey, dark-on-light, contrast stretched to the full range, upscaled if small, and turned by [degrees]. */
    private fun enhanced(source: Bitmap, degrees: Int): Bitmap {
        val longest = maxOf(source.width, source.height)
        val scale = if (longest < 500) 3f else if (longest < 1500) 2f else 1f
        val values = samples(source).also { it.sort() }
        // The extreme half percent is ignored, so one stray pixel does not decide the range.
        val low = values[values.size / 200]
        val high = values[values.size - 1 - values.size / 200]
        val gain = if (high - low in 1..200) 255f / (high - low) else 1f
        val shift = if (gain > 1f) -low * gain else 0f
        val matrix = ColorMatrix().apply { setSaturation(0f) }
        matrix.postConcat(
            ColorMatrix(floatArrayOf(gain, 0f, 0f, 0f, shift, 0f, gain, 0f, 0f, shift, 0f, 0f, gain, 0f, shift, 0f, 0f, 0f, 1f, 0f)),
        )
        // Dark-mode screenshots are inverted.
        if (values.average() < 110) {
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
        private const val SAMPLE = 256
    }
}
