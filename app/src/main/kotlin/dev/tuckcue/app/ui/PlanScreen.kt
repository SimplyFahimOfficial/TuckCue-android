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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.R
import dev.tuckcue.app.planning.Organizer
import dev.tuckcue.app.storage.Planned

/** Named plans such as meals, a trip or a routine, each a list the owner orders. */
@Composable
fun PlanScreen(viewModel: MainViewModel) {
    val knowledge = knowledgeViewModel()
    val rows by remember { knowledge.observe { observePlanned() } }.collectAsStateWithLifecycle(null)
    // A plan name to add to; empty for a new plan.
    var adding by rememberSaveable { mutableStateOf<String?>(null) }
    var editing by rememberSaveable { mutableStateOf<Long?>(null) }
    var deleting by rememberSaveable { mutableStateOf<Long?>(null) }
    var deletingPlan by rememberSaveable { mutableStateOf<String?>(null) }
    var renamingPlan by rememberSaveable { mutableStateOf<String?>(null) }
    val all = rows.orEmpty()
    val plans = Organizer.planOrder(all.map { it.entry })
    val byPlan = all.groupBy { it.entry.plan }

    TopBar("Plan") {
        SearchAction(viewModel)
        SettingsAction(viewModel)
    }
    Page {
        item(key = "actions") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                Button(onClick = { adding = "" }) { Text("New entry") }
                if (plans.none { it.equals(Organizer.PANTRY, ignoreCase = true) }) {
                    OutlinedButton(onClick = { adding = Organizer.PANTRY }) { Text("Add to pantry") }
                }
                OutlinedButton(onClick = { viewModel.open(Route.STUDY) }) { Text("Study cards") }
            }
        }
        if (rows == null) item { Loading() }
        if (rows != null && all.isEmpty()) {
            item { EmptyState(R.drawable.ic_checklist, "No plans yet.", "Plan meals, a trip or a routine. Items can be added from their own screen.") }
        }
        plans.forEach { plan ->
            val entries = byPlan.getValue(plan)
            item(key = "plan:$plan") {
                SectionHeader(plan)
                if (plan.equals(Organizer.PANTRY, ignoreCase = true)) {
                    Text(
                        "Write the amount first, such as “2 kg rice”. Tick what has run out. Grocery lists leave out what is here.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    TextButton(onClick = { adding = plan }) { Text("Add entry") }
                    TextButton(onClick = {
                        knowledge.makeNote(viewModel::open, "This plan is empty.") { planChecklist(plan, System.currentTimeMillis()) }
                    }) { Text("Make checklist note") }
                    TextButton(onClick = { renamingPlan = plan }) { Text("Rename plan") }
                    if (entries.any { it.entry.done }) {
                        TextButton(onClick = { knowledge.act { resetPlan(plan); null } }) { Text("Uncheck all") }
                    }
                    if (plans.size > 1) {
                        fun Modifier.named(action: String) = semantics { contentDescription = "$action: $plan" }
                        TextButton(
                            enabled = plan != plans.first(),
                            onClick = { knowledge.act { movePlan(plan, up = true); null } },
                            modifier = Modifier.named("Move plan up"),
                        ) { Text("Plan up") }
                        TextButton(
                            enabled = plan != plans.last(),
                            onClick = { knowledge.act { movePlan(plan, up = false); null } },
                            modifier = Modifier.named("Move plan down"),
                        ) { Text("Plan down") }
                    }
                    TextButton(onClick = { deletingPlan = plan }) { Text("Delete plan") }
                }
            }
            items(entries, key = { it.entry.id }) { row ->
                val sameDay = entries.filter { it.entry.day == row.entry.day }
                PlanRow(
                    viewModel, knowledge, row,
                    first = sameDay.first().entry.id == row.entry.id,
                    last = sameDay.last().entry.id == row.entry.id,
                    edit = { editing = row.entry.id },
                    delete = { deleting = row.entry.id },
                )
            }
        }
    }

    adding?.let { PlanEntryDialog(knowledge, { adding = null }, plan = it, pickItem = true) }
    all.find { it.entry.id == editing }?.entry?.let { entry ->
        PlanEntryDialog(knowledge, { editing = null }, plan = entry.plan, day = entry.day, note = entry.note, editingId = entry.id)
    }
    deleting?.let { id ->
        ConfirmDialog("Delete entry?", "A linked item stays in the library.", "Delete", onDismiss = { deleting = null }) {
            knowledge.act { deletePlanEntry(id); null }
        }
    }
    renamingPlan?.let { plan ->
        NameDialog("Rename plan", plan, onDismiss = { renamingPlan = null }) { name, _ ->
            knowledge.act { if (renamePlan(plan, name)) null else "Another plan already has that name." }
        }
    }
    deletingPlan?.let { plan ->
        ConfirmDialog("Delete “$plan”?", "All its entries are removed. Linked items stay.", "Delete", onDismiss = { deletingPlan = null }) {
            knowledge.act { deletePlan(plan); null }
        }
    }
}

@Composable
private fun PlanRow(
    viewModel: MainViewModel,
    knowledge: KnowledgeViewModel,
    row: Planned,
    first: Boolean,
    last: Boolean,
    edit: () -> Unit,
    delete: () -> Unit,
) {
    val entry = row.entry
    val name = entry.note.ifEmpty { row.title ?: "Entry" }
    Panel(onClick = null) {
        Column(Modifier.padding(Space.m)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(entry.done, role = Role.Checkbox) { done ->
                    knowledge.act { setPlanDone(entry.id, done); null }
                },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                Checkbox(entry.done, null)
                Column {
                    entry.day?.let { Text(formatDay(it), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) }
                    Text(name, style = MaterialTheme.typography.bodyLarge, textDecoration = if (entry.done) TextDecoration.LineThrough else null)
                }
            }
            val linked = entry.itemId
            if (linked != null && row.title != null) {
                TextButton(onClick = { viewModel.open(Route.item(linked)) }) {
                    Text("Open: ${row.title}" + if (row.trashed) " (in the trash)" else "")
                }
            }
            FlowRow {
                fun Modifier.named(action: String) = semantics { contentDescription = "$action: $name" }
                TextButton(enabled = !first, onClick = { knowledge.act { movePlanEntry(entry.id, up = true); null } }, modifier = Modifier.named("Move up")) {
                    Text("Up")
                }
                TextButton(enabled = !last, onClick = { knowledge.act { movePlanEntry(entry.id, up = false); null } }, modifier = Modifier.named("Move down")) {
                    Text("Down")
                }
                TextButton(onClick = edit, modifier = Modifier.named("Edit")) { Text("Edit") }
                TextButton(onClick = delete, modifier = Modifier.named("Delete")) { Text("Delete") }
            }
        }
    }
}
