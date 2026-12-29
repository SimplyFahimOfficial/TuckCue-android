package dev.tuckcue.app.extract

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import com.googlecode.tesseract.android.TessBaseAPI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** On-device Tesseract OCR for English, Hindi and Bengali. One recognition runs at a time. */
class Ocr(private val context: Context) {
    private val mutex = Mutex()

    suspend fun recognize(bitmap: Bitmap, crop: Rect? = null, languages: String = LANGUAGES): String = mutex.withLock {
        withContext(Dispatchers.Default) {
            val data = installData()
            val tesseract = TessBaseAPI()
            try {
                check(tesseract.init(data.absolutePath, languages)) { "OCR engine failed to start" }
                tesseract.setImage(bitmap)
                crop?.let { tesseract.setRectangle(it) }
                tesseract.utF8Text.orEmpty().trim()
            } finally {
                tesseract.recycle()
            }
        }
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
    }
}
