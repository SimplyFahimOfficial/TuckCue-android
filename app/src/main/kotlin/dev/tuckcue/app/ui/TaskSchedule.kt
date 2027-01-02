package dev.tuckcue.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AssistChip
import androidx.compose.material3.MaterialTheme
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.App
import dev.tuckcue.app.storage.Item
import java.time.LocalDate

/** A task's start day, and the tasks it waits on. */
@Composable
fun TaskSchedule(viewModel: MainViewModel, item: Item) {
    val context = LocalContext.current
    val repository = (context.applicationContext as App).repository
    val blockers by remember(item.id) { repository.knowledge.observeBlockers(item.id) }.collectAsStateWithLifecycle(emptyList())
    var adding by rememberSaveable(item.id) { mutableStateOf(false) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        AssistChip(
            onClick = {
                pickDate(context, item.startDay?.let(LocalDate::ofEpochDay) ?: LocalDate.now()) { day ->
                    viewModel.change { it.setStart(item.id, day.toEpochDay()) }
                }
            },
            label = { Text(item.startDay?.let { "Starts ${formatDay(it)}" } ?: "Set start date") },
        )
        if (item.startDay != null) {
            TextButton(onClick = { viewModel.change { it.setStart(item.id, null) } }) { Text("Clear start date") }
        }
        AssistChip(onClick = { adding = true }, label = { Text("Add a blocker") })
    }
    blockers.forEach { blocker ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { viewModel.open(Route.item(blocker.itemId)) }, Modifier.weight(1f)) {
                Text(
                    (if (blocker.done) "Was blocked by (done): " else "Blocked by: ") + blocker.title,
                    Modifier.fillMaxWidth(),
                    color = if (blocker.done) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                )
            }
            TextButton(
                onClick = { viewModel.change { it.knowledge.dropRelation(blocker.relationId); null } },
                modifier = Modifier.semantics { contentDescription = "Remove blocker ${blocker.title}" },
            ) { Text("Remove") }
        }
    }
    if (adding) {
        // shortcut: offers the tasks the list holds (the first 500), add a search if there are ever more open ones.
        val tasks by viewModel.tasks.collectAsStateWithLifecycle()
        val taken = blockers.mapTo(mutableSetOf(item.id)) { it.itemId }
        val open = tasks.filter { it.completedAt == null && it.id !in taken }
        ChoiceDialog("Blocked by", onDismiss = { adding = false }) {
            if (open.isEmpty()) Text("There is no other open task to wait for.")
            open.forEach { task ->
                TextButton(onClick = { adding = false; viewModel.change { it.block(item.id, task.id, System.currentTimeMillis()) } }) {
                    Text(task.title)
                }
            }
        }
    }
}
