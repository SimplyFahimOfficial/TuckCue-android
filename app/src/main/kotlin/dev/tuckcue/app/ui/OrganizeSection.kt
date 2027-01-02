package dev.tuckcue.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AssistChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.SavedSearch
import java.time.LocalDate

fun shelfTitle(type: EntryType) = when (type) {
    EntryType.ARTICLE -> "Articles and bookmarks"
    EntryType.DOCUMENT -> "Documents"
    EntryType.MOVIE -> "Films to watch"
    EntryType.SERIES -> "Series to watch"
    EntryType.BOOK -> "Reading list"
    EntryType.STUDY -> "Study material"
    EntryType.RECIPE -> "Recipes"
    EntryType.PRODUCT -> "Wishlist"
    EntryType.PLACE -> "Places"
    EntryType.EVENT -> "Events and deadlines"
    EntryType.PROJECT -> "Projects"
    EntryType.MUSIC -> "Music to hear"
    EntryType.GUIDE -> "Guides"
    EntryType.BILL -> "Bills"
    EntryType.CUSTOM -> "Your categories"
}

/** Types and smart collections, at the top of the Library. */
@Composable
fun OrganizeSection(viewModel: MainViewModel) {
    val knowledge = knowledgeViewModel()
    val totals by remember { knowledge.typeCounts }.collectAsStateWithLifecycle(emptyList())
    val searches by remember { knowledge.observe { observeSearches() } }.collectAsStateWithLifecycle(emptyList())
    var renaming by rememberSaveable { mutableStateOf<Long?>(null) }
    var deleting by rememberSaveable { mutableStateOf<Long?>(null) }
    val counts = totals.associate { it.type to it.total }

    Column {
        // One scrolling row, used shelves first, so the folders and items below stay in view.
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            // Shown once the owner has made a category; there is nothing to offer before that.
            EntryType.entries.filter { it != EntryType.CUSTOM || it in counts }.sortedByDescending { counts[it] ?: 0 }.forEach { type ->
                AssistChip(
                    onClick = { viewModel.open(Route.type(type.name)) },
                    label = { Text(counts[type]?.let { "${shelfTitle(type)} ($it)" } ?: shelfTitle(type)) },
                )
            }
            AssistChip(onClick = { viewModel.open(Route.STUDY) }, label = { Text("Study cards") })
        }
        if (searches.isNotEmpty()) SectionHeader("Smart collections")
        Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
            searches.forEach { search ->
                Panel(onClick = { viewModel.search(search.query) }) {
                    Row(Modifier.padding(start = Space.m), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(vertical = Space.s + Space.xs)) {
                            Text(search.name, style = MaterialTheme.typography.titleSmall)
                            Text(search.query, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        OverflowMenu(
                            "Options for ${search.name}",
                            "Rename" to { renaming = search.id },
                            "Delete" to { deleting = search.id },
                        )
                    }
                }
            }
        }
    }

    searches.find { it.id == renaming }?.let { search ->
        NameDialog("Rename smart collection", search.name, onDismiss = { renaming = null }) { name, _ ->
            knowledge.write { update(search.copy(name = name.trim().take(80))) }
        }
    }
    searches.find { it.id == deleting }?.let { search ->
        ConfirmDialog("Delete “${search.name}”?", "Only the saved search goes. Items stay.", "Delete", onDismiss = { deleting = null }) {
            knowledge.write { dropSearch(search.id) }
        }
    }
}

/** Keeps the words in the search box under a name. */
@Composable
fun SaveSearchChip(query: String) {
    val knowledge = knowledgeViewModel()
    var naming by rememberSaveable { mutableStateOf(false) }
    AssistChip(onClick = { naming = true }, label = { Text("Save search") })
    if (naming) {
        NameDialog("Save this search", onDismiss = { naming = false }) { name, _ ->
            knowledge.write { insert(SavedSearch(name = name.trim().take(80), query = query.trim().take(500))) }
        }
    }
}
