package dev.tuckcue.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AssistChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.planning.Candidate
import dev.tuckcue.app.planning.Catalog
import dev.tuckcue.app.planning.Catalogs
import dev.tuckcue.app.planning.EntryTypes
import dev.tuckcue.app.planning.Lookup
import dev.tuckcue.app.planning.Organizer
import dev.tuckcue.app.planning.Places
import dev.tuckcue.app.storage.Entry
import dev.tuckcue.app.storage.EntryFields
import dev.tuckcue.app.storage.EntryStatus
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.FactState
import dev.tuckcue.app.storage.FactType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Related
import dev.tuckcue.app.storage.RelationKind
import dev.tuckcue.app.storage.StudyCard
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.time.LocalDate

/** Hands an address or coordinates the owner saved to whichever maps app they choose. */
fun openMap(context: Context, geo: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(geo)))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "No maps app is installed.", Toast.LENGTH_LONG).show()
    }
}

/** Type, links, plans and cards of one item, on its own screen. */
@Composable
fun KnowledgeSection(viewModel: MainViewModel, item: Item) {
    val knowledge = knowledgeViewModel()
    val entry by remember(item.id) { knowledge.entry(item.id) }.collectAsStateWithLifecycle(null)
    TypeDetails(viewModel, knowledge, item, entry)
    Links(viewModel, knowledge, item, entry)
    Cards(knowledge, item)
}

@Composable
private fun TypeDetails(viewModel: MainViewModel, knowledge: KnowledgeViewModel, item: Item, entry: Entry?) {
    val context = LocalContext.current
    var choosing by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf(false) }
    var looking by rememberSaveable { mutableStateOf(false) }
    var removing by rememberSaveable { mutableStateOf(false) }
    var shopping by rememberSaveable { mutableStateOf(false) }

    fun setType(type: EntryType) {
        val current = entry
        knowledge.act {
            if (current == null) setEntry(item.id, type, null, emptyMap(), "", System.currentTimeMillis())
            else updateEntry(item.id, System.currentTimeMillis()) { it.copy(type = type) }
            null
        }
    }

    SectionHeader("What this is")
    val suggestion by produceState<EntryType?>(null, item.id, item.body, item.extractedText, item.linkState) {
        value = knowledge.read {
            val page = online.source(item.id)
            EntryTypes.suggest(
                item.kind, item.sourceUrl, page?.recipe?.isNotEmpty() == true, page?.article?.isNotEmpty() == true,
                item.body + "\n" + item.extractedText,
            )
        }
    }
    if (entry == null) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            suggestion?.let { AssistChip(onClick = { setType(it) }, label = { Text("Suggested: set as ${it.label.lowercase()}") }) }
            TextButton(onClick = { choosing = true }) { Text("Set type") }
        }
    } else {
        val fields = remember(entry.fields) { EntryFields.read(entry.fields) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            AssistChip(onClick = { choosing = true }, label = { Text("${entry.type.label} · change") })
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            EntryStatus.entries.forEach { status ->
                CheckChip(
                    selected = entry.status == status,
                    onClick = {
                        knowledge.act {
                            updateEntry(item.id, System.currentTimeMillis()) { it.copy(status = status.takeIf { s -> s != it.status }) }
                            null
                        }
                    },
                    label = EntryTypes.statusLabel(entry.type, status),
                )
            }
        }
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                EntryTypes.fields(entry.type).forEach { field ->
                    fields[field.key]?.let { Text("${field.label.substringBefore(" (")}: $it", style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }
        if (entry.source.isNotEmpty()) {
            Text("Some details from ${entry.source}", style = MaterialTheme.typography.bodySmall)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            OutlinedButton(onClick = { editing = true }) { Text("Edit details") }
            if (Catalogs.of(entry.type) != null) TextButton(onClick = { looking = true }) { Text("Look up in a catalog") }
            fields["url"]?.let { url -> TextButton(onClick = { openLink(context, url) }) { Text("Open link") } }
            if (entry.type == EntryType.PLACE || entry.type == EntryType.EVENT) {
                Places.geoUri(fields)?.let { geo -> TextButton(onClick = { openMap(context, geo) }) { Text("Open in maps") } }
            }
            if (entry.type == EntryType.EVENT) {
                fields["date"]?.let(EntryTypes::day)?.let { day ->
                    TextButton(onClick = { addToCalendar(context, item.title, day) }) { Text("Add to calendar") }
                }
            }
            TextButton(onClick = { removing = true }) { Text("Remove type") }
        }
    }
    if (entry?.type == EntryType.RECIPE || entry == null && suggestion == EntryType.RECIPE) {
        OutlinedButton(onClick = { shopping = true }) { Text("Make grocery list") }
    }

    if (choosing) {
        ChoiceDialog("What is this?", onDismiss = { choosing = false }) {
            EntryType.entries.forEach { type -> TextButton(onClick = { setType(type); choosing = false }) { Text(type.label) } }
        }
    }
    if (editing && entry != null) DetailsDialog(knowledge, item, entry) { editing = false }
    if (looking && entry != null) {
        Catalogs.of(entry.type)?.let { CatalogDialog(viewModel, knowledge, item, it) { looking = false } }
    }
    if (removing) {
        ConfirmDialog(
            "Remove type?", "The details entered for it are removed. The item itself stays.", "Remove",
            onDismiss = { removing = false },
        ) { knowledge.act { removeEntry(item.id); null } }
    }
    if (shopping) GroceryDialog(viewModel, knowledge, listOf(item.id)) { shopping = false }
}

/** Values read from the item that the owner may copy into a field by tapping. */
private suspend fun readValues(knowledge: KnowledgeViewModel, itemId: Long): Map<String, List<Pair<String, Map<String, String>>>> =
    knowledge.read {
        val facts = items.observeFacts(itemId).first().filter { it.state != FactState.DISMISSED }
        mapOf(
            "price" to facts.filter { it.type == FactType.AMOUNT }.map {
                val price = BigDecimal.valueOf(it.value, 2).stripTrailingZeros().toPlainString()
                val currency = it.currency.orEmpty()
                "$price $currency".trim() to mapOf("price" to price, "currency" to currency)
            },
            "address" to facts.filter { it.type == FactType.ADDRESS }.map { it.text to mapOf("address" to it.text) },
            "date" to facts.filter { it.type == FactType.DATE }.map {
                val date = LocalDate.ofEpochDay(it.value).toString()
                date to mapOf("date" to date)
            },
        ).mapValues { entry -> entry.value.distinct().take(3) }
    }

@Composable
private fun DetailsDialog(knowledge: KnowledgeViewModel, item: Item, entry: Entry, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var values by rememberSaveable { mutableStateOf(HashMap(EntryFields.read(entry.fields))) }
    val found by produceState(emptyMap<String, List<Pair<String, Map<String, String>>>>(), item.id) { value = readValues(knowledge, item.id) }
    val specs = EntryTypes.fields(entry.type)
    val problems = specs.associate { it.key to EntryTypes.problem(it.key, values[it.key].orEmpty(), values) }
    FormDialog(
        "${entry.type.label} details",
        "Save",
        enabled = problems.values.all { it == null },
        onDismiss = onDismiss,
        onConfirm = {
            val saved = HashMap(values)
            values["currency"]?.let { saved["currency"] = it.trim().uppercase() }
            knowledge.act {
                updateEntry(item.id, System.currentTimeMillis()) { it.copy(fields = EntryFields.write(saved)) }
                null
            }
        },
    ) {
        specs.forEach { field ->
            val problem = problems[field.key]
            OutlinedTextField(
                values[field.key].orEmpty(),
                { values = HashMap(values + (field.key to it.take(2_000))) },
                Modifier.fillMaxWidth(),
                label = { Text(field.label) },
                isError = problem != null,
                supportingText = problem?.let { { Text(it) } },
                singleLine = !field.multiline,
                maxLines = if (field.multiline) 6 else 1,
                keyboardOptions = KeyboardOptions(
                    keyboardType = when (field.key) {
                        "year", "servings" -> KeyboardType.Number
                        "price" -> KeyboardType.Decimal
                        "url" -> KeyboardType.Uri
                        else -> KeyboardType.Text
                    },
                ),
            )
            if (field.key == "date") {
                TextButton(onClick = {
                    val start = values["date"]?.let(EntryTypes::day)?.let(LocalDate::ofEpochDay) ?: LocalDate.now()
                    pickDate(context, start) { values = HashMap(values + ("date" to it.toString())) }
                }) { Text("Pick a date") }
            }
            found[field.key].orEmpty().forEach { (label, set) ->
                TextButton(onClick = { values = HashMap(values + set) }) { Text("Use $label (found in this item)") }
            }
        }
    }
}

/** Nothing is sent until Search is tapped, and only the words shown. */
@Composable
private fun CatalogDialog(
    viewModel: MainViewModel,
    knowledge: KnowledgeViewModel,
    item: Item,
    catalog: Catalog,
    onDismiss: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf(Catalogs.query(item.title)) }
    var result by remember { mutableStateOf<Lookup?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val allowed by produceState<Boolean?>(null) { value = knowledge.lookupAllowed() }
    val private by produceState(false, item.id) { value = knowledge.isPrivate(item.id) }

    fun use(candidate: Candidate) {
        val from = "${catalog.label}, read ${LocalDate.now()}" + candidate.url.takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()
        knowledge.act {
            var changed = false
            updateEntry(item.id, System.currentTimeMillis()) { entry ->
                val before = EntryFields.read(entry.fields)
                val offered = EntryTypes.fields(entry.type).map { it.key }.toSet()
                val after = Catalogs.fill(before, candidate).filterKeys { it in offered || it in before }
                changed = after != before
                if (changed) entry.copy(fields = EntryFields.write(after), source = from) else entry
            }
            if (changed) "Empty details filled from ${catalog.label}." else "Nothing to fill: those details already have values."
        }
        onDismiss()
    }

    ChoiceDialog("Look up in ${catalog.label}", onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
            if (allowed == false) {
                Text("Offline mode: nothing can be sent. Type the details yourself, or change the network mode.")
                TextButton(onClick = { onDismiss(); viewModel.open(Route.INTELLIGENCE) }) { Text("Network settings") }
                return@Column
            }
            if (private) {
                Text("This item is private. Only the words below are sent, and only when you tap Search.", color = MaterialTheme.colorScheme.error)
            }
            OutlinedTextField(query, { query = it.take(200) }, Modifier.fillMaxWidth(), label = { Text("Words to search for") })
            Text("Sends to ${catalog.host}: “${Catalogs.query(query)}”", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(
                enabled = !busy && allowed == true && Catalogs.query(query).isNotEmpty(),
                onClick = {
                    busy = true
                    result = null
                    scope.launch {
                        result = knowledge.lookup(item.id, catalog, query)
                        busy = false
                    }
                },
            ) { Text(if (busy) "Searching…" else "Search") }
            when (val found = result) {
                is Lookup.Failed -> Text(found.reason, color = MaterialTheme.colorScheme.error)
                is Lookup.Found -> {
                    if (found.candidates.isEmpty()) Text("No results. Change the words, or type the details yourself.")
                    found.candidates.forEach { candidate ->
                        Panel(onClick = null) {
                            Column(Modifier.padding(Space.m)) {
                                Text(candidate.title, style = MaterialTheme.typography.titleSmall)
                                val facts = listOf(candidate.creator, candidate.year, candidate.about).filter { it.isNotEmpty() }
                                if (facts.isNotEmpty()) Text(facts.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                                Text("${catalog.label}, ${LocalDate.now()}", style = MaterialTheme.typography.labelSmall)
                                TextButton(onClick = { use(candidate) }) { Text("Fill empty details") }
                            }
                        }
                    }
                }
                null -> Unit
            }
        }
    }
}

private fun relationLabel(related: Related) = when (related.kind) {
    RelationKind.RELATED -> "Related"
    RelationKind.EXTRACTED_FROM -> if (related.outgoing) "Made from" else "Used in"
    RelationKind.PART_OF -> if (related.outgoing) "Part of" else "Contains"
    RelationKind.TASK_FOR -> if (related.outgoing) "Task for" else "Has task"
    RelationKind.BLOCKED_BY -> if (related.outgoing) "Blocked by" else "Blocks"
}

@Composable
private fun Links(viewModel: MainViewModel, knowledge: KnowledgeViewModel, item: Item, entry: Entry?) {
    var adding by rememberSaveable { mutableStateOf<String?>(null) }
    var removing by rememberSaveable { mutableStateOf<Long?>(null) }
    var planning by rememberSaveable { mutableStateOf(false) }
    val related by remember(item.id) { knowledge.observe { observeRelated(item.id) } }.collectAsStateWithLifecycle(emptyList())
    val projects by remember { knowledge.observe { observeShelf(EntryType.PROJECT) } }.collectAsStateWithLifecycle(emptyList())
    val isProject = entry?.type == EntryType.PROJECT

    SectionHeader("Links and plans")
    related.forEach { link ->
        Panel(onClick = { viewModel.open(Route.item(link.itemId)) }) {
            Column(Modifier.padding(Space.m)) {
                Text(relationLabel(link), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(link.title, style = MaterialTheme.typography.titleSmall)
                TextButton(onClick = { removing = link.relationId }) { Text("Remove link") }
            }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        AssistChip(onClick = { adding = "related" }, label = { Text("Add related item") })
        if (isProject) {
            AssistChip(onClick = { adding = "member" }, label = { Text("Add to this project") })
        } else if (projects.isNotEmpty()) {
            AssistChip(onClick = { adding = "project" }, label = { Text("Add to a project") })
        }
        AssistChip(onClick = { planning = true }, label = { Text("Add to a plan") })
    }

    fun link(from: Long, to: Long, kind: RelationKind) = knowledge.act {
        if (relate(from, to, kind, System.currentTimeMillis())) null else "Those two are already linked."
    }
    when (adding) {
        "related" -> ItemPicker("Add related item", knowledge, setOf(item.id), { adding = null }) { link(item.id, it, RelationKind.RELATED) }
        "member" -> ItemPicker("Add to this project", knowledge, setOf(item.id), { adding = null }) { link(it, item.id, RelationKind.PART_OF) }
        "project" -> ChoiceDialog("Add to a project", onDismiss = { adding = null }) {
            projects.filter { it.entry.itemId != item.id }.forEach { project ->
                TextButton(onClick = { link(item.id, project.entry.itemId, RelationKind.PART_OF); adding = null }) { Text(project.title) }
            }
        }
    }
    removing?.let { id ->
        ConfirmDialog("Remove link?", "Both items stay.", "Remove", onDismiss = { removing = null }) { knowledge.write { dropRelation(id) } }
    }
    if (planning) PlanEntryDialog(knowledge, { planning = false }, itemId = item.id)
}

@Composable
private fun Cards(knowledge: KnowledgeViewModel, item: Item) {
    val cards by remember(item.id) { knowledge.observe { observeCards(item.id) } }.collectAsStateWithLifecycle(emptyList())
    // 0 is a new card.
    var editing by rememberSaveable { mutableStateOf<Long?>(null) }
    var deleting by rememberSaveable { mutableStateOf<Long?>(null) }

    SectionHeader("Study cards") { TextButton(onClick = { editing = 0 }) { Text("Add card") } }
    cards.forEach { card ->
        Panel(onClick = null) {
            Column(Modifier.padding(Space.m)) {
                Text(card.front, style = MaterialTheme.typography.titleSmall)
                Text(card.back, style = MaterialTheme.typography.bodyMedium)
                Text("Box ${card.box + 1} · due ${formatDay(card.dueDay)}", style = MaterialTheme.typography.bodySmall)
                FlowRow {
                    TextButton(onClick = { editing = card.id }) { Text("Edit card") }
                    TextButton(onClick = { deleting = card.id }) { Text("Delete card") }
                }
            }
        }
    }
    editing?.let { id ->
        val card = cards.find { it.id == id }
        if (id == 0L || card != null) CardDialog(knowledge, item, card) { editing = null }
    }
    deleting?.let { id ->
        ConfirmDialog("Delete card?", "Its review history goes with it.", "Delete", onDismiss = { deleting = null }) {
            knowledge.write { dropCard(id) }
        }
    }
}

/** The question and answer can be typed, or copied from a selection of the item's own text. */
@Composable
private fun CardDialog(knowledge: KnowledgeViewModel, item: Item, card: StudyCard?, onDismiss: () -> Unit) {
    var front by rememberSaveable { mutableStateOf(card?.front.orEmpty()) }
    var back by rememberSaveable { mutableStateOf(card?.back.orEmpty()) }
    var showText by rememberSaveable { mutableStateOf(false) }
    val text by produceState("", item.id, item.body, item.extractedText) {
        val article = knowledge.read { online.source(item.id)?.article.orEmpty() }
        value = listOf(item.body, item.extractedText, article).filter { it.isNotBlank() }.joinToString("\n\n").take(20_000)
    }
    var selection by remember { mutableStateOf(TextRange.Zero) }
    FormDialog(
        if (card == null) "New study card" else "Edit study card",
        "Save",
        enabled = front.isNotBlank() && back.isNotBlank(),
        onDismiss = onDismiss,
        onConfirm = {
            knowledge.act {
                if (card != null) editCard(card, front, back)
                else addCard(item.id, front, back, LocalDate.now().toEpochDay(), System.currentTimeMillis())
                null
            }
        },
    ) {
        OutlinedTextField(front, { front = it.take(Organizer.MAX_CARD) }, Modifier.fillMaxWidth(), label = { Text("Question") })
        OutlinedTextField(back, { back = it.take(Organizer.MAX_CARD) }, Modifier.fillMaxWidth(), label = { Text("Answer") })
        if (text.isNotEmpty()) {
            TextButton(onClick = { showText = !showText }) { Text(if (showText) "Hide the item's text" else "Take from the item's text") }
        }
        if (showText) {
            OutlinedTextField(
                TextFieldValue(text, selection),
                { selection = it.selection },
                Modifier.fillMaxWidth(),
                readOnly = true,
                maxLines = 8,
                label = { Text("Select words, then use them") },
            )
            val picked = text.substring(selection.min.coerceAtMost(text.length), selection.max.coerceAtMost(text.length)).trim()
            FlowRow {
                TextButton(enabled = picked.isNotEmpty(), onClick = { front = picked.take(Organizer.MAX_CARD) }) { Text("Use as question") }
                TextButton(enabled = picked.isNotEmpty(), onClick = { back = picked.take(Organizer.MAX_CARD) }) { Text("Use as answer") }
            }
        }
    }
}
