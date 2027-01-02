package dev.tuckcue.app.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.planning.Ingredients
import dev.tuckcue.app.planning.Organizer
import dev.tuckcue.app.planning.Wanted
import java.time.LocalDate

@Composable
fun knowledgeViewModel(): KnowledgeViewModel {
    val activity = LocalActivity.current as ComponentActivity
    return remember(activity) { ViewModelProvider(activity)[KnowledgeViewModel::class.java] }
}

/** A dialog whose content scrolls, so large text and small screens keep every field reachable. */
@Composable
fun FormDialog(
    title: String,
    confirm: String,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    content: @Composable () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Space.s)) { content() }
        },
        confirmButton = { TextButton(enabled = enabled, onClick = { onDismiss(); onConfirm() }) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Search the library and pick one item. */
@Composable
fun ItemPicker(title: String, knowledge: KnowledgeViewModel, exclude: Set<Long>, onDismiss: () -> Unit, onPick: (Long) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    val found by produceState<List<Pair<Long, String>>?>(null, text) { value = knowledge.find(text) }
    ChoiceDialog(title, onDismiss) {
        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), label = { Text("Search your items") }, singleLine = true)
        val shown = found?.filter { it.first !in exclude }
        if (shown != null && shown.isEmpty()) Text("No matching item.", Modifier.padding(vertical = Space.s))
        shown?.forEach { (id, name) ->
            Text(
                name,
                Modifier.fillMaxWidth().clickable { onPick(id); onDismiss() }.heightIn(min = 48.dp).padding(vertical = Space.m),
                style = MaterialTheme.typography.bodyLarge,
            )
        }
    }
}

private val PLAN_NAMES = listOf("Meals", "Trip", "Routine", Organizer.PANTRY)

/** A new or changed plan entry. [plan] is fixed when editing; [linked] is null when no item can be chosen here. */
@Composable
fun PlanEntryDialog(
    knowledge: KnowledgeViewModel,
    onDismiss: () -> Unit,
    itemId: Long? = null,
    plan: String = "",
    day: Long? = null,
    note: String = "",
    editingId: Long? = null,
    pickItem: Boolean = false,
) {
    val context = LocalContext.current
    var name by rememberSaveable { mutableStateOf(plan) }
    var chosenDay by rememberSaveable { mutableStateOf(day) }
    var text by rememberSaveable { mutableStateOf(note) }
    var linked by rememberSaveable { mutableStateOf(itemId) }
    var picking by rememberSaveable { mutableStateOf(false) }
    val planned by remember { knowledge.observe { observePlanned() } }.collectAsStateWithLifecycle(emptyList())
    val editing = editingId != null
    FormDialog(
        if (editing) "Edit entry" else "Add to a plan",
        "Save",
        enabled = editing || name.isNotBlank() && (linked != null || text.isNotBlank()),
        onDismiss = onDismiss,
        onConfirm = {
            val id = editingId
            knowledge.act {
                if (id != null) {
                    editPlanEntry(id, chosenDay, text)
                    null
                } else if (addToPlan(name, linked, chosenDay, text)) {
                    "Added to ${name.trim()}."
                } else {
                    "Nothing was added."
                }
            }
        },
    ) {
        if (!editing) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                (planned.map { it.entry.plan } + PLAN_NAMES).distinct().forEach {
                    CheckChip(selected = name == it, onClick = { name = it }, label = it)
                }
            }
            OutlinedTextField(name, { name = it.take(Organizer.MAX_PLAN_NAME) }, Modifier.fillMaxWidth(), label = { Text("Plan name") }, singleLine = true)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            TextButton(onClick = { pickDate(context, chosenDay?.let(LocalDate::ofEpochDay) ?: LocalDate.now()) { chosenDay = it.toEpochDay() } }) {
                Text(chosenDay?.let { "Day: ${formatDay(it)}" } ?: "Choose a day (optional)")
            }
            if (chosenDay != null) TextButton(onClick = { chosenDay = null }) { Text("Clear day") }
        }
        val pantry = name.trim().equals(Organizer.PANTRY, ignoreCase = true)
        OutlinedTextField(
            text,
            { text = it.take(Organizer.MAX_NOTE) },
            Modifier.fillMaxWidth(),
            label = { Text(if (pantry) "Amount and name, such as 2 kg rice" else "Note") },
        )
        if (pickItem && !editing) {
            val title by produceState<String?>(null, linked) { value = linked?.let { id -> knowledge.read { items.get(id)?.title } } }
            TextButton(onClick = { picking = true }) { Text(title?.let { "Item: $it" } ?: "Link an item (optional)") }
        }
    }
    if (picking) ItemPicker("Link an item", knowledge, emptySet(), { picking = false }) { linked = it }
}

/** Chooses servings for each recipe, then makes one checklist note. */
@Composable
fun GroceryDialog(viewModel: MainViewModel, knowledge: KnowledgeViewModel, ids: List<Long>, onDismiss: () -> Unit) {
    val recipes by produceState(emptyList<dev.tuckcue.app.planning.RecipeSource>(), ids) {
        value = knowledge.read { ids.mapNotNull { Organizer(this).recipe(it) } }
    }
    var servings by rememberSaveable { mutableStateOf(HashMap<Long, String>()) }
    val invalid = servings.values.any { it.isNotBlank() && it.toIntOrNull() !in 1..1000 }
    FormDialog(
        "Grocery list",
        "Create list",
        enabled = !invalid && recipes.any { it.lines.isNotEmpty() },
        onDismiss = onDismiss,
        onConfirm = {
            val wanted = recipes.filter { it.lines.isNotEmpty() }.map { Wanted(it, servings[it.itemId]?.toIntOrNull()) }
            knowledge.makeNote(viewModel::open, "These recipes list no ingredients.") { groceryList(wanted, System.currentTimeMillis()) }
        },
    ) {
        recipes.forEach { recipe ->
            Text(recipe.title, style = MaterialTheme.typography.titleSmall)
            when {
                recipe.lines.isEmpty() -> Text("No ingredient list found. Add one under Edit details, one per line.")
                recipe.servings == null -> Text(
                    "${recipe.lines.size} lines. Servings are not stated, so amounts are used as written.",
                    style = MaterialTheme.typography.bodySmall,
                )
                else -> OutlinedTextField(
                    servings[recipe.itemId] ?: recipe.servings.toString(),
                    { servings = HashMap(servings + (recipe.itemId to it.filter(Char::isDigit).take(4))) },
                    Modifier.fillMaxWidth(),
                    label = { Text("Servings") },
                    supportingText = { Text("The recipe makes ${recipe.servings}.") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = servings[recipe.itemId]?.let { it.isNotBlank() && it.toIntOrNull() !in 1..1000 } == true,
                    singleLine = true,
                )
            }
        }
        if (recipes.any { it.lines.isNotEmpty() }) {
            val unread = remember(recipes) {
                recipes.flatMap { it.lines }.count { Ingredients.parse(it)?.quantity == null && Ingredients.range(it) == null }
            }
            if (unread > 0) {
                Text("$unread line(s) have no amount that can be read; they are listed as written.", style = MaterialTheme.typography.bodySmall)
            }
            Text("What your Pantry plan lists is left out.", style = MaterialTheme.typography.bodySmall)
        }
    }
}
