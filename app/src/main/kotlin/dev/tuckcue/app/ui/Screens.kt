package dev.tuckcue.app.ui

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.BuildConfig
import dev.tuckcue.app.extract.ActionHit
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.Backup
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.ReminderState
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val dateTime = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)

private fun format(millis: Long) = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).format(dateTime)

fun statusLine(item: Item): String {
    val kind = item.kind.name.lowercase().replaceFirstChar { it.uppercase() }
    val state = when {
        item.captureStatus == CaptureStatus.COPYING -> "copying…"
        item.captureStatus == CaptureStatus.FAILED -> "not saved: ${item.analysisNote}"
        item.analysisStatus == AnalysisStatus.PENDING -> "saved, waiting to read"
        item.analysisStatus == AnalysisStatus.RUNNING -> "saved, reading…"
        item.kind == Kind.URL && item.analysisStatus == AnalysisStatus.LOCAL_COMPLETE -> "link only"
        else -> item.analysisStatus.name.lowercase().replace('_', ' ')
    }
    return "$kind · $state"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TuckCueScreen(viewModel: MainViewModel) {
    val detail by viewModel.detail.collectAsStateWithLifecycle()
    val error by viewModel.storageError.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var menu by remember { mutableStateOf(false) }
    // Export asks for the passphrase before creating a file; restore asks after picking one.
    var exporting by remember { mutableStateOf(false) }
    var restoreFrom by remember { mutableStateOf<Uri?>(null) }
    val createBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        viewModel.finishExport(it)
    }
    val openBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { restoreFrom = it }

    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            viewModel.message.value = null
        }
    }
    BackHandler(enabled = detail != null) { viewModel.selected.value = null }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(if (detail == null) "TuckCue" else "Saved item") },
                navigationIcon = {
                    if (detail != null) TextButton(onClick = { viewModel.selected.value = null }) { Text("Back") }
                },
                actions = {
                    if (detail == null) {
                        TextButton(onClick = { menu = true }) { Text("Backup") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text("Export encrypted backup") },
                                onClick = { menu = false; exporting = true },
                            )
                            DropdownMenuItem(
                                text = { Text("Restore backup") },
                                onClick = { menu = false; openBackup.launch(arrayOf("*/*")) },
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        val modifier = Modifier.padding(padding).fillMaxSize().imePadding()
        val current = detail
        when {
            error != null -> Text(error!!, modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
            current != null -> Detail(viewModel, current, modifier)
            else -> Library(viewModel, modifier)
        }
    }

    if (exporting) {
        PassphraseDialog(exporting = true, onDismiss = { exporting = false }) { passphrase ->
            exporting = false
            viewModel.prepareExport(passphrase)
            createBackup.launch("tuckcue-${LocalDate.now()}.tcbk")
        }
    }
    restoreFrom?.let { uri ->
        PassphraseDialog(exporting = false, onDismiss = { restoreFrom = null }) { passphrase ->
            viewModel.restore(uri, passphrase)
            restoreFrom = null
        }
    }
}

@Composable
private fun PassphraseDialog(exporting: Boolean, onDismiss: () -> Unit, onConfirm: (CharArray) -> Unit) {
    var passphrase by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }

    @Composable
    fun field(value: String, label: String, onChange: (String) -> Unit) = OutlinedTextField(
        value,
        onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        // Password input keeps the keyboard from learning or suggesting it.
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (exporting) "Protect this backup" else "Unlock backup") },
        text = {
            Column {
                if (exporting) Text("A forgotten passphrase cannot be recovered. At least ${Backup.MIN_PASSPHRASE} characters.")
                field(passphrase, "Passphrase") { passphrase = it }
                if (exporting) field(repeated, "Repeat passphrase") { repeated = it }
            }
        },
        confirmButton = {
            TextButton(
                enabled = if (exporting) passphrase.length >= Backup.MIN_PASSPHRASE && passphrase == repeated else passphrase.isNotEmpty(),
                onClick = { onConfirm(passphrase.toCharArray()) },
            ) { Text(if (exporting) "Export" else "Restore") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Library(viewModel: MainViewModel, modifier: Modifier) {
    val draft by viewModel.draft.collectAsStateWithLifecycle()
    val saving by viewModel.savingRevision.collectAsStateWithLifecycle()
    val canSave = draft.text.isNotBlank() && saving != draft.revision
    val state by viewModel.list.collectAsStateWithLifecycle()
    val query by viewModel.query.collectAsStateWithLifecycle()
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) {
        if (it.isNotEmpty()) viewModel.import(it)
    }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) viewModel.import(it)
    }

    LazyColumn(modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            OutlinedTextField(
                draft.text,
                viewModel::setDraft,
                label = { Text("Write a note or paste a link") },
                modifier = Modifier.fillMaxWidth(),
                maxLines = 6,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = canSave, onClick = { viewModel.saveDraft(Kind.NOTE) }) {
                    Text("Save note")
                }
                OutlinedButton(enabled = canSave, onClick = { viewModel.saveDraft(Kind.TASK) }) {
                    Text("Save task")
                }
                OutlinedButton(
                    onClick = { pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                ) { Text("Import screenshot") }
                OutlinedButton(onClick = { pickFile.launch(arrayOf("*/*")) }) { Text("Import file") }
            }
            OutlinedTextField(
                query,
                { viewModel.query.value = it },
                label = { Text("Search") },
                supportingText = {
                    Text(state.filters.ifEmpty { "Filters: type:url amount<1000 before:2027-01-31" })
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (state.items.isEmpty()) {
            item { Text(if (state.searching) "No matches." else "Nothing saved yet.") }
        }
        items(state.items, key = { it.id }) { item ->
            Card(Modifier.fillMaxWidth().clickable { viewModel.selected.value = item.id }) {
                Column(Modifier.padding(12.dp)) {
                    Text(item.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(statusLine(item), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun Detail(viewModel: MainViewModel, state: DetailState, modifier: Modifier) {
    val item = state.item
    var title by rememberSaveable(item.id, item.revision, item.title) { mutableStateOf(item.title) }
    var body by rememberSaveable(item.id, item.revision) { mutableStateOf(item.body) }
    var confirmDelete by remember { mutableStateOf(false) }

    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(statusLine(item))
        if (item.analysisNote.isNotEmpty()) Text(item.analysisNote, style = MaterialTheme.typography.bodySmall)
        if (item.meta.isNotEmpty()) Text(item.meta, style = MaterialTheme.typography.bodySmall)
        Text("Saved ${format(item.createdAt)} · changed ${format(item.updatedAt)}", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(title, { title = it }, label = { Text("Title") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(body, { body = it }, label = { Text("Text") }, modifier = Modifier.fillMaxWidth())
        Button(enabled = title != item.title || body != item.body, onClick = { viewModel.edit(item.id, title, body) }) {
            Text("Save changes")
        }
        if (item.extractedText.isNotEmpty()) {
            ExtractedText(item.extractedText, state.searchTerms)
        }

        Text("Privacy", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Privacy.entries.forEach { privacy ->
                FilterChip(
                    selected = item.privacy == privacy,
                    onClick = { viewModel.setPrivacy(item.id, privacy) },
                    label = { Text(privacy.name.lowercase()) },
                )
            }
        }

        Reminders(viewModel, state)

        if (item.captureStatus == CaptureStatus.FAILED) {
            // Nothing was saved, so there is nothing to read again; only the source has the file.
            Text("The file was not saved. Share or import it again to keep it.", style = MaterialTheme.typography.bodySmall)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (item.captureStatus == CaptureStatus.SAVED) {
                OutlinedButton(onClick = { viewModel.retryAnalysis(item.id) }) { Text("Read again") }
            }
            TextButton(onClick = { confirmDelete = true }) { Text("Delete") }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this item?") },
            text = { Text("The saved copy and its reminders are removed. Exported backups keep their own copy.") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; viewModel.delete(item.id) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Keep") } },
        )
    }
}

@Composable
private fun ExtractedText(text: String, terms: List<String>) {
    var start by rememberSaveable(text, terms) { mutableIntStateOf(TextWindow.initialStart(text, terms)) }
    val end = TextWindow.end(text, start)
    Text("Text read from the file", style = MaterialTheme.typography.titleSmall)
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

private data class PendingReminder(
    val itemId: Long,
    val text: String,
    val at: LocalDateTime,
    val recurrence: Recurrence,
) : java.io.Serializable

@Composable
private fun Reminders(viewModel: MainViewModel, state: DetailState) {
    val context = LocalContext.current
    var pending by rememberSaveable { mutableStateOf<PendingReminder?>(null) }
    var recurrence by remember { mutableStateOf(Recurrence.NONE) }
    // Asked only when the first reminder is confirmed. A denial still keeps the reminder listed.
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        pending?.let { viewModel.remind(it.itemId, it.text, it.at, it.recurrence) }
        pending = null
    }

    fun confirm(text: String, at: LocalDateTime) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pending = PendingReminder(state.item.id, text, at, recurrence)
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.remind(state.item.id, text, at, recurrence)
        }
    }

    Text("Reminders", style = MaterialTheme.typography.titleSmall)
    state.reminders.forEach { reminder ->
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Text(reminder.text)
                Text(
                    "${format(reminder.snoozedUntil ?: reminder.nextAt)} · " +
                        "${reminder.recurrence.name.lowercase()} · ${reminder.state.name.lowercase()}",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (reminder.state == ReminderState.SCHEDULED) {
                    TextButton(onClick = { viewModel.cancelReminder(reminder.id) }) { Text("Cancel reminder") }
                }
            }
        }
    }

    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Recurrence.entries.forEach {
            FilterChip(selected = recurrence == it, onClick = { recurrence = it }, label = { Text("repeat ${it.name.lowercase()}") })
        }
    }
    state.suggestions.forEach { suggestion ->
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Text("Suggested: ${suggestion.text}")
                Text(describeDue(suggestion), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(
                    onClick = {
                        pickDateTime(context, suggestion.due?.date, suggestion.time) { confirm(suggestion.text, it) }
                    },
                ) { Text("Choose time and confirm") }
            }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = {
                pickDateTime(context, null, null) { confirm(state.item.title, it) }
            },
        ) { Text("Add reminder") }
        // Diagnostic shortcut for device testing; compiled out of release builds.
        if (BuildConfig.DEBUG) {
            TextButton(
                onClick = {
                    confirm(state.item.title, LocalDateTime.now().plusMinutes(1))
                },
            ) { Text("Test: in 1 minute") }
        }
        if (Build.VERSION.SDK_INT >= 31) {
            TextButton(
                onClick = {
                    context.startActivity(
                        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}")),
                    )
                },
            ) { Text("Exact alarm setting") }
        }
    }
}

private fun describeDue(suggestion: ActionHit): String {
    val due = suggestion.due ?: return "No date found"
    val date = due.date?.toString() ?: "unresolved"
    return "“${due.dateText}” → $date" + (due.note?.let { " ($it)" } ?: "")
}

/** Both pickers must be completed; nothing is scheduled from a suggestion alone. */
private fun pickDateTime(context: Context, date: LocalDate?, time: LocalTime?, onPicked: (LocalDateTime) -> Unit) {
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
