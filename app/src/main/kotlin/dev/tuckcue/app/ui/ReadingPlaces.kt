package dev.tuckcue.app.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

/**
 * Where the owner stopped in a saved page or a PDF. Kept in app preferences, which are not
 * encrypted, so it holds ids and positions only.
 */
data class ReadingPlace(
    val itemId: Long,
    val pdf: Boolean,
    /** The PDF's attachment, or 0 for the item's own file and for saved pages. */
    val attachmentId: Long,
    /** The first line or page on screen, and how far it is scrolled past. */
    val index: Int,
    val offset: Int,
    val total: Int,
    val at: Long,
)

object ReadingPlaces {
    const val KEPT = 30

    fun key(itemId: Long, pdf: Boolean, attachmentId: Long) = if (pdf) "pdf:$itemId:$attachmentId" else "page:$itemId"

    fun value(place: ReadingPlace) = "${place.index},${place.offset},${place.total},${place.at}"

    private fun read(key: String, value: Any?): ReadingPlace? {
        val name = key.split(':')
        val numbers = (value as? String)?.split(',')?.map { it.toLongOrNull() ?: return null } ?: return null
        if (numbers.size != 4) return null
        val pdf = name[0] == "pdf"
        if (name.size != (if (pdf) 3 else 2) || !pdf && name[0] != "page") return null
        return ReadingPlace(
            name[1].toLongOrNull() ?: return null, pdf, if (pdf) name[2].toLongOrNull() ?: return null else 0,
            numbers[0].toInt(), numbers[1].toInt(), numbers[2].toInt(), numbers[3],
        )
    }

    /** Newest first. Entries that cannot be read are skipped. */
    fun all(stored: Map<String, *>): List<ReadingPlace> = stored.mapNotNull { read(it.key, it.value) }.sortedByDescending { it.at }

    /** False at the very start and once the end has been on screen: neither is a place to return to. */
    fun unfinished(index: Int, offset: Int, lastShown: Int, total: Int) = (index > 0 || offset > 0) && lastShown < total - 1
}

/** Notes where [list] stands when the screen or the app is left. */
@Composable
fun KeepPlace(viewModel: MainViewModel, list: LazyListState, itemId: Long, pdf: Boolean, attachmentId: Long = 0) {
    fun keep() {
        val layout = list.layoutInfo
        val last = layout.visibleItemsInfo.lastOrNull() ?: return
        val index = list.firstVisibleItemIndex
        // A page's offset is in pixels of one zoom level and screen width, so only its number is kept.
        val offset = if (pdf) 0 else list.firstVisibleItemScrollOffset
        val place = ReadingPlace(itemId, pdf, attachmentId, index, offset, layout.totalItemsCount, System.currentTimeMillis())
        viewModel.keepPlace(place, ReadingPlaces.unfinished(index, offset, last.index, layout.totalItemsCount))
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { keep() }
    DisposableEffect(itemId, attachmentId) { onDispose { keep() } }
}
