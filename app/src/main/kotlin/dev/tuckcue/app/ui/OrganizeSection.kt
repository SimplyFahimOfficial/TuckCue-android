package dev.tuckcue.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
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
}

/** Types and smart collections, at the top of the Library. */
@Composable
fun OrganizeSection(viewModel: MainViewModel) {
    val knowledge = knowledgeViewModel()
    val entries by remember { knowledge.allEntries }.collectAsStateWithLifecycle(emptyList())
    val searches by remember { knowledge.observe { observeSearches() } }.collectAsStateWithLifecycle(emptyList())
    var renaming by rememberSaveable { mutableStateOf<Long?>(null) }
    var deleting by rememberSaveable { mutableStateOf<Long?>(null) }
    val counts = entries.groupingBy { it.type }.eachCount()

    Column {
        SectionHeader("By type")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            EntryType.entries.forEach { type ->
                AssistChip(
                    onClick = { viewModel.open(Route.type(type.name)) },
                    label = { Text("${shelfTitle(type)} (${counts[type] ?: 0})") },
                )
            }
            AssistChip(onClick = { viewModel.open(Route.STUDY) }, label = { Text("Study cards") })
        }
        SectionHeader("Smart collections")
        if (searches.isEmpty()) {
            Text("Search, then tap Save search to keep it here.", style = MaterialTheme.typography.bodySmall)
        }
        Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
            searches.forEach { search ->
                Panel(onClick = { viewModel.search(search.query) }) {
                    Column(Modifier.padding(Space.m)) {
                        Text(search.name, style = MaterialTheme.typography.titleSmall)
                        Text(search.query, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        FlowRow {
                            TextButton(onClick = { renaming = search.id }) { Text("Rename") }
                            TextButton(onClick = { deleting = search.id }) { Text("Delete") }
                        }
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
