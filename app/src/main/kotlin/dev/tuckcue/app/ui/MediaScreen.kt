package dev.tuckcue.app.ui

import dev.tuckcue.app.storage.candidateOf
import dev.tuckcue.app.storage.EntryType
import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.App
import dev.tuckcue.app.analysis.Part
import dev.tuckcue.app.analysis.Region
import dev.tuckcue.app.analysis.Selection
import dev.tuckcue.app.extract.MediaFile
import dev.tuckcue.app.extract.Pictures
import dev.tuckcue.app.extract.mediaFiles
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.SegmentKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Pictures, recordings and videos of one item, with what has been read from them. */
@Composable
fun MediaScreen(viewModel: MainViewModel, id: Long, at: Place? = null) {
    TopBar("Media", onBack = viewModel::back)
    val media = mediaViewModel()
    val ready by media.ready.collectAsStateWithLifecycle()
    if (!ready) return Loading()
    val item by remember(id) { media.item(id) }.collectAsStateWithLifecycle(null)
    val attachments by remember(id) { media.attachments(id) }.collectAsStateWithLifecycle(emptyList())
    val segments by remember(id) { media.segments(id) }.collectAsStateWithLifecycle(emptyList())
    val job by remember(id) { media.job(id) }.collectAsStateWithLifecycle(null)
    OpenAt(media, at)
    val current = item ?: return Loading()
    val files = mediaFiles(current, attachments).filter { it.kind != Kind.PDF }
    // media.shown survives process death and is what the item screen sets, so nothing else is restored over it.
    var shown by remember(id) { mutableLongStateOf(media.shown) }
    val file = files.find { it.attachmentId == shown } ?: files.firstOrNull()
    if (file == null || current.deletedAt != null) {
        EmptyState(dev.tuckcue.app.R.drawable.ic_file, "Nothing to show", "This item has no picture, recording or video.")
        return
    }

    var editing by rememberSaveable { mutableStateOf<Long?>(null) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    val own = segments.filter { it.attachmentId == file.attachmentId && it.kind != SegmentKind.PAGE }
    val playback = if (file.kind == Kind.AUDIO || file.kind == Kind.VIDEO) rememberPlayback(file, at?.ms ?: 0) else null
    // The area of the picture being selected, or shown for a piece of text read from it.
    var area by rememberSaveable(file.file) { mutableStateOf(at?.region) }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { if (at?.region != null) list.scrollToItem(1) }
    val showArea: ((String) -> Unit)? = if (file.kind != Kind.IMAGE) null else { region ->
        area = region
        // The first item holds the file chooser and name; the picture is the next one.
        scope.launch { list.animateScrollToItem(1) }
    }

    fun send(selection: Selection) {
        media.sending = selection
        playback?.pause()
        viewModel.open(Route.sendMedia(id))
    }

    Page(state = list) {
        item(key = "file") {
            Column {
                if (files.size > 1) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        files.forEach {
                            CheckChip(
                                selected = it.attachmentId == file.attachmentId,
                                onClick = { shown = it.attachmentId; media.shown = it.attachmentId },
                                label = it.name.take(30),
                            )
                        }
                    }
                }
                Text(file.name, style = MaterialTheme.typography.titleMedium)
            }
        }
        if (playback != null) {
            item(key = "player-${file.file}") { PlayerControls(playback, file.name, video = file.kind == Kind.VIDEO) }
        }
        item(key = "actions-${file.file}") {
            when (file.kind) {
                Kind.IMAGE -> PictureActions(media, file, area, { area = it }, ::send)
                Kind.VIDEO -> Column {
                    val reading by media.reading.collectAsStateWithLifecycle()
                    val frames by media.frameProgress.collectAsStateWithLifecycle()
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        OutlinedButton(
                            enabled = !reading && playback!!.prepared,
                            onClick = { playback!!.pause(); media.readFrame(file, playback.position) },
                        ) { Text("Read text in this frame") }
                        OutlinedButton(
                            enabled = !reading && playback!!.prepared,
                            onClick = { media.readFrames(file) },
                        ) { Text("Read text in 6 frames") }
                        OutlinedButton(
                            enabled = playback!!.prepared,
                            onClick = { send(Selection(file.attachmentId, Part.FRAME, atMs = playback.position)) },
                        ) { Text("Send this frame…") }
                        OutlinedButton(onClick = { send(Selection(file.attachmentId, Part.TRACK)) }) { Text("Transcribe the sound…") }
                    }
                    frames?.let { (done, total) ->
                        if (total > 0) Text("Reading frame ${done + 1} of $total on this phone", style = MaterialTheme.typography.bodySmall)
                    }
                    if (reading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("The video itself is never uploaded.", style = MaterialTheme.typography.bodySmall)
                }
                else -> OutlinedButton(onClick = { send(Selection(file.attachmentId, Part.AUDIO)) }) { Text("Transcribe…") }
            }
        }
        job?.let { waiting -> item(key = "job") { MediaJobPanel(waiting) } }
        segmentList(own, playback, showArea, onEdit = { editing = it })
        if (file.kind == Kind.AUDIO || file.kind == Kind.VIDEO) {
            item(key = "delete") {
                TextButton(onClick = { deleting = true }) {
                    Text(if (file.kind == Kind.AUDIO) "Delete recording" else "Delete video")
                }
            }
        }
    }

    editing?.let { target ->
        val segment = own.find { it.id == target }
        if (segment != null) {
            TextDialog("Correct the text", segment.text, onDismiss = { editing = null }) { media.edit(segment.id, it) }
        }
    }
    if (deleting) {
        ConfirmDialog(
            "Delete this file?",
            if (file.attachmentId == 0L) "The item moves to the trash, where it can be restored for 30 days."
            else "The added file and what was read from it are removed from this item.",
            "Delete",
            onDismiss = { deleting = false },
        ) {
            playback?.pause()
            if (file.attachmentId == 0L) viewModel.trash(id) else viewModel.detach(file.attachmentId)
            viewModel.back()
        }
    }
}

/** Shows the file a search result or citation points into, once, before anything reads [MediaViewModel.shown]. */
@Composable
fun OpenAt(media: MediaViewModel, at: Place?) {
    var arrived by rememberSaveable { mutableStateOf(false) }
    if (at != null && !arrived) {
        media.shown = at.attachmentId
        arrived = true
    }
}

private fun heading(kind: SegmentKind) = when (kind) {
    SegmentKind.TRANSCRIPT -> "Transcript"
    SegmentKind.FRAME -> "Read from video frames"
    SegmentKind.REGION -> "Read from areas of the picture"
    SegmentKind.VISION -> "AI reading (may be wrong)"
    SegmentKind.PAGE -> "Pages"
}

/** What was read, each piece correctable. A line with a time plays from there. */
private fun LazyListScope.segmentList(
    segments: List<ContentSegment>,
    playback: Playback?,
    showArea: ((String) -> Unit)?,
    onEdit: (Long) -> Unit,
) {
    segments.groupBy { it.kind }.forEach { (kind, group) ->
        item(key = "head-$kind") { SectionHeader(heading(kind)) }
        items(group, key = { "segment${it.id}" }) { SegmentRow(it, playback, showArea, onEdit) }
    }
}

@Composable
private fun UseReading(itemId: Long, type: EntryType, name: String) {
    val knowledge = knowledgeViewModel()
    var asking by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { asking = true }) { Text("Use this") }
    if (asking) {
        ConfirmDialog(
            "Use this reading?", "The type becomes ${type.label} and the title “$name”. The reading may be wrong.", "Use this",
            onDismiss = { asking = false },
        ) { knowledge.useReading(itemId, type, name) }
    }
}

@Composable
private fun SegmentRow(segment: ContentSegment, playback: Playback?, showArea: ((String) -> Unit)?, onEdit: (Long) -> Unit) {
    val media = mediaViewModel()
    Column(Modifier.fillMaxWidth()) {
        val at = segment.startMs
        val marks = listOfNotNull(
            at?.let(::clock),
            segment.region?.let(Region::parse)?.let {
                "area ${(it.left * 100).toInt()}–${(it.right * 100).toInt()}% across, ${(it.top * 100).toInt()}–${(it.bottom * 100).toInt()}% down"
            },
            "uncertain".takeIf { segment.uncertain },
            "corrected by you".takeIf { segment.edited },
            segment.source,
        )
        val region = segment.region
        val tap = if (at != null && playback != null) {
            Modifier.clickable(onClickLabel = "Play from ${clock(at)}", role = Role.Button) { playback.seekTo(at) }
        } else if (region != null && showArea != null) {
            Modifier.clickable(onClickLabel = "Show this area on the picture", role = Role.Button) { showArea(region) }
        } else {
            Modifier
        }
        Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).then(tap).padding(vertical = Space.xs)) {
            Text(segment.text, style = MaterialTheme.typography.bodyLarge)
            if (segment.kind == SegmentKind.VISION) candidateOf(segment.text)?.let { (type, name) -> UseReading(segment.itemId, type, name) }
            Text(
                marks.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = if (segment.uncertain) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Every line has these buttons, so a screen reader is told which line each belongs to.
        fun Modifier.named(action: String) = semantics { contentDescription = "$action: ${segment.text.take(40)}" }
        var removing by rememberSaveable { mutableStateOf(false) }
        if (removing) {
            ConfirmDialog(
                "Remove this text?", "“${segment.text.take(80)}” is removed and no longer searchable. The file stays.", "Remove",
                onDismiss = { removing = false },
            ) { media.delete(segment.id) }
        }
        FlowRow {
            TextButton(onClick = { onEdit(segment.id) }, modifier = Modifier.named("Correct")) { Text("Correct") }
            TextButton(onClick = { removing = true }, modifier = Modifier.named("Remove")) { Text("Remove") }
        }
    }
}

/** The picture, with an area chosen by dragging or from the fixed choices. */
@Composable
private fun PictureActions(
    media: MediaViewModel,
    file: MediaFile,
    chosen: String?,
    choose: (String?) -> Unit,
    send: (Selection) -> Unit,
) {
    val store = (LocalContext.current.applicationContext as App).repository.attachments
    val picture by produceState<Result<Bitmap>?>(null, file.file) {
        value = withContext(Dispatchers.IO) { runCatching { Pictures.decode(store, file.file, file.size, 1600) } }
    }
    var dragging by rememberSaveable(file.file) { mutableStateOf(false) }
    val region = chosen?.let(Region::parse)
    val reading by media.reading.collectAsStateWithLifecycle()
    val bitmap = picture?.getOrNull()
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        when {
            picture == null -> Loading()
            bitmap == null -> Text("No preview. The original is saved.")
            else -> {
                val color = MaterialTheme.colorScheme.primary
                var start by remember { mutableStateOf(Offset.Zero) }
                Box(Modifier.fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height)) {
                    Image(bitmap.asImageBitmap(), "Picture ${file.name}", Modifier.fillMaxWidth())
                    // Only while selecting, so dragging over the picture otherwise scrolls the screen.
                    val drag = if (!dragging) Modifier else Modifier.pointerInput(file.file) {
                        detectDragGestures(onDragStart = { start = it; choose(null) }) { change, _ ->
                            change.consume()
                            Region.between(
                                start.x / size.width, start.y / size.height,
                                change.position.x / size.width, change.position.y / size.height,
                            )?.let { choose(it.toString()) }
                        }
                    }
                    Canvas(
                        Modifier.matchParentSize().then(drag).semantics {
                            contentDescription = if (region == null) "No area selected" else "An area is selected"
                        },
                    ) {
                        region?.let {
                            drawRect(
                                color, Offset(it.left * size.width, it.top * size.height),
                                Size((it.right - it.left) * size.width, (it.bottom - it.top) * size.height),
                                style = Stroke(3.dp.toPx()),
                            )
                        }
                    }
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            CheckChip(selected = dragging, onClick = { dragging = !dragging }, label = "Drag to select an area")
            listOf(
                "Top half" to Region(0f, 0f, 1f, 0.5f), "Bottom half" to Region(0f, 0.5f, 1f, 1f),
                "Left half" to Region(0f, 0f, 0.5f, 1f), "Right half" to Region(0.5f, 0f, 1f, 1f),
            ).forEach { (label, preset) ->
                CheckChip(selected = region == preset, onClick = { choose(preset.toString()) }, label = label)
            }
            if (region != null) TextButton(onClick = { choose(null) }) { Text("Clear area") }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            Button(enabled = region != null && !reading && bitmap != null, onClick = { media.readRegion(file, region!!) }) {
                Text("Read this area on the phone")
            }
            OutlinedButton(enabled = bitmap != null, onClick = { send(Selection(file.attachmentId, Part.IMAGE, region)) }) {
                Text(if (region == null) "Send picture for reading…" else "Send this area…")
            }
        }
        if (reading) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}
