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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.R
import dev.tuckcue.app.planning.Leitner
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
    // What the last answer did.
    var feedback by rememberSaveable { mutableStateOf("") }

    TopBar("Study", onBack = viewModel::back)
    Page {
        val cards = due
        if (cards == null) {
            item { Loading() }
            return@Page
        }
        val card = cards.minByOrNull { it.reviewedAt ?: 0L }
        if (feedback.isNotEmpty()) {
            item(key = "feedback") {
                Text(feedback, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (card == null) {
            item { EmptyState(R.drawable.ic_checklist, "Nothing due today.", "Add study cards from any saved item.") }
            return@Page
        }
        item(key = "card") {
            val showing = "${card.id}:${card.reviewedAt}"
            val shown = revealed == showing
            fun answer(good: Boolean) {
                feedback = "Marked ${if (good) "Good" else "Again"}. That card returns ${Leitner.interval(card, good, today)}."
                knowledge.act { review(card, good, today, System.currentTimeMillis()); null }
            }
            // The next step holds the focus, so a keyboard needs no tabbing between cards.
            val next = remember { FocusRequester() }
            LaunchedEffect(showing, shown) { runCatching { next.requestFocus() } }
            Column(
                Modifier.onPreviewKeyEvent {
                    if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when {
                        !shown && it.key == Key.Spacebar -> revealed = showing
                        shown && (it.key == Key.One || it.key == Key.NumPad1) -> answer(false)
                        shown && (it.key == Key.Two || it.key == Key.NumPad2) -> answer(true)
                        else -> return@onPreviewKeyEvent false
                    }
                    true
                },
                verticalArrangement = Arrangement.spacedBy(Space.m),
            ) {
                Text(if (cards.size >= SESSION) "$SESSION or more cards due" else "${cards.size} card(s) due")
                val title by produceState("", card.itemId) { value = knowledge.read { items.get(card.itemId)?.title.orEmpty() } }
                TextButton(onClick = { viewModel.open(Route.item(card.itemId)) }) { Text("From: $title") }
                Panel(onClick = null) {
                    Column(Modifier.padding(Space.l).semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(Space.m)) {
                        Text(card.front, style = MaterialTheme.typography.titleLarge)
                        if (shown) Text(card.back, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                if (!shown) {
                    Button(onClick = { revealed = showing }, modifier = Modifier.focusRequester(next)) { Text("Show answer") }
                } else {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        OutlinedButton(onClick = { answer(false) }) { Text("Again (${Leitner.interval(card, false, today)})") }
                        Button(onClick = { answer(true) }, modifier = Modifier.focusRequester(next)) {
                            Text("Good (${Leitner.interval(card, true, today)})")
                        }
                    }
                }
                Text("Keyboard: Space shows the answer, 1 is Again, 2 is Good.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
