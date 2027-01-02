package dev.tuckcue.app.ui

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import dev.tuckcue.app.App
import dev.tuckcue.app.sources.rowSample
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/** Larger originals keep their kind icon: decrypting them just for a row is not worth the memory. */
private const val MAX_BYTES = 12 shl 20

/** Held in memory only. Stored file names are never reused, so an entry cannot go stale. */
private val cache = object : LruCache<String, Bitmap>(12 shl 20) {
    override fun sizeOf(key: String, value: Bitmap) = value.byteCount
}
private val decodes = Semaphore(2)

/** Files that gave no picture, so a row coming back does not decrypt them again. */
private val unusable: MutableSet<String> = ConcurrentHashMap.newKeySet()

/** The small picture already decoded for [file], to show while a full one loads. */
fun cachedThumbnail(file: String): Bitmap? = cache.get(file)

/** A small picture of a stored file, or [fallback] while loading and for anything that is not a picture. */
@Composable
fun Thumbnail(file: String, modifier: Modifier = Modifier, fallback: @Composable () -> Unit) {
    val store = (LocalContext.current.applicationContext as App).repository.attachments
    val bitmap by produceState(cache.get(file), file) {
        // The state outlives a change of file, so the picture of the old one is replaced here.
        value = cache.get(file)
        if (value != null || file in unusable) return@produceState
        value = decodes.withPermit {
            withContext(Dispatchers.IO) {
                runCatching {
                    // The stored size, a little over the picture's own, rules a large one out unread.
                    if (store.storedBytes(file) > MAX_BYTES + MAX_BYTES / 500) return@runCatching null
                    // One byte past the limit shows that the file is over it.
                    val bytes = store.read(file).use { it.readNBytesCompat(MAX_BYTES + 1) }
                    if (bytes.size > MAX_BYTES) return@runCatching null
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                        decoder.setTargetSampleSize(rowSample(info.size.width, info.size.height))
                    }.also { cache.put(file, it) }
                }.getOrNull().also { if (it == null) unusable.add(file) }
            }
        }
    }
    val picture = bitmap
    // Decorative: the row or card it sits in already names the item.
    if (picture == null) fallback() else Image(picture.asImageBitmap(), null, modifier, contentScale = ContentScale.Crop)
}

/** InputStream.readNBytes needs Android 13. */
private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(1 shl 16)
    while (out.size() < limit) {
        val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (read < 0) break
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}
