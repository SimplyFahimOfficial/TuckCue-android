package dev.tuckcue.app.ui

import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.App
import dev.tuckcue.app.analysis.MediaModels
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.analysis.neurons
import dev.tuckcue.app.network.Category
import dev.tuckcue.app.network.NetworkMode
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun modeText(mode: NetworkMode) = when (mode) {
    NetworkMode.OFFLINE -> "Offline" to "TuckCue makes no network requests."
    NetworkMode.LOCAL -> "Local analysis" to "Fetches the public pages of links you save. Nothing goes to AI."
    NetworkMode.CLOUD -> "Protected cloud" to
        "Also sends what you approve on a review screen (filtered text, a picture or a recording) to the one AI provider you choose."
}

/** What each provider does with what it receives, from its documentation as checked on 2026-12-31. */
private fun providerTerms(provider: ProviderId) = when (provider) {
    ProviderId.CLOUDFLARE ->
        "Cloudflare processes the text you send. Its Workers AI documentation says inputs and outputs are not kept after the " +
            "reply, not used for training, with legal and safety exceptions; request metadata is kept. Keep the account on the " +
            "Workers Free plan: it stops at 10,000 neurons a day. On a paid Workers plan, use beyond that is billed. Do not " +
            "route requests through AI Gateway logging."
    ProviderId.GROQ ->
        "Groq processes the text you send, in the United States. Its documentation says requests are not kept by default, " +
            "but may be logged for up to 30 days to fix problems or investigate abuse unless you turn on Zero Data Retention " +
            "in Data Controls. Turn it on there; TuckCue cannot check it. Stay on the Free plan: upgrading adds billing."
}

@Composable
fun IntelligenceScreen(viewModel: MainViewModel, online: OnlineViewModel) {
    TopBar("Intelligence", onBack = viewModel::back)
    val ready by online.ready.collectAsStateWithLifecycle()
    if (!ready) return Loading()
    val version by online.settingsVersion.collectAsStateWithLifecycle()
    val settings = online.online.settings
    // Read again whenever a setting changes.
    val state = remember(version) { Snapshot(version, settings.mode, settings.provider, settings.consent) }
    val provider = state.provider
    // Still unknown counts as not saved for the buttons, but the key fields wait.
    val known = hasKey(online, provider, version)
    val saved = known == true
    val usage by remember(provider) { online.usage(provider) }.collectAsStateWithLifecycle(null)
    val pending by online.pending.collectAsStateWithLifecycle(emptyList())
    val mediaViewModel = mediaViewModel()
    val mediaJobs by remember { mediaViewModel.jobs }.collectAsStateWithLifecycle(emptyList())
    var consenting by rememberSaveable { mutableStateOf(false) }
    var budgeting by rememberSaveable { mutableStateOf(false) }

    Page {
        item {
            SectionHeader("Mode")
            NetworkMode.entries.forEach { mode ->
                val (title, text) = modeText(mode)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(state.mode == mode, role = Role.RadioButton) { online.act { setMode(mode); null } }
                        .padding(vertical = Space.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s),
                ) {
                    RadioButton(state.mode == mode, onClick = null)
                    Column {
                        Text(title, style = MaterialTheme.typography.bodyLarge)
                        Text(text, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Toggle("Only on Wi-Fi or unmetered networks", null, settings.wifiOnly) { on -> online.act { setWifiOnly(on); null } }
            Toggle(
                "New bare links start as public",
                "A public link may be analysed automatically if you allow that below. Signed and private-looking links never start as public.",
                settings.publicLinks,
            ) { settings.publicLinks = it }
        }
        item {
            SectionHeader("AI provider")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                ProviderId.entries.forEach {
                    FilterChip(selected = provider == it, onClick = { settings.provider = it; online.act { kick(); null } }, label = { Text(it.label) })
                }
            }
            Text("Model", style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                provider.models.forEach { model ->
                    FilterChip(
                        selected = settings.model(provider) == model,
                        onClick = {
                            settings.setModel(provider, model)
                            settings.pause(provider, null)
                            online.act { kick(); null }
                        },
                        label = { Text(model.substringAfterLast('/')) },
                    )
                }
            }
            settings.paused(provider)?.let { Text("Paused: $it", color = MaterialTheme.colorScheme.error) }
            Text(providerTerms(provider), style = MaterialTheme.typography.bodySmall)
            Text(
                "Sending is encrypted, but this is not end-to-end encryption: the provider reads what you send to answer it.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        item(key = "credentials-${provider.name}") {
            SectionHeader("Credentials")
            if (known == null) {
                Loading()
            } else if (saved) {
                Text("A key is saved on this phone, encrypted. It is never shown again or backed up.")
                TextButton(onClick = { online.act { removeCredentials(provider); "Key removed." } }) { Text("Remove credentials") }
            } else {
                CredentialFields(online, provider)
            }
            OutlinedButton(onClick = { online.act { ai.test() } }, enabled = saved && state.mode == NetworkMode.CLOUD) {
                Text("Test with a synthetic sentence")
            }
            if (state.mode != NetworkMode.CLOUD) Text("Testing needs Protected cloud mode.", style = MaterialTheme.typography.bodySmall)
        }
        item {
            SectionHeader("Automatic analysis")
            val on = state.consent == provider
            Toggle(
                "Analyse new public pages automatically",
                "Only links saved from now on, marked public, in the categories below. Your notes are never included, " +
                    "and pages with IDs, card, account or key numbers are skipped.",
                on,
                enabled = on || saved && state.mode == NetworkMode.CLOUD,
            ) { wanted -> if (wanted) consenting = true else online.act { revoke(); "Consent withdrawn. Waiting requests were cancelled." } }
            Category.entries.forEach { category ->
                val chosen = category in settings.categories
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(chosen, role = Role.Checkbox) {
                        settings.categories = if (it) settings.categories + category else settings.categories - category
                    },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s),
                ) {
                    Checkbox(chosen, null)
                    Text(category.label)
                }
            }
            Text(
                state.consent?.let { "You allowed automatic analysis by ${it.label}." } ?: "Automatic analysis is off.",
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = { online.act { revoke(); "Consent withdrawn and waiting requests cancelled." } }) { Text("Revoke consent") }
        }
        item {
            SectionHeader("Usage today")
            val requests = usage?.requests ?: 0
            val tokens = usage?.let { it.inputTokens + it.outputTokens } ?: 0
            Text("Requests: $requests of ${settings.requestBudget(provider)}")
            Text("Tokens: $tokens of ${settings.tokenBudget(provider)}")
            Text("Audio sent: ${((usage?.audioSeconds ?: 0) + 59) / 60} of ${settings.audioMinutes} minutes")
            if (provider == ProviderId.CLOUDFLARE) {
                val used = neurons(settings.model(provider), usage?.inputTokens ?: 0, usage?.outputTokens ?: 0)
                Text("About ${used + MediaModels.audioNeurons(usage?.audioSeconds ?: 0)} of the 10,000 free neurons")
            }
            Text(
                "These are TuckCue's own counts and limits, reset at 00:00 UTC. The provider's remaining quota is not known: " +
                    "other apps on the account use it too.",
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = { budgeting = true }) { Text("Change daily budget") }
        }
        item { SectionHeader("Waiting requests") }
        items(mediaJobs.size, key = { "media${mediaJobs[it].itemId}" }) { index ->
            MediaJobPanel(mediaJobs[index])
            TextButton(onClick = { viewModel.open(Route.item(mediaJobs[index].itemId)) }) { Text("Open the item") }
        }
        if (pending.isEmpty() && mediaJobs.isEmpty()) {
            item { Text("Nothing is waiting.", style = MaterialTheme.typography.bodySmall) }
        } else {
            items(pending.size, key = { "pending${pending[it].itemId}" }) { index ->
                val request = pending[index]
                Panel(onClick = { viewModel.open(Route.item(request.itemId)) }) {
                    Column(Modifier.padding(Space.m)) {
                        Text(request.title, maxLines = 2)
                        Text(
                            (if (request.auto) "Automatic · " else "Approved · ") + request.note.ifEmpty { "Queued." },
                            style = MaterialTheme.typography.bodySmall,
                        )
                        TextButton(onClick = { online.act { ai.cancel(request.itemId, request.requestId); "Cancelled." } }) { Text("Cancel") }
                    }
                }
            }
            item { TextButton(onClick = { online.act { clearPending(); "Waiting requests cleared." } }) { Text("Clear pending requests") } }
        }
        item {
            SectionHeader("Links")
            TextButton(onClick = { viewModel.open(Route.IMPORT) }) { Text("Import links or bookmarks") }
        }
    }

    if (consenting) {
        ConfirmDialog(
            "Send public pages to ${provider.label}?",
            "The title, description and text of newly saved public links in your chosen categories will be sent to " +
                "${provider.label} without asking each time. Turn this off or revoke consent at any time.",
            "Allow",
            onDismiss = { consenting = false },
        ) {
            settings.allowAutomatic(provider, System.currentTimeMillis())
        }
    }
    if (budgeting) BudgetDialog(online, provider) { budgeting = false }
}

/** [version] makes every change a different value, so the whole list is redrawn. */
private data class Snapshot(val version: Int, val mode: NetworkMode, val provider: ProviderId, val consent: ProviderId?)

@Composable
private fun Toggle(title: String, text: String?, on: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            text?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        Switch(on, onCheckedChange = null, enabled = enabled)
    }
}

/** What is typed here is held only in memory, never in saved state, and screenshots are blocked meanwhile. */
@Composable
private fun CredentialFields(online: OnlineViewModel, provider: ProviderId) {
    var account by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    val activity = LocalActivity.current
    val lockOn = (activity?.application as? App)?.lock?.enabled == true
    val typing = key.isNotEmpty() || account.isNotEmpty()
    DisposableEffect(typing) {
        if (typing) activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (typing && !lockOn) activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
    val keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false)
    if (provider == ProviderId.CLOUDFLARE) {
        OutlinedTextField(
            account, { account = it }, label = { Text("Cloudflare account ID") }, singleLine = true,
            keyboardOptions = keyboard, modifier = Modifier.fillMaxWidth(),
        )
    }
    OutlinedTextField(
        key, { key = it },
        label = { Text(if (provider == ProviderId.CLOUDFLARE) "Workers AI API token" else "Groq API key") },
        singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = keyboard,
        modifier = Modifier.fillMaxWidth(),
    )
    Button(
        enabled = key.isNotBlank(),
        onClick = {
            val problem = online.online.credentials.put(provider, account, key)
            if (problem == null) {
                account = ""
                key = ""
                online.online.settings.pause(provider, null)
                online.act { kick(); "Key saved, encrypted on this phone." }
            } else {
                online.act { problem }
            }
        },
    ) { Text("Save key") }
}

@Composable
private fun BudgetDialog(online: OnlineViewModel, provider: ProviderId, onDismiss: () -> Unit) {
    val settings = online.online.settings
    var requests by rememberSaveable { mutableStateOf(settings.requestBudget(provider).toString()) }
    var tokens by rememberSaveable { mutableStateOf(settings.tokenBudget(provider).toString()) }
    var minutes by rememberSaveable { mutableStateOf(settings.audioMinutes.toString()) }
    val numbers = KeyboardOptions(keyboardType = KeyboardType.Number)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Daily budget") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Text("Automatic analysis uses at most 80% of each.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(requests, { requests = it.filter(Char::isDigit).take(5) }, label = { Text("Requests") }, keyboardOptions = numbers)
                OutlinedTextField(tokens, { tokens = it.filter(Char::isDigit).take(8) }, label = { Text("Tokens") }, keyboardOptions = numbers)
                OutlinedTextField(
                    minutes, { minutes = it.filter(Char::isDigit).take(3) },
                    label = { Text("Minutes of audio (all providers, up to 480)") }, keyboardOptions = numbers,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = requests.isNotEmpty() && tokens.isNotEmpty() && minutes.isNotEmpty(),
                onClick = {
                    settings.setBudget(provider, requests.toInt(), tokens.toInt())
                    settings.audioMinutes = minutes.toInt()
                    online.act { ai.budgetChanged(); media.budgetChanged(); kick(); null }
                    onDismiss()
                },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Whether a key is saved, or null while that is read: it decrypts the key, too slow for composition. */
@Composable
fun hasKey(online: OnlineViewModel, provider: ProviderId, version: Int): Boolean? {
    val read by produceState<Pair<ProviderId, Boolean>?>(null, provider, version) {
        value = withContext(Dispatchers.IO) { provider to online.online.credentials.has(provider) }
    }
    return read?.takeIf { it.first == provider }?.second
}
