package dev.tuckcue.app.sources

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream

private const val EDGE = 720

/** A small JPEG copy of a downloaded picture, or null. Huge images are refused before they are decoded. */
fun thumbnail(bytes: ByteArray): ByteArray? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val width = bounds.outWidth
    val height = bounds.outHeight
    // Tracking pixels and decompression bombs.
    if (width < 32 || height < 32 || width.toLong() * height > 40_000_000) return null
    var sample = 1
    while (maxOf(width, height) / (sample * 2) >= EDGE) sample *= 2
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        ?: return null
    val scale = minOf(1f, EDGE.toFloat() / maxOf(decoded.width, decoded.height))
    val scaled = if (scale < 1f) {
        Bitmap.createScaledBitmap(decoded, (decoded.width * scale).toInt().coerceAtLeast(1), (decoded.height * scale).toInt().coerceAtLeast(1), true)
    } else {
        decoded
    }
    val out = ByteArrayOutputStream()
    scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
    if (scaled !== decoded) scaled.recycle()
    decoded.recycle()
    return out.toByteArray()
}

private const val ROW_EDGE = 360

/**
 * How far a stored picture is scaled down for a row or card. Both edges are bounded: scaled by its
 * short edge alone, a tall screenshot would be larger than the whole cache.
 */
fun rowSample(width: Int, height: Int): Int {
    var sample = 1
    while (minOf(width, height) / (sample * 2) >= ROW_EDGE || maxOf(width, height) / sample > 4 * ROW_EDGE) sample *= 2
    return sample
}
