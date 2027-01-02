package dev.tuckcue.app.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.App
import dev.tuckcue.app.R
import dev.tuckcue.app.extract.MediaProblem
import dev.tuckcue.app.extract.PdfPages
import dev.tuckcue.app.extract.mediaFiles
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.SegmentKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Pages of a PDF, drawn as they are scrolled to, with search over the text read from them. */
@Composable
fun PdfScreen(viewModel: MainViewModel, id: Long, at: Place? = null) {
    TopBar("Pages", onBack = viewModel::back)
    val media = mediaViewModel()
    val ready by media.ready.collectAsStateWithLifecycle()
    if (!ready) return Loading()
    val item by remember(id) { media.item(id) }.collectAsStateWithLifecycle(null)
    val attachments by remember(id) { media.attachments(id) }.collectAsStateWithLifecycle(emptyList())
    OpenAt(media, at)
    val current = item ?: return Loading()
    val files = mediaFiles(current, attachments).filter { it.kind == Kind.PDF }
    val file = files.find { it.attachmentId == media.shown } ?: files.firstOrNull()
    if (file == null || current.deletedAt != null) {
        EmptyState(dev.tuckcue.app.R.drawable.ic_pdf, "Nothing to show", "This item has no PDF.")
        return
    }

    val store = (LocalContext.current.applicationContext as App).repository.attachments
    val opened by produceState<Result<PdfPages>?>(null, file.file) {
        value = withContext(Dispatchers.IO) { runCatching { PdfPages(store, file.file, file.size) } }
    }
    val pdf = opened?.getOrNull()
    DisposableEffect(pdf) { onDispose { pdf?.close() } }
    if (pdf == null) {
        if (opened == null) return Loading()
        EmptyState(dev.tuckcue.app.R.drawable.ic_pdf, "Cannot open", (opened?.exceptionOrNull() as? MediaProblem)?.message ?: "The file could not be read. Nothing else was changed.")
        return
    }

    val segments by remember(id) { media.segments(id) }.collectAsStateWithLifecycle(emptyList())
    val pages = segments.filter { it.kind == SegmentKind.PAGE && it.attachmentId == file.attachmentId }
    val progress by media.pageProgress.collectAsStateWithLifecycle()
    val list = rememberSaveable(file.attachmentId, saver = LazyListState.Saver) {
        LazyListState(at?.page?.minus(1) ?: viewModel.place(id, pdf = true, file.attachmentId)?.index ?: 0)
    }
    KeepPlace(viewModel, list, id, pdf = true, file.attachmentId)
    val page by remember { derivedStateOf { list.firstVisibleItemIndex } }
    val scope = rememberCoroutineScope()
    var zoom by rememberSaveable { mutableFloatStateOf(1f) }
    var query by rememberSaveable { mutableStateOf("") }
    var jumping by rememberSaveable { mutableStateOf(false) }
    var textOf by rememberSaveable { mutableStateOf<Int?>(null) }
    var editing by rememberSaveable { mutableStateOf<Long?>(null) }

    fun go(index: Int) {
        scope.launch { list.scrollToItem(index.coerceIn(0, pdf.count - 1)) }
    }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = Space.m)) {
            OutlinedTextField(
                query, { query = it.take(200) }, Modifier.fillMaxWidth(),
                label = { Text("Search in this document") }, singleLine = true,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.xs), itemVerticalAlignment = Alignment.CenterVertically) {
                LabelledIcon(R.drawable.ic_back, "Previous", enabled = page > 0) { go(page - 1) }
                TextButton(onClick = { jumping = true }) { Text("Page ${page + 1} of ${pdf.count}") }
                LabelledIcon(R.drawable.ic_forward, "Next", enabled = page < pdf.count - 1) { go(page + 1) }
                LabelledIcon(R.drawable.ic_zoom_out, "Zoom out", enabled = zoom > 1f) { zoom = (zoom - 0.5f).coerceAtLeast(1f) }
                LabelledIcon(R.drawable.ic_zoom_in, "Zoom in", enabled = zoom < 3f) { zoom = (zoom + 0.5f).coerceAtMost(3f) }
                LabelledIcon(R.drawable.ic_note, "Page text") { textOf = page + 1 }
                if (progress == null) {
                    LabelledIcon(R.drawable.ic_search, "Read pages for search") { media.readPages(file) }
                } else {
                    LabelledIcon(R.drawable.ic_close, "Stop reading", onClick = media::stopReadingPages)
                }
            }
            progress?.let { (done, total) ->
                Text("Reading page ${minOf(done + 1, total)} of $total on this phone", style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
        if (query.isNotBlank()) {
            SearchResults(pages, query.trim()) {
                query = ""
                go(it - 1)
            }
        } else {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val width = maxWidth * zoom
                val pixels = with(LocalDensity.current) { width.roundToPx() }
                Box(Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) {
                    LazyColumn(Modifier.width(width), state = list, verticalArrangement = Arrangement.spacedBy(Space.s)) {
                        items(pdf.count) { index -> PdfPage(pdf, index, pixels) }
                    }
                }
            }
        }
    }

    if (jumping) {
        TextDialog("Go to page", "${page + 1}", onDismiss = { jumping = false }, keyboard = KeyboardType.Number) {
            it.trim().toIntOrNull()?.let { wanted -> go(wanted - 1) }
        }
    }
    textOf?.let { number ->
        val segment = pages.find { it.page == number }
        ChoiceDialog("Text of page $number", onDismiss = { textOf = null }) {
            if (segment == null) {
                Text("Not read yet, or the page has no text. Use “Read pages for search”.")
            } else {
                Text(segment.text)
                Text(
                    segment.source + (if (segment.uncertain) " · hard to read" else "") + (if (segment.edited) " · corrected by you" else ""),
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = { editing = segment.id; textOf = null }) { Text("Correct") }
            }
        }
    }
    editing?.let { target ->
        pages.find { it.id == target }?.let { segment ->
            TextDialog("Correct the text", segment.text, onDismiss = { editing = null }) { media.edit(segment.id, it) }
        }
    }
}

@Composable
private fun PdfPage(pdf: PdfPages, index: Int, width: Int) {
    val drawn by produceState<Result<Bitmap>?>(null, pdf, index, width) {
        value = withContext(Dispatchers.IO) { runCatching { pdf.render(index, width) } }
    }
    val bitmap = drawn?.getOrNull()
    when {
        bitmap != null -> Image(
            bitmap.asImageBitmap(), "Page ${index + 1} of ${pdf.count}",
            Modifier.fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height),
        )
        drawn == null -> Loading(Modifier.heightIn(min = 400.dp))
        else -> Text("Page ${index + 1} cannot be shown.", Modifier.padding(Space.m))
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.SearchResults(pages: List<ContentSegment>, query: String, open: (Int) -> Unit) {
    val hits = remember(pages, query) { pages.filter { it.text.contains(query, ignoreCase = true) } }
    LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = Space.m)) {
        item {
            Text(
                when {
                    pages.isEmpty() -> "No pages have been read yet. Use “Read pages for search”."
                    hits.isEmpty() -> "Not found in the ${pages.size} pages read."
                    else -> "Found on ${hits.size} pages."
                },
                style = MaterialTheme.typography.bodySmall,
            )
        }
        items(hits, key = { it.id }) { hit ->
            val page = hit.page ?: return@items
            val at = hit.text.indexOf(query, ignoreCase = true).coerceAtLeast(0)
            val around = hit.text.substring(maxOf(0, at - 60), minOf(hit.text.length, at + query.length + 60)).replace('\n', ' ')
            Column(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .clickable(onClickLabel = "Go to page $page", role = Role.Button) { open(page) }.padding(vertical = Space.s),
            ) {
                Text("Page $page", style = MaterialTheme.typography.titleSmall)
                Text("…$around…", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
