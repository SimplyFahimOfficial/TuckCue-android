package dev.tuckcue.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.R
import dev.tuckcue.app.planning.EntryTypes
import dev.tuckcue.app.planning.Places
import dev.tuckcue.app.storage.EntryFields
import dev.tuckcue.app.storage.EntryStatus
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.FactState
import dev.tuckcue.app.storage.FactType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.RelationKind
import dev.tuckcue.app.storage.Shelved
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

private val RANDOM_PICK = setOf(EntryType.MOVIE, EntryType.SERIES, EntryType.BOOK, EntryType.MUSIC)

/** Everything of one type, arranged for what that type is used for. */
@Composable
fun TypeScreen(viewModel: MainViewModel, type: String) {
    val kind = EntryType.entries.find { it.name == type }
    TopBar(kind?.let(::shelfTitle) ?: "Not found", onBack = viewModel::back)
    if (kind != null) Shelf(viewModel, kind)
}

@Composable
private fun Shelf(viewModel: MainViewModel, type: EntryType) {
    val knowledge = knowledgeViewModel()
    val rows by remember(type) { knowledge.observe { observeShelf(type) } }.collectAsStateWithLifecycle(null)
    var selected by rememberSaveable { mutableStateOf(ArrayList<Long>()) }
    var shopping by rememberSaveable { mutableStateOf(false) }
    var picked by rememberSaveable { mutableStateOf<Long?>(null) }
    val today = LocalDate.now().toEpochDay()
    val all = rows.orEmpty()
    // Wanted, or not yet marked at all.
    val waiting = all.filter { it.entry.status == null || it.entry.status == EntryStatus.WANT }
    val groups: List<Pair<String, List<Shelved>>> = if (type == EntryType.EVENT) {
        val (dated, undated) = all.map { it to EntryTypes.day(EntryFields.read(it.entry.fields)["date"].orEmpty()) }
            .partition { it.second != null }
        val (ahead, past) = dated.sortedBy { it.second }.partition { it.second!! >= today }
        listOf("Coming up" to ahead.map { it.first }, "No date" to undated.map { it.first }, "Past" to past.reversed().map { it.first })
    } else if (type == EntryType.CUSTOM) {
        all.groupBy { EntryTypes.label(type, EntryFields.read(it.entry.fields)) }.toSortedMap(String.CASE_INSENSITIVE_ORDER).toList()
    } else {
        listOf(EntryStatus.ACTIVE, EntryStatus.WANT, null, EntryStatus.DONE).map { status ->
            (status?.let { EntryTypes.statusLabel(type, it) } ?: "Not marked") to all.filter { it.entry.status == status }
        }
    }

    Page {
        if (rows == null) item { Loading() }
        if (rows != null && all.isEmpty()) {
            item {
                EmptyState(R.drawable.ic_collection, "Nothing here yet.", "Open a saved item and set its type to ${type.label.lowercase()}.")
            }
        }
        if (all.isNotEmpty()) {
            item(key = "actions") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    if (type in RANDOM_PICK) {
                        Button(enabled = waiting.isNotEmpty(), onClick = { picked = waiting.random().entry.itemId }) { Text("Pick one at random") }
                    }
                    if (type == EntryType.RECIPE) {
                        Button(enabled = selected.isNotEmpty(), onClick = { shopping = true }) { Text("Grocery list (${selected.size} chosen)") }
                    }
                    if (type == EntryType.STUDY) Button(onClick = { viewModel.open(Route.STUDY) }) { Text("Review due cards") }
                }
                if (type == EntryType.PRODUCT) {
                    Text("Prices are the ones saved here. TuckCue does not check current prices.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        groups.filter { it.second.isNotEmpty() }.forEach { (label, group) ->
            item(key = "h$label") { SectionHeader("$label (${group.size})") }
            items(group, key = { "${it.entry.itemId}" }) { row ->
                ShelfRow(viewModel, knowledge, row, selected.takeIf { type == EntryType.RECIPE }) { on ->
                    val id = row.entry.itemId
                    selected = ArrayList(if (on) selected + id else selected - id)
                }
            }
        }
    }
    if (shopping) {
        GroceryDialog(viewModel, knowledge, selected.filter { id -> all.any { it.entry.itemId == id } }) { shopping = false }
    }
    all.find { it.entry.itemId == picked }?.let { row ->
        AlertDialog(
            onDismissRequest = { picked = null },
            title = { Text("How about this?") },
            text = { Text(row.title) },
            confirmButton = { TextButton(onClick = { picked = null; viewModel.open(Route.item(row.entry.itemId)) }) { Text("Open") } },
            dismissButton = {
                Row {
                    if (waiting.size > 1) {
                        TextButton(onClick = { picked = waiting.filter { it.entry.itemId != picked }.random().entry.itemId }) { Text("Another") }
                    }
                    TextButton(onClick = { picked = null }) { Text("Close") }
                }
            },
        )
    }
}

@Composable
private fun ShelfRow(
    viewModel: MainViewModel,
    knowledge: KnowledgeViewModel,
    row: Shelved,
    /** Set on the recipe screen, where rows can be chosen. */
    selected: List<Long>?,
    choose: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val fields = remember(row.entry.fields) { EntryFields.read(row.entry.fields) }
    val id = row.entry.itemId
    Panel(onClick = { viewModel.open(Route.item(id)) }) {
        Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text(row.title, style = MaterialTheme.typography.titleMedium)
            val details = when (row.entry.type) {
                EntryType.RECIPE -> listOf(fields["servings"]?.let { "Serves $it" }, fields["creator"])
                EntryType.PRODUCT -> listOf(price(fields, "Price"), fields["rating"])
                EntryType.BILL -> listOf(
                    price(fields, "Amount"), fields["creator"], fields["date"]?.let(EntryTypes::day)?.let { "Due ${formatDay(it)}" },
                    fields["paidOn"]?.let(EntryTypes::day)?.let { "Paid ${formatDay(it)}" },
                )
                EntryType.PLACE -> listOf(fields["address"], fields["rating"])
                EntryType.EVENT -> listOf(fields["date"]?.let(EntryTypes::day)?.let(::formatDay), fields["address"])
                EntryType.STUDY -> listOf(fields["subject"], fields["creator"])
                else -> listOf(
                    fields["creator"], fields["year"], fields["runtime"]?.let { "$it min" },
                    fields["progress"]?.let { "${if (row.entry.type == EntryType.BOOK) "Page" else "Episode"} $it" },
                    fields["rating"], price(fields, "Price"), fields["date"],
                )
            }.filterNotNull().toMutableList()
            if (row.kind == Kind.URL) row.sourceUrl?.let { details += android.net.Uri.parse(it).host.orEmpty() }
            details.filter { it.isNotEmpty() }.joinToString(" · ").takeIf { it.isNotEmpty() }
                ?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            when (row.entry.type) {
                EntryType.PRODUCT -> if (fields["price"] == null) FoundPrice(knowledge, id)
                EntryType.PLACE -> Places.geoUri(fields)?.let { geo ->
                    TextButton(onClick = { openMap(context, geo) }) { Text("Open in maps") }
                }
                EntryType.EVENT -> EventActions(viewModel, id, row.title, fields["date"]?.let(EntryTypes::day))
                EntryType.PROJECT -> Members(viewModel, knowledge, id)
                else -> Unit
            }
            if (selected != null) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(id in selected, role = Role.Checkbox, onValueChange = choose),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s),
                ) {
                    Checkbox(id in selected, null)
                    Text("Add to grocery list")
                }
            }
        }
    }
}

private fun price(fields: Map<String, String>, label: String): String? =
    fields["price"]?.let { "$label: $it ${fields["currency"].orEmpty()}".trim() }

@Composable
private fun FoundPrice(knowledge: KnowledgeViewModel, itemId: Long) {
    val found by produceState("No price saved", itemId) {
        val fact = knowledge.read {
            items.observeFacts(itemId).first().firstOrNull { it.type == FactType.AMOUNT && it.state != FactState.DISMISSED }
        }
        if (fact != null) {
            val amount = BigDecimal.valueOf(fact.value, 2).stripTrailingZeros().toPlainString()
            value = "Read from the item: $amount ${fact.currency.orEmpty()}".trim()
        }
    }
    Text(found, style = MaterialTheme.typography.bodySmall)
}

/** The same reminder and calendar actions an item screen offers. */
@Composable
private fun EventActions(viewModel: MainViewModel, itemId: Long, title: String, day: Long?) {
    val context = LocalContext.current
    var waiting by rememberSaveable { mutableStateOf<String?>(null) }
    fun schedule(at: String) = viewModel.remind(itemId, title, LocalDateTime.parse(at), Recurrence.NONE)
    // A denial still keeps the reminder listed.
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        waiting?.let(::schedule)
        waiting = null
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        OutlinedButton(onClick = {
            pickDateTime(context, day?.let(LocalDate::ofEpochDay), LocalTime.of(9, 0)) { at ->
                if (Build.VERSION.SDK_INT >= 33 &&
                    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    waiting = at.toString()
                    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    schedule(at.toString())
                }
            }
        }) { Text("Add reminder") }
        if (day != null) TextButton(onClick = { addToCalendar(context, title, day) }) { Text("Add to calendar") }
    }
}

/** A project's tasks and items, tasks first. */
@Composable
private fun Members(viewModel: MainViewModel, knowledge: KnowledgeViewModel, projectId: Long) {
    val members by remember(projectId) {
        knowledge.observe {
            observeRelated(projectId).mapLatest { related ->
                val ids = related.filter { it.kind == RelationKind.PART_OF && !it.outgoing }.map { it.itemId }
                knowledge.read { ids.mapNotNull { items.get(it) } }
            }
        }
    }.collectAsStateWithLifecycle(emptyList<Item>())
    val tasks = members.filter { it.kind == Kind.TASK }
    if (tasks.isNotEmpty()) {
        Text("${tasks.count { it.completedAt != null }} of ${tasks.size} task(s) done", style = MaterialTheme.typography.labelMedium)
    }
    members.sortedBy { it.kind != Kind.TASK }.forEach { member ->
        TextButton(onClick = { viewModel.open(Route.item(member.id)) }) {
            Text(
                when {
                    member.kind != Kind.TASK -> member.title
                    member.completedAt != null -> "Done: ${member.title}"
                    else -> "To do: ${member.title}" + member.dueDay?.let { " · due ${formatDay(it)}" }.orEmpty()
                },
            )
        }
    }
    if (members.isEmpty()) Text("No tasks or items yet. Open one and choose Add to a project.", style = MaterialTheme.typography.bodySmall)
}
