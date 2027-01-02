package dev.tuckcue.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import dev.tuckcue.app.sources.LinkTable
import dev.tuckcue.app.sources.Parsed
import dev.tuckcue.app.sources.RowProblem
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.storage.BatchProgress
import dev.tuckcue.app.storage.BatchState
import dev.tuckcue.app.storage.EntryState
import dev.tuckcue.app.storage.ImportEntry
import dev.tuckcue.app.storage.Failure
import androidx.compose.material3.AlertDialog
import androidx.compose.foundation.lazy.LazyColumn

/** Paste links or choose a bookmarks file, check the list, then import it. */
@Composable
fun ImportScreen(viewModel: MainViewModel, online: OnlineViewModel, pickers: Pickers) {
    TopBar("Import links", onBack = viewModel::back)
    val ready by online.ready.collectAsStateWithLifecycle()
    if (!ready) return Loading()
    val parsed by online.importPreview.collectAsStateWithLifecycle()
    val batches by online.batches.collectAsStateWithLifecycle(emptyList())
    // Held by the view model: rotation or the lock must not reselect links, and a large paste would
    // not fit in saved state. Everything not already saved starts chosen.
    var pasted by online.pasted
    var excluded by online.excluded
    var report by remember { mutableStateOf<List<Failure>?>(null) }
    var files by remember { mutableStateOf<List<ImportEntry>?>(null) }
    val table by online.table.collectAsStateWithLifecycle()
    fun show(problems: List<RowProblem>) {
        report = problems.map { Failure("Row ${it.row}" + if (it.value.isEmpty()) "" else ": ${it.value}", it.reason) }
    }

    Page {
        val preview = parsed
        val columns = table
        if (columns != null) {
            item(key = "columns") { ColumnChoice(online, columns, ::show) }
        } else if (preview == null) {
            item {
                OutlinedTextField(
                    pasted, { pasted = it.take(500_000) }, label = { Text("Paste links, one per line") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp), maxLines = 10,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    Button(enabled = pasted.isNotBlank(), onClick = { online.preview(pasted) }) { Text("Preview") }
                    OutlinedButton(onClick = pickers.importFile) { Text("Choose bookmarks, CSV, JSON or text file") }
                }
                Text(
                    "Nothing is saved until you confirm. Imported links are never sent to AI without your approval.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        } else {
            val chosen = preview.candidates.indices.filter { !preview.candidates[it].duplicate && it !in excluded }
            item {
                val duplicates = preview.candidates.count { it.duplicate }
                Text(
                    "${online.importName}: ${preview.candidates.size} link(s), $duplicates already saved" +
                        (if (preview.skipped > 0) ", ${preview.skipped} entries that are not web links" else "") +
                        (if (preview.truncated) ". Only the first links are listed" else "") + ".",
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    Button(
                        enabled = chosen.isNotEmpty(),
                        onClick = {
                            val links = chosen.map { preview.candidates[it] }
                            val name = online.importName
                            online.importPreview.value = null
                            pasted = ""
                            online.act {
                                imports.start(name, links)
                                startImport()
                                "Importing ${links.size} link(s)."
                            }
                        },
                    ) { Text("Import ${chosen.size}") }
                    TextButton(onClick = { excluded = emptySet() }) { Text("Select all") }
                    TextButton(onClick = { excluded = preview.candidates.indices.toSet() }) { Text("Select none") }
                    if (preview.problems.isNotEmpty()) {
                        TextButton(onClick = { show(preview.problems) }) { Text("Rows left out (${preview.problems.size})") }
                    }
                    TextButton(onClick = { online.importPreview.value = null }) { Text("Cancel") }
                }
            }
            items(preview.candidates.indices.toList(), key = { "link$it" }) { index ->
                val link = preview.candidates[index]
                val selected = !link.duplicate && index !in excluded
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(selected, enabled = !link.duplicate, role = Role.Checkbox) {
                        excluded = if (it) excluded - index else excluded + index
                    },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s),
                ) {
                    Checkbox(selected, null, enabled = !link.duplicate)
                    Column {
                        Text(link.title.ifEmpty { link.url }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            listOfNotNull(
                                "Already saved".takeIf { link.duplicate },
                                link.folder.joinToString(" / ").ifEmpty { null },
                                link.url.takeIf { link.title.isNotEmpty() },
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        if (batches.isNotEmpty()) item { SectionHeader("Imports") }
        items(batches, key = { "batch${it.id}" }) { batch ->
            Batch(online, batch, onFiles = { online.showFiles(batch.id) { files = it } }) {
                online.showReport(batch.id) { report = it }
            }
        }
    }
    files?.let { entries ->
        ChoiceDialog("Shared together", onDismiss = { files = null }) {
            entries.forEach { entry ->
                ActionRow(
                    entry.title + " · " + when (entry.state) {
                        EntryState.FAILED -> "not saved: ${entry.note}"
                        EntryState.DUPLICATE -> "already saved"
                        else -> "saved"
                    },
                ) {
                    files = null
                    entry.itemId?.let { viewModel.open(Route.item(it)) }
                }
            }
        }
    }
    report?.let { failures ->
        // Not a ChoiceDialog: an import can fail thousands of links, so the list is lazy.
        AlertDialog(
            onDismissRequest = { report = null },
            title = { Text("Import report") },
            text = {
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    if (failures.isEmpty()) item { Text("Nothing failed.") }
                    items(failures) {
                        Text(it.url, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(it.reason, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = Space.s))
                    }
                }
            },
            confirmButton = { TextButton(onClick = { report = null }) { Text("Close") } },
        )
    }
}

/** Which column of a CSV or JSON list is which, with a sample and a dry run before anything is saved. */
@Composable
private fun ColumnChoice(online: OnlineViewModel, table: LinkTable, showProblems: (List<RowProblem>) -> Unit) {
    var mapping by online.mapping
    val dryRun by produceState<Parsed?>(null, table, mapping) {
        value = null
        value = online.dryRun(table, mapping)
    }
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        Text(
            "${online.importName}: ${table.rows.size} row(s)" + (if (table.truncated) ", only the first are read" else "") +
                ". Choose what each column is.",
        )
        ColumnPicker("Link", table.columns, mapping.url, optional = false) { mapping = mapping.copy(url = it) }
        ColumnPicker("Title", table.columns, mapping.title) { mapping = mapping.copy(title = it) }
        ColumnPicker("Folder (levels split on /)", table.columns, mapping.folder) { mapping = mapping.copy(folder = it) }
        ColumnPicker("Tags", table.columns, mapping.tags) { mapping = mapping.copy(tags = it) }

        val result = dryRun
        if (result == null) {
            Loading()
        } else {
            SectionHeader("First links")
            result.candidates.take(3).forEach { link ->
                Column {
                    Text(link.title.ifEmpty { "(no title)" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        listOfNotNull(
                            link.url, link.folder.joinToString(" / ").ifEmpty { null },
                            link.tags.joinToString(" ") { "#$it" }.ifEmpty { null },
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            val saved = result.candidates.count { it.duplicate }
            Text(
                "Dry run, nothing saved yet: ${result.candidates.size - saved} link(s) to import, $saved already saved, " +
                    "${result.problems.size} row(s) left out.",
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            Button(enabled = !result?.candidates.isNullOrEmpty(), onClick = { result?.let(online::choose) }) { Text("Continue") }
            if (!result?.problems.isNullOrEmpty()) {
                TextButton(onClick = { showProblems(result!!.problems) }) { Text("Why rows are left out") }
            }
            TextButton(onClick = { online.table.value = null }) { Text("Cancel") }
        }
    }
}

@Composable
private fun ColumnPicker(field: String, columns: List<String>, chosen: Int, optional: Boolean = true, choose: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) { Text("$field: ${columns.getOrNull(chosen) ?: "none"}") }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            val choices = (if (optional) listOf(-1) else emptyList()) + columns.indices
            choices.forEach { index ->
                DropdownMenuItem(
                    { Text(columns.getOrNull(index) ?: "None") },
                    onClick = {
                        open = false
                        choose(index)
                    },
                )
            }
        }
    }
}

@Composable
private fun Batch(online: OnlineViewModel, batch: BatchProgress, onFiles: () -> Unit, onReport: () -> Unit) {
    Panel(onClick = null) {
        Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text(batch.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val done = batch.total - batch.pending
            Text(
                listOfNotNull(
                    batch.state.name.lowercase().replaceFirstChar { it.uppercase() },
                    "$done of ${batch.total}",
                    "${batch.saved} saved",
                    "${batch.duplicates} already saved".takeIf { batch.duplicates > 0 },
                    "${batch.retrieving} waiting for pages".takeIf { batch.retrieving > 0 },
                    "${batch.failed + batch.unretrieved} with problems".takeIf { batch.failed + batch.unretrieved > 0 },
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
            )
            if (batch.pending > 0 || batch.retrieving > 0) {
                LinearProgressIndicator(
                    progress = { if (batch.total == 0) 1f else (done - batch.retrieving).coerceAtLeast(0).toFloat() / batch.total },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            val active = batch.pending > 0 || batch.retrieving > 0
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                if (batch.state == BatchState.PAUSED) {
                    TextButton(onClick = { online.act { imports.resume(batch.id); startImport(); kick(); null } }) { Text("Resume") }
                } else if (active) {
                    TextButton(onClick = { online.act { imports.pause(batch.id); null } }) { Text("Pause") }
                }
                if (active) TextButton(onClick = { online.act { imports.cancel(batch.id); "Import cancelled. Saved links stay." } }) { Text("Cancel import") }
                if (batch.files > 0) TextButton(onClick = onFiles) { Text("Files") }
                if (batch.files == 0 && batch.failed + batch.unretrieved > 0) {
                    TextButton(onClick = { online.act { imports.retry(batch.id); startImport(); kick(); null } }) { Text("Retry failed") }
                    TextButton(onClick = onReport) { Text("Report") }
                }
                if (!active) TextButton(onClick = { online.act { imports.remove(batch.id); null } }) { Text("Remove from list") }
            }
        }
    }
}
