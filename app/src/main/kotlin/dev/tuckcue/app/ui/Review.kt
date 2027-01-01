package dev.tuckcue.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.tuckcue.app.R
import dev.tuckcue.app.storage.ListEntry
import dev.tuckcue.app.storage.NO_DAY
import dev.tuckcue.app.storage.Suggestion
import dev.tuckcue.app.storage.UpcomingAlert
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow

private fun Suggestion.due() = value.takeIf { it != NO_DAY }?.let(LocalDate::ofEpochDay)

private data class Wanted(val fact: Long, val text: String, val due: LocalDate, val at: LocalDateTime) : java.io.Serializable

/** The suggestions with the due dates the owner changed, [NO_DAY] for one they removed. */
fun withDates(suggestions: List<Suggestion>, changed: Map<Long, Long>): List<Suggestion> =
    suggestions.map { suggestion -> changed[suggestion.id]?.let { suggestion.copy(value = it) } ?: suggestion }

/** Suggested tasks wait here. Nothing becomes a task or an alert until the owner says so. */
@Composable
fun reviewInbox(viewModel: MainViewModel, found: List<Suggestion>): LazyListScope.() -> Unit {
    val context = LocalContext.current
    // Changed dates live here until the suggestion is accepted, by any of the ways below.
    var dates by rememberSaveable { mutableStateOf(mapOf<Long, Long>()) }
    val suggestions = withDates(found, dates)
    var selected by rememberSaveable { mutableStateOf(listOf<Long>()) }
    var editing by rememberSaveable { mutableStateOf<Long?>(null) }
    // A reminder was confirmed but notification access has not been asked for yet.
    var pending by rememberSaveable { mutableStateOf<Wanted?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        pending?.let { viewModel.accept(it.fact, it.text, it.due, it.at) }
        pending = null
    }
    fun remind(suggestion: Suggestion) {
        val time = suggestion.minutes?.let { java.time.LocalTime.of(it / 60, it % 60) }
        pickDateTime(context, suggestion.due(), time) { at ->
            // The deadline stays the deadline; the reminder may well be earlier.
            val due = suggestion.due() ?: at.toLocalDate()
            if (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                pending = Wanted(suggestion.id, suggestion.text, due, at)
                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                viewModel.accept(suggestion.id, suggestion.text, due, at)
            }
        }
    }
    suggestions.find { it.id == editing }?.let { suggestion ->
        TextDialog("Edit and add as task", suggestion.text, onDismiss = { editing = null }) {
            if (it.isNotBlank()) viewModel.accept(suggestion.id, it, suggestion.due())
        }
    }
    return {
        if (suggestions.isEmpty()) {
            item { EmptyState(R.drawable.ic_task, "Nothing to review.", "Deadlines and to-dos found in saved items appear here.") }
        } else {
            item(key = "bulk") {
                TextButton(
                    enabled = suggestions.any { it.id in selected },
                    onClick = {
                        viewModel.acceptAll(suggestions.filter { it.id in selected })
                        selected = emptyList()
                    },
                ) { Text("Add selected as tasks") }
            }
        }
        items(suggestions, key = { "s${it.id}" }) { suggestion ->
            Panel(onClick = null, modifier = Modifier.animateItem()) {
                Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        Checkbox(
                            suggestion.id in selected,
                            { on -> selected = if (on) selected + suggestion.id else selected - suggestion.id },
                            Modifier.semantics { contentDescription = "Select: ${suggestion.text}" },
                        )
                        Text(suggestion.text, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    }
                    val due = suggestion.due()?.let { "Due ${formatDay(it.toEpochDay())}" }
                        ?: if (suggestion.id in dates) "No due date" else "No date found"
                    Text(
                        due + (suggestion.minutes?.let { " · ${formatMinutes(it)}" } ?: "") +
                            if (suggestion.id in dates) " · changed by you"
                            else if (suggestion.low) " · uncertain, check it" else "",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    // The words it was read from, so the date and task can be checked against them.
                    Text(
                        "“${suggestion.quote}”",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        val change = if (suggestion.due() == null) "Set due date" else "Change due date"
                        TextButton(
                            onClick = {
                                pickDate(context, suggestion.due() ?: LocalDate.now()) { dates = dates + (suggestion.id to it.toEpochDay()) }
                            },
                            modifier = Modifier.semantics { contentDescription = "$change: ${suggestion.text}" },
                        ) { Text(change) }
                        if (suggestion.due() != null) {
                            TextButton(
                                onClick = { dates = dates + (suggestion.id to NO_DAY) },
                                modifier = Modifier.semantics { contentDescription = "No date: ${suggestion.text}" },
                            ) { Text("No date") }
                        }
                    }
                    TextButton(onClick = { viewModel.open(Route.item(suggestion.itemId)) }) {
                        Text("From: ${suggestion.sourceTitle}", maxLines = 1)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        Button(onClick = { viewModel.accept(suggestion.id, suggestion.text, suggestion.due()) }) { Text("Add task") }
                        OutlinedButton(onClick = { remind(suggestion) }) { Text("Remind me") }
                        TextButton(onClick = { editing = suggestion.id }) { Text("Edit") }
                        TextButton(onClick = { viewModel.dismiss(suggestion.id) }) { Text("Ignore") }
                    }
                }
            }
        }
    }
}

private val monthName = DateTimeFormatter.ofPattern("LLLL yyyy")
private val dayName = DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL)

private fun day(at: Long) = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate()

/** A month of due dates and reminders, with the chosen day listed under it. */
@Composable
fun calendar(viewModel: MainViewModel, tasks: List<ListEntry>, alerts: List<UpcomingAlert>): LazyListScope.() -> Unit {
    val context = LocalContext.current
    var chosen by rememberSaveable { mutableStateOf(LocalDate.now()) }
    val due = remember(tasks) { tasks.filter { it.completedAt == null && it.dueDay != null }.groupBy { LocalDate.ofEpochDay(it.dueDay!!) } }
    val alerted = remember(alerts) { alerts.groupBy { day(it.at) } }
    val month = YearMonth.from(chosen)
    // Weeks start on the day the phone's language uses.
    val locale = LocalConfiguration.current.locales[0]
    val first = java.time.temporal.WeekFields.of(locale).firstDayOfWeek
    val blanks = (month.atDay(1).dayOfWeek.value - first.value + 7) % 7
    val cells = List<LocalDate?>(blanks) { null } + (1..month.lengthOfMonth()).map(month::atDay)
    return {
        item(key = "month") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { chosen = chosen.minusMonths(1) }) { Text("Previous") }
                Text(month.atDay(1).format(monthName), Modifier.weight(1f), textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { chosen = chosen.plusMonths(1) }) { Text("Next") }
            }
            Row(Modifier.fillMaxWidth()) {
                (0..6).forEach {
                    Text(
                        first.plus(it.toLong()).getDisplayName(TextStyle.NARROW, locale),
                        Modifier.weight(1f), textAlign = TextAlign.Center, style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            cells.chunked(7).forEach { week ->
                Row(Modifier.fillMaxWidth()) {
                    (0..6).forEach { index ->
                        val date = week.getOrNull(index)
                        Box(Modifier.weight(1f).heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                            if (date != null) {
                                val count = (due[date]?.size ?: 0) + (alerted[date]?.size ?: 0)
                                Surface(
                                    color = if (date == chosen) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                                    shape = MaterialTheme.shapes.medium,
                                    // The fill alone barely differs from the surface.
                                    border = if (date == chosen) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                                ) {
                                    Column(
                                        Modifier.selectable(date == chosen, role = Role.Button) { chosen = date }
                                            .semantics { contentDescription = "${date.format(dayName)}, $count item(s)" }
                                            .heightIn(min = 48.dp).fillMaxWidth().padding(vertical = Space.xs),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        Text("${date.dayOfMonth}", style = MaterialTheme.typography.bodyMedium)
                                        Text(if (count > 0) "•".repeat(minOf(count, 3)) else " ", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            SectionHeader(chosen.format(dayName))
        }
        val tasksThen = due[chosen].orEmpty()
        val alertsThen = alerted[chosen].orEmpty()
        if (tasksThen.isEmpty() && alertsThen.isEmpty()) item { Text("Nothing on this day.") }
        items(tasksThen, key = { "t${it.id}" }) { task ->
            Column {
                TaskRow(viewModel, task)
                TextButton(onClick = { addToCalendar(context, task.title, task.dueDay!!) }) { Text("Add to phone calendar") }
            }
        }
        items(alertsThen, key = { "a${it.id}" }) { alert ->
            Panel(onClick = null) {
                Column(Modifier.clickable { viewModel.open(Route.item(alert.itemId)) }.padding(Space.m)) {
                    Text(alert.text, style = MaterialTheme.typography.titleSmall)
                    Text("Reminder · ${format(alert.at)}", style = MaterialTheme.typography.bodySmall)
                    val at = Instant.ofEpochMilli(alert.at).atZone(ZoneId.systemDefault())
                    TextButton(onClick = {
                        addToCalendar(context, alert.text, at.toLocalDate().toEpochDay(), at.hour * 60 + at.minute)
                    }) { Text("Add to phone calendar") }
                }
            }
        }
    }
}
