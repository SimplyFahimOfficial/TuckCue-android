package dev.tuckcue.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.R
import dev.tuckcue.app.storage.EditDraft
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.tasks.TaskGroups
import java.time.LocalDate
import java.time.ZoneId
import androidx.compose.material3.MaterialTheme
import dev.tuckcue.app.tasks.BriefingCounts

@Composable
fun HomeScreen(viewModel: MainViewModel, pickers: Pickers) {
    val draft = viewModel.draft
    val saving by viewModel.savingRevision.collectAsStateWithLifecycle()
    val canSave = draft.text.isNotBlank() && saving != draft.revision
    val recent by viewModel.recent.collectAsStateWithLifecycle()
    val drafts by viewModel.drafts.collectAsStateWithLifecycle()
    val tasks by viewModel.tasks.collectAsStateWithLifecycle()
    val today = LocalDate.now().toEpochDay()
    val due = tasks.filter { it.completedAt == null && it.dueDay != null && it.dueDay <= today }

    val suggestions by viewModel.suggestions.collectAsStateWithLifecycle()
    val alerts by viewModel.alerts.collectAsStateWithLifecycle()
    val zone = ZoneId.systemDefault()
    val tomorrow = LocalDate.ofEpochDay(today + 1).atStartOfDay(zone).toInstant().toEpochMilli()
    val counts = BriefingCounts(
        overdue = due.count { it.dueDay!! < today },
        today = due.count { it.dueDay == today },
        reminders = alerts.count { it.at < tomorrow },
        suggestions = suggestions.size,
    ).line()

    TopBar("TuckCue") { SettingsAction(viewModel) }
    Page {
        // Always present: an item inserted later, above the first visible one, would start off screen.
        item(key = "briefing") {
            if (counts.isNotEmpty()) {
                Panel(onClick = {
                    viewModel.tasksTab.value = if (due.isEmpty() && suggestions.isNotEmpty()) TasksTab.REVIEW else TasksTab.LIST
                    viewModel.tab(Route.TASKS)
                }) {
                    Column(Modifier.padding(Space.m)) {
                        Text("Today", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                        Text(counts, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
        item(key = "capture") {
            Panel(onClick = null) {
                Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                    OutlinedTextField(
                        draft.text,
                        viewModel::setDraft,
                        label = { Text("Write a note or paste a link") },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 6,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        Button(enabled = canSave, onClick = { viewModel.saveDraft(Kind.NOTE) }) { Text("Save note") }
                        OutlinedButton(enabled = canSave, onClick = { viewModel.saveDraft(Kind.TASK) }) { Text("Save task") }
                        AddMenu(viewModel, pickers)
                    }
                }
            }
        }
        item(key = "assistant-entry") { AssistantEntry(viewModel) }
        if (drafts.isNotEmpty()) {
            item(key = "drafts") { SectionHeader("Unsaved edits") }
            items(drafts, key = { "draft${it.itemId}" }) { kept ->
                Panel(onClick = { viewModel.open(Route.edit(kept.itemId)) }) {
                    Text(
                        kept.title.ifBlank { kept.body.lineSequence().firstOrNull().orEmpty().ifBlank { "Untitled" } } +
                            if (kept.itemId == EditDraft.NEW_NOTE) " · new note" else " · tap to continue",
                        Modifier.padding(Space.m),
                        maxLines = 2,
                    )
                }
            }
        }
        if (due.isNotEmpty()) {
            item(key = "due") { SectionHeader("Due now") }
            items(due, key = { "due${it.id}" }) { task -> TaskRow(viewModel, task, Modifier.animateItem()) }
        }
        item(key = "recent") { SectionHeader("Recently saved") }
        when {
            recent.loading -> item { Loading() }
            recent.items.isEmpty() -> item {
                EmptyState(R.drawable.ic_add, "Nothing saved yet.", "Write a note above, or share something to TuckCue from another app.")
            }
            else -> items(recent.items, key = { it.id }) { item ->
                ItemRow(
                    item,
                    onClick = { viewModel.open(Route.item(item.id)) },
                    modifier = Modifier.animateItem(),
                    onTrash = { viewModel.trash(item.id) },
                )
            }
        }
    }
}

/** Every other way in, behind one button so the saved items stay in view. */
@Composable
private fun AddMenu(viewModel: MainViewModel, pickers: Pickers) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }) { Text("Add…") }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            fun choose(action: () -> Unit) {
                open = false
                action()
            }
            DropdownMenuItem({ Text("Screenshot or photo") }, onClick = { choose(pickers.images) })
            DropdownMenuItem({ Text("File") }, onClick = { choose(pickers.files) })
            DropdownMenuItem({ Text("Take photo") }, onClick = { choose(pickers.photo) })
            DropdownMenuItem({ Text("Record audio") }, onClick = { choose { viewModel.open(Route.RECORD) } })
        }
    }
}
