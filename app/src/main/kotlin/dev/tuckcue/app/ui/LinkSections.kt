package dev.tuckcue.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.App
import dev.tuckcue.app.analysis.AiExtraction
import dev.tuckcue.app.analysis.AiFact
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.sources.Recipe
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.AiResult
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.LinkState
import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.time.LocalTime
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.semantics.Role

fun linkStateLabel(state: LinkState?) = when (state) {
    null, LinkState.LINK_ONLY -> "link only"
    LinkState.AWAITING -> "awaiting retrieval"
    LinkState.METADATA -> "details available"
    LinkState.ARTICLE -> "article saved"
    LinkState.PARTIAL -> "partly saved"
    LinkState.AUTH_REQUIRED -> "needs sign-in"
    LinkState.UNSUPPORTED -> "unsupported source"
    LinkState.FAILED -> "retrieval failed"
    LinkState.OFFLINE_PENDING -> "offline, will retry"
}

fun recipeOf(source: Source?): Recipe? = source?.recipe?.takeIf { it.isNotEmpty() }
    ?.let { runCatching { Json.decodeFromString(Recipe.serializer(), it) }.getOrNull() }

/** Opens a link in the owner's browser, only when tapped. */
fun openLink(context: Context, url: String) {
    val uri = Uri.parse(url)
    if (uri.scheme?.lowercase() !in setOf("http", "https")) return
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
}

/** The rich card for a saved link: what was retrieved, what is missing and what can be done. */
@Composable
fun LinkSection(viewModel: MainViewModel, online: OnlineViewModel, item: Item) {
    val source by remember(item.id) { online.source(item.id) }.collectAsStateWithLifecycle(null)
    val version by online.settingsVersion.collectAsStateWithLifecycle()
    val ready by online.ready.collectAsStateWithLifecycle()
    // Notes can hold links too; only a saved link has a page of its own.
    val url = item.sourceUrl?.takeIf { item.kind == Kind.URL } ?: return
    if (!ready) return
    val context = LocalContext.current
    val mode = remember(version) { online.online.settings.mode }
    // A private folder or collection makes the link private too. Null until that is known.
    val private by produceState<Boolean?>(null, item) {
        val repository = (context.applicationContext as App).repository
        value = repository.privacyToSend(item) == Privacy.PRIVATE
    }
    val current = source
    var removing by rememberSaveable(item.id) { mutableStateOf(false) }
    if (removing) {
        ConfirmDialog(
            "Remove downloaded content?", "The saved page text, details and picture are removed. The link stays.", "Remove",
            onDismiss = { removing = false },
        ) { online.removeContent(item.id) }
    }
    Panel(onClick = null, Modifier.animateContentSize()) {
        current?.imageFile?.let { PagePicture(it) }
        Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            val host = Uri.parse(current?.finalUrl?.ifEmpty { null } ?: url).host.orEmpty()
            Text(
                listOf(current?.siteName.orEmpty(), host).filter { it.isNotEmpty() }.distinct().joinToString(" · "),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            current?.title?.takeIf { it.isNotEmpty() }?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
            current?.description?.takeIf { it.isNotEmpty() }?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
            val facts = listOfNotNull(
                current?.author?.takeIf { it.isNotEmpty() },
                current?.published?.takeIf { it.isNotEmpty() }?.take(10),
                current?.readingMinutes?.takeIf { it > 0 }?.let { "$it min read" },
            )
            if (facts.isNotEmpty()) Text(facts.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
            val state = current?.state ?: LinkState.LINK_ONLY
            Text(
                linkStateLabel(state).replaceFirstChar { it.uppercase() } +
                    current?.note?.takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = if (state == LinkState.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (current?.pending == true && current.state != LinkState.OFFLINE_PENDING) LinearProgressIndicator(Modifier.fillMaxWidth())
            when {
                mode == NetworkMode.OFFLINE -> Text("Offline mode: nothing is fetched.", style = MaterialTheme.typography.bodySmall)
                private == true -> Text("Private: this link is not fetched.", style = MaterialTheme.typography.bodySmall)
            }
            if (item.deletedAt == null) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    if (current != null && (current.article.isNotEmpty() || current.recipe.isNotEmpty())) {
                        OutlinedButton(onClick = { online.highlight = null; viewModel.open(Route.reader(item.id)) }) { Text("Read offline") }
                    }
                    if (mode != NetworkMode.OFFLINE && private == false && current?.pending != true) {
                        TextButton(onClick = { online.retrieve(item.id) }) {
                            Text(
                                when {
                                    current?.hasContent == true -> "Refresh"
                                    current == null || current.state == LinkState.LINK_ONLY -> "Retrieve page"
                                    else -> "Retry"
                                },
                            )
                        }
                    }
                    TextButton(onClick = { openLink(context, url) }) { Text("Open original") }
                    if (current?.hasContent == true) {
                        TextButton(onClick = { removing = true }) { Text("Remove downloaded content") }
                    }
                    if (mode == NetworkMode.OFFLINE) {
                        TextButton(onClick = { viewModel.open(Route.INTELLIGENCE) }) { Text("Network settings") }
                    }
                }
            }
        }
    }
    recipeOf(current)?.let { RecipeView(it) }
}

@Composable
private fun PagePicture(file: String) {
    val store = (LocalContext.current.applicationContext as App).repository.attachments
    val bitmap by produceState<android.graphics.Bitmap?>(null, file) {
        value = withContext(Dispatchers.IO) {
            runCatching { store.read(file).use { it.readBytes() }.let { BitmapFactory.decodeByteArray(it, 0, it.size) } }.getOrNull()
        }
    }
    bitmap?.let {
        // Decorative: the title below says what the page is.
        Image(it.asImageBitmap(), null, Modifier.fillMaxWidth().aspectRatio(16f / 9f), contentScale = ContentScale.Crop)
    }
}

@Composable
fun RecipeView(recipe: Recipe) {
    SectionHeader("Recipe")
    Panel(onClick = null) {
        Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            val summary = listOfNotNull(
                recipe.servings.takeIf { it.isNotEmpty() }?.let { "Serves $it" },
                recipe.minutes.takeIf { it > 0 }?.let { "$it minutes" },
            )
            if (summary.isNotEmpty()) Text(summary.joinToString(" · "), style = MaterialTheme.typography.labelLarge)
            if (recipe.ingredients.isNotEmpty()) {
                Text("Ingredients", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                recipe.ingredients.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium) }
            }
            if (recipe.steps.isNotEmpty()) {
                Text("Method", Modifier.padding(top = Space.s).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                recipe.steps.forEachIndexed { index, step -> Text("${index + 1}. $step", style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }
}

private val FACT_GROUPS = listOf(
    "task" to "Suggested tasks", "reminder" to "Suggested reminders", "deadline" to "Deadlines", "date" to "Dates",
    "amount" to "Amounts", "product" to "Products", "ingredient" to "Ingredients", "step" to "Steps",
    "person" to "People", "organization" to "Organizations", "place" to "Places",
)

/** The AI part of an item: what is waiting, what came back, where it came from and what can be done. */
@Composable
fun AiSection(viewModel: MainViewModel, online: OnlineViewModel, item: Item, reader: Boolean) {
    val ready by online.ready.collectAsStateWithLifecycle()
    if (!ready || item.captureStatus != CaptureStatus.SAVED || item.deletedAt != null) return
    val result by remember(item.id) { online.result(item.id) }.collectAsStateWithLifecycle(null)
    val job by remember(item.id) { online.job(item.id) }.collectAsStateWithLifecycle(null)
    val version by online.settingsVersion.collectAsStateWithLifecycle()
    val mode = remember(version) { online.online.settings.mode }
    var menu by remember { mutableStateOf(false) }
    var removing by rememberSaveable(item.id) { mutableStateOf(false) }
    if (removing) {
        ConfirmDialog(
            "Remove AI results?", "The AI summary and details are removed. The item and any earlier results stay.", "Remove",
            onDismiss = { removing = false },
        ) { online.act { ai.removeResult(item.id); null } }
    }

    SectionHeader("Intelligence") {
        Box {
            TextButton(onClick = { menu = true }) { Text("AI options") }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem({ Text("Analyse with AI…") }, onClick = { menu = false; viewModel.open(Route.analyse(item.id)) })
                job?.let { waiting ->
                    DropdownMenuItem(
                        { Text("Cancel pending request") },
                        onClick = { menu = false; online.act { ai.cancel(item.id, waiting.requestId); "Cancelled." } },
                    )
                }
                if (result != null) {
                    DropdownMenuItem({ Text("Remove AI results") }, onClick = { menu = false; removing = true })
                }
                DropdownMenuItem({ Text("Intelligence settings") }, onClick = { menu = false; viewModel.open(Route.INTELLIGENCE) })
            }
        }
    }
    job?.let { waiting ->
        val provider = ProviderId.entries.find { it.name == waiting.provider }?.label ?: waiting.provider
        Panel(onClick = null) {
            Column(Modifier.padding(Space.m)) {
                Text(if (waiting.auto) "Automatic analysis by $provider" else "Analysis by $provider", style = MaterialTheme.typography.titleSmall)
                Text(waiting.note.ifEmpty { "Queued." }, style = MaterialTheme.typography.bodySmall)
                if (waiting.nextAttemptAt != Long.MAX_VALUE) LinearProgressIndicator(Modifier.fillMaxWidth())
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    TextButton(onClick = {
                        online.act { if (ai.retry(item.id, waiting.requestId)) kick().let { null } else "This request is no longer waiting." }
                    }) { Text("Retry now") }
                    TextButton(onClick = { online.act { ai.cancel(item.id, waiting.requestId); "Cancelled." } }) { Text("Cancel") }
                }
            }
        }
    }
    val stored = result
    val extraction = remember(stored?.json) { stored?.let(online::extraction) }
    if (stored != null && extraction != null) {
        AiResultView(viewModel, online, item, stored, extraction, reader)
    } else if (job == null) {
        Text(
            if (mode == NetworkMode.CLOUD) "Nothing has been sent. Choose Analyse with AI to review what would go."
            else "Cloud AI is off. The item stays on this phone.",
            style = MaterialTheme.typography.bodySmall,
        )
        if (mode == NetworkMode.CLOUD) {
            OutlinedButton(onClick = { viewModel.open(Route.analyse(item.id)) }) { Text("Analyse with AI…") }
        }
    }
    PastResults(online, item.id)
}

/** Replies that a newer one replaced, each with who made it and when, until the owner deletes it. */
@Composable
private fun PastResults(online: OnlineViewModel, itemId: Long) {
    val past by remember(itemId) { online.history(itemId) }.collectAsStateWithLifecycle(emptyList())
    var open by rememberSaveable(itemId) { mutableStateOf(false) }
    var deleting by rememberSaveable(itemId) { mutableStateOf<Long?>(null) }
    if (past.isEmpty()) return
    deleting?.let { id ->
        ConfirmDialog("Delete this earlier result?", "It cannot be brought back.", "Delete", onDismiss = { deleting = null }) {
            online.deletePast(id)
        }
    }
    TextButton(onClick = { open = !open }) { Text(if (open) "Hide earlier results" else "Earlier results (${past.size})") }
    if (!open) return
    past.forEach { result ->
        val provider = ProviderId.entries.find { it.name == result.provider }?.label ?: result.provider
        val extraction = remember(result.json) { online.extraction(result.json) }
        Panel(onClick = null) {
            Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                Text(
                    "$provider · ${result.model.substringAfterLast('/')} · ${format(result.createdAt)}",
                    style = MaterialTheme.typography.labelMedium,
                )
                Text(
                    extraction?.let { listOfNotNull(it.shortSummary, it.detailedSummary).joinToString("\n\n") }.orEmpty()
                        .ifEmpty { "No summary in this result." },
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(onClick = { deleting = result.id }) { Text("Delete") }
            }
        }
    }
}

@Composable
private fun AiResultView(
    viewModel: MainViewModel,
    online: OnlineViewModel,
    item: Item,
    result: AiResult,
    extraction: AiExtraction,
    reader: Boolean,
) {
    var expanded by rememberSaveable(item.id) { mutableStateOf(false) }
    val provider = ProviderId.entries.find { it.name == result.provider }?.label ?: result.provider
    Panel(onClick = null, Modifier.animateContentSize()) {
        Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text(
                "AI summary · $provider · ${result.model.substringAfterLast('/')} · ${format(result.createdAt)}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            val notes = listOfNotNull(
                "Made automatically from the public page.".takeIf { result.auto },
                "Made from the redacted excerpt you approved.".takeIf { result.excerpt },
                "Only the start of the content was sent.".takeIf { result.truncated },
                "Made before the latest edit.".takeIf { result.revision != item.revision },
                "Check it against the source.",
            )
            Text(notes.joinToString(" "), style = MaterialTheme.typography.bodySmall)
            extraction.shortSummary?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
            extraction.title?.takeIf { it != item.title }?.let { title ->
                Text("Suggested title: $title", style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = { online.useTitle(item.id, title) }) { Text("Use this title") }
            }
            if (extraction.tags.isNotEmpty()) {
                Text("Suggested tags: ${extraction.tags.joinToString()}", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { online.addTags(item.id, extraction.tags) }) { Text("Add these tags") }
            }
            TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "Show less" else "Show details (${extraction.facts.size})")
            }
            if (expanded) Details(viewModel, online, item, extraction, reader)
        }
    }
}

@Composable
private fun Details(viewModel: MainViewModel, online: OnlineViewModel, item: Item, extraction: AiExtraction, reader: Boolean) {
    extraction.detailedSummary?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
    listOfNotNull(
        extraction.category?.let { "Category: $it" },
        extraction.language?.let { "Language: $it" },
    ).takeIf { it.isNotEmpty() }?.let { Text(it.joinToString(" · "), style = MaterialTheme.typography.bodySmall) }
    val points = extraction.facts.filter { it.type == "keypoint" }
    if (points.isNotEmpty()) {
        Text("Key points", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        points.forEach { Fact(viewModel, online, item, it, reader) }
    }
    for ((type, label) in FACT_GROUPS) {
        val facts = extraction.facts.filter { it.type == type }
        if (facts.isEmpty()) continue
        Text(label, Modifier.padding(top = Space.s).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        facts.forEach { Fact(viewModel, online, item, it, reader) }
    }
    if (extraction.unresolved.isNotEmpty()) {
        Text("Uncertain or unresolved", Modifier.padding(top = Space.s).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        extraction.unresolved.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium) }
    }
    if (extraction.dropped > 0) {
        Text(
            "${extraction.dropped} detail(s) without matching words in the source were left out.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** A detail with its supporting words one tap away, and for tasks, actions the owner confirms. */
@Composable
private fun Fact(viewModel: MainViewModel, online: OnlineViewModel, item: Item, fact: AiFact, reader: Boolean) {
    var open by rememberSaveable(fact) { mutableStateOf(false) }
    val context = LocalContext.current
    val extra = listOfNotNull(
        fact.value?.let { listOfNotNull(fact.currency, it).joinToString(" ") },
        fact.date?.let { runCatching { formatDay(LocalDate.parse(it).toEpochDay()) }.getOrNull() },
        fact.time,
    ).joinToString(" · ")
    Column(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(onClickLabel = "Show source words", role = Role.Button) { open = !open }.padding(vertical = Space.xs),
    ) {
        Text(fact.text + if (extra.isEmpty()) "" else " — $extra", style = MaterialTheme.typography.bodyMedium)
        if (open) {
            Text("“${fact.quote}”", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (reader) {
                TextButton(onClick = { online.highlight = fact.quote; viewModel.open(Route.reader(item.id)) }) { Text("Show in source") }
            }
        }
    }
    if (fact.type == "task" || fact.type == "reminder" || fact.type == "deadline") {
        // Asked for at the first reminder. A denial still keeps the reminder listed.
        // Saveable: the permission dialog can outlive this activity.
        var pending by rememberSaveable { mutableStateOf<java.time.LocalDateTime?>(null) }
        val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            pending?.let { viewModel.remind(item.id, fact.text, it, Recurrence.NONE) }
            pending = null
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            TextButton(onClick = { online.addTask(item.id, fact) }) { Text("Add task") }
            TextButton(
                onClick = {
                    val date = fact.date?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                    val time = fact.time?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
                    // Both pickers must be completed; nothing is scheduled from a suggestion alone.
                    pickDateTime(context, date, time) { at ->
                        if (Build.VERSION.SDK_INT >= 33 &&
                            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        ) {
                            pending = at
                            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            viewModel.remind(item.id, fact.text, at, Recurrence.NONE)
                        }
                    }
                },
            ) { Text("Set reminder") }
        }
    }
}
