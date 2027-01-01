package dev.tuckcue.app.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.tuckcue.app.App
import dev.tuckcue.app.storage.AttachmentStore
import dev.tuckcue.app.storage.Kind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private const val MAX_PREVIEW_BYTES = 40L shl 20
private const val PREVIEW_SIDE = 1280

/** An item with many files would otherwise decrypt and decode them all at once. */
private val decodes = Semaphore(2)

/** Images and the first page of a PDF, decoded in memory; no plaintext copy is written to disk. */
@Composable
fun Preview(file: String, mime: String?, kind: Kind, size: Long, name: String) {
    val image = kind == Kind.IMAGE || mime?.startsWith("image/") == true
    val pdf = kind == Kind.PDF || mime == "application/pdf"
    if (!image && !pdf) return
    val store = (LocalContext.current.applicationContext as App).repository.attachments
    val preview by produceState<Result<Bitmap>?>(null, file) {
        value = decodes.withPermit {
            withContext(Dispatchers.IO) {
                // Damaged, oversized and password-protected files all end up as "no preview".
                runCatching { if (pdf) firstPage(store, file, size) else decode(store, file, size) }
            }
        }
    }
    val result = preview
    val bitmap = result?.getOrNull()
    when {
        result == null -> Loading()
        bitmap == null -> Text("No preview. The original is saved.", style = MaterialTheme.typography.bodySmall)
        else -> Image(
            bitmap.asImageBitmap(),
            contentDescription = if (pdf) "First page of $name" else "Preview of $name",
            modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).clip(MaterialTheme.shapes.medium),
            contentScale = ContentScale.Fit,
        )
    }
}

private fun decode(store: AttachmentStore, file: String, size: Long): Bitmap {
    require(size <= MAX_PREVIEW_BYTES)
    val bytes = store.read(file).use { it.readBytes() }
    return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
        var sample = 1
        while (maxOf(info.size.width, info.size.height) / sample > PREVIEW_SIDE) sample *= 2
        decoder.setTargetSampleSize(sample)
    }
}

private fun firstPage(store: AttachmentStore, file: String, size: Long): Bitmap =
    store.openSeekable(file, size).use { descriptor ->
        PdfRenderer(descriptor).use { renderer ->
            renderer.openPage(0).use { page ->
                val scale = PREVIEW_SIDE.toFloat() / maxOf(page.width, page.height)
                val bitmap = Bitmap.createBitmap(
                    (page.width * scale).toInt().coerceAtLeast(1), (page.height * scale).toInt().coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888,
                )
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap
            }
        }
    }
