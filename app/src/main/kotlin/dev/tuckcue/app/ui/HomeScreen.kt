package dev.tuckcue.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
fun HomeScreen(viewModel: MainViewModel, online: OnlineViewModel) {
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
    val grid by viewModel.grid.collectAsStateWithLifecycle()
    val pending by viewModel.pendingAnalysis.collectAsStateWithLifecycle()
    val reading by viewModel.continueReading.collectAsStateWithLifecycle()
    val media = mediaViewModel()
    val haptics = LocalHapticFeedback.current
    val columns = gridColumns()
    var showPending by rememberSaveable { mutableStateOf(false) }

    TopBar("TuckCue") {
        GridToggle(viewModel)
        SearchAction(viewModel)
        SettingsAction(viewModel)
    }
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
                    // Only once there is something to save, so an empty box stays small.
                    AnimatedVisibility(draft.text.isNotBlank()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                            fun save(kind: Kind) {
                                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                                viewModel.saveDraft(kind)
                            }
                            Button(enabled = canSave, onClick = { save(Kind.NOTE) }) { Text("Save note") }
                            OutlinedButton(enabled = canSave, onClick = { save(Kind.TASK) }) { Text("Save task") }
                        }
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
        if (reading.isNotEmpty()) {
            item(key = "reading") { SectionHeader("Continue reading") }
            items(reading, key = { "read${it.first.pdf}${it.first.itemId}.${it.first.attachmentId}" }) { (place, title) ->
                Panel(onClick = {
                    // Not a quote being looked up, which would move away from the place and not keep it.
                    if (place.pdf) media.shown = place.attachmentId else online.highlight = null
                    viewModel.open(if (place.pdf) Route.pdf(place.itemId) else Route.reader(place.itemId))
                }) {
                    Column(Modifier.padding(Space.m)) {
                        Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2)
                        Text(
                            if (place.pdf) "PDF · page ${place.index + 1} of ${place.total}"
                            else "Saved page · about ${place.index * 100 / place.total.coerceAtLeast(1)}% read",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
        if (pending.isNotEmpty()) {
            // Folded away: what was just saved matters more than the queue.
            item(key = "pending") {
                SectionHeader("Waiting for analysis (${pending.size}${if (pending.size == 100) "+" else ""})") {
                    TextButton(
                        onClick = { showPending = !showPending },
                        modifier = Modifier.semantics { contentDescription = if (showPending) "Hide waiting items" else "Show waiting items" },
                    ) { Text(if (showPending) "Hide" else "Show") }
                }
            }
            if (showPending) {
                items(pending.take(3), key = { "pending${it.id}" }) { item ->
                    ItemRow(item, onClick = { viewModel.open(Route.item(item.id)) }, modifier = Modifier.animateItem(), shared = false)
                }
            }
        }
        item(key = "recent") { SectionHeader("Recently saved") }
        when {
            recent.loading -> item { Loading() }
            recent.items.isEmpty() -> item {
                EmptyState(R.drawable.ic_add, "Nothing saved yet.", "Write a note above, or share something to TuckCue from another app.")
            }
            else -> rowsOrTiles(recent.items, grid, columns) { item, modifier ->
                ItemRow(
                    item,
                    onClick = { viewModel.open(Route.item(item.id)) },
                    modifier = modifier,
                    onTrash = { viewModel.trash(item.id) },
                    tile = grid,
                )
            }
        }
    }
}
