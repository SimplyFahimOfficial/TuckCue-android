package dev.tuckcue.app.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.App
import dev.tuckcue.app.storage.ItemCollection

/** The list with the entry at [index] moved [by] places, or unchanged if that would leave it. */
fun <T> List<T>.moved(index: Int, by: Int): List<T> {
    val to = index + by
    if (index !in indices || to !in indices) return this
    return toMutableList().apply { add(to, removeAt(index)) }
}

/** A collection's cover, and the owner's order for what is in it. */
@Composable
fun CollectionExtras(viewModel: MainViewModel, collection: ItemCollection) {
    var arranging by rememberSaveable(collection.id) { mutableStateOf(false) }
    CoverEditor(viewModel, collection.cover) { repository, picture -> repository.setCollectionCover(collection.id, picture) }
    TextButton(onClick = { arranging = true }) { Text("Arrange items") }
    if (!arranging) return
    val repository = (LocalContext.current.applicationContext as App).repository
    // shortcut: every member is listed at once, page it if a collection grows past a few hundred.
    val members by remember(collection.id) { repository.items.observeInCollection(collection.id, Int.MAX_VALUE) }
        .collectAsStateWithLifecycle(emptyList())
    fun move(index: Int, by: Int) {
        val order = members.map { it.id }.moved(index, by)
        viewModel.change { it.reorder(collection.id, order); null }
    }
    ChoiceDialog("Arrange items", onDismiss = { arranging = false }) {
        members.forEachIndexed { index, member ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(member.title, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                TextButton(
                    enabled = index > 0,
                    onClick = { move(index, -1) },
                    modifier = Modifier.semantics { contentDescription = "Move ${member.title} up" },
                ) { Text("Up") }
                TextButton(
                    enabled = index < members.lastIndex,
                    onClick = { move(index, 1) },
                    modifier = Modifier.semantics { contentDescription = "Move ${member.title} down" },
                ) { Text("Down") }
            }
        }
    }
}
