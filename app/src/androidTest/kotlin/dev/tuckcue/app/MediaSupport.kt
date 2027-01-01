package dev.tuckcue.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.defaultPrivacy
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A silent 16 kHz mono recording of [seconds], as a WAV file. */
fun wav(seconds: Int): ByteArray {
    val data = seconds * 32_000
    return ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()).putInt(36 + data).put("WAVEfmt ".toByteArray())
        putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16)
        put("data".toByteArray()).putInt(data)
    }.array()
}

fun words(vararg lines: String, width: Int = 1080, height: Int = 600): Bitmap {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 56f; color = Color.BLACK }
    Canvas(bitmap).apply {
        drawColor(Color.WHITE)
        lines.forEachIndexed { i, line -> drawText(line, 40f, 120f + i * 300f, paint) }
    }
    return bitmap
}

fun Bitmap.png(): ByteArray = ByteArrayOutputStream().also { compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

/** Saves [bytes] as an item the way a finished capture leaves it. */
suspend fun Repository.media(
    bytes: ByteArray, kind: Kind, mime: String, title: String = "Synthetic $kind", privacy: Privacy = defaultPrivacy(kind),
): Item {
    val file = attachments.write(bytes.inputStream())
    return insert(
        Item(
            kind = kind, title = title, attachment = file.name, sizeBytes = file.size, sha256 = file.sha256, mime = mime,
            privacy = privacy, analyzedRevision = 1, extractorVersion = 1, createdAt = 1,
        ),
    )
}
