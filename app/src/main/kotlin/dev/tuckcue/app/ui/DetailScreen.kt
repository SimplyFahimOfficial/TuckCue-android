package dev.tuckcue.app.ui

import dev.tuckcue.app.tasks.changedTasks
import android.webkit.MimeTypeMap
import androidx.compose.runtime.produceState
import dev.tuckcue.app.storage.NO_DAY
import dev.tuckcue.app.storage.FactState
import dev.tuckcue.app.storage.FactType
import dev.tuckcue.app.storage.Tags
import dev.tuckcue.app.storage.AnalysisStatus
import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.foundation.layout.size
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.BuildConfig
import dev.tuckcue.app.R
import dev.tuckcue.app.capture.SharedText
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.ReminderState
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import androidx.compose.ui.semantics.contentDescription

private val inline = Regex("\\*\\*(.+?)\\*\\*|(?<![\\p{L}\\p{N}])_(.+?)_(?![\\p{L}\\p{N}])|(https?://[^\\s<>\"]+[^\\s<>\".,;:!?)\\]])")

/** Bold, italic and web links. Links open in the browser only when tapped. */
@Composable
private fun styled(text: String): AnnotatedString {
    val link = TextLinkStyles(SpanStyle(color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline))
    return buildAnnotatedString {
        var at = 0
        for (match in inline.findAll(text)) {
            append(text.substring(at, match.range.first))
            val (bold, italic, url) = match.destructured
            when {
                bold.isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(bold) }
                italic.isNotEmpty() -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(italic) }
                else -> withLink(LinkAnnotation.Url(url, link)) { append(url) }
            }
            at = match.range.last + 1
        }
        append(text.substring(at))
    }
}

@Composable
private fun NoteBody(body: String, onToggle: ((Int) -> Unit)?) {
    // shortcut: every line is composed at once; split into a lazy list if very long notes scroll poorly.
    val blocks = remember(body) { Markdown.parse(body.take(20_000)) }
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
            blocks.forEach { block ->
                when (block) {
                    is Markdown.Block.Heading -> Text(
                        styled(block.text),
                        Modifier.semantics { heading() },
                        style = when (block.level) {
                            1 -> MaterialTheme.typography.headlineSmall
                            2 -> MaterialTheme.typography.titleLarge
                            else -> MaterialTheme.typography.titleMedium
                        },
                    )
                    is Markdown.Block.Bullet -> Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        Text(block.marker, style = MaterialTheme.typography.bodyLarge)
                        Text(styled(block.text), style = MaterialTheme.typography.bodyLarge)
                    }
                    is Markdown.Block.Check -> Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .toggleable(block.done, enabled = onToggle != null, role = Role.Checkbox) { onToggle?.invoke(block.line) },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.s),
                    ) {
                        Checkbox(block.done, null)
                        Text(
                            block.text,
                            style = MaterialTheme.typography.bodyLarge,
                            textDecoration = if (block.done) TextDecoration.LineThrough else null,
                        )
                    }
                    is Markdown.Block.Paragraph -> Text(styled(block.text), style = MaterialTheme.typography.bodyLarge)
                    is Markdown.Block.Table -> NoteTable(block)
                }
            }
        }
    }
    if (body.length > 20_000) Text("Only the first 20,000 characters are shown here. Edit to see the rest.")
}

/** Columns of one width that scroll sideways, so a wide table never squeezes its words. */
@Composable
private fun NoteTable(table: Markdown.Block.Table) {
    val column = 140.dp
    Column(Modifier.horizontalScroll(rememberScrollState())) {
        (listOf(table.header) + table.rows).forEachIndexed { number, cells ->
            // One screen reader stop for each row.
            Row(Modifier.semantics(mergeDescendants = true) {}) {
                cells.forEach {
                    Text(
                        styled(it),
                        Modifier.width(column).padding(Space.xs),
                        style = if (number == 0) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            if (number == 0) HorizontalDivider(Modifier.width(column * cells.size))
        }
    }
}

private fun privacyMeaning(privacy: Privacy) = when (privacy) {
    Privacy.PRIVATE -> "Sent to AI only after you review it and tick to confirm: text as a redacted excerpt, " +
        "a recording or picture whole, with nothing removed."
    Privacy.PREVIEW -> "You review the text before each AI request."
    Privacy.PUBLIC -> "May be analysed automatically if you allow that in Intelligence settings."
}

@Composable
fun DetailScreen(viewModel: MainViewModel, online: OnlineViewModel, id: Long, pickers: Pickers) {
    val current by viewModel.detail.collectAsStateWithLifecycle()
    val loaded = current?.takeIf { it.first == id }
    val state = loaded?.second
    TopBar("Saved item", onBack = viewModel::back) {
        val item = state?.item ?: return@TopBar
        if (item.deletedAt == null && item.captureStatus != CaptureStatus.COPYING) {
            ActionIcon(R.drawable.ic_edit, "Edit") { viewModel.open(Route.edit(item.id)) }
        }
    }
    when {
        loaded == null -> Loading()
        state == null -> EmptyState(R.drawable.ic_file, "This item is gone", "It was deleted, or merged into another item.")
        else -> Detail(viewModel, online, state, pickers)
    }
}

@Composable
private fun Detail(viewModel: MainViewModel, online: OnlineViewModel, state: DetailState, pickers: Pickers) {
    val item = state.item
    val context = LocalContext.current
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    var moving by rememberSaveable { mutableStateOf(false) }
    var collecting by rememberSaveable { mutableStateOf(false) }
    var removing by rememberSaveable { mutableStateOf<Long?>(null) }
    val folders by viewModel.folders.collectAsStateWithLifecycle()
    val collections by viewModel.collections.collectAsStateWithLifecycle()
    val trashed = item.deletedAt != null

    var tagging by rememberSaveable { mutableStateOf(false) }
    // Stored file and the name offered for it.
    var copying by rememberSaveable { mutableStateOf<Pair<String, String>?>(null) }
    val haptics = LocalHapticFeedback.current
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = Space.contentWidth).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = Space.m, end = Space.m, bottom = Space.xl),
            verticalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            val header = item.cover ?: item.attachment?.takeIf { item.kind == Kind.IMAGE }
            if (header != null) {
                val own = item.cover == null
                Preview(
                    header, if (own) item.mime else "image/jpeg", Kind.IMAGE, if (own) item.sizeBytes else 0,
                    if (own) item.title else "the cover", Modifier.sharedPicture(item.id),
                )
            }
            Text(item.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            val forced = item.privacy != Privacy.PRIVATE &&
                (state.collections.any { it.isPrivate } || folderIsPrivate(state.folder?.id, folders))
            val privately = item.privacy == Privacy.PRIVATE || forced
            Text(
                statusLine(item) + if (privately) " · private" else "",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            val small = MaterialTheme.typography.bodySmall
            val quiet = MaterialTheme.colorScheme.onSurfaceVariant
            // A failed save already gives its reason in the status line.
            if (item.analysisNote.isNotEmpty() && item.captureStatus != CaptureStatus.FAILED) Text(item.analysisNote, style = small)
            if (item.meta.isNotEmpty()) Text(item.meta, style = small, color = quiet)
            Text("Saved ${format(item.createdAt)} · changed ${format(item.updatedAt)}", style = small, color = quiet)

            if (trashed) {
                Text("This item is in the trash.", color = MaterialTheme.colorScheme.error)
                Button(onClick = { viewModel.restoreFromTrash(item.id) }) { Text("Restore") }
                TextButton(onClick = { confirmDelete = true }) { Text("Delete for good") }
            }
            if (item.captureStatus == CaptureStatus.FAILED && !trashed) {
                // Nothing was saved, so there is nothing to read again; only the source has the file.
                Text("The file was not saved. Pick it again to keep it, or share it again.", style = small)
                OutlinedButton(onClick = { pickers.replace(item.id) }) { Text("Pick the file again") }
            }

            // Filing and marking sit under the title in one row, so the content itself stays in view.
            if (!trashed) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    if (item.kind == Kind.TASK) {
                        CheckChip(
                            selected = item.completedAt != null,
                            onClick = {
                                haptics.performHapticFeedback(
                                    if (item.completedAt == null) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                                )
                                viewModel.setDone(item.id, item.completedAt == null)
                            },
                            label = if (item.completedAt == null) "Mark done" else "Completed",
                        )
                    }
                    CheckChip(
                        selected = item.favorite,
                        onClick = { viewModel.setFavorite(listOf(item.id), !item.favorite) },
                        label = "Favourite",
                    )
                    AssistChip(
                        onClick = { moving = true },
                        label = { Text(state.folder?.let { "Folder: ${it.name}" } ?: "Move to folder") },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_folder), null, Modifier.size(AssistChipDefaults.IconSize)) },
                    )
                    AssistChip(
                        onClick = { collecting = true },
                        label = {
                            Text(if (state.collections.isEmpty()) "Collections" else state.collections.joinToString { it.name })
                        },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_collection), null, Modifier.size(AssistChipDefaults.IconSize)) },
                    )
                    Tags.list(item.userTags).forEach {
                        AssistChip(onClick = { viewModel.tab(Route.LIBRARY); viewModel.search("tag:$it") }, label = { Text("#$it") })
                    }
                    AssistChip(onClick = { tagging = true }, label = { Text(if (item.userTags.isEmpty()) "Add tags" else "Edit tags") })
                    AssistChip(
                        onClick = { pickers.attach(item.id) },
                        label = { Text("Add files") },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_attach), null, Modifier.size(AssistChipDefaults.IconSize)) },
                    )
                    CheckChip(
                        selected = item.archivedAt != null,
                        onClick = { viewModel.setArchived(listOf(item.id), item.archivedAt == null) },
                        label = if (item.archivedAt == null) "Archive" else "Archived",
                    )
                    if (item.kind != Kind.TASK) AssistChip(onClick = { viewModel.makeTask(item.id) }, label = { Text("Make a task") })
                }
            }
            if (!trashed && item.kind == Kind.TASK) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    AssistChip(
                        onClick = {
                            pickDate(context, item.dueDay?.let(LocalDate::ofEpochDay) ?: LocalDate.now()) { viewModel.setDue(item.id, it) }
                        },
                        label = { Text(item.dueDay?.let { "Due ${formatDay(it)}" } ?: "Set due date") },
                    )
                    if (item.dueDay != null) TextButton(onClick = { viewModel.setDue(item.id, null) }) { Text("Clear date") }
                    item.dueDay?.let {
                        AssistChip(onClick = { addToCalendar(context, item.title, it) }, label = { Text("Add to calendar") })
                    }
                    CheckChip(
                        selected = item.priority > 0,
                        onClick = { viewModel.setPriority(item.id, item.priority == 0) },
                        label = "High priority",
                    )
                    if (item.completedAt == null) {
                        ChoiceChip("Repeat this task", Recurrence.entries, item.recurrence, { it.name.lowercase() }) {
                            viewModel.setRepeat(item.id, it)
                        }
                    }
                }
                TaskSchedule(viewModel, item)
            }

            // A cover takes the top, so the saved picture itself follows.
            if (item.cover != null || item.kind != Kind.IMAGE) {
                item.attachment?.let { Preview(it, item.mime, item.kind, item.sizeBytes, item.title) }
            }
            item.attachment?.let { stored ->
                TextButton(onClick = { copying = stored to copyName(item.title, item.mime) }) { Text("Save a copy") }
            }
            if (item.body.isNotEmpty()) NoteBody(item.body, if (trashed) null else { line -> viewModel.toggleCheck(item.id, line) })
            val written = remember(item.body) { SharedText.urls(item.body).size }
            if (!trashed && written > 0 && (item.kind == Kind.NOTE || item.kind == Kind.TEXT)) {
                OutlinedButton(onClick = { viewModel.saveLinks(item.id) }) { Text("Save $written link(s) in this note") }
            }
            LinkSection(viewModel, online, item)
            MediaSection(viewModel, item, state.attachments)
            val page by remember(item.id) { online.source(item.id) }.collectAsStateWithLifecycle(null)
            AiSection(viewModel, online, item, reader = page?.article?.isNotEmpty() == true || page?.recipe?.isNotEmpty() == true)
            if (!trashed) {
                val media = mediaViewModel()
                val segments by remember(item.id) { media.segments(item.id) }.collectAsStateWithLifecycle(emptyList())
                val readable = (item.body.isNotBlank() && item.body != item.sourceUrl) || item.extractedText.isNotBlank() ||
                    page?.hasContent == true || state.attachments.any { !it.extractedText.isNullOrBlank() } || segments.isNotEmpty()
                if (readable) {
                    val assistant = assistantViewModel()
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        OutlinedButton(onClick = { assistant.summarize(item.id); viewModel.tab(Route.ASSISTANT) }) {
                            Text("Summarise on this phone")
                        }
                        OutlinedButton(onClick = { assistant.askAbout(listOf(item.id)); viewModel.tab(Route.ASSISTANT) }) {
                            Text("Ask about this")
                        }
                    }
                }
            }

            if (state.attachments.isNotEmpty()) {
                Section("Attachments (${state.attachments.size})", initiallyOpen = true) {
                    state.attachments.forEach { file ->
                        Panel(onClick = null) {
                            Column(Modifier.padding(Space.m)) {
                                Text(file.name, style = MaterialTheme.typography.titleSmall)
                                Text(Formatter.formatShortFileSize(context, file.sizeBytes), style = small)
                                val reading = file.status == AnalysisStatus.PENDING || file.status == AnalysisStatus.RUNNING
                                Text(
                                    (if (reading) "waiting to read" else readingLabel(file.status)) +
                                        if (file.note.isEmpty()) "" else " · ${file.note}",
                                    style = small,
                                    color = if (file.status == AnalysisStatus.FAILED) MaterialTheme.colorScheme.error else quiet,
                                )
                                if (!trashed && !reading) {
                                    TextButton(onClick = { viewModel.retryAnalysis(item.id) }) { Text("Read this item's files again") }
                                }
                                Preview(file.file, file.mime, Kind.FILE, file.sizeBytes, file.name)
                                TextButton(
                                    onClick = { copying = file.file to copyName(file.name, file.mime) },
                                    modifier = Modifier.semantics { contentDescription = "Save a copy of ${file.name}" },
                                ) { Text("Save a copy") }
                                if (!trashed) {
                                    TextButton(
                                        onClick = { removing = file.id },
                                        modifier = Modifier.semantics { contentDescription = "Remove ${file.name}" },
                                    ) { Text("Remove") }
                                }
                            }
                        }
                    }
                }
            }
            if (item.extractedText.isNotEmpty()) ExtractedText(item.extractedText, state.searchTerms)
            if (trashed || item.completedAt != null) FoundSection(viewModel, state.facts, editable = !trashed)

            if (!trashed) {
                if (item.completedAt == null) {
                    // What can be acted on comes first, then the details it was read from.
                    Reminders(viewModel, state)
                    FoundSection(viewModel, state.facts, editable = true)
                }
                item.sourceUuid?.let { SourceLink(viewModel, it) }

                CustomFields(viewModel, item)
                KnowledgeSection(viewModel, item)

                Section(
                    "Privacy",
                    summary = if (forced) "private, from its folder or collection" else item.privacy.name.lowercase(),
                ) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        Privacy.entries.forEach { privacy ->
                            CheckChip(
                                selected = item.privacy == privacy,
                                onClick = { viewModel.setPrivacy(item.id, privacy) },
                                label = privacy.name.lowercase(),
                            )
                        }
                    }
                    Text(
                        if (forced) "Treated as private because its folder or collection is private." else privacyMeaning(item.privacy),
                        style = small,
                    )
                }

                CoverEditor(viewModel, item.cover, picture = false) { repository, picture -> repository.setCover(item.id, picture) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    if (item.captureStatus == CaptureStatus.SAVED) {
                        OutlinedButton(onClick = { viewModel.retryAnalysis(item.id) }) { Text("Read again") }
                    }
                    TextButton(onClick = { viewModel.trash(item.id) }) {
                        Text("Move to trash", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }

    copying?.let { (stored, name) ->
        ConfirmDialog(
            "Save an unencrypted copy?",
            "The copy is written where you choose, outside TuckCue's encryption and app lock. Anyone who can open it there can read it.",
            "Choose where",
            onDismiss = { copying = null },
        ) { pickers.saveCopy(stored, name) }
    }
    if (tagging) {
        TextDialog("Tags, separated by spaces", Tags.list(item.userTags).joinToString(" "), onDismiss = { tagging = false }) {
            viewModel.setTags(item.id, it)
        }
    }
    if (confirmDelete) {
        ConfirmDialog(
            "Delete for good?",
            "The saved copy and its reminders are removed. Exported backups keep their own copy.",
            "Delete",
            onDismiss = { confirmDelete = false },
        ) { viewModel.delete(item.id) }
    }
    state.attachments.find { it.id == removing }?.let { file ->
        ConfirmDialog(
            "Remove ${file.name}?",
            "The file and what was read from it are removed from this item, with any AI result you asked for.",
            "Remove",
            onDismiss = { removing = null },
        ) { viewModel.detach(file.id) }
    }
    if (moving) {
        ChoiceDialog("Move to folder", onDismiss = { moving = false }) {
            TextButton(onClick = { viewModel.move(item.id, null); moving = false }) { Text("No folder") }
            folders.forEach { folder ->
                TextButton(onClick = { viewModel.move(item.id, folder.id); moving = false }) {
                    Text(folderPath(folder.id, folders))
                }
            }
            if (folders.isEmpty()) Text("Create folders in the Library.")
        }
    }
    if (collecting) {
        var naming by rememberSaveable { mutableStateOf(false) }
        ChoiceDialog("Collections", onDismiss = { collecting = false }) {
            collections.forEach { collection ->
                val member = state.collections.any { it.id == collection.id }
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(member, role = Role.Checkbox) { viewModel.setMember(item.id, collection.id, it) },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s),
                ) {
                    Checkbox(member, null)
                    Text(collection.name)
                }
            }
            TextButton(onClick = { naming = true }) { Text("New collection") }
        }
        if (naming) NameDialog("New collection", onDismiss = { naming = false }) { name, _ -> viewModel.createCollection(name, item.id) }
    }
}

@Composable
private fun ExtractedText(text: String, terms: List<String>) {
    var start by rememberSaveable(text, terms) { mutableIntStateOf(TextWindow.initialStart(text, terms)) }
    val end = TextWindow.end(text, start)
    // Opens by itself when it holds what was searched for.
    val searched = terms.any { text.contains(it, ignoreCase = true) }
    Section("Text read from the file", summary = text.lineSequence().first().take(60), initiallyOpen = searched) {
        if (text.length > TextWindow.SIZE) {
            Text(
                "Showing characters ${start + 1}–$end of ${text.length}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        SelectionContainer { Text(text.substring(start, end)) }
        if (text.length > TextWindow.SIZE) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(enabled = start > 0, onClick = { start = TextWindow.clamp(text, start - TextWindow.SIZE) }) {
                    Text("Earlier text")
                }
                TextButton(enabled = end < text.length, onClick = { start = TextWindow.clamp(text, end) }) {
                    Text("Later text")
                }
            }
        }
    }
}

private data class PendingReminder(
    val itemId: Long,
    val text: String,
    val at: LocalDateTime,
    val recurrence: Recurrence,
    val interval: Int,
    /** The suggestion it came from, if any. */
    val fact: Long?,
    val fixed: java.time.ZoneId?,
) : java.io.Serializable

@Composable
private fun Reminders(viewModel: MainViewModel, state: DetailState) {
    val context = LocalContext.current
    var pending by rememberSaveable { mutableStateOf<PendingReminder?>(null) }
    var recurrence by rememberSaveable { mutableStateOf(Recurrence.NONE) }
    var interval by rememberSaveable { mutableIntStateOf(1) }
    var keepZone by rememberSaveable { mutableStateOf(false) }
    val here = java.time.ZoneId.systemDefault()
    fun schedule(it: PendingReminder) {
        viewModel.remind(it.itemId, it.text, it.at, it.recurrence, it.interval, it.fact, it.fixed)
    }
    // Asked only when the first reminder is confirmed. A denial still keeps the reminder listed.
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        pending?.let(::schedule)
        pending = null
    }

    fun confirm(text: String, at: LocalDateTime, fact: Long? = null) {
        val wanted = PendingReminder(state.item.id, text, at, recurrence, interval, fact, here.takeIf { keepZone })
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pending = wanted
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            schedule(wanted)
        }
    }

    val made by remember(state.item.uuid) { viewModel.tasksFrom(state.item.uuid) }.collectAsStateWithLifecycle(emptyList())
    val changed = changedTasks(made, state.facts)
    changed.forEach { (task, fact) ->
        Panel(onClick = null) {
            Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                fun due(day: Long?) = day?.takeIf { it != NO_DAY }?.let { " · due ${formatDay(it)}" }.orEmpty()
                Text("This note changed after a task was made from it.", style = MaterialTheme.typography.titleSmall)
                Text("Task: ${task.title}${due(task.dueDay)}")
                Text("Note now: ${fact.text}${due(fact.value)}")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    OutlinedButton(onClick = { viewModel.updateTask(task.id, fact) }) { Text("Update task") }
                    TextButton(onClick = { viewModel.keepTask(fact) }) { Text("Keep task as it is") }
                }
            }
        }
    }
    val offered = changed.mapTo(HashSet()) { it.second.id }
    val suggested = state.facts.filter { it.type == FactType.ACTION && it.state == FactState.FOUND && it.id !in offered }.take(10)
    val set = state.reminders.size
    Section(
        "Reminders",
        summary = if (set == 0) "None set" else "$set set",
        initiallyOpen = set > 0 || suggested.isNotEmpty(),
        action = { TextButton(onClick = { pickDateTime(context, null, null) { confirm(state.item.title, it) } }) { Text("Add reminder") } },
    ) {
        if (set > 0) ReminderPermissions()
        state.reminders.forEach { reminder ->
            Panel(onClick = null) {
                Column(Modifier.padding(Space.m)) {
                    Text(reminder.text)
                    Text(
                        "${format(reminder.snoozedUntil ?: reminder.nextAt)} · " +
                            (if (reminder.interval > 1) "every ${reminder.interval}, " else "") +
                            "${reminder.recurrence.name.lowercase()} · ${reminder.state.name.lowercase()}" +
                            reminder.zone?.let { " · $it time" }.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    FlowRow {
                        if (reminder.state == ReminderState.SCHEDULED) {
                            TextButton(onClick = { viewModel.cancelReminder(reminder.id) }) { Text("Cancel reminder") }
                        }
                        if (reminder.state == ReminderState.SCHEDULED || reminder.state == ReminderState.FIRED) {
                            TextButton(onClick = { pickDateTime(context, null, null) { viewModel.snooze(reminder.id, it) } }) {
                                Text("Snooze until…")
                            }
                        }
                    }
                }
            }
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s), itemVerticalAlignment = Alignment.CenterVertically) {
            ChoiceChip("Reminder repeats", Recurrence.entries, recurrence, { it.name.lowercase() }) { recurrence = it }
            if (recurrence != Recurrence.NONE && recurrence != Recurrence.WEEKDAYS) {
                TextButton(
                    onClick = { if (interval > 1) interval-- },
                    modifier = Modifier.semantics { contentDescription = "Less: shorten the reminder repeat interval" },
                ) { Text("Less") }
                Text("Every $interval")
                TextButton(
                    onClick = { interval++ },
                    modifier = Modifier.semantics { contentDescription = "More: lengthen the reminder repeat interval" },
                ) { Text("More") }
            }
            // For a flight or a call: the alert stays at that moment when the phone changes zone.
            CheckChip(selected = keepZone, onClick = { keepZone = !keepZone }, label = "Keep ${here.id} time")
        }
        suggested.forEach { suggestion ->
            val due = suggestion.value.takeIf { it != NO_DAY }?.let(LocalDate::ofEpochDay)
            val time = suggestion.minutes?.let { LocalTime.of(it / 60, it % 60) }
            Panel(onClick = null) {
                Column(Modifier.padding(Space.m)) {
                    Text("Suggested: ${suggestion.text}")
                    Text(
                        (due?.let { formatDay(it.toEpochDay()) } ?: "No date found") +
                            if (suggestion.low) " · uncertain, check it" else "",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        OutlinedButton(onClick = { pickDateTime(context, due, time) { confirm(suggestion.text, it, suggestion.id) } }) {
                            Text("Choose time and confirm")
                        }
                        if (state.item.kind != Kind.TASK) {
                            TextButton(onClick = { viewModel.accept(suggestion.id, suggestion.text, due) }) { Text("Add task") }
                        }
                        TextButton(onClick = { viewModel.dismiss(suggestion.id) }) { Text("Ignore") }
                    }
                }
            }
        }
        // Diagnostic shortcut for device testing; compiled out of release builds.
        if (BuildConfig.DEBUG) {
            TextButton(onClick = { confirm(state.item.title, LocalDateTime.now().plusMinutes(1)) }) { Text("Test: in 1 minute") }
        }
    }
}

@Composable
private fun SourceLink(viewModel: MainViewModel, uuid: String) {
    val source by produceState<Long?>(null, uuid) { value = viewModel.sourceId(uuid) }
    source?.let { id -> TextButton(onClick = { viewModel.open(Route.item(id)) }) { Text("Open the source item") } }
}

/** The title as a file name, with the ending its type calls for if it has none. */
private fun copyName(title: String, mime: String?): String {
    val types = MimeTypeMap.getSingleton()
    val ending = types.getExtensionFromMimeType(mime)
    val named = types.getMimeTypeFromExtension(title.substringAfterLast('.', "").lowercase()) != null
    return if (named || ending == null) title else "$title.$ending"
}

/** Both pickers must be completed; nothing is scheduled from a suggestion alone. */
fun pickDateTime(context: Context, date: LocalDate?, time: LocalTime?, onPicked: (LocalDateTime) -> Unit) {
    val initialDate = date ?: LocalDate.now().plusDays(1)
    val initialTime = time ?: LocalTime.of(9, 0)
    DatePickerDialog(
        context,
        { _, year, month, day ->
            TimePickerDialog(
                context,
                { _, hour, minute -> onPicked(LocalDateTime.of(year, month + 1, day, hour, minute)) },
                initialTime.hour,
                initialTime.minute,
                android.text.format.DateFormat.is24HourFormat(context),
            ).show()
        },
        initialDate.year,
        initialDate.monthValue - 1,
        initialDate.dayOfMonth,
    ).show()
}

/** "Parent / Child", stopping if a damaged library ever held a loop. */
fun folderPath(id: Long, folders: List<dev.tuckcue.app.storage.Folder>): String =
    folderChain(id, folders).asReversed().joinToString(" / ") { it.name }

fun folderIsPrivate(id: Long?, folders: List<dev.tuckcue.app.storage.Folder>) =
    id != null && folderChain(id, folders).any { it.isPrivate }

private fun folderChain(id: Long, folders: List<dev.tuckcue.app.storage.Folder>): List<dev.tuckcue.app.storage.Folder> {
    val byId = folders.associateBy { it.id }
    return generateSequence(byId[id]) { byId[it.parentId] }.take(folders.size).toList()
}
