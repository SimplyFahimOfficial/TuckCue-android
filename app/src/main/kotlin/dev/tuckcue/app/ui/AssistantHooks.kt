package dev.tuckcue.app.ui

import android.Manifest
import android.app.TimePickerDialog
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.InputChipDefaults
import androidx.compose.foundation.layout.size
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.assistant.Answer
import dev.tuckcue.app.assistant.AssistantState
import dev.tuckcue.app.assistant.AssistantViewModel
import dev.tuckcue.app.assistant.CloudAnswer
import dev.tuckcue.app.assistant.Excerpt
import dev.tuckcue.app.assistant.Pick
import dev.tuckcue.app.assistant.ResurfacingPrefs
import dev.tuckcue.app.assistant.TurnView
import dev.tuckcue.app.tasks.Briefing
import dev.tuckcue.app.R

@Composable
fun assistantViewModel(): AssistantViewModel {
    val activity = LocalActivity.current as ComponentActivity
    return remember(activity) { ViewModelProvider(activity)[AssistantViewModel::class.java] }
}

private val EXAMPLES = listOf(
    "What tasks are due tomorrow?", "Find the notes I saved last week", "Show films I have not watched", "Pick a random recipe",
)

@Composable
fun AssistantScreen(viewModel: MainViewModel) {
    val assistant = assistantViewModel()
    val state by assistant.state.collectAsStateWithLifecycle()
    val turns by assistant.turns.collectAsStateWithLifecycle()
    val picks by assistant.picks.collectAsStateWithLifecycle()
    val collections by viewModel.collections.collectAsStateWithLifecycle()
    var text by rememberSaveable { mutableStateOf("") }
    var choosing by rememberSaveable { mutableStateOf(false) }
    var clearing by rememberSaveable { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        assistant.refreshPicks()
        onPauseOrDispose {}
    }

    if (state.preview != null) {
        PreviewScreen(viewModel, assistant, state)
        return
    }

    fun ask(question: String) {
        assistant.ask(question)
        text = ""
    }

    TopBar("Ask") {
        SearchAction(viewModel)
        SettingsAction(viewModel)
    }
    Page {
        item(key = "question") {
            OutlinedTextField(
                text,
                { text = it },
                label = { Text(if (state.answer == null) "Ask about what you saved" else "Ask more, or narrow the result") },
                modifier = Modifier.fillMaxWidth(),
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { ask(text) }),
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                Button(onClick = { ask(text) }, enabled = text.isNotBlank() && !state.searching) { Text("Find answer") }
                TextButton(onClick = { choosing = true }) { Text("Summarise a collection") }
            }
        }
        if (state.searching) item(key = "searching") { Loading() }
        val answer = state.answer
        if (answer == null) {
            item(key = "examples") {
                Text("Answers come from your library, on this phone.", style = MaterialTheme.typography.bodyMedium)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Space.s),
                    verticalArrangement = Arrangement.spacedBy(Space.xs),
                ) {
                    EXAMPLES.forEach { AssistChip(onClick = { ask(it) }, label = { Text(it) }) }
                }
            }
            picks(viewModel, assistant, picks)
        } else {
            answerItems(viewModel, assistant, state, answer) { choosing = true }
        }
        if (turns.isNotEmpty()) {
            item(key = "history") {
                SectionHeader("History") { TextButton(onClick = { clearing = true }) { Text("Delete all") } }
            }
            items(turns, key = { "turn${it.turn.id}" }) { Turn(viewModel, assistant, it) }
        }
    }
    if (choosing) {
        ChoiceDialog("Summarise which collection?", onDismiss = { choosing = false }) {
            if (collections.isEmpty()) Text("There are no collections yet. Create one in the Library.")
            collections.forEach {
                TextButton(onClick = { choosing = false; assistant.chooseCollection(it.id) }) { Text(it.name) }
            }
        }
    }
    if (clearing) {
        ConfirmDialog("Delete history?", "All questions and answers are removed. Your items stay.", "Delete", { clearing = false }) {
            assistant.clearHistory()
        }
    }
}

private fun LazyListScope.answerItems(
    viewModel: MainViewModel,
    assistant: AssistantViewModel,
    state: AssistantState,
    answer: Answer,
    choose: () -> Unit,
) {
    item(key = "answer") {
        Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Text(state.question, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            val chips = answer.request.chips()
            if (chips.isNotEmpty()) {
                Text("Understood as (tap to remove a wrong one)", style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    chips.forEach { chip ->
                        InputChip(
                            selected = false,
                            onClick = { assistant.remove(chip) },
                            label = { Text(chip.label) },
                            trailingIcon = { Icon(painterResource(R.drawable.ic_close), null, Modifier.size(InputChipDefaults.IconSize)) },
                            modifier = Modifier.semantics { contentDescription = "Remove filter ${chip.label}" },
                        )
                    }
                }
            }
            Text(answer.headline, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.titleMedium)
            answer.note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (answer.chooseCollection) OutlinedButton(onClick = choose) { Text("Choose a collection") }
            answer.planned.forEach { Text("From your plans: $it", style = MaterialTheme.typography.bodyMedium) }
            if (answer.hits.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    OutlinedButton(onClick = assistant::preview, enabled = !state.searching) { Text("Preview a cloud answer") }
                    OutlinedButton(
                        onClick = { assistant.saveAsNote { viewModel.open(Route.item(it)) } },
                        enabled = !state.searching,
                    ) { Text("Save answer as note") }
                }
            }
        }
    }
    state.cloud?.let { cloud ->
        item(key = "cloud") { CloudPanel(viewModel, cloud, answer.hits.associate { it.item.id to it.quote }) }
    }
    if (answer.summary.isNotEmpty()) {
        items(answer.summary, key = { "summary${it.item.id}" }) { part ->
            Panel(onClick = { viewModel.open(Route.item(part.item.id)) }) {
                Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                    Text(part.item.title, style = MaterialTheme.typography.titleSmall)
                    if (part.sentences.isEmpty()) Text("No readable text.", style = MaterialTheme.typography.bodySmall)
                    part.sentences.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }
        item(key = "sources") { SectionHeader("Sources") }
    }
    items(answer.hits, key = { "hit${it.item.id}" }) { hit ->
        Panel(onClick = { viewModel.openMatch(hit.item.id, hit.quote) }) {
            Column(Modifier.padding(Space.m)) {
                Text(hit.item.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(hit.why, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                hit.quote?.let { Text("“${it.trim()}”", style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis) }
                if (answer.summary.isEmpty()) {
                    TextButton(onClick = { assistant.summarize(hit.item.id) }) { Text("Summarise") }
                }
            }
        }
    }
    if (answer.total > answer.hits.size) {
        item(key = "more") { Text("Showing ${answer.hits.size} of ${answer.total}. Add a word or a date to narrow it.") }
    }
}

@Composable
private fun CloudPanel(viewModel: MainViewModel, cloud: CloudAnswer, quotes: Map<Long, String?>) {
    Panel(onClick = null) {
        Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text("From ${cloud.origin}. Check it against the sources.", style = MaterialTheme.typography.labelMedium)
            // Plain text only: nothing in a reply is a link or a command.
            Text(cloud.text, style = MaterialTheme.typography.bodyLarge)
            if (!cloud.enough) Text("The provider said the excerpts do not fully answer this.", style = MaterialTheme.typography.bodySmall)
            cloud.cited.forEach { source ->
                TextButton(onClick = { viewModel.openMatch(source.itemId, quotes[source.itemId]) }) {
                    Text("[${source.id}] ${source.label}", maxLines = 2)
                }
            }
        }
    }
}

/** Exactly what would be sent, to whom, before anything is. */
@Composable
private fun PreviewScreen(viewModel: MainViewModel, assistant: AssistantViewModel, state: AssistantState) {
    val preview = state.preview ?: return
    BackHandler(onBack = assistant::closePreview)
    TopBar("Review what is sent", onBack = assistant::closePreview)
    val (private, open) = preview.excerpts.partition(Excerpt::isPrivate)
    Page {
        item(key = "to") {
            Text("To ${preview.provider.label}, model ${preview.model.substringAfterLast('/')}", style = MaterialTheme.typography.titleSmall)
            Text("Question sent: ${preview.question}", style = MaterialTheme.typography.bodyMedium)
            Text(
                "Only the question and the ticked excerpts are sent, without history. Automatic removal of details misses things, " +
                    "so read them. The provider processes this text to answer; it is encrypted on the way, not end to end.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (preview.leftOut > 0) Text("${preview.leftOut} more item(s) are left out for length or lack of text.")
        }
        items(open, key = { it.id }) { ExcerptPanel(it, it.id in state.included, assistant) }
        if (private.isNotEmpty()) {
            item(key = "private") {
                SectionHeader("Private, not sent unless ticked")
                Text(
                    "A ticked excerpt is sent without its title, links or file names. The item stays private.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            items(private, key = { it.id }) { ExcerptPanel(it, it.id in state.included, assistant) }
        }
        item(key = "send") {
            state.cloudError?.let {
                Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { viewModel.open(Route.INTELLIGENCE) }) { Text("Intelligence settings") }
            }
            if (state.sending) {
                Loading()
                OutlinedButton(onClick = { assistant.cancelSending() }) { Text("Cancel") }
            } else {
                Button(onClick = assistant::send, enabled = preview.excerpts.any { it.id in state.included }) {
                    Text("Send to ${preview.provider.label}")
                }
            }
        }
    }
}

@Composable
private fun ExcerptPanel(excerpt: Excerpt, included: Boolean, assistant: AssistantViewModel) {
    Panel(onClick = null) {
        Column(Modifier.padding(Space.m)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = Space.xl * 2)
                    .toggleable(included, role = Role.Checkbox) { assistant.include(excerpt.id, it) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                Checkbox(included, null)
                // The title is shown to the owner only; it is not part of what is sent.
                Text("[${excerpt.id}] ${excerpt.label}", style = MaterialTheme.typography.titleSmall)
            }
            // Never shortened: what is ticked is what was read.
            Text(excerpt.text, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun Turn(viewModel: MainViewModel, assistant: AssistantViewModel, view: TurnView) {
    Panel(onClick = null) {
        Column(Modifier.padding(Space.m)) {
            Text(view.turn.question, style = MaterialTheme.typography.titleSmall)
            Text(view.turn.answer, style = MaterialTheme.typography.bodyMedium)
            Text("${view.turn.origin} · ${format(view.turn.createdAt)}", style = MaterialTheme.typography.bodySmall)
            view.sources.forEach { item ->
                TextButton(onClick = { viewModel.open(Route.item(item.id)) }) { Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
            TextButton(onClick = { assistant.deleteTurn(view.turn.id) }) { Text("Delete this answer") }
        }
    }
}

private fun LazyListScope.picks(viewModel: MainViewModel, assistant: AssistantViewModel, picks: List<Pick>) {
    if (picks.isEmpty()) return
    item(key = "picks") { SectionHeader("Worth another look") }
    items(picks, key = { "pick${it.id}" }) { PickRow(viewModel, assistant, it) }
}

@Composable
private fun PickRow(viewModel: MainViewModel, assistant: AssistantViewModel, pick: Pick) {
    Panel(onClick = { viewModel.open(Route.item(pick.id)) }) {
        Row(Modifier.padding(start = Space.m), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = Space.s)) {
                Text(pick.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    pick.reason.label + pick.day?.let { " · ${formatDay(it)}" }.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(
                onClick = {
                    assistant.dismissPick(pick.id) { undo -> viewModel.undoable.value = "Will not suggest it again." to undo }
                },
                modifier = Modifier.semantics { contentDescription = "Do not suggest ${pick.title} again" },
            ) { Text("Not again") }
        }
    }
}

/** On Home: nothing unless resurfacing is on, and then a few items. The Ask tab is one tap away. */
@Composable
fun AssistantEntry(viewModel: MainViewModel) {
    val assistant = assistantViewModel()
    val picks by assistant.picks.collectAsStateWithLifecycle()
    val recent by viewModel.recent.collectAsStateWithLifecycle()
    LaunchedEffect(recent.items) { assistant.refreshPicks() }
    if (picks.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        SectionHeader("Worth another look") { TextButton(onClick = { viewModel.tab(Route.ASSISTANT) }) { Text("Ask") } }
        picks.take(3).forEach { PickRow(viewModel, assistant, it) }
    }
}

@Composable
fun ResurfacingSettings() {
    val context = LocalContext.current
    val prefs = remember { ResurfacingPrefs(context) }
    var on by remember { mutableStateOf(prefs.on) }
    var weekly by remember { mutableStateOf(prefs.weekly) }
    var from by remember { mutableIntStateOf(prefs.quietFrom) }
    var to by remember { mutableIntStateOf(prefs.quietTo) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

    SectionHeader("Resurfacing")
    SwitchRow(
        "Suggest things to look at again",
        "Deadlines, unfinished and forgotten items on Home and Ask, and one in the daily briefing. Off stops all of it.",
        on,
    ) {
        on = it
        prefs.on = it
        Briefing.schedule(context)
    }
    if (!on) return
    SwitchRow("Weekly summary", "At most once a week, at the briefing time. It names items only while app lock is off.", weekly) {
        weekly = it
        prefs.weekly = it
        Briefing.schedule(context)
        if (it && Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    fun pick(current: Int, save: (Int) -> Unit) = TimePickerDialog(
        context,
        { _, hour, minute ->
            save(hour * 60 + minute)
            Briefing.schedule(context)
        },
        current / 60, current % 60, android.text.format.DateFormat.is24HourFormat(context),
    ).show()
    Text("Quiet hours for summaries. They also delay the daily briefing. Reminders you set are not affected.", style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        TextButton(onClick = { pick(from) { from = it; prefs.quietFrom = it } }) { Text("From ${formatMinutes(from)}") }
        TextButton(onClick = { pick(to) { to = it; prefs.quietTo = it } }) { Text("Until ${formatMinutes(to)}") }
    }
}

@Composable
private fun SwitchRow(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange).padding(vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked, onCheckedChange = null)
    }
}
