package dev.tuckcue.app.ui

import android.app.DatePickerDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.R
import dev.tuckcue.app.storage.ListEntry
import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.tasks.ReminderScheduler
import dev.tuckcue.app.tasks.TaskGroups
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import androidx.compose.foundation.layout.FlowRow

private val day = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)

fun formatDay(epochDay: Long): String = LocalDate.ofEpochDay(epochDay).format(day)

fun pickDate(context: Context, initial: LocalDate, onPicked: (LocalDate) -> Unit) {
    DatePickerDialog(
        context,
        { _, year, month, dayOfMonth -> onPicked(LocalDate.of(year, month + 1, dayOfMonth)) },
        initial.year, initial.monthValue - 1, initial.dayOfMonth,
    ).show()
}

@Composable
fun TaskRow(viewModel: MainViewModel, task: ListEntry, modifier: Modifier = Modifier) {
    val haptics = LocalHapticFeedback.current
    val done = task.completedAt != null
    Panel(onClick = { viewModel.open(Route.item(task.id)) }, modifier = modifier) {
        // Finished tasks step back, and fade there rather than jump.
        val faded by animateFloatAsState(if (done) 0.6f else 1f, label = "done")
        Row(Modifier.padding(Space.s).alpha(faded), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                done,
                {
                    haptics.performHapticFeedback(if (it) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
                    viewModel.setDone(task.id, it)
                },
                Modifier.semantics { contentDescription = "Done: ${task.title}" },
            )
            Column(Modifier.padding(start = Space.s)) {
                Text(
                    task.title,
                    style = MaterialTheme.typography.bodyLarge,
                    textDecoration = if (done) TextDecoration.LineThrough else null,
                    maxLines = 3,
                )
                // Checklist lines in a task's text are its subtasks.
                val steps = remember(task.preview) { Markdown.parse(task.preview).filterIsInstance<Markdown.Block.Check>() }
                val today = LocalDate.now().toEpochDay()
                val waiting = !done && TaskGroups.waiting(task, today)
                val overdue = !done && task.dueDay != null && task.dueDay < today
                val details = listOfNotNull(
                    "Blocked".takeIf { !done && task.blocked },
                    "High priority".takeIf { task.priority > 0 },
                    task.startDay?.takeIf { waiting }?.let { "Starts " + formatDay(it) },
                    task.dueDay?.let { (if (overdue) "Overdue · " else "Due ") + formatDay(it) },
                    "repeats ${task.recurrence.name.lowercase()}".takeIf { task.recurrence != Recurrence.NONE },
                    "${steps.count { it.done }}/${steps.size} steps".takeIf { steps.isNotEmpty() },
                ).joinToString(" · ")
                if (details.isNotEmpty()) {
                    Text(
                        details,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (overdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Says why a confirmed reminder might not arrive, and opens the setting that fixes it. */
@Composable
fun ReminderPermissions() {
    val context = LocalContext.current
    var notifications by remember { mutableStateOf(true) }
    var exact by remember { mutableStateOf(true) }
    // Checked again on every return, since access can be revoked at any time.
    LifecycleResumeEffect(Unit) {
        notifications = ReminderScheduler.notificationsEnabled(context)
        exact = ReminderScheduler.canUseExactAlarms(context)
        onPauseOrDispose {}
    }
    fun open(intent: Intent) = context.startActivity(intent)
    var limits by rememberSaveable { mutableStateOf(false) }
    val late = !exact && Build.VERSION.SDK_INT >= 31
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        if (!notifications || late) {
            Panel(onClick = null) {
                Column(Modifier.padding(start = Space.m, end = Space.s, top = Space.s, bottom = Space.xs)) {
                    val small = MaterialTheme.typography.bodyMedium
                    if (!notifications) Text("Notifications are off, so reminders cannot alert you. They stay listed here.", style = small)
                    if (late) Text("Exact alarms are not allowed, so reminders may arrive late.", style = small)
                    FlowRow {
                        if (!notifications) {
                            TextButton(onClick = {
                                open(
                                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                                )
                            }) { Text("Notification settings") }
                        }
                        if (late) {
                            TextButton(onClick = {
                                open(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}")))
                            }) { Text("Exact alarm setting") }
                        }
                    }
                }
            }
        }
        TextButton(onClick = { limits = !limits }) { Text(if (limits) "Hide reminder limits" else "Reminder limits") }
        if (limits) Text(REMINDER_LIMITS, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun TasksScreen(viewModel: MainViewModel) {
    val tasks by viewModel.tasks.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var text by rememberSaveable { mutableStateOf("") }
    var due by rememberSaveable { mutableStateOf<LocalDate?>(null) }
    val today = LocalDate.now()

    fun add() {
        if (text.isBlank()) return
        viewModel.addTask(text, due)
        text = ""
        due = null
    }

    val focusNewTask by viewModel.focusNewTask.collectAsStateWithLifecycle()
    val field = remember { FocusRequester() }
    val tab by viewModel.tasksTab.collectAsStateWithLifecycle()
    val suggestions by viewModel.suggestions.collectAsStateWithLifecycle()
    val alerts by viewModel.alerts.collectAsStateWithLifecycle()

    TopBar("Tasks") {
        SearchAction(viewModel)
        SettingsAction(viewModel)
    }
    FlowRow(Modifier.padding(horizontal = Space.m), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        TasksTab.entries.forEach {
            val count = if (it == TasksTab.REVIEW && suggestions.isNotEmpty()) " (${suggestions.size})" else ""
            CheckChip(selected = tab == it, onClick = { viewModel.tasksTab.value = it }, label = it.label + count)
        }
    }
    val other = when (tab) {
        TasksTab.LIST -> null
        TasksTab.REVIEW -> reviewInbox(viewModel, suggestions)
        TasksTab.CALENDAR -> calendar(viewModel, tasks, alerts)
    }
    if (other != null) return Page(content = other)
    Page {
        item(key = "add") {
            OutlinedTextField(
                text,
                { text = it },
                label = { Text("Add a task") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { add() }),
                modifier = Modifier.fillMaxWidth().focusRequester(field),
            )
            // Inside the item, so the field exists by the time it is asked to take focus.
            LaunchedEffect(focusNewTask) {
                if (focusNewTask) {
                    field.requestFocus()
                    viewModel.focusNewTask.value = false
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s), itemVerticalAlignment = Alignment.CenterVertically) {
                AssistChip(
                    onClick = { pickDate(context, due ?: today) { due = it } },
                    label = { Text(due?.let { "Due ${it.format(day)}" } ?: "Due date") },
                )
                if (due != null) TextButton(onClick = { due = null }) { Text("Clear date") }
                TextButton(onClick = ::add, enabled = text.isNotBlank()) { Text("Add task") }
            }
            ReminderPermissions()
        }
        if (tasks.isEmpty()) {
            item { EmptyState(R.drawable.ic_task, "No tasks.", "Add one above. Set a reminder from the task if you want an alert.") }
        }
        TaskGroups.group(tasks, today.toEpochDay()).forEach { (group, list) ->
            item(key = group.name) { SectionHeader("${group.label} (${list.size})") }
            items(list, key = { it.id }) { TaskRow(viewModel, it, Modifier.animateItem()) }
        }
    }
}
