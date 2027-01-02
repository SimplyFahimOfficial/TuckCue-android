package dev.tuckcue.app.capture

import android.app.Application
import dev.tuckcue.app.ui.iconFor
import dev.tuckcue.app.ui.folderPath
import dev.tuckcue.app.ui.Space
import dev.tuckcue.app.storage.Folder
import dev.tuckcue.app.storage.ItemCollection
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import dev.tuckcue.app.analysis.AnalysisWorker
import dev.tuckcue.app.R
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.res.painterResource
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Button
import androidx.compose.material3.AssistChip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.AnimatedVisibility
import android.view.WindowManager
import android.view.Gravity
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.App
import dev.tuckcue.app.BuildConfig
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.ui.TuckCueTheme
import dev.tuckcue.app.ui.statusLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ShareState(
    val total: Int = 0,
    val results: List<Saved> = emptyList(),
    val done: Boolean = false,
    val private: Boolean = false,
    /** Every stream is open, so closing the sheet can no longer lose access to a file. */
    val opened: Boolean = false,
    val problem: String? = null,
    val folderId: Long? = null,
    val collectionId: Long? = null,
    val note: String = "",
    val retrying: Boolean = false,
)

/** Runs the import in the application scope so dismissing the sheet never cancels a copy. */
class ShareViewModel @JvmOverloads constructor(
    application: Application,
    /** Outlives the sheet; a test passes its own to control the order writes run in. */
    private val scope: CoroutineScope = (application as App).scope,
) : AndroidViewModel(application) {
    private val app = application as App
    private var importing: Job? = null
    val state = MutableStateFlow(ShareState())
    private var started = false
    @Volatile private var shown = false
    private val holding = Mutex()

    /** What was shared, for trying a failed file again while this sheet still holds the grant. */
    private var shared: SharePayload? = null

    /** The record of the files that arrived together, if there was more than one. */
    private var batch: Long? = null

    fun start(payload: SharePayload) {
        if (started) return
        started = true
        shared = payload
        if (payload.isEmpty) {
            state.value = ShareState(done = true, problem = "There is nothing TuckCue can save from this share.")
            return
        }
        // With no files there is no grant to protect, so the sheet may close at once.
        state.value = ShareState(total = maxOf(payload.uris.size, 1), opened = payload.uris.isEmpty())
        importing = scope.launch {
            try {
                app.ready.await()
                if (payload.uris.isEmpty()) {
                    add(app.importer.saveText(payload.text!!, payload.subject))
                } else {
                    app.importer.importUris(
                        payload.uris, payload.mime, payload.text ?: payload.subject,
                        onOpened = { state.update { it.copy(opened = true) } }, onSaved = ::add,
                    )
                    // The files are saved whether or not this record of them can be.
                    if (payload.uris.size > 1) batch = runCatching { app.importer.group(state.value.results) }.getOrNull()
                }
                val problems = listOfNotNull(
                    payload.rejected.takeIf { it > 0 }?.let { "$it item(s) were refused." },
                    "Only the first ${SharePayload.MAX_TEXT} characters of the text were kept.".takeIf { payload.truncated },
                )
                state.update { it.copy(done = true, problem = problems.joinToString(" ").ifEmpty { null }) }
            } catch (e: CancellationException) {
                state.update { it.copy(done = true, opened = true, problem = "Stopped. Share it again to retry.") }
                throw e
            } catch (e: Exception) {
                state.update { it.copy(done = true, problem = "Not saved (${e.javaClass.simpleName}). Try sharing again.") }
            }
        }
    }

    /** Tries the failed file at [index] again, then applies what the sheet's switches and chips say to it. */
    fun retry(index: Int) {
        val payload = shared ?: return
        val uri = payload.uris.getOrNull(index) ?: return
        val failed = state.value.results.getOrNull(index)?.takeIf { it.item.captureStatus == CaptureStatus.FAILED } ?: return
        if (!state.value.done || state.value.retrying) return
        state.update { it.copy(retrying = true) }
        change {
            try {
                val saved = app.importer.retry(uri, payload.mime, payload.text ?: payload.subject, failed, batch)
                state.update { it.copy(results = it.results.toMutableList().apply { set(index, saved) }) }
                state.value.let {
                    if (it.private) setPrivate(true)
                    it.folderId?.let(::setFolder)
                    it.collectionId?.let(::setCollection)
                }
            } finally {
                state.update { it.copy(retrying = false) }
            }
        }
    }

    /** Gives up on apps that are not answering. */
    fun stop() {
        importing?.cancel()
    }

    private fun add(saved: Saved) {
        state.update { it.copy(results = it.results + saved) }
        if (shown) holdLinks()
    }

    /** Nothing is requested for a saved link while its Private switch is on screen. */
    fun shown(shown: Boolean) {
        this.shown = shown
        if (state.value.results.isNotEmpty()) holdLinks()
    }

    /** Applies whatever [shown] says when it runs, so a late run cannot undo a later one. */
    private fun holdLinks() = change {
        holding.withLock {
            val ids = state.value.results.map { it.item.id }
            if (shown) {
                app.online.retriever.hold(ids)
            } else {
                app.online.retriever.release(ids)
                app.online.kick()
            }
        }
    }

    /** Applies to duplicates too; switching off restores what each item had when this sheet saved it. */
    fun setPrivate(private: Boolean) {
        state.update { it.copy(private = private) }
        val results = state.value.results
        // Recorded now, in tap order; the writes below may run in any order.
        results.forEach { app.repository.choosePrivacy(it.item.id, if (private) Privacy.PRIVATE else it.item.privacy) }
        change { results.forEach { app.repository.writePrivacy(it.item.id) } }
    }

    val folders = MutableStateFlow<List<Folder>>(emptyList())
    val collections = MutableStateFlow<List<ItemCollection>>(emptyList())

    fun loadPlaces() = change {
        app.ready.await()
        folders.value = app.repository.library.folders()
        collections.value = app.repository.library.collections()
    }

    private val collecting = Mutex()

    /** The collections this sheet itself added items to, so changing the choice takes out only those. */
    private val joined = HashSet<Pair<Long, Long>>()

    /** Puts everything this sheet saved into one collection; null takes it out again. */
    fun setCollection(collectionId: Long?) {
        state.update { it.copy(collectionId = collectionId) }
        // As with folders: a duplicate was filed by the owner already, and may be private through it.
        val ids = state.value.results.filterNot { it.duplicate }.map { it.item.id }
        change {
            collecting.withLock {
                // The latest choice, whatever order these writes run in.
                val wanted = state.value.collectionId
                joined.filter { it.first != wanted }.forEach { app.repository.library.leave(it.first, it.second) }
                joined.removeAll { it.first != wanted }
                if (wanted != null) {
                    ids.forEach {
                        app.repository.library.join(wanted, it)
                        joined.add(wanted to it)
                    }
                }
                app.repository.dropChangedJobs()
            }
        }
    }

    /** Files everything this sheet saved; null takes it out again. */
    fun setFolder(folderId: Long?) {
        state.update { it.copy(folderId = folderId) }
        // Duplicates are items the owner already filed; moving them could strip a private folder.
        val results = state.value.results.filterNot { it.duplicate }
        change { results.forEach { saved -> app.repository.modify(saved.item.id) { it.copy(folderId = folderId) } } }
    }

    fun setNote(note: String) = state.update { it.copy(note = note) }

    /** Appends the typed note to what was saved. Safe to call again: the note is taken once. */
    fun keepNote() {
        var note = ""
        state.update {
            note = it.note.trim()
            it.copy(note = "")
        }
        val results = state.value.results
        if (note.isEmpty()) return
        change {
            results.forEach { saved ->
                val edited = app.repository.edit(saved.item.id, System.currentTimeMillis()) {
                    it.copy(body = if (it.body.isEmpty()) note else "${it.body}\n\n$note")
                }
                if (edited != null) AnalysisWorker.enqueue(app, saved.item.id)
            }
        }
    }

    /** Removes what this share created; earlier duplicates stay. */
    fun undo() = change {
        batch?.let { app.repository.online.deleteBatch(it) }
        state.value.results.filterNot { it.duplicate }.forEach { saved ->
            app.reminders.deleteItem(saved.item.id) {
                app.repository.delete(saved.item.id)
                true
            }
        }
    }

    private fun change(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                val problem = "That change failed (${e.javaClass.simpleName})."
                state.update { it.copy(problem = problem) }
                // The sheet may already be closed; the main screen shows this too.
                app.message.value = problem
            }
        }
    }
}

class ShareActivity : ComponentActivity() {
    private val viewModel: ShareViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val payload = SharePayload.from(this, intent)
        viewModel.start(payload)
        viewModel.loadPlaces()
        // Which fields another app supplied, for checking real shares on a device. Never logged.
        val received = "Received: ${intent.action?.substringAfterLast('.')} · ${intent.type} · " +
            "subject ${if (payload.subject == null) "no" else "yes"} · " +
            "${payload.text?.length ?: 0} characters · ${payload.uris.size} file(s)"
        // Closing the activity ends the URI grant, so it stays until every file is open.
        setFinishOnTouchOutside(false)
        window.setGravity(Gravity.BOTTOM)
        window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
        val lock = (application as App).lock
        if (lock.enabled) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            TuckCueTheme {
                val state by viewModel.state.collectAsStateWithLifecycle()
                val folders by viewModel.folders.collectAsStateWithLifecycle()
                val collections by viewModel.collections.collectAsStateWithLifecycle()
                BackHandler(enabled = !state.opened && !state.done) {}
                var shown by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) { shown = true }
                AnimatedVisibility(shown, enter = slideInVertically { it / 3 } + fadeIn()) {
                    Sheet(state, folders, collections, lock.locked, if (BuildConfig.DEBUG) received else null)
                }
            }
        }
    }

    @Composable
    private fun Sheet(
        state: ShareState,
        folders: List<Folder>,
        collections: List<ItemCollection>,
        locked: Boolean,
        received: String?,
    ) {
        var choosing by remember { mutableStateOf(false) }
        var collecting by remember { mutableStateOf(false) }
        Surface(
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState()).padding(Space.l),
                verticalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                val saved = state.results.count { it.item.captureStatus == CaptureStatus.SAVED }
                Text(
                    when {
                        !state.done -> "Saving ${state.results.size + 1} of ${state.total}…"
                        saved == 0 -> "Not saved"
                        saved < state.results.size -> "Saved $saved of ${state.results.size}"
                        state.results.all { it.duplicate } -> "Already in TuckCue"
                        else -> "Saved to TuckCue"
                    },
                    Modifier.semantics {
                        heading()
                        liveRegion = LiveRegionMode.Polite
                    },
                    style = MaterialTheme.typography.titleLarge,
                )
                if (!state.done) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                received?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
                // Titles would show what is in the library to whoever holds a locked app.
                if (!locked) {
                    state.results.forEachIndexed { index, it ->
                        Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                            Icon(painterResource(iconFor(it.item.kind)), null, tint = MaterialTheme.colorScheme.primary)
                            Column(Modifier.weight(1f)) {
                                Text(it.item.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(statusLine(it.item), style = MaterialTheme.typography.bodySmall)
                            }
                            if (state.done && it.item.captureStatus == CaptureStatus.FAILED) {
                                TextButton(enabled = !state.retrying, onClick = { viewModel.retry(index) }) { Text("Retry") }
                            }
                        }
                    }
                }
                if (state.done && saved > 0) {
                    OutlinedTextField(
                        state.note,
                        viewModel::setNote,
                        label = { Text("Add a note (optional)") },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (!locked && folders.isNotEmpty() && state.results.any { !it.duplicate }) {
                        Box {
                            AssistChip(
                                onClick = { choosing = true },
                                label = { Text(state.folderId?.let { "Folder: ${folderPath(it, folders)}" } ?: "Choose folder") },
                                leadingIcon = { Icon(painterResource(R.drawable.ic_folder), null) },
                            )
                            DropdownMenu(choosing, onDismissRequest = { choosing = false }) {
                                DropdownMenuItem({ Text("No folder") }, onClick = { choosing = false; viewModel.setFolder(null) })
                                folders.forEach { folder ->
                                    DropdownMenuItem(
                                        { Text(folderPath(folder.id, folders)) },
                                        onClick = { choosing = false; viewModel.setFolder(folder.id) },
                                    )
                                }
                            }
                        }
                    }
                    // Names would show what is in the library to whoever holds a locked app.
                    if (!locked && collections.isNotEmpty() && state.results.any { !it.duplicate }) {
                        Box {
                            AssistChip(
                                onClick = { collecting = true },
                                label = {
                                    val chosen = collections.find { it.id == state.collectionId }
                                    Text(chosen?.let { "Collection: ${it.name}" } ?: "Choose collection")
                                },
                                leadingIcon = { Icon(painterResource(R.drawable.ic_collection), null) },
                            )
                            DropdownMenu(collecting, onDismissRequest = { collecting = false }) {
                                DropdownMenuItem({ Text("No collection") }, onClick = { collecting = false; viewModel.setCollection(null) })
                                collections.forEach { collection ->
                                    DropdownMenuItem(
                                        { Text(collection.name) },
                                        onClick = { collecting = false; viewModel.setCollection(collection.id) },
                                    )
                                }
                            }
                        }
                    }
                    // Items that were already private stay so; the switch shows that and is locked.
                    val canChange = state.results.any { it.item.privacy != Privacy.PRIVATE }
                    val checked = state.private || !canChange
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .toggleable(checked, enabled = canChange, role = Role.Switch) { viewModel.setPrivate(it) },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Private: sent to AI only if you review and tick it", Modifier.weight(1f).padding(end = Space.s))
                        Switch(checked = checked, onCheckedChange = null, enabled = canChange)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s, Alignment.End)) {
                    if (state.done && state.results.any { !it.duplicate }) {
                        // Not during a retry, which would save its file after the others were removed.
                        TextButton(enabled = !state.retrying, onClick = { viewModel.setNote(""); viewModel.undo(); finish() }) { Text("Undo") }
                    }
                    if (state.opened || state.done) {
                        Button(onClick = { finish() }) { Text(if (state.done) "Done" else "Hide") }
                    } else {
                        TextButton(onClick = { viewModel.stop() }) { Text("Stop") }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.shown(true)
    }

    // The sheet never touches the lock's timer: using it must not extend the app's grace period.
    override fun onStop() {
        super.onStop()
        // However the sheet is left, a typed note is not lost.
        if (!isChangingConfigurations) {
            viewModel.keepNote()
            viewModel.shown(false)
        }
    }
}
