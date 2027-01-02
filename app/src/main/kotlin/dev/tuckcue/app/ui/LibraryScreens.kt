package dev.tuckcue.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.InputChipDefaults
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.App
import dev.tuckcue.app.R
import dev.tuckcue.app.storage.Folder
import java.time.LocalDate

private val typeFilters = listOf("Notes" to "type:note", "Tasks" to "type:task", "Links" to "type:url", "Images" to "type:image", "PDFs" to "type:pdf", "Files" to "type:file")

/** Adds or removes a filter word, replacing any other with the same [prefix]. */
private fun filtered(query: String, prefix: String, token: String?): String =
    (query.split(' ').filter { it.isNotBlank() && !it.startsWith(prefix) } + listOfNotNull(token)).joinToString(" ")

@Composable
fun LibraryScreen(viewModel: MainViewModel, pickers: Pickers) {
    val state by viewModel.list.collectAsStateWithLifecycle()
    val query by viewModel.query.collectAsStateWithLifecycle()
    val folders by viewModel.folders.collectAsStateWithLifecycle()
    val collections by viewModel.collections.collectAsStateWithLifecycle()
    val grid by viewModel.grid.collectAsStateWithLifecycle()
    var creating by rememberSaveable { mutableStateOf<String?>(null) }
    // A new search hides rows, and an action must never reach items that are not on screen.
    var selection by rememberSaveable(query) { mutableStateOf(listOf<Long>()) }
    var filtering by rememberSaveable { mutableStateOf(false) }

    BackHandler(enabled = selection.isNotEmpty()) { selection = emptyList() }
    if (selection.isEmpty()) {
        TopBar("Library") {
            SearchAction(viewModel)
            GridToggle(viewModel)
            ActionIcon(R.drawable.ic_delete, "Trash") { viewModel.open(Route.TRASH) }
            SettingsAction(viewModel)
        }
    } else {
        SelectionBar(viewModel, pickers, selection, query) { selection = emptyList() }
    }
    val focusSearch by viewModel.focusSearch.collectAsStateWithLifecycle()
    val focusManager = LocalFocusManager.current
    val columns = gridColumns()
    val field = remember { FocusRequester() }
    val scroll = rememberLazyListState()
    LaunchedEffect(focusSearch) { if (focusSearch) scroll.scrollToItem(0) }
    Page(state = scroll) {
        item(key = "search") {
            // Inside the item, so the field exists by the time it is asked to take focus.
            LaunchedEffect(focusSearch) {
                if (focusSearch) {
                    field.requestFocus()
                    viewModel.focusSearch.value = false
                }
            }
            var focused by remember { mutableStateOf(false) }
            // The example is only of use while the box is being typed in; applied filters always show.
            val help = state.filters.ifEmpty { if (focused) "Try: type:url amount<1000 tag:home" else "" }
            OutlinedTextField(
                query,
                viewModel::search,
                label = { Text("Search") },
                leadingIcon = { Icon(painterResource(R.drawable.ic_search), null) },
                trailingIcon = if (query.isEmpty()) {
                    null
                } else {
                    { ActionIcon(R.drawable.ic_close, "Clear search") { viewModel.search("") } }
                },
                supportingText = if (help.isEmpty()) null else ({ Text(help) }),
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                modifier = Modifier.fillMaxWidth().focusRequester(field).onFocusChanged { focused = it.isFocused },
            )
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                AssistChip(onClick = { filtering = true }, label = { Text("Filter and sort") })
                if (query.isNotBlank()) SaveSearchChip(query)
                listOf("Favourites" to "is:favorite", "Archived" to "is:archived").forEach { (label, token) ->
                    val on = token in query.split(' ')
                    CheckChip(
                        selected = on,
                        onClick = { viewModel.search(filtered(query, token, token.takeUnless { on })) },
                        label = label,
                    )
                }
                typeFilters.forEach { (label, token) ->
                    val on = token in query.split(' ')
                    CheckChip(
                        selected = on,
                        onClick = { viewModel.search(filtered(query, "type:", token.takeUnless { on })) },
                        label = label,
                    )
                }
            }
            InterpretedFilters(viewModel, state)
        }
        if (query.isBlank()) {
            item(key = "organize") { OrganizeSection(viewModel) }
            item(key = "folders") {
                SectionHeader("Folders") { TextButton(onClick = { creating = "folder" }) { Text("New folder") } }
            }
            items(folders.filter { it.parentId == null }, key = { "f${it.id}" }) { folder -> FolderRow(viewModel, folder, Modifier.animateItem()) }
            item(key = "collections") {
                SectionHeader("Collections") { TextButton(onClick = { creating = "collection" }) { Text("New collection") } }
            }
            items(collections, key = { "c${it.id}" }) { collection ->
                GroupRow(R.drawable.ic_collection, collection.name, collection.isPrivate, Modifier.animateItem(), collection.cover) {
                    viewModel.open(Route.collection(collection.id))
                }
            }
            item(key = "all") { SectionHeader("All items") }
        }
        when {
            state.loading -> item { Loading() }
            state.items.isEmpty() -> item {
                if (state.searching) {
                    EmptyState(R.drawable.ic_search, "No matches.", "Try fewer words, or remove a filter.")
                } else {
                    EmptyState(R.drawable.ic_folder, "Nothing saved yet.", "Saved notes, links and files appear here.")
                }
            }
            else -> itemRows(viewModel, state, grid, columns, selection) { id ->
                selection = if (id in selection) selection - id else selection + id
            }
        }
        if (state.more) {
            // Composed only when scrolled into view, which is when the next page is wanted.
            item(key = "more${state.items.size}") {
                LaunchedEffect(Unit) { viewModel.loadMore() }
                Loading()
            }
        }
    }

    if (filtering) FilterDialog(viewModel, query, viewModel::search) { filtering = false }
    creating?.let { kind ->
        NameDialog(
            if (kind == "folder") "New folder" else "New collection",
            onDismiss = { creating = null },
        ) { name, _ -> if (kind == "folder") viewModel.createFolder(name, null) else viewModel.createCollection(name) }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.itemRows(
    viewModel: MainViewModel,
    state: ListState,
    grid: Boolean,
    columns: Int,
    selection: List<Long>,
    onSelect: (Long) -> Unit,
) = rowsOrTiles(state.items, grid, columns) { item, modifier ->
    val choosing = selection.isNotEmpty()
    ItemRow(
        item,
        onClick = { if (choosing) onSelect(item.id) else viewModel.open(Route.item(item.id)) },
        modifier = modifier,
        onTrash = if (choosing) null else ({ viewModel.trash(item.id) }),
        snippet = state.snippets[item.id],
        onLongClick = { onSelect(item.id) },
        selected = if (choosing) item.id in selection else null,
        tile = grid,
    )
}

/** What can be done to the chosen items, wherever they were chosen. [collectionId] is set inside a collection. */
@Composable
private fun SelectionBar(
    viewModel: MainViewModel,
    pickers: Pickers,
    selection: List<Long>,
    query: String,
    collectionId: Long? = null,
    clear: () -> Unit,
) {
    val folders by viewModel.folders.collectAsStateWithLifecycle()
    val collections by viewModel.collections.collectAsStateWithLifecycle()
    var dialog by rememberSaveable { mutableStateOf<String?>(null) }
    val archived = "is:archived" in query.split(' ')
    val favourites = "is:favorite" in query.split(' ')
    fun act(block: () -> Unit) {
        block()
        clear()
    }
    TopBar("${selection.size} selected", onBack = clear)
    FlowRow(Modifier.padding(horizontal = Space.m), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        val assistant = assistantViewModel()
        TextButton(onClick = { act { assistant.askAbout(selection); viewModel.tab(Route.ASSISTANT) } }) { Text("Ask about these") }
        TextButton(onClick = { act { viewModel.setFavorite(selection, !favourites) } }) {
            Text(if (favourites) "Unfavourite" else "Favourite")
        }
        TextButton(onClick = { act { viewModel.setArchived(selection, !archived) } }) { Text(if (archived) "Unarchive" else "Archive") }
        TextButton(onClick = { dialog = "tag" }) { Text("Tag") }
        TextButton(onClick = { dialog = "move" }) { Text("Move") }
        TextButton(onClick = { dialog = "collect" }) { Text("Collect") }
        if (collectionId != null) {
            TextButton(onClick = { act { viewModel.removeFromCollection(selection, collectionId) } }) { Text("Remove from collection") }
        }
        TextButton(onClick = { dialog = "export" }) { Text("Export") }
        TextButton(onClick = { act { viewModel.trashAll(selection) } }) { Text("Trash") }
    }
    when (dialog) {
        "tag" -> TextDialog("Add tags", "", onDismiss = { dialog = null }) { text -> act { viewModel.addTags(selection, text) } }
        "move" -> ChoiceDialog("Move to folder", onDismiss = { dialog = null }) {
            TextButton(onClick = { act { viewModel.moveAll(selection, null) } }) { Text("No folder") }
            folders.forEach { folder ->
                TextButton(onClick = { act { viewModel.moveAll(selection, folder.id) } }) { Text(folderPath(folder.id, folders)) }
            }
        }
        "collect" -> ChoiceDialog("Add to collection", onDismiss = { dialog = null }) {
            collections.forEach { collection ->
                TextButton(onClick = { act { viewModel.addToCollection(selection, collection.id) } }) { Text(collection.name) }
            }
            if (collections.isEmpty()) Text("Create collections in the Library.")
        }
        "export" -> ConfirmDialog(
            "Export ${selection.size} item(s) without encryption?",
            "The copy holds their text and files in plain form, private ones too. Anyone who gets the file can read it.",
            "Export",
            onDismiss = { dialog = null },
        ) { act { pickers.exportSelected(selection) } }
    }
}

/** The filters read from the search words, so a misread one can be taken away; and matching plan lines. */
@Composable
private fun InterpretedFilters(viewModel: MainViewModel, state: ListState) {
    if (state.chips.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            state.chips.forEach { chip ->
                InputChip(
                    selected = false,
                    onClick = { viewModel.removeFilter(chip) },
                    label = { Text(chip.label) },
                    trailingIcon = { Icon(painterResource(R.drawable.ic_close), null, Modifier.size(InputChipDefaults.IconSize)) },
                    modifier = Modifier.semantics { contentDescription = "Remove filter ${chip.label}" },
                )
            }
        }
    }
    state.notes?.let {
        Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
    }
    state.planned.forEach { Text("From your plans: $it", style = MaterialTheme.typography.bodyMedium) }
}

/** Every choice becomes a word in the search box, so what is applied is always visible. */
@Composable
private fun FilterDialog(viewModel: MainViewModel, query: String, apply: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val sites by produceState(emptyList<String>()) { value = viewModel.sites() }
    var amount by rememberSaveable { mutableStateOf<String?>(null) }
    ChoiceDialog("Filter and sort", onDismiss) {
        Text("Sort", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            listOf("Best match" to null, "Newest" to "sort:newest", "Oldest" to "sort:oldest", "Title" to "sort:title").forEach { (label, token) ->
                val on = if (token == null) "sort:" !in query else token in query.split(' ')
                CheckChip(selected = on, onClick = { apply(filtered(query, "sort:", token)) }, label = label)
            }
        }
        listOf(
            "Date in the item, from" to "after:", "Date in the item, to" to "before:",
            "Saved from" to "savedafter:", "Saved to" to "savedbefore:",
        ).forEach { (label, prefix) ->
            val value = query.split(' ').find { it.startsWith(prefix) }?.removePrefix(prefix)
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { pickDate(context, LocalDate.now()) { apply(filtered(query, prefix, "$prefix$it")) } }) {
                    Text("$label: ${value ?: "any"}")
                }
                if (value != null) TextButton(onClick = { apply(filtered(query, prefix, null)) }) { Text("Clear") }
            }
        }
        if (sites.isNotEmpty()) {
            Text("Saved from site", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                sites.forEach { site ->
                    val on = "site:$site" in query.split(' ')
                    CheckChip(selected = on, onClick = { apply(filtered(query, "site:", "site:$site".takeUnless { on })) }, label = site)
                }
            }
        }
        listOf("Amount at least" to "amount>", "Amount at most" to "amount<").forEach { (label, prefix) ->
            val value = query.split(' ').find { it.startsWith(prefix) }?.removePrefix(prefix)
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { amount = prefix }) { Text("$label: ${value ?: "any"}") }
                if (value != null) TextButton(onClick = { apply(filtered(query, prefix, null)) }) { Text("Clear") }
            }
        }
    }
    amount?.let { prefix ->
        TextDialog("Amount in rupees, or add a code such as 20usd", "", onDismiss = { amount = null }) { text ->
            val value = text.replace(",", "").replace(" ", "")
            if (value.isNotEmpty()) apply(filtered(query, prefix, "$prefix$value"))
        }
    }
}

@Composable
fun DuplicatesScreen(viewModel: MainViewModel) {
    val groups by viewModel.duplicates.collectAsStateWithLifecycle()
    var merging by rememberSaveable { mutableStateOf<Long?>(null) }
    LaunchedEffect(Unit) { viewModel.findDuplicates() }
    TopBar("Duplicates", onBack = viewModel::back)
    Page {
        val found = groups
        if (found == null) {
            item { Loading() }
        } else if (found.isEmpty()) {
            item { EmptyState(R.drawable.ic_collection, "No duplicates found.", "Items with the same file, text or link show up here.") }
        }
        items(found.orEmpty(), key = { it.first().id }) { group ->
            Panel(onClick = null) {
                Column(Modifier.padding(Space.s), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                    group.forEach { item -> ItemRow(item, onClick = { viewModel.open(Route.item(item.id)) }) }
                    TextButton(onClick = { merging = group.first().id }) { Text("Merge these ${group.size}") }
                }
            }
        }
    }
    groups?.find { it.first().id == merging }?.let { group ->
        MergeDialog(group, onDismiss = { merging = null }) { viewModel.merge(group) }
    }
}

@Composable
private fun GroupRow(
    icon: Int,
    name: String,
    private: Boolean,
    modifier: Modifier = Modifier,
    cover: String? = null,
    onClick: () -> Unit,
) {
    Panel(onClick, modifier) {
        Row(
            Modifier.padding(horizontal = Space.s + Space.xs, vertical = Space.s),
            horizontalArrangement = Arrangement.spacedBy(Space.s + Space.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val box = Modifier.size(40.dp).clip(MaterialTheme.shapes.small)
            val kind: @Composable () -> Unit = {
                Box(box.background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
                    Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
                }
            }
            if (cover == null) kind() else Thumbnail(cover, box, kind)
            Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (private) Icon(painterResource(R.drawable.ic_lock), "Private")
        }
    }
}

@Composable
private fun FolderRow(viewModel: MainViewModel, folder: Folder, modifier: Modifier = Modifier) =
    GroupRow(R.drawable.ic_folder, folder.name, folder.isPrivate, modifier) { viewModel.open(Route.folder(folder.id)) }

@Composable
fun FolderScreen(viewModel: MainViewModel, pickers: Pickers, id: Long) {
    val folders by viewModel.folders.collectAsStateWithLifecycle()
    val folder = folders.find { it.id == id }
    var query by rememberSaveable(id) { mutableStateOf("") }
    var limit by rememberSaveable(id, query) { mutableIntStateOf(60) }
    val state by remember(id, query, limit) { viewModel.scoped(query, limit, folderId = id) }.collectAsState(ListState())
    var dialog by rememberSaveable { mutableStateOf<String?>(null) }
    // As in the Library: a new search hides rows, and an action must never reach items that are not on screen.
    var selection by rememberSaveable(id, query) { mutableStateOf(listOf<Long>()) }
    val grid by viewModel.grid.collectAsStateWithLifecycle()
    val columns = gridColumns()

    BackHandler(enabled = selection.isNotEmpty()) { selection = emptyList() }
    if (selection.isNotEmpty()) {
        SelectionBar(viewModel, pickers, selection, query) { selection = emptyList() }
    } else {
        TopBar(folder?.name ?: "Folder", onBack = viewModel::back) {
            ActionIcon(R.drawable.ic_add, "New subfolder", folder != null) { dialog = "new" }
            ActionIcon(R.drawable.ic_edit, "Edit folder", folder != null) { dialog = "edit" }
            ActionIcon(R.drawable.ic_delete, "Delete folder", folder != null) { dialog = "delete" }
        }
    }
    Page {
        item(key = "search") {
            ScopedSearch(query) { viewModel.restoreFilters(); query = it }
            InterpretedFilters(viewModel, state)
        }
        val children = folders.filter { it.parentId == id }
        if (query.isBlank()) items(children, key = { "f${it.id}" }) { FolderRow(viewModel, it, Modifier.animateItem()) }
        if (!state.loading && state.items.isEmpty()) {
            if (query.isNotBlank()) {
                item { EmptyState(R.drawable.ic_search, "No matches.", "Try fewer words, or remove a filter.") }
            } else if (children.isEmpty()) {
                item { EmptyState(R.drawable.ic_folder, "This folder is empty.", "Open an item and choose Move to folder.") }
            }
        }
        if (state.loading) {
            item { Loading() }
        } else {
            itemRows(viewModel, state, grid, columns, selection) { selection = if (it in selection) selection - it else selection + it }
        }
        if (state.more) item(key = "more${state.items.size}") { LaunchedEffect(Unit) { limit *= 2 } }
    }
    if (folder == null) return
    when (dialog) {
        "new" -> NameDialog("New subfolder", onDismiss = { dialog = null }) { name, _ -> viewModel.createFolder(name, id) }
        "edit" -> NameDialog("Edit folder", folder.name, folder.isPrivate, onDismiss = { dialog = null }) { name, private ->
            viewModel.updateFolder(folder.copy(name = name, isPrivate = private))
        }
        "delete" -> ConfirmDialog(
            "Delete this folder?",
            "Its items and subfolders are kept and move up one level." +
                if (folder.isPrivate) " They lose the folder's private setting." else "",
            "Delete",
            onDismiss = { dialog = null },
        ) { viewModel.deleteFolder(id) }
    }
}

@Composable
fun CollectionScreen(viewModel: MainViewModel, pickers: Pickers, id: Long) {
    val collections by viewModel.collections.collectAsStateWithLifecycle()
    val collection = collections.find { it.id == id }
    var query by rememberSaveable(id) { mutableStateOf("") }
    var limit by rememberSaveable(id, query) { mutableIntStateOf(60) }
    val state by remember(id, query, limit) { viewModel.scoped(query, limit, collectionId = id) }.collectAsState(ListState())
    var dialog by rememberSaveable { mutableStateOf<String?>(null) }
    var selection by rememberSaveable(id, query) { mutableStateOf(listOf<Long>()) }
    val grid by viewModel.grid.collectAsStateWithLifecycle()
    val columns = gridColumns()

    BackHandler(enabled = selection.isNotEmpty()) { selection = emptyList() }
    if (selection.isNotEmpty()) {
        SelectionBar(viewModel, pickers, selection, query, collectionId = id) { selection = emptyList() }
    } else {
        TopBar(collection?.name ?: "Collection", onBack = viewModel::back) {
            ActionIcon(R.drawable.ic_edit, "Edit collection", collection != null) { dialog = "edit" }
            ActionIcon(R.drawable.ic_delete, "Delete collection", collection != null) { dialog = "delete" }
        }
    }
    Page {
        item(key = "search") {
            ScopedSearch(query) { viewModel.restoreFilters(); query = it }
            InterpretedFilters(viewModel, state)
        }
        if (collection != null && query.isBlank()) item(key = "extras") { CollectionExtras(viewModel, collection) }
        if (!state.loading && state.items.isEmpty()) {
            item {
                if (query.isNotBlank()) {
                    EmptyState(R.drawable.ic_search, "No matches.", "Try fewer words, or remove a filter.")
                } else {
                    EmptyState(R.drawable.ic_collection, "This collection is empty.", "Open an item and choose Collections.")
                }
            }
        }
        if (state.loading) {
            item { Loading() }
        } else {
            itemRows(viewModel, state, grid, columns, selection) { selection = if (it in selection) selection - it else selection + it }
        }
        if (state.more) item(key = "more${state.items.size}") { LaunchedEffect(Unit) { limit *= 2 } }
    }
    if (collection == null) return
    when (dialog) {
        "edit" -> NameDialog("Edit collection", collection.name, collection.isPrivate, onDismiss = { dialog = null }) { name, private ->
            viewModel.updateCollection(collection.copy(name = name, isPrivate = private))
        }
        "delete" -> ConfirmDialog(
            "Delete this collection?", "Its items are kept." + if (collection.isPrivate) " They lose the collection's private setting." else "",
            "Delete", onDismiss = { dialog = null },
        ) { viewModel.deleteCollection(id) }
    }
}

@Composable
private fun ScopedSearch(query: String, change: (String) -> Unit) {
    OutlinedTextField(query, change, Modifier.fillMaxWidth(), label = { Text("Search here") }, singleLine = true)
}

@Composable
fun TrashScreen(viewModel: MainViewModel) {
    val trashed by viewModel.trashed.collectAsStateWithLifecycle()
    var confirming by rememberSaveable { mutableStateOf(false) }

    TopBar("Trash", onBack = viewModel::back) {
        if (trashed.isNotEmpty()) TextButton(onClick = { confirming = true }) { Text("Empty trash") }
    }
    Page {
        item { Text("Items are removed for good after ${App.TRASH_DAYS} days.") }
        if (trashed.isEmpty()) {
            item { EmptyState(R.drawable.ic_delete, "The trash is empty.", "Deleted items wait here before they are removed.") }
        }
        items(trashed, key = { it.id }) { item ->
            ItemRow(item, onClick = { viewModel.open(Route.item(item.id)) }, modifier = Modifier.animateItem())
        }
    }
    if (confirming) {
        ConfirmDialog(
            "Delete ${trashed.size} item(s) for good?",
            "Their files and reminders are removed. Exported backups keep their own copy.",
            "Delete for good",
            onDismiss = { confirming = false },
        ) { viewModel.emptyTrash() }
    }
}
