package dev.tuckcue.app.ui

import android.app.Application
import java.time.LocalDate
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.Flow
import dev.tuckcue.app.storage.isOutOfSpace
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.ReadableExport
import dev.tuckcue.app.storage.ItemCollection
import dev.tuckcue.app.storage.Folder
import dev.tuckcue.app.storage.EditDraft
import dev.tuckcue.app.storage.BackupException
import dev.tuckcue.app.storage.Attachment
import dev.tuckcue.app.capture.SharedText
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.tuckcue.app.App
import dev.tuckcue.app.analysis.AnalysisWorker
import dev.tuckcue.app.extract.ActionHit
import dev.tuckcue.app.extract.LocalAnalyzer
import dev.tuckcue.app.search.SearchQuery
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.Reminder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/** [conflicts] are items that differ from the backup; the phone's copy was kept. */
data class RestoreResult(val summary: String, val conflicts: List<String> = emptyList())

data class ListState(
    val items: List<Item> = emptyList(),
    val filters: String = "",
    val searching: Boolean = false,
    val loading: Boolean = true,
)

/** What an open editor started from. [title] and [body] are the text to show, recovered or current. */
data class EditorState(
    val itemId: Long,
    val title: String,
    val body: String,
    val baseTitle: String,
    val baseBody: String,
    /** True when [title] and [body] come from a draft that was never applied. */
    val recovered: Boolean = false,
)

data class Draft(val text: String = "", val revision: Long = 0)

private const val DRAFT_TEXT = "draftText"
private const val DRAFT_REVISION = "draftRevision"
private const val STACK = "stack"
private const val LAST_BACKUP = "lastBackup"
/** The quick-capture box's draft, apart from editor drafts, which use item ids. */
private const val COMPOSER = -1L

private fun problem(e: Exception) = when {
    e is BackupException -> e.message!!
    e.isOutOfSpace() -> "Not enough free storage. Free some space and try again."
    e is SecurityException -> "Access was refused. Choose the file or permission again."
    else -> "That did not work (${e.javaClass.simpleName})."
}

/** Screens are plain strings so the back stack can sit in saved state. */
object Route {
    const val HOME = "home"
    const val LIBRARY = "library"
    const val TASKS = "tasks"
    const val SETTINGS = "settings"
    const val TRASH = "trash"
    const val ABOUT = "about"
    const val ITEM = "item/"
    const val EDIT = "edit/"
    const val FOLDER = "folder/"
    const val COLLECTION = "collection/"

    fun item(id: Long) = "$ITEM$id"
    fun edit(id: Long) = "$EDIT$id"
    fun folder(id: Long) = "$FOLDER$id"
    fun collection(id: Long) = "$COLLECTION$id"

    fun id(route: String, prefix: String): Long? = if (route.startsWith(prefix)) route.removePrefix(prefix).toLongOrNull() else null
}

/** Persisted grants shared by imports running at the same time: taken by the first, released by the last. */
class SharedGrants<T>(private val take: (T) -> Unit, private val release: (T) -> Unit) {
    private val users = HashMap<T, Int>()

    // The platform call happens under the lock with its count change, so a release of a URI's last
    // user and a new import's take of it cannot interleave. The lock is held for one URI at a time.

    /** Returns the keys this caller now holds. */
    fun acquire(keys: Collection<T>): List<T> = keys.distinct().filter { key ->
        synchronized(this) {
            val count = users[key]
            when {
                count != null -> users[key] = count + 1
                runCatching { take(key) }.isSuccess -> users[key] = 1
                else -> return@filter false
            }
            true
        }
    }

    /** Pass only keys [acquire] returned. */
    fun release(keys: Collection<T>) = keys.forEach { key ->
        synchronized(this) {
            val left = (users[key] ?: return@forEach) - 1
            if (left > 0) {
                users[key] = left
            } else {
                users.remove(key)
                runCatching { release(key) }
            }
        }
    }
}

private const val GONE = "This item no longer exists, so the change was not saved."

data class DetailState(
    val item: Item,
    val reminders: List<Reminder>,
    val suggestions: List<ActionHit>,
    /** Words from the search that opened it, so its text can open at the match. */
    val searchTerms: List<String> = emptyList(),
    val attachments: List<Attachment> = emptyList(),
    val collections: List<ItemCollection> = emptyList(),
    val folder: Folder? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModel @JvmOverloads constructor(
    application: Application,
    /** Keeps the composer draft through process death. */
    private val saved: SavedStateHandle,
    /** The application scope; a test passes its own to control the order actions run in. */
    private val actions: CoroutineScope = (application as App).scope,
) : AndroidViewModel(application) {
    private val app = application as App

    val query = MutableStateFlow("")

    /**
     * The composer's text. Every change gets a new revision, so a save can tell if it was edited since.
     * Snapshot state rather than a flow: a text field must read back its own edits at once.
     */
    var draft by mutableStateOf(Draft(saved[DRAFT_TEXT] ?: "", saved[DRAFT_REVISION] ?: 0L))
        private set

    private val prefsDraftLock = Mutex()

    init {
        // Saved state is lost when the app is swiped away; the encrypted copy is not.
        if (saved.get<String>(DRAFT_TEXT) == null) {
            actions.launch {
                runCatching {
                    app.ready.await()
                    val kept = app.repository.library.draft(COMPOSER) ?: return@runCatching
                    withContext(Dispatchers.Main) { if (draft.text.isEmpty()) storeDraft(Draft(kept.body, draft.revision + 1)) }
                }
            }
        }
    }

    private fun persistComposer() {
        actions.launch {
            runCatching {
                app.ready.await()
                prefsDraftLock.withLock {
                    val text = draft.text
                    if (text.isEmpty()) {
                        app.repository.library.dropDraft(COMPOSER)
                    } else {
                        app.repository.library.putDraft(COMPOSER, "", text, "", "", System.currentTimeMillis())
                    }
                }
            }
        }
    }

    /** The revision being saved right now, so it cannot be submitted twice. */
    val savingRevision = MutableStateFlow<Long?>(null)

    fun setDraft(text: String) {
        val current = draft
        if (text != current.text) storeDraft(Draft(text, current.revision + 1))
    }

    private fun storeDraft(value: Draft) {
        draft = value
        saved[DRAFT_TEXT] = value.text
        saved[DRAFT_REVISION] = value.revision
        persistComposer()
    }

    /** The screens above the current tab, newest last. Kept through process death. */
    val stack = saved.getStateFlow(STACK, arrayListOf(Route.HOME))

    fun open(route: String) {
        if (stack.value.last() != route) saved[STACK] = ArrayList(stack.value + route)
    }

    fun tab(route: String) {
        saved[STACK] = arrayListOf(route)
    }

    fun back() {
        if (stack.value.size > 1) saved[STACK] = ArrayList(stack.value.dropLast(1))
    }

    private fun closeItem(id: Long) {
        val left = stack.value.filterNot { it == Route.item(id) || it == Route.edit(id) }
        if (left.size != stack.value.size) saved[STACK] = ArrayList(left.ifEmpty { listOf(Route.HOME) })
    }

    val message = app.message

    /** A message with an Undo button. */
    val undoable = MutableStateFlow<Pair<String, () -> Unit>?>(null)
    val storageError = MutableStateFlow<String?>(null)

    private val ready = flow {
        try {
            app.ready.await()
            emit(true)
        } catch (e: Exception) {
            storageError.value = "Your library could not be unlocked, so nothing was changed or deleted. " +
                "Restart the phone and try again. If it still fails, reinstall and restore a backup."
        }
    }

    private fun <T> library(initial: T, source: () -> Flow<T>): StateFlow<T> =
        ready.flatMapLatest { source() }.flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), initial)

    val list: StateFlow<ListState> = library(ListState()) {
        combine(query, app.repository.items.observeRecent()) { text, recent -> text to recent }
            .mapLatest { (text, recent) ->
                if (text.isBlank()) {
                    ListState(recent, loading = false)
                } else {
                    val (parsed, results) = app.repository.search(text)
                    ListState(results, parsed.describe(), searching = true, loading = false)
                }
            }
    }

    val recent: StateFlow<ListState> = library(ListState()) {
        app.repository.items.observeRecent().map { ListState(it.take(20), loading = false) }
    }
    val tasks: StateFlow<List<Item>> = library(emptyList()) { app.repository.items.observeTasks() }
    val trashed: StateFlow<List<Item>> = library(emptyList()) { app.repository.items.observeTrash() }
    val folders: StateFlow<List<Folder>> = library(emptyList()) { app.repository.library.observeFolders() }
    val collections: StateFlow<List<ItemCollection>> = library(emptyList()) { app.repository.library.observeCollections() }
    val drafts: StateFlow<List<EditDraft>> = library(emptyList()) { app.repository.library.observeDrafts(COMPOSER) }

    fun inFolder(id: Long): Flow<List<Item>> = ready.flatMapLatest { app.repository.items.observeInFolder(id) }

    fun inCollection(id: Long): Flow<List<Item>> = ready.flatMapLatest { app.repository.items.observeInCollection(id) }

    val detail: StateFlow<DetailState?> = ready.flatMapLatest { stack }
        .map { routes -> Route.id(routes.last(), Route.ITEM) }
        .distinctUntilChanged()
        .flatMapLatest { id ->
            if (id == null) {
                flowOf(null)
            } else {
                combine(
                    app.repository.items.observe(id),
                    app.repository.reminders.observeFor(id),
                    app.repository.library.observeAttachments(id),
                    app.repository.library.observeCollectionsOf(id),
                    app.repository.library.observeFolders(),
                ) { item, reminders, attachments, collections, folders ->
                    item?.let {
                        DetailState(
                            it, reminders, suggestions(it), SearchQuery.parse(query.value).terms,
                            attachments, collections, folders.find { folder -> folder.id == it.folderId },
                        )
                    }
                }
            }
        }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private fun suggestions(item: Item): List<ActionHit> {
        // Relative words are dated only against the owner's own notes and tasks.
        val reference = if (item.kind == Kind.NOTE || item.kind == Kind.TASK) {
            Instant.ofEpochMilli(item.createdAt).atZone(ZoneId.systemDefault()).toLocalDate()
        } else {
            null
        }
        return LocalAnalyzer.analyze(Markdown.openText(item.body) + "\n" + item.extractedText, reference).actions.take(10)
    }

    /** Held in memory only, so it survives rotation but is never written to saved instance state. */
    private var exportPassphrase: CharArray? = null

    /** How the last restore ended, shown until dismissed: it is too important for a passing message. */
    val restored = MutableStateFlow<RestoreResult?>(null)

    private val prefs = application.getSharedPreferences("app", Context.MODE_PRIVATE)
    val lastBackup = MutableStateFlow(prefs.getLong(LAST_BACKUP, 0))

    /** An unencrypted copy, offered only after the warning in Settings. */
    fun exportReadable(uri: Uri) = run {
        try {
            val missing = withContext(Dispatchers.IO) {
                val output = app.contentResolver.openOutputStream(uri, "wt") ?: error("No output")
                output.use { ReadableExport(app.repository).export(it) }
            }
            message.value = "Readable copy written. It is not encrypted." +
                if (missing > 0) " $missing file(s) could not be read." else ""
        } catch (e: Exception) {
            discard(uri)
            throw e
        }
    }

    // The application scope: leaving the screen must not abandon an import, export or restore.
    private fun run(block: suspend () -> Unit): Job {
        return actions.launch {
            try {
                app.ready.await()
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                message.value = problem(e)
            }
        }
    }

    /**
     * Saves the draft as it is now. The composer is cleared afterwards only if nothing was typed
     * meanwhile; otherwise the newer text stays. A failed save leaves the draft untouched.
     */
    fun saveDraft(kind: Kind) {
        val submitted = draft
        if (submitted.text.isBlank() || savingRevision.value == submitted.revision) return
        savingRevision.value = submitted.revision
        run {
            try {
                val text = submitted.text
                val url = SharedText.urls(text).firstOrNull()
                // A lone link saved from the composer is a bookmark.
                val actual = if (kind == Kind.NOTE && url == text.trim()) Kind.URL else kind
                val result = app.importer.saveText(text, kind = actual)
                message.value = if (result.duplicate) "Already saved." else "Saved."
                withContext(Dispatchers.Main) {
                    if (draft.revision == submitted.revision) storeDraft(Draft("", submitted.revision + 1))
                }
            } finally {
                savingRevision.compareAndSet(submitted.revision, null)
            }
        }
    }

    /** Every selected file is imported, in groups that keep few streams open. */
    fun import(uris: List<Uri>) {
        // A picker's grant can end with the activity that received it; a persisted one keeps later
        // groups readable. Released at the end, or by App's startup recovery after a process death.
        // shortcut: Android keeps 128 (API 29 and older) or 512 persisted grants and drops the oldest, upgrade by persisting per group if selections that large matter.
        val held = app.importGrants.acquire(uris)
        run {
            val results = app.importer.importUris(uris)
            val failed = results.count { it.item.captureStatus == CaptureStatus.FAILED }
            message.value = if (failed == 0) {
                "Saved ${results.size} of ${uris.size}."
            } else {
                "Saved ${results.size - failed} of ${uris.size}. $failed could not be saved; open them for the reason."
            }
        }.invokeOnCompletion {
            // However it ends, even cancelled before it started or with the library locked. A file
            // picked again by an import still running keeps its grant until that one ends.
            app.importGrants.release(held)
        }
    }

    fun edit(id: Long, title: String, body: String) = run {
        val now = System.currentTimeMillis()
        val edited = app.repository.edit(id, now) {
            it.copy(title = title, titleEdited = it.titleEdited || title != it.title, body = body)
        }
        if (edited == null) {
            // It can vanish under the editor when an import turns out to be a duplicate.
            message.value = GONE
            return@run
        }
        AnalysisWorker.enqueue(app, id)
        message.value = "Saved."
    }

    fun setPrivacy(id: Long, privacy: Privacy) {
        // Recorded on the tapping thread: the writes below may run in any order.
        app.repository.choosePrivacy(id, privacy)
        run { if (!app.repository.writePrivacy(id)) message.value = GONE }
    }

    /** Reads a saved original again. A failed capture has nothing to read, so it is left as it is. */
    fun retryAnalysis(id: Long) = run {
        val reset = app.repository.modify(id) {
            if (it.captureStatus != CaptureStatus.SAVED) it
            else it.copy(analyzedRevision = 0, analysisStatus = AnalysisStatus.PENDING, analysisNote = "")
        }
        if (reset?.captureStatus == CaptureStatus.SAVED) AnalysisWorker.enqueue(app, id)
    }

    /** Removes for good. Used from the trash and for captures that never finished. */
    fun delete(id: Long) = run {
        app.reminders.deleteItem(id) { app.repository.delete(id) }
        // If its file is still arriving, stop waiting for it so the rest of the batch continues.
        app.importer.stop(id)
        closeItem(id)
    }

    fun trash(id: Long) = run {
        app.reminders.deleteItem(id) { app.repository.trash(id, System.currentTimeMillis()) }
        app.importer.stop(id)
        closeItem(id)
        undoable.value = "Moved to trash." to { restoreFromTrash(id) }
    }

    fun restoreFromTrash(id: Long) = run {
        app.repository.restoreFromTrash(id) ?: return@run
        app.reminders.rearm(id)
    }

    fun emptyTrash() = run {
        app.repository.items.trashedBefore(Long.MAX_VALUE).forEach { id ->
            app.reminders.deleteItem(id) { app.repository.delete(id) }
        }
    }

    fun setDone(id: Long, done: Boolean) = run {
        val now = System.currentTimeMillis()
        if (done) {
            app.reminders.deleteItem(id) { app.repository.setDone(id, true, now) }
        } else {
            app.repository.setDone(id, false, now)
            app.reminders.rearm(id)
        }
    }

    fun addTask(text: String, due: LocalDate?) = run {
        val saved = app.importer.saveText(text, kind = Kind.TASK)
        due?.let { day -> app.repository.modify(saved.item.id) { it.copy(dueDay = day.toEpochDay()) } }
    }

    fun toggleCheck(id: Long, line: Int) = run {
        app.repository.edit(id, System.currentTimeMillis()) { it.copy(body = Markdown.toggle(it.body, line)) } ?: return@run
        AnalysisWorker.enqueue(app, id)
    }

    fun setDue(id: Long, due: LocalDate?) = run { app.repository.modify(id) { it.copy(dueDay = due?.toEpochDay()) } }

    fun createFolder(name: String, parentId: Long?) = run {
        app.repository.library.insert(Folder(name = name.trim().take(80), parentId = parentId))
    }

    fun updateFolder(folder: Folder) = run { app.repository.library.update(folder.copy(name = folder.name.trim().take(80))) }

    fun deleteFolder(id: Long) = run {
        app.repository.deleteFolder(id)
        back()
    }

    fun createCollection(name: String, join: Long? = null) = run {
        val id = app.repository.library.insert(ItemCollection(name = name.trim().take(80)))
        join?.let { app.repository.library.join(id, it) }
    }

    fun updateCollection(collection: ItemCollection) = run {
        app.repository.library.update(collection.copy(name = collection.name.trim().take(80)))
    }

    fun deleteCollection(id: Long) = run {
        app.repository.library.deleteCollection(id)
        back()
    }

    fun move(id: Long, folderId: Long?) = run { app.repository.modify(id) { it.copy(folderId = folderId) } }

    fun setMember(itemId: Long, collectionId: Long, member: Boolean) = run {
        if (member) app.repository.library.join(collectionId, itemId) else app.repository.library.leave(collectionId, itemId)
    }

    fun attach(itemId: Long, uris: List<Uri>) {
        val held = app.importGrants.acquire(uris)
        run {
            val problems = app.importer.attach(itemId, uris)
            message.value = if (problems.isEmpty()) "Added ${uris.size} file(s)." else problems.joinToString(" ")
        }.invokeOnCompletion { app.importGrants.release(held) }
    }

    fun detach(attachmentId: Long) = run { app.repository.detach(attachmentId) }

    /** Imports the file again and moves what was added to the failed row onto the result. */
    fun replaceFailed(failedId: Long, uri: Uri) {
        val held = app.importGrants.acquire(listOf(uri))
        run {
            val result = app.importer.importUris(listOf(uri)).single()
            if (result.item.captureStatus == CaptureStatus.SAVED) {
                app.repository.replaceFailed(failedId, result.item.id, System.currentTimeMillis())
                closeItem(failedId)
                message.value = "Saved."
                withContext(Dispatchers.Main) { open(Route.item(result.item.id)) }
            } else {
                // The new row would only repeat the old failure.
                app.repository.delete(result.item.id)
                message.value = result.item.analysisNote
            }
        }.invokeOnCompletion { app.importGrants.release(held) }
    }

    // ---- Editor

    var editor by mutableStateOf<EditorState?>(null)
        private set

    /** Set when the item changed underneath the edit and the owner has to choose. */
    var conflict by mutableStateOf<Item?>(null)
        private set

    /** Loads a draft if one was left behind, otherwise the item as it is. */
    fun startEditing(itemId: Long) {
        if (editor?.itemId == itemId) return
        editor = null
        conflict = null
        run {
            val draft = app.repository.library.draft(itemId)
            val item = app.repository.items.get(itemId)
            val state = when {
                draft != null -> EditorState(itemId, draft.title, draft.body, draft.baseTitle, draft.baseBody, recovered = true)
                item != null -> EditorState(itemId, item.title, item.body, item.title, item.body)
                itemId == EditDraft.NEW_NOTE -> EditorState(itemId, "", "", "", "")
                else -> null
            }
            withContext(Dispatchers.Main) {
                if (state == null) {
                    message.value = GONE
                    closeItem(itemId)
                } else {
                    editor = state
                }
            }
        }
    }

    private val draftWrites = Mutex()

    /** Called as the owner types. Keeps the text safe without touching the item. */
    fun keepDraft(title: String, body: String) {
        val state = editor ?: return
        val changed = title != state.baseTitle || body != state.baseBody
        editor = state.copy(title = title, body = body)
        run {
            draftWrites.withLock {
                // A newer call may already be waiting, or the edit may have been applied: write only the latest.
                val latest = editor?.takeIf { it.itemId == state.itemId } ?: return@withLock
                if (changed) {
                    app.repository.library.putDraft(
                        latest.itemId, latest.title, latest.body, latest.baseTitle, latest.baseBody, System.currentTimeMillis(),
                    )
                } else {
                    app.repository.library.dropDraft(latest.itemId)
                }
            }
        }
    }

    /** Applies the edit and leaves the editor, unless it conflicts or cannot be written. */
    fun finishEditing(title: String, body: String) = run {
        draftWrites.withLock {
            // Read under the lock: a second tap on Done finds nothing left to apply.
            val state = editor ?: return@run
            val now = System.currentTimeMillis()
            if (state.itemId == EditDraft.NEW_NOTE) {
                if (title.isNotBlank() || body.isNotBlank()) insertNote(title, body)
                app.repository.library.dropDraft(EditDraft.NEW_NOTE)
            } else {
                val draft = EditDraft(state.itemId, title, body, state.baseTitle, state.baseBody, now)
                when (val result = app.repository.commit(draft, now)) {
                    Repository.Commit.Saved -> {
                        AnalysisWorker.enqueue(app, state.itemId)
                        message.value = "Saved."
                    }
                    Repository.Commit.Unchanged -> Unit
                    Repository.Commit.Gone -> {
                        // Merged or deleted under the editor: the typed text must not be lost.
                        insertNote(title, body)
                        app.repository.library.dropDraft(state.itemId)
                        message.value = "The item no longer exists, so your text was saved as a new note."
                    }
                    is Repository.Commit.Conflict -> {
                        app.repository.library.putDraft(state.itemId, title, body, state.baseTitle, state.baseBody, now)
                        withContext(Dispatchers.Main) {
                            editor = state.copy(title = title, body = body)
                            conflict = result.current
                        }
                        return@run
                    }
                }
            }
            editor = null
        }
        withContext(Dispatchers.Main) { back() }
    }

    enum class Resolution { MINE, SAVED, BOTH }

    fun resolveConflict(resolution: Resolution) {
        val state = editor ?: return
        val current = conflict ?: return
        conflict = null
        if (resolution == Resolution.MINE) {
            editor = state.copy(baseTitle = current.title, baseBody = current.body)
            finishEditing(state.title, state.body)
            return
        }
        run {
            draftWrites.withLock {
                if (resolution == Resolution.BOTH) insertNote(state.title, state.body)
                app.repository.library.dropDraft(state.itemId)
                editor = null
            }
            withContext(Dispatchers.Main) { back() }
        }
    }

    /** Creates the note now, so files can be added to it, and continues editing it. */
    fun saveNewNoteForAttachments(title: String, body: String, then: (Long) -> Unit) = run {
        val id = draftWrites.withLock {
            if (editor?.itemId != EditDraft.NEW_NOTE) return@run
            val item = insertNote(title, body)
            app.repository.library.dropDraft(EditDraft.NEW_NOTE)
            editor = EditorState(item.id, item.title, body, item.title, body)
            item.id
        }
        withContext(Dispatchers.Main) {
            saved[STACK] = ArrayList(stack.value.dropLast(1) + Route.edit(id))
            then(id)
        }
    }

    private suspend fun insertNote(title: String, body: String): Item {
        val item = app.repository.insert(
            Item(
                kind = Kind.NOTE,
                title = title.trim().ifEmpty { SharedText.title(body.trim(), null).ifEmpty { "Untitled note" } },
                titleEdited = title.isNotBlank(),
                body = body,
                createdAt = System.currentTimeMillis(),
            ),
        )
        AnalysisWorker.enqueue(app, item.id)
        return item
    }

    fun remind(itemId: Long, text: String, at: LocalDateTime, recurrence: Recurrence) = run {
        val reminder = app.reminders.create(itemId, text, at, recurrence)
        message.value = when {
            reminder == null -> "That time has passed. Pick a later one."
            !app.reminders.notificationsEnabled() -> "Saved, but notifications are off, so it cannot alert you."
            !app.reminders.canUseExactAlarms() -> "Reminder set. It may arrive late until exact alarms are allowed."
            else -> "Reminder set."
        }
    }

    fun cancelReminder(id: Long) = run { app.reminders.cancel(id) }

    fun prepareExport(passphrase: CharArray) {
        exportPassphrase = passphrase
    }

    /** Called with the document the picker created, or null when the picker was cancelled. */
    fun finishExport(uri: Uri?) {
        val passphrase = exportPassphrase
        exportPassphrase = null
        when {
            uri == null -> passphrase?.fill('\u0000')
            // The process died while the picker was open: do not leave an empty file posing as a backup.
            passphrase == null -> run {
                discardIfEmpty(uri)
                message.value = "Export was interrupted. Start it again."
            }
            else -> export(uri, passphrase)
        }
    }

    /**
     * The archive is built in app-private cache first, so a failed export never replaces an older
     * backup with a broken one. The staged file is already encrypted.
     */
    private fun export(uri: Uri, passphrase: CharArray) = run {
        var staged: File? = null
        var truncated = false
        val access = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { app.contentResolver.takePersistableUriPermission(uri, access) }
        try {
            val report = withContext(Dispatchers.IO) {
                val file = File.createTempFile("backup", ".tcbk", app.cacheDir).also { staged = it }
                val result = file.outputStream().use { app.backup.export(it, passphrase) }
                val output = app.contentResolver.openOutputStream(uri, "wt") ?: error("No output")
                truncated = true
                output.use { out -> file.inputStream().use { it.copyTo(out) } }
                result
            }
            lastBackup.value = System.currentTimeMillis()
            prefs.edit().putLong(LAST_BACKUP, lastBackup.value).apply()
            message.value = listOfNotNull(
                "Encrypted backup written.",
                "${report.unreadableFiles} file(s) could not be read and are not in it.".takeIf { report.unreadableFiles > 0 },
                "${report.addedSinceStart} item(s) added since it started are not in it."
                    .takeIf { report.addedSinceStart > 0 },
            ).joinToString(" ")
        } catch (e: Exception) {
            // Once the destination was overwritten, a partial file must not stay behind as a "backup".
            if (truncated) discard(uri) else discardIfEmpty(uri)
            throw e
        } finally {
            staged?.delete()
            runCatching { app.contentResolver.releasePersistableUriPermission(uri, access) }
            passphrase.fill('\u0000')
        }
    }

    /** Removes the document only while it is still empty, never an earlier backup. */
    private suspend fun discardIfEmpty(uri: Uri) = withContext(Dispatchers.IO) {
        runCatching {
            val empty = app.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize == 0L } == true
            if (empty) DocumentsContract.deleteDocument(app.contentResolver, uri)
        }
    }

    private suspend fun discard(uri: Uri) = withContext(Dispatchers.IO) {
        runCatching { DocumentsContract.deleteDocument(app.contentResolver, uri) }
    }

    fun restore(uri: Uri, passphrase: CharArray) = run {
        try {
            val input = app.contentResolver.openInputStream(uri) ?: error("No input")
            val report = input.use { app.backup.restore(it, passphrase) }
            app.repository.items.needingAnalysis().forEach { AnalysisWorker.enqueue(app, it) }
            app.reminders.reconcile()
            restored.value = RestoreResult("Restored ${report.added}. ${report.alreadyPresent} already present.", report.conflicts)
        } catch (e: BackupException) {
            restored.value = RestoreResult(e.message!!)
        } finally {
            passphrase.fill('\u0000')
        }
    }
}
