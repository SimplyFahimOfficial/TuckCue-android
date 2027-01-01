package dev.tuckcue.app.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
import dev.tuckcue.app.R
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

/** Images and the first page of a PDF, decoded in memory; no plaintext copy is written to disk. Tap to enlarge. */
@Composable
fun Preview(file: String, mime: String?, kind: Kind, size: Long, name: String, modifier: Modifier = Modifier) {
    val image = kind == Kind.IMAGE || mime?.startsWith("image/") == true
    val pdf = kind == Kind.PDF || mime == "application/pdf"
    if (!image && !pdf) return
    val store = (LocalContext.current.applicationContext as App).repository.attachments
    // The row's small picture stands in, so there is something for the transition from the list to land on.
    val preview by produceState(cachedThumbnail(file)?.let { Result.success(it) }, file) {
        value = decodes.withPermit {
            withContext(Dispatchers.IO) {
                // Damaged, oversized and password-protected files all end up as "no preview".
                runCatching { if (pdf) firstPage(store, file, size) else decode(store, file, size) }
            }
        }
    }
    val result = preview
    val bitmap = result?.getOrNull()
    var enlarged by rememberSaveable(file) { mutableStateOf(false) }
    val description = if (pdf) "First page of $name" else "Preview of $name"
    when {
        result == null -> Loading()
        bitmap == null -> Text("No preview. The original is saved.", style = MaterialTheme.typography.bodySmall)
        else -> Image(
            bitmap.asImageBitmap(),
            contentDescription = description,
            modifier = modifier.fillMaxWidth().heightIn(max = 420.dp).clip(MaterialTheme.shapes.medium)
                .clickable(onClickLabel = "Enlarge") { enlarged = true },
            contentScale = ContentScale.Fit,
        )
    }
    if (enlarged && bitmap != null) Enlarged(bitmap, description) { enlarged = false }
}

/** The picture over the whole screen, to pinch and drag. Back closes it. */
@Composable
private fun Enlarged(bitmap: Bitmap, description: String, onDismiss: () -> Unit) {
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        var scale by remember { mutableFloatStateOf(1f) }
        var offset by remember { mutableStateOf(Offset.Zero) }
        var size by remember { mutableStateOf(IntSize.Zero) }
        val gestures = rememberTransformableState { zoom, pan, _ ->
            scale = (scale * zoom).coerceIn(1f, 5f)
            // Never dragged further than the zoomed picture reaches.
            val x = size.width * (scale - 1) / 2
            val y = size.height * (scale - 1) / 2
            offset = Offset((offset.x + pan.x).coerceIn(-x, x), (offset.y + pan.y).coerceIn(-y, y))
        }
        val shown = remember { MutableTransitionState(false).apply { targetState = true } }
        AnimatedVisibility(shown, enter = fadeIn() + scaleIn(initialScale = 0.85f)) {
            Surface(Modifier.fillMaxSize()) {
                Box {
                    Image(
                        bitmap.asImageBitmap(),
                        description,
                        Modifier.fillMaxSize().onSizeChanged { size = it }.transformable(gestures).graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                        contentScale = ContentScale.Fit,
                    )
                    Box(Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(Space.s)) {
                        ActionIcon(R.drawable.ic_close, "Close picture", onClick = onDismiss)
                    }
                }
            }
        }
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
