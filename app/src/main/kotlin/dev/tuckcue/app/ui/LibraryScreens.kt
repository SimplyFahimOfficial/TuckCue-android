package dev.tuckcue.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.App
import dev.tuckcue.app.R
import dev.tuckcue.app.storage.Folder
import dev.tuckcue.app.storage.Item

private val typeFilters = listOf("Notes" to "type:note", "Tasks" to "type:task", "Links" to "type:url", "Images" to "type:image", "PDFs" to "type:pdf", "Files" to "type:file")

@Composable
fun LibraryScreen(viewModel: MainViewModel) {
    val state by viewModel.list.collectAsStateWithLifecycle()
    val query by viewModel.query.collectAsStateWithLifecycle()
    val folders by viewModel.folders.collectAsStateWithLifecycle()
    val collections by viewModel.collections.collectAsStateWithLifecycle()
    var creating by rememberSaveable { mutableStateOf<String?>(null) }

    TopBar("Library") {
        ActionIcon(R.drawable.ic_delete, "Trash") { viewModel.open(Route.TRASH) }
        SettingsAction(viewModel)
    }
    Page {
        item(key = "search") {
            OutlinedTextField(
                query,
                { viewModel.query.value = it },
                label = { Text("Search") },
                leadingIcon = { Icon(painterResource(R.drawable.ic_search), null) },
                supportingText = { Text(state.filters.ifEmpty { "Filters: type:url amount<1000 before:2027-01-31" }) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                typeFilters.forEach { (label, token) ->
                    val on = token in query.split(' ')
                    FilterChip(
                        selected = on,
                        onClick = {
                            val words = query.split(' ').filter { it.isNotBlank() && !it.startsWith("type:") }
                            viewModel.query.value = (if (on) words else words + token).joinToString(" ")
                        },
                        label = { Text(label) },
                    )
                }
            }
        }
        if (query.isBlank()) {
            item(key = "folders") {
                SectionHeader("Folders") { TextButton(onClick = { creating = "folder" }) { Text("New folder") } }
            }
            items(folders.filter { it.parentId == null }, key = { "f${it.id}" }) { folder -> FolderRow(viewModel, folder) }
            item(key = "collections") {
                SectionHeader("Collections") { TextButton(onClick = { creating = "collection" }) { Text("New collection") } }
            }
            items(collections, key = { "c${it.id}" }) { collection ->
                GroupRow(R.drawable.ic_collection, collection.name, collection.isPrivate) {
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
            else -> itemRows(viewModel, state.items)
        }
    }

    creating?.let { kind ->
        NameDialog(
            if (kind == "folder") "New folder" else "New collection",
            onDismiss = { creating = null },
        ) { name, _ -> if (kind == "folder") viewModel.createFolder(name, null) else viewModel.createCollection(name) }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.itemRows(viewModel: MainViewModel, list: List<Item>) =
    items(list, key = { it.id }) { item ->
        ItemRow(
            item,
            onClick = { viewModel.open(Route.item(item.id)) },
            modifier = Modifier.animateItem(),
            onTrash = { viewModel.trash(item.id) },
        )
    }

@Composable
private fun GroupRow(icon: Int, name: String, private: Boolean, onClick: () -> Unit) {
    Panel(onClick) {
        Row(Modifier.padding(Space.m), horizontalArrangement = Arrangement.spacedBy(Space.m), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(icon), null)
            Text(name, Modifier.weight(1f))
            if (private) Icon(painterResource(R.drawable.ic_lock), "Private")
        }
    }
}

@Composable
private fun FolderRow(viewModel: MainViewModel, folder: Folder) =
    GroupRow(R.drawable.ic_folder, folder.name, folder.isPrivate) { viewModel.open(Route.folder(folder.id)) }

@Composable
fun FolderScreen(viewModel: MainViewModel, id: Long) {
    val folders by viewModel.folders.collectAsStateWithLifecycle()
    val folder = folders.find { it.id == id }
    val items by remember(id) { viewModel.inFolder(id) }.collectAsState(null)
    var dialog by rememberSaveable { mutableStateOf<String?>(null) }

    TopBar(folder?.name ?: "Folder", onBack = viewModel::back) {
        ActionIcon(R.drawable.ic_add, "New subfolder", folder != null) { dialog = "new" }
        ActionIcon(R.drawable.ic_edit, "Edit folder", folder != null) { dialog = "edit" }
        ActionIcon(R.drawable.ic_delete, "Delete folder", folder != null) { dialog = "delete" }
    }
    Page {
        val children = folders.filter { it.parentId == id }
        items(children, key = { "f${it.id}" }) { FolderRow(viewModel, it) }
        items?.let { list ->
            if (list.isEmpty() && children.isEmpty()) {
                item { EmptyState(R.drawable.ic_folder, "This folder is empty.", "Open an item and choose Move to folder.") }
            }
            itemRows(viewModel, list)
        } ?: item { Loading() }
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
fun CollectionScreen(viewModel: MainViewModel, id: Long) {
    val collections by viewModel.collections.collectAsStateWithLifecycle()
    val collection = collections.find { it.id == id }
    val items by remember(id) { viewModel.inCollection(id) }.collectAsState(null)
    var dialog by rememberSaveable { mutableStateOf<String?>(null) }

    TopBar(collection?.name ?: "Collection", onBack = viewModel::back) {
        ActionIcon(R.drawable.ic_edit, "Edit collection", collection != null) { dialog = "edit" }
        ActionIcon(R.drawable.ic_delete, "Delete collection", collection != null) { dialog = "delete" }
    }
    Page {
        items?.let { list ->
            if (list.isEmpty()) {
                item { EmptyState(R.drawable.ic_collection, "This collection is empty.", "Open an item and choose Collections.") }
            }
            itemRows(viewModel, list)
        } ?: item { Loading() }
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
