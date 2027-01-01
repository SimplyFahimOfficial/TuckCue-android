package dev.tuckcue.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.R
import java.time.LocalDate

private const val SESSION = 200

/** Due cards, one at a time. A card marked Again comes back after the others. */
@Composable
fun StudyScreen(viewModel: MainViewModel) {
    val knowledge = knowledgeViewModel()
    val today = LocalDate.now().toEpochDay()
    val due by remember(today) { knowledge.observe { observeDueCards(today, SESSION) } }.collectAsStateWithLifecycle(null)
    // Which showing of which card has its answer up, so a reviewed card starts hidden again.
    var revealed by rememberSaveable { mutableStateOf("") }

    TopBar("Study", onBack = viewModel::back)
    Page {
        val cards = due
        if (cards == null) {
            item { Loading() }
            return@Page
        }
        val card = cards.minByOrNull { it.reviewedAt ?: 0L }
        if (card == null) {
            item { EmptyState(R.drawable.ic_checklist, "Nothing due today.", "Add study cards from any saved item.") }
            return@Page
        }
        item(key = "card") {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                val showing = "${card.id}:${card.reviewedAt}"
                Text(if (cards.size >= SESSION) "$SESSION or more cards due" else "${cards.size} card(s) due")
                val title by produceState("", card.itemId) { value = knowledge.read { items.get(card.itemId)?.title.orEmpty() } }
                TextButton(onClick = { viewModel.open(Route.item(card.itemId)) }) { Text("From: $title") }
                Panel(onClick = null) {
                    Column(Modifier.padding(Space.l).semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(Space.m)) {
                        Text(card.front, style = MaterialTheme.typography.titleLarge)
                        if (revealed == showing) Text(card.back, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                if (revealed != showing) {
                    Button(onClick = { revealed = showing }) { Text("Show answer") }
                } else {
                    fun answer(good: Boolean) = knowledge.act { review(card, good, today, System.currentTimeMillis()); null }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        OutlinedButton(onClick = { answer(false) }) { Text("Again") }
                        Button(onClick = { answer(true) }) { Text("Good") }
                    }
                }
            }
        }
    }
}
