package dev.tuckcue.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.analysis.Draft as OutgoingDraft
import dev.tuckcue.app.analysis.Outgoing
import dev.tuckcue.app.network.NetworkMode

/** Exactly what would be sent, to whom, before anything is. */
@Composable
fun AnalyseScreen(viewModel: MainViewModel, online: OnlineViewModel, id: Long) {
    TopBar("Review what is sent", onBack = viewModel::back)
    val ready by online.ready.collectAsStateWithLifecycle()
    if (!ready) return Loading()
    val version by online.settingsVersion.collectAsStateWithLifecycle()
    val item by remember(id) { online.item(id) }.collectAsStateWithLifecycle(null)
    var notes by rememberSaveable { mutableStateOf(false) }
    var redact by rememberSaveable { mutableStateOf(true) }
    var reviewed by rememberSaveable { mutableStateOf(false) }
    var draft by remember { mutableStateOf<OutgoingDraft?>(null) }
    var text by rememberSaveable { mutableStateOf("") }
    // What the text field was last filled from, so rotation does not undo the owner's edits.
    var filled by rememberSaveable { mutableStateOf("") }
    var empty by remember { mutableStateOf(false) }

    LaunchedEffect(id, notes, redact, version, item?.revision, item?.privacy) {
        // Until the item has loaded, a restored screen must not refill the text the owner had edited.
        if (item == null) return@LaunchedEffect
        val next = online.online.ai.draft(id, notes, redact)
        draft = next
        empty = next == null
        val key = "$id/$notes/$redact/${item?.revision}/${next?.excerpt}"
        if (next != null && key != filled) {
            filled = key
            text = next.text
            reviewed = false
        }
    }
    val current = draft
    // A link's own notes are offered even when nothing else can be sent, also for a private link.
    val hasNotes = item?.let { it.kind == dev.tuckcue.app.storage.Kind.URL && it.body.isNotBlank() && it.body != it.sourceUrl } == true
    if (current == null) {
        if (!empty) return Loading()
        EmptyState(dev.tuckcue.app.R.drawable.ic_note, "Nothing to send", "This item has no text to analyse yet.")
        if (hasNotes) Box(Modifier.padding(horizontal = Space.m)) { Check("Include my notes on this link", notes) { notes = it } }
        return
    }
    val settings = online.online.settings
    val mode = remember(version) { settings.mode }
    val hasKey = hasKey(online, current.provider, version)

    Page {
        item {
            Text("To ${current.provider.label}, model ${current.model.substringAfterLast('/')}", style = MaterialTheme.typography.titleSmall)
            val tokens = Outgoing.tokens(text)
            Text("About $tokens tokens of content.", style = MaterialTheme.typography.bodySmall)
            if (tokens > Outgoing.MAX_CONTENT_TOKENS) {
                Text(
                    "Too long to send. Shorten it to about ${Outgoing.MAX_CONTENT_TOKENS} tokens; nothing is cut without you seeing it.",
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (current.found.isNotEmpty()) {
                Text(
                    "Removed or trimmed before showing: " + current.found.entries.joinToString { "${it.value} ${it.key}" } + ".",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Text("Automatic removal misses things. Read the text before sending.", style = MaterialTheme.typography.bodySmall)
            if (current.truncated) {
                Text(
                    "Too long for one request: the text below is the first ${current.text.length} of ${current.total} " +
                        "characters (${current.text.length * 100L / current.total}%). The rest is not analysed.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (current.excerpt) {
                Panel(onClick = null) {
                    Text(
                        "This item is private. Only the text below is sent, as a separate excerpt without its title, links or " +
                            "file names. The item stays private.",
                        Modifier.padding(Space.m),
                    )
                }
            } else {
                Check("Remove detected details", redact) { redact = it }
            }
            if (hasNotes) Check("Include my notes on this link", notes) { notes = it }
        }
        item {
            OutlinedTextField(
                text,
                {
                    text = it.take(60_000)
                    reviewed = false
                },
                label = { Text("Text that will be sent") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp),
            )
        }
        item {
            Text(
                "The provider processes this text to answer. It is encrypted on the way, not end to end.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (current.excerpt) Check("I have read every line and want to send this excerpt", reviewed) { reviewed = it }
            if (mode != NetworkMode.CLOUD || hasKey == false) {
                Text(
                    if (mode != NetworkMode.CLOUD) "Protected cloud is off." else "No key is saved for ${current.provider.label}.",
                    color = MaterialTheme.colorScheme.error,
                )
                TextButton(onClick = { viewModel.open(Route.INTELLIGENCE) }) { Text("Intelligence settings") }
            }
            Button(
                enabled = mode == NetworkMode.CLOUD && hasKey == true && text.isNotBlank() && (!current.excerpt || reviewed) &&
                    Outgoing.tokens(text) <= Outgoing.MAX_CONTENT_TOKENS,
                onClick = {
                    val sending = text
                    val truncated = current.truncated
                    online.act {
                        val refused = ai.approve(id, sending, reviewed, truncated)
                        if (refused == null) {
                            kick()
                            viewModel.back()
                            "Queued for ${current.provider.label}."
                        } else {
                            refused
                        }
                    }
                },
            ) { Text("Send to ${current.provider.label}") }
        }
    }
}

@Composable
private fun Check(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        Checkbox(checked, null)
        Text(label)
    }
}
