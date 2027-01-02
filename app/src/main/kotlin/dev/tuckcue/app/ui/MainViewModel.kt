package dev.tuckcue.app.ui

import kotlinx.coroutines.flow.emitAll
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
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.tuckcue.app.App
import dev.tuckcue.app.analysis.AnalysisWorker
import dev.tuckcue.app.assistant.Assistant
import dev.tuckcue.app.assistant.Chip
import dev.tuckcue.app.search.SearchQuery
import dev.tuckcue.app.search.Snippet
import dev.tuckcue.app.storage.Fact
import dev.tuckcue.app.storage.FactState
import dev.tuckcue.app.storage.ListEntry
import dev.tuckcue.app.storage.Listed
import dev.tuckcue.app.storage.NO_DAY
import dev.tuckcue.app.storage.Suggestion
import dev.tuckcue.app.storage.Tags
import dev.tuckcue.app.storage.UpcomingAlert
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.SearchAlias
import dev.tuckcue.app.storage.Reminder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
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
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.onEach
import dev.tuckcue.app.storage.FactType
import dev.tuckcue.app.extract.MediaTemp
import dev.tuckcue.app.storage.ContentSegment

/** [conflicts] are items that differ from the backup; the phone's copy was kept. */
data class RestoreResult(val summary: String, val conflicts: List<String> = emptyList())

data class ListState(
    val items: List<Listed> = emptyList(),
    val filters: String = "",
    val searching: Boolean = false,
    /** Filters read from the words of the search, each removable. */
    val chips: List<Chip> = emptyList(),
    /** Lines of plans that link no item and say the searched words. */
    val planned: List<String> = emptyList(),
    val loading: Boolean = true,
    val snippets: Map<Long, Snippet> = emptyMap(),
    /** The list was cut off at its current length. */
    val more: Boolean = false,
    /** Why some results are weaker than asked for, or what a filter could not judge. */
    val notes: String? = null,
)

private const val PAGE = 60

/** How long typing must stop before a search runs. */
private const val SEARCH_PAUSE_MS = 200L

enum class TasksTab(val label: String) { LIST("Tasks"), REVIEW("Review"), CALENDAR("Calendar") }

/**
 * One editing session of one item. Keystrokes and pending writes belong to the session they were
 * made in, so they cannot land on whichever editor happens to be open by the time they run.
 */
class EditorState(
    val itemId: Long,
    title: String,
    body: String,
    /** The item's text when the edit started, for the three-way merge. */
    @Volatile var baseTitle: String,
    @Volatile var baseBody: String,
    /** True when the text comes from a draft that was never applied. */
    val recovered: Boolean = false,
) {
    /** Unrepeatable, so the screen never restores text fields saved by another session. */
    val session = Random.nextLong()

    /**
     * What the editor's fields hold, with cursor and undo history. Kept here rather than in saved
     * instance state, which fails on very long text; after process death the stored draft is used.
     */
    val titleField = TextFieldState(title)
    val bodyField = TextFieldState(body)

    /** The latest title and body typed, kept together. */
    @Volatile var text = title to body
    val title get() = text.first
    val body get() = text.second

    /** Set once the text was applied or discarded; nothing may be written for it again. */
    @Volatile var closed = false
        private set

    /** Ignored once closed, so a keystroke is either seen by whoever closes the session or refused. */
    @Synchronized fun type(title: String, body: String) {
        if (!closed) text = title to body
    }

    @Synchronized fun close() {
        closed = true
    }

    /** Set when the item changed underneath the edit and the owner has to choose. */
    var conflict by mutableStateOf<Item?>(null)
}

data class Draft(val text: String = "", val revision: Long = 0)

/** Longer drafts stay out of saved instance state, which has a small size limit; the database has them. */
private const val MAX_SAVED_DRAFT = 100_000
private const val DRAFT_TEXT = "draftText"
private const val DRAFT_REVISION = "draftRevision"
private const val STACK = "stack"
private const val LAST_BACKUP = "lastBackup"
private const val WELCOMED = "welcomed"
private const val GRID = "grid"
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
    const val DUPLICATES = "duplicates"
    const val SEARCH_WORDS = "words"
    const val ITEM = "item/"
    const val EDIT = "edit/"
    const val FOLDER = "folder/"
    const val COLLECTION = "collection/"
    const val INTELLIGENCE = "intelligence"
    const val IMPORT = "import"
    const val READER = "reader/"
    const val ANALYSE = "analyse/"

    // M7: media. M8: knowledge and plans. M9: assistant.
    const val MEDIA = "media/"
    const val PDF = "pdf/"
    const val SEND_MEDIA = "sendMedia/"
    const val RECORD = "record"
    const val PLAN = "plan"
    const val STUDY = "study"
    const val TYPE = "type/"
    const val ASSISTANT = "assistant"

    fun item(id: Long) = "$ITEM$id"
    fun edit(id: Long) = "$EDIT$id"
    fun folder(id: Long) = "$FOLDER$id"
    fun collection(id: Long) = "$COLLECTION$id"
    fun reader(id: Long) = "$READER$id"
    fun analyse(id: Long) = "$ANALYSE$id"
    fun media(id: Long) = "$MEDIA$id"
    fun pdf(id: Long) = "$PDF$id"
    fun sendMedia(id: Long) = "$SEND_MEDIA$id"
    fun type(name: String) = "$TYPE$name"

    /** The viewer for [place], opened at it. */
    fun at(id: Long, place: Place) = (if (place.page != null) pdf(id) else media(id)) + "@" + place.encode()

    fun place(route: String): Place? = Place.parse(route.substringAfter('@', ""))

    fun id(route: String, prefix: String): Long? =
        if (route.startsWith(prefix)) route.removePrefix(prefix).substringBefore('@').toLongOrNull() else null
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
    /** Dates, amounts, contacts and suggestions read from it, without the dismissed ones. */
    val facts: List<Fact>,
    /** Words from the search that opened it, so its text can open at the match. */
    val searchTerms: List<String> = emptyList(),
    val attachments: List<Attachment> = emptyList(),
    val collections: List<ItemCollection> = emptyList(),
    val folder: Folder? = null,
)

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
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

    /** What the last write stored, so queued writes of the same text do nothing. */
    private var composerStored: String? = null

    private fun persistComposer() {
        actions.launch {
            runCatching {
                app.ready.await()
                prefsDraftLock.withLock {
                    val text = draft.text
                    if (text == composerStored) return@withLock
                    if (text.isEmpty()) {
                        app.repository.library.dropDraft(COMPOSER)
                    } else {
                        app.repository.library.putDraft(COMPOSER, "", text, "", "", System.currentTimeMillis())
                    }
                    composerStored = text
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
        saved[DRAFT_TEXT] = value.text.takeIf { it.length <= MAX_SAVED_DRAFT }
        saved[DRAFT_REVISION] = value.revision
        persistComposer()
    }

    /** The screens above the current tab, newest last. Kept through process death. */
    val stack = saved.getStateFlow(STACK, arrayListOf(Route.HOME))

    fun open(route: String) {
        val from = stack.value.last()
        if (from != route) saved[STACK] = ArrayList(stack.value + route)
        Route.id(route, Route.ITEM)?.let { id ->
            run { app.repository.items.opened(id, System.currentTimeMillis()) }
            // A search result opens where it matched; Back then shows the item.
            val list = from == Route.LIBRARY || from.startsWith(Route.FOLDER) || from.startsWith(Route.COLLECTION)
            if (list) found[id]?.let { snippet -> jump(id) { Place.of(it, snippet) } }
        }
    }

    /** What the latest search showed under each result. */
    private var found: Map<Long, Snippet> = emptyMap()

    /** Opens the item and, when [quote] comes from a page, moment or area of one of its files, that place. */
    fun openMatch(itemId: Long, quote: String?) {
        open(Route.item(itemId))
        if (quote != null) jump(itemId) { Place.of(it, quote) }
    }

    private fun jump(itemId: Long, place: (List<ContentSegment>) -> Place?) {
        viewModelScope.launch {
            val at = place(app.repository.knowledge.segments(itemId)) ?: return@launch
            // Not if the owner has moved on meanwhile.
            if (stack.value.last() == Route.item(itemId)) open(Route.at(itemId, at))
        }
    }

    fun tab(route: String) {
        saved[STACK] = arrayListOf(route)
    }

    fun back() {
        if (stack.value.size > 1) saved[STACK] = ArrayList(stack.value.dropLast(1))
    }

    private fun closeItem(id: Long) {
        val gone = setOf(
            Route.item(id), Route.edit(id), Route.reader(id), Route.analyse(id), Route.media(id), Route.pdf(id), Route.sendMedia(id),
        )
        val left = stack.value.filterNot { it.substringBefore('@') in gone }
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

    private val listLimit = MutableStateFlow(PAGE)

    /** Doubling keeps the total rows read within twice what is shown. */
    fun loadMore() = listLimit.update { it * 2 }

    /** Labels of the interpreted filters the owner took away from the current search. */
    private val removedFilters = MutableStateFlow(emptyList<String>())

    fun removeFilter(chip: Chip) = removedFilters.update { it + chip.label }

    fun restoreFilters() {
        removedFilters.value = emptyList()
    }

    fun search(text: String) {
        query.value = text
        restoreFilters()
        listLimit.value = PAGE
    }

    /** The sites links are saved from, for the filter. */
    suspend fun sites(): List<String> = withContext(Dispatchers.Default) {
        app.ready.await()
        app.repository.items.sourceUrls()
            .mapNotNull { runCatching { java.net.URI(it.trim()).host?.lowercase()?.removePrefix("www.") }.getOrNull() }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key }.take(30)
    }

    /** The whole library, or one folder or collection, listed or searched. */
    private fun listing(text: String, limit: Int, folderId: Long? = null, collectionId: Long? = null): Flow<ListState> {
        val items = app.repository.items
        val parsed = SearchQuery.parse(text)
        if (parsed.isEmpty) {
            found = emptyMap()
            val source = when {
                folderId != null -> items.observeInFolder(folderId, limit)
                collectionId != null -> items.observeInCollection(collectionId, limit)
                else -> items.observePage(limit)
            }
            return source.map { ListState(it, parsed.describe(), loading = false, more = it.size >= limit) }
        }
        // The one-row page only reports that something changed, so the search runs again.
        return combine(app.repository.reminders.observeSearchable(), removedFilters, ::Pair).mapLatest { (_, removed) ->
            val (query, results, chips, note) = Assistant(app.repository).library(text, limit, folderId, collectionId, removed)
            val snippets = app.repository.snippets(query, results)
            found = snippets
            val notes = listOfNotNull(query.caveat(), note).joinToString(" ").ifEmpty { null }
            val planned = if (folderId == null && collectionId == null && chips.isEmpty()) {
                app.repository.planMatches(query.terms)
            } else {
                emptyList()
            }
            ListState(
                app.repository.listed(results), query.describe(), searching = true, loading = false, snippets = snippets,
                more = results.size >= limit, chips = chips, planned = planned, notes = notes,
            )
        }
    }

    val list: StateFlow<ListState> = library(ListState()) {
        // The box follows [query] at once; only the search waits, and clearing it does not.
        combine(query.debounce { if (it.isBlank()) 0L else SEARCH_PAUSE_MS }, listLimit, ::Pair).flatMapLatest { (text, limit) -> listing(text, limit) }
    }

    fun scoped(text: String, limit: Int, folderId: Long? = null, collectionId: Long? = null): Flow<ListState> =
        ready.onEach { if (text.isNotBlank()) delay(SEARCH_PAUSE_MS) }
            .flatMapLatest { listing(text, limit, folderId, collectionId) }.flowOn(Dispatchers.Default)

    val recent: StateFlow<ListState> = library(ListState()) {
        app.repository.items.observePage(20).map { ListState(it, loading = false) }
    }

    val pendingAnalysis: StateFlow<List<ListEntry>> = library(emptyList()) { app.repository.items.observeAwaitingAnalysis(100) }

    // shortcut: completed tasks past the newest few hundred are reached through search only.
    val tasks: StateFlow<List<ListEntry>> = library(emptyList()) { app.repository.items.observeTasks(500) }
    val trashed: StateFlow<List<ListEntry>> = library(emptyList()) { app.repository.items.observeTrash() }
    val suggestions: StateFlow<List<Suggestion>> = library(emptyList()) { app.repository.items.observeSuggestions(100) }
    val alerts: StateFlow<List<UpcomingAlert>> = library(emptyList()) { app.repository.reminders.observeUpcoming() }
    val folders: StateFlow<List<Folder>> = library(emptyList()) { app.repository.library.observeFolders() }
    val collections: StateFlow<List<ItemCollection>> = library(emptyList()) { app.repository.library.observeCollections() }
    val drafts: StateFlow<List<EditDraft>> = library(emptyList()) { app.repository.library.observeDrafts(COMPOSER) }

    val tasksTab = MutableStateFlow(TasksTab.LIST)

    /** Set by a Search button until the Library's search field has taken the keyboard. */
    val focusSearch = MutableStateFlow(false)

    fun openSearch() {
        focusSearch.value = true
        tab(Route.LIBRARY)
    }

    /** Saves a link typed or pasted into the create menu. */
    fun saveLink(text: String) = run {
        val url = SharedText.urls(text).firstOrNull()
        if (url == null) {
            message.value = "That is not a web link. It has to start with http:// or https://."
        } else {
            app.importer.saveText(url, kind = Kind.URL)
            message.value = "Saved."
        }
    }

    /** A reminder with nothing behind it yet: a task is made to hold it. */
    fun remindNew(text: String, at: LocalDateTime) = run {
        if (at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() <= System.currentTimeMillis()) {
            message.value = "That time has passed. Pick a later one."
            return@run
        }
        val task = app.importer.saveText(text, kind = Kind.TASK).item
        app.repository.modify(task.id) { it.copy(dueDay = at.toLocalDate().toEpochDay()) }
        schedule(task.id, task.title, at, Recurrence.NONE, 1)
    }

    /** Set by the New task shortcut until the task field has taken the keyboard. */
    val focusNewTask = MutableStateFlow(false)

    fun newTask() {
        tasksTab.value = TasksTab.LIST
        focusNewTask.value = true
        tab(Route.TASKS)
    }

    /**
     * The state of the last two item screens on the stack, by id; null for an item that is not there.
     * Two, so a back gesture can show the one it leads to, and kept while a screen opened from an item
     * is in front, so coming back does not start from nothing.
     */
    val detail: StateFlow<Map<Long, DetailState?>> = ready.flatMapLatest { stack }
        .map { routes -> routes.mapNotNull { Route.id(it, Route.ITEM) }.takeLast(2).distinct() }
        .filter { it.isNotEmpty() }
        .distinctUntilChanged()
        .flatMapLatest { ids -> combine(ids.map(::detailOf)) { it.toMap() } }
        .flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    private fun detailOf(id: Long): Flow<Pair<Long, DetailState?>> {
        val stored = combine(
            app.repository.items.observe(id),
            app.repository.reminders.observeFor(id),
            app.repository.library.observeAttachments(id),
            app.repository.library.observeCollectionsOf(id),
            app.repository.library.observeFolders(),
        ) { item, reminders, attachments, collections, folders ->
            item?.let {
                DetailState(
                    it, reminders, emptyList(), SearchQuery.parse(query.value).terms,
                    attachments, collections, folders.find { folder -> folder.id == it.folderId },
                )
            }
        }
        return combine(stored, app.repository.items.observeFacts(id)) { state, facts ->
            id to state?.copy(facts = facts.filter { it.state != FactState.DISMISSED })
        }
    }

    // ---- The owner's own search words

    val aliases: StateFlow<List<SearchAlias>> = library(emptyList()) { app.repository.knowledge.observeAliases() }

    fun saveAlias(alias: SearchAlias) = run { app.repository.knowledge.put(alias) }

    fun removeAlias(word: String) = run { app.repository.knowledge.dropAlias(word) }

    // ---- What was read, and what to do about it

    /** Creates a task from a suggestion, and a reminder on it only if a time was confirmed. */
    fun accept(factId: Long, title: String, due: LocalDate?, remindAt: LocalDateTime? = null) = run {
        val task = app.repository.accept(factId, title, due?.toEpochDay(), System.currentTimeMillis()) ?: return@run
        AnalysisWorker.enqueue(app, task.id)
        if (remindAt != null) schedule(task.id, task.title, remindAt, Recurrence.NONE, 1) else message.value = "Task added."
    }

    fun acceptAll(chosen: List<Suggestion>) = run {
        var added = 0
        for (suggestion in chosen) {
            val due = suggestion.value.takeIf { it != NO_DAY }
            val task = app.repository.accept(suggestion.id, suggestion.text, due, System.currentTimeMillis()) ?: continue
            AnalysisWorker.enqueue(app, task.id)
            added++
        }
        message.value = "Added $added task(s). No reminders were set."
    }

    fun dismiss(factId: Long) = run {
        val before = app.repository.items.fact(factId) ?: return@run
        app.repository.decide(factId, FactState.DISMISSED)
        undoable.value = (if (before.type == FactType.ACTION) "Suggestion ignored." else "Removed.") to {
            run { app.repository.undismiss(before) }
        }
    }

    fun correct(fact: Fact, value: Long, text: String) = run {
        app.repository.decide(fact.id, FactState.CORRECTED) { it.copy(value = value, text = text.trim().take(200)) }
    }

    fun makeTask(id: Long) = run {
        val source = app.repository.items.get(id) ?: return@run
        val task = app.repository.taskFrom(source, source.title, null, System.currentTimeMillis())
        AnalysisWorker.enqueue(app, task.id)
        message.value = "Task added."
        withContext(Dispatchers.Main) { open(Route.item(task.id)) }
    }

    fun saveLinks(noteId: Long) = run {
        val added = app.repository.saveLinks(noteId, System.currentTimeMillis())
        added.forEach {
            AnalysisWorker.enqueue(app, it.id)
            // Refuses private links and does nothing offline, like any link just saved.
            if (app.online.retriever.captured(it.id)) app.online.kick()
        }
        message.value = when {
            added.isEmpty() -> "Every link in this note is already saved."
            added.first().privacy == Privacy.PRIVATE -> "Saved ${added.size} link(s), private like this note."
            else -> "Saved ${added.size} link(s)."
        }
    }

    fun tasksFrom(uuid: String): Flow<List<Item>> = flow {
        app.ready.await()
        emitAll(app.repository.items.observeTasksFrom(uuid))
    }

    /** The owner takes the note's new wording and date for a task made from its old one. */
    fun updateTask(taskId: Long, fact: Fact) = run {
        val task = app.repository.items.get(taskId) ?: return@run
        val due = fact.value.takeIf { it != NO_DAY }
        val start = task.startDay
        if (due != null && start != null && due < start) {
            message.value = "Not updated: the new date is before the start date. Change the start date first."
            return@run
        }
        app.repository.edit(taskId, System.currentTimeMillis()) {
            it.copy(
                title = fact.text.trim().take(120), body = fact.text.trim(), dueDay = due,
                repeatFrom = it.repeatFrom.takeIf { _ -> due == it.dueDay },
            )
        } ?: return@run
        app.repository.decide(fact.id, FactState.ACCEPTED)
        AnalysisWorker.enqueue(app, taskId)
        val dropped = task.dueDay?.takeIf { due == null }
        if (dropped == null) {
            message.value = "Task updated."
        } else {
            undoable.value = "Task updated. The new line has no date, so the due date was cleared." to
                { setDue(taskId, LocalDate.ofEpochDay(dropped)) }
        }
    }

    /** The task stays as it is; the changed line is not offered again. */
    fun keepTask(fact: Fact) = run { app.repository.decide(fact.id, FactState.ACCEPTED) }

    fun setTags(id: Long, text: String) = run {
        app.repository.modify(id) { it.copy(userTags = Tags.store(text.split(',', ' '))) }
    }

    /**
     * Applies [change] to those of [ids] it would alter, and offers to put exactly those back as they
     * were, so undoing never touches an item that was already that way.
     */
    private fun <T> undoably(ids: Collection<Long>, done: String, read: (Item) -> T, write: (Item, T) -> Item, change: (T) -> T) = run {
        val before = LinkedHashMap<Long, T>()
        suspend fun putBack() = before.forEach { (id, value) -> app.repository.modify(id) { write(it, value) } }
        try {
            ids.forEach { id ->
                app.repository.modify(id) { item ->
                    val old = read(item)
                    val new = change(old)
                    if (new == old) item else write(item, new).also { before[id] = old }
                }
            }
        } finally {
            if (before.isNotEmpty()) undoable.value = "$done ${before.size}." to { run { putBack() }; Unit }
        }
    }

    fun setFavorite(ids: Collection<Long>, on: Boolean) =
        undoably(ids, if (on) "Added to favourites:" else "Removed from favourites:", { it.favorite }, { item, v -> item.copy(favorite = v) }) { on }

    fun setArchived(ids: Collection<Long>, on: Boolean): Job {
        val now = System.currentTimeMillis()
        return undoably(ids, if (on) "Archived" else "Unarchived", { it.archivedAt }, { item, v -> item.copy(archivedAt = v) }) {
            // An item already archived keeps the time it was.
            if (on) it ?: now else null
        }
    }

    fun addTags(ids: Collection<Long>, text: String) = run {
        ids.forEach { id ->
            app.repository.modify(id) { it.copy(userTags = Tags.store(Tags.list(it.userTags) + text.split(',', ' '))) }
        }
    }

    fun moveAll(ids: Collection<Long>, folderId: Long?) = run {
        ids.forEach { id -> app.repository.modify(id) { it.copy(folderId = folderId) } }
        app.repository.dropChangedJobs()
    }

    fun addToCollection(ids: Collection<Long>, collectionId: Long) = run {
        ids.forEach { if (app.repository.items.get(it) != null) app.repository.library.join(collectionId, it) }
        app.repository.dropChangedJobs()
    }

    fun trashAll(ids: Collection<Long>) {
        run {
            val now = System.currentTimeMillis()
            val trashed = ArrayList<Long>()
            try {
                ids.forEach { id ->
                    val moved = app.reminders.deleteItem(id) {
                        val there = app.repository.items.get(id)?.deletedAt == null
                        if (there) app.repository.trash(id, now)
                        there
                    }
                    if (moved) {
                        app.importer.stop(id)
                        trashed += id
                    }
                }
            } finally {
                // Offered even if a later one failed, for those already moved.
                if (trashed.isNotEmpty()) undoable.value = "Moved ${trashed.size} to trash." to { trashed.forEach(::restoreFromTrash) }
            }
        }
    }

    fun removeFromCollection(ids: Collection<Long>, collectionId: Long) = run {
        val members = ids.filter { id -> app.repository.library.collectionsOf(id).any { it.id == collectionId } }
        // Leaving forgets the place in the manual order, so it is kept for Undo.
        val places = app.repository.library.memberships().filter { it.collectionId == collectionId && it.itemId in members }
        members.forEach { app.repository.library.leave(collectionId, it) }
        app.repository.dropChangedJobs()
        if (members.isNotEmpty()) {
            undoable.value = "Removed ${members.size} from the collection." to {
                run {
                    addToCollection(members, collectionId).join()
                    places.forEach { app.repository.library.setPosition(collectionId, it.itemId, it.position) }
                }
                Unit
            }
        }
    }

    /** Groups of items with the same file, text or link. Null while looking. */
    val duplicates = MutableStateFlow<List<List<Item>>?>(null)

    fun findDuplicates() = run { duplicates.value = app.repository.duplicates() }

    /** Keeps the first of [group] and folds the others into it, if they are still duplicates. */
    fun merge(group: List<Item>) = run {
        val ids = group.map { it.id }
        var refused: String? = null
        app.reminders.moving(ids.drop(1)) {
            refused = app.repository.merge(ids, System.currentTimeMillis())
            refused == null
        }
        if (refused == null) AnalysisWorker.enqueue(app, ids.first())
        message.value = refused?.let { "Not merged. $it" } ?: "Merged."
        duplicates.value = app.repository.duplicates()
    }

    fun rebuildIndex() = run {
        app.repository.rebuildIndex()
        message.value = "Search index rebuilt."
    }

    fun setRepeat(id: Long, recurrence: Recurrence) = run {
        app.repository.modify(id) { it.copy(recurrence = recurrence, repeatFrom = null) }
    }

    fun setPriority(id: Long, high: Boolean) = run { app.repository.modify(id) { it.copy(priority = if (high) 1 else 0) } }

    fun snooze(reminderId: Long, until: LocalDateTime) = run {
        val at = until.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        message.value = if (app.reminders.snoozeUntil(reminderId, at)) "Snoozed." else "Pick a later time."
    }

    suspend fun sourceId(uuid: String): Long? {
        app.ready.await()
        return app.repository.items.byUuid(uuid)?.takeIf { it.deletedAt == null }?.id
    }

    /** Recordings and photos that could not be saved. Filled by [findWaitingCaptures]. */
    val waitingCaptures = MutableStateFlow<List<File>>(emptyList())

    private suspend fun listWaitingCaptures() = withContext(Dispatchers.IO) {
        waitingCaptures.value = MediaTemp.finished(MediaTemp.pending(app))
    }

    fun findWaitingCaptures() = run { listWaitingCaptures() }

    fun retryWaitingCaptures() = run {
        app.importer.saveWaitingCaptures(MediaTemp.pending(app))?.let { message.value = it }
        listWaitingCaptures()
    }

    /** Only [files], which is what the owner was asked about. */
    fun discardWaitingCaptures(files: List<File>) = run {
        app.importer.discardCaptures(files)
        listWaitingCaptures()
    }

    /** Held in memory only, so it survives rotation but is never written to saved instance state. */
    private var exportPassphrase: CharArray? = null

    /** How the last restore ended, shown until dismissed: it is too important for a passing message. */
    val restored = MutableStateFlow<RestoreResult?>(null)

    private val prefs = application.getSharedPreferences("app", Context.MODE_PRIVATE)

    /** Only on a fresh install: an update means the owner has been here before. */
    val welcome = MutableStateFlow(
        !prefs.getBoolean(WELCOMED, false) &&
            application.packageManager.getPackageInfo(application.packageName, 0).let { it.firstInstallTime == it.lastUpdateTime },
    )

    /** Items as tiles side by side rather than rows, on Home and in the Library. */
    val grid = MutableStateFlow(prefs.getBoolean(GRID, false))

    fun toggleGrid() {
        grid.value = !grid.value
        prefs.edit().putBoolean(GRID, grid.value).apply()
    }

    private val reading = application.getSharedPreferences("reading", Context.MODE_PRIVATE)
    private val places = MutableStateFlow(ReadingPlaces.all(reading.all))

    fun place(itemId: Long, pdf: Boolean, attachmentId: Long = 0): ReadingPlace? =
        places.value.find { it.itemId == itemId && it.pdf == pdf && it.attachmentId == attachmentId }

    /** Remembers [place], or forgets it when [unfinished] says there is nothing to return to. */
    fun keepPlace(place: ReadingPlace, unfinished: Boolean) {
        val key = ReadingPlaces.key(place.itemId, place.pdf, place.attachmentId)
        reading.edit().apply {
            if (unfinished) putString(key, ReadingPlaces.value(place)) else remove(key)
        }.apply()
        val all = ReadingPlaces.all(reading.all)
        all.drop(ReadingPlaces.KEPT).forEach { reading.edit().remove(ReadingPlaces.key(it.itemId, it.pdf, it.attachmentId)).apply() }
        places.value = all.take(ReadingPlaces.KEPT)
    }

    /** The newest places whose item is still there, with its title. */
    val continueReading: StateFlow<List<Pair<ReadingPlace, String>>> = library(emptyList()) {
        // Only reports that an item or file changed, so a trashed item or removed file drops out.
        combine(places, app.repository.reminders.observeSearchable()) { all, _ -> all }.mapLatest { all ->
            val found = ArrayList<Pair<ReadingPlace, String>>()
            for (place in all) {
                val item = app.repository.items.get(place.itemId)?.takeIf { it.deletedAt == null } ?: continue
                // The screen would open another file in place of a removed one.
                if (place.attachmentId != 0L && app.repository.library.attachment(place.attachmentId)?.itemId != item.id) continue
                found += place to item.title
                if (found.size == 3) break
            }
            found
        }
    }

    fun welcomed() {
        welcome.value = false
        prefs.edit().putBoolean(WELCOMED, true).apply()
    }
    val lastBackup = MutableStateFlow(prefs.getLong(LAST_BACKUP, 0))

    /** An unencrypted copy of everything, or of [only] those items, offered only after a warning. */
    fun exportReadable(uri: Uri, only: Set<Long>? = null) = run {
        try {
            val missing = withContext(Dispatchers.IO) {
                val output = app.contentResolver.openOutputStream(uri, "wt") ?: error("No output")
                output.use { ReadableExport(app.repository).export(it, only) }
            }
            val what = only?.let { " of ${it.size} item(s)" }.orEmpty()
            message.value = "Readable copy$what written. It is not encrypted." +
                if (missing > 0) " $missing file(s) could not be read." else ""
        } catch (e: Exception) {
            discard(uri)
            throw e
        }
    }

    /** Writes one stored file, decrypted, where the owner chose. */
    fun saveCopy(stored: String, uri: Uri) = run {
        try {
            withContext(Dispatchers.IO) {
                val output = app.contentResolver.openOutputStream(uri, "wt") ?: error("No output")
                output.use { out -> app.repository.attachments.read(stored).use { it.copyTo(out) } }
            }
            message.value = "Copy saved. It is not encrypted."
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
        val reset = app.repository.requestReading(id)
        if (reset?.captureStatus == CaptureStatus.SAVED) AnalysisWorker.enqueue(app, id)
    }

    /** Removes for good. Used from the trash and for captures that never finished. */
    fun delete(id: Long) = run {
        // Only what is still in the trash: it may have been restored since the question was asked.
        if (app.reminders.deleteItem(id) { app.repository.deleteTrashed(id, Long.MAX_VALUE) }) forget(id)
    }

    private fun forget(id: Long) {
        sessions.remove(id)?.close()
        // If its file is still arriving, stop waiting for it so the rest of the batch continues.
        app.importer.stop(id)
        closeItem(id)
    }

    fun trash(id: Long) = run {
        app.reminders.deleteItem(id) {
            app.repository.trash(id, System.currentTimeMillis())
            true
        }
        app.importer.stop(id)
        closeItem(id)
        undoable.value = "Moved to trash." to { restoreFromTrash(id) }
    }

    fun restoreFromTrash(id: Long) = run {
        app.repository.restoreFromTrash(id) ?: return@run
        app.reminders.rearm(id)
    }

    fun emptyTrash() {
        // What was in the trash when the owner confirmed, not what arrives while this runs.
        val confirmed = System.currentTimeMillis() + 1
        run { app.reminders.purgeTrash(app.repository, confirmed).forEach(::forget) }
    }

    fun setDone(id: Long, done: Boolean) = run {
        val now = System.currentTimeMillis()
        if (done) {
            app.reminders.complete(app.repository, id, now)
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

    fun setDue(id: Long, due: LocalDate?) = change { it.setDue(id, due?.toEpochDay()) }

    /** Runs a repository change; what it returns, if anything, is why it was not made. */
    fun change(block: suspend (Repository) -> String?) = run { block(app.repository)?.let { message.value = it } }

    fun createFolder(name: String, parentId: Long?) = run {
        app.repository.library.insert(Folder(name = name.trim().take(80), parentId = parentId))
    }

    fun updateFolder(folder: Folder) = run {
        app.repository.library.update(folder.copy(name = folder.name.trim().take(80)))
        app.repository.dropChangedJobs()
    }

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
        app.repository.dropChangedJobs()
    }

    fun deleteCollection(id: Long) = run {
        app.repository.deleteCollection(id)
        back()
    }

    fun move(id: Long, folderId: Long?) = run {
        app.repository.modify(id) { it.copy(folderId = folderId) }
        app.repository.dropChangedJobs()
    }

    fun setMember(itemId: Long, collectionId: Long, member: Boolean) = run {
        if (member) app.repository.library.join(collectionId, itemId) else app.repository.library.leave(collectionId, itemId)
        app.repository.dropChangedJobs()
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
                app.reminders.moving(listOf(failedId)) {
                    app.repository.replaceFailed(failedId, result.item.id, System.currentTimeMillis())
                    true
                }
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

    /** The newest session of each item edited and not yet applied or discarded. */
    private val sessions = ConcurrentHashMap<Long, EditorState>()

    /** Serialises every draft read and write. */
    private val draftWrites = Mutex()

    /** Counts editor requests, so a slow load never replaces a newer one. */
    private var loads = 0

    /** Loads a draft if one was left behind, otherwise the item as it is. */
    fun startEditing(itemId: Long) {
        val request = ++loads
        if (editor?.itemId != itemId) editor = null
        run {
            draftWrites.withLock {
                // Whatever an earlier session of this item still holds is written before reading.
                val previous = sessions[itemId]
                val before = previous?.text
                val flushed = previous == null || runCatching { write(previous) }.isSuccess
                val draft = app.repository.library.draft(itemId)
                val item = app.repository.items.get(itemId)
                val loaded = when {
                    !flushed -> previous
                    draft != null -> EditorState(itemId, draft.title, draft.body, draft.baseTitle, draft.baseBody, recovered = true)
                    item != null -> EditorState(itemId, item.title, item.body, item.title, item.body)
                    itemId == EditDraft.NEW_NOTE -> EditorState(itemId, "", "", "", "")
                    else -> null
                }
                withContext(Dispatchers.Main) {
                    if (request != loads) return@withContext
                    if (loaded == null) {
                        message.value = GONE
                        closeItem(itemId)
                        return@withContext
                    }
                    // Keep the session, and its cursor, if it was typed into meanwhile or nothing differs,
                    // as after a rotation or a short detour.
                    val same = previous != null && !previous.closed && (
                        previous.text != before || previous.text == loaded.text &&
                            previous.baseTitle == loaded.baseTitle && previous.baseBody == loaded.baseBody
                        )
                    val session = if (same) previous!! else loaded
                    sessions[itemId] = session
                    editor = session
                }
            }
        }
    }

    /** Remembers what was typed at once, so no later step can work from older text. */
    fun typed(session: EditorState, title: String, body: String) = session.type(title, body)

    /** Called as the owner types. Keeps the text safe without touching the item. */
    fun keepDraft(session: EditorState, title: String, body: String) {
        if (session.closed) return
        typed(session, title, body)
        run { draftWrites.withLock { write(session) } }
    }

    /** Call with [draftWrites] held. Decides from the latest text, whenever it gets to run. */
    private suspend fun write(session: EditorState) {
        if (session.closed || sessions[session.itemId] !== session) return
        val (title, body) = session.text
        if (title != session.baseTitle || body != session.baseBody) {
            app.repository.library.putDraft(
                session.itemId, title, body, session.baseTitle, session.baseBody, System.currentTimeMillis(),
            )
        } else {
            app.repository.library.dropDraft(session.itemId)
        }
    }

    /** Applies the edit and leaves the editor, unless it conflicts or cannot be written. */
    fun finishEditing(session: EditorState, title: String, body: String) {
        typed(session, title, body)
        run { if (draftWrites.withLock { apply(session) }) leave(session) }
    }

    /** Call with [draftWrites] held. False if there was nothing to apply or a choice is needed. */
    private suspend fun apply(session: EditorState): Boolean {
        // A second tap on Done finds nothing left to apply.
        if (session.closed) return false
        val applied = session.text
        val (title, body) = applied
        val now = System.currentTimeMillis()
        var target: Long? = session.itemId
        if (session.itemId == EditDraft.NEW_NOTE) {
            target = if (title.isNotBlank() || body.isNotBlank()) insertNote(title, body).id else null
            app.repository.library.dropDraft(EditDraft.NEW_NOTE)
        } else {
            val draft = EditDraft(session.itemId, title, body, session.baseTitle, session.baseBody, now)
            when (val result = app.repository.commit(draft, now)) {
                Repository.Commit.Saved -> {
                    AnalysisWorker.enqueue(app, session.itemId)
                    message.value = "Saved."
                }
                Repository.Commit.Unchanged -> Unit
                Repository.Commit.Gone -> {
                    // Merged or deleted under the editor: the typed text must not be lost.
                    target = insertNote(title, body).id
                    app.repository.library.dropDraft(session.itemId)
                    message.value = "The item no longer exists, so your text was saved as a new note."
                }
                is Repository.Commit.Conflict -> {
                    app.repository.library.putDraft(session.itemId, title, body, session.baseTitle, session.baseBody, now)
                    withContext(Dispatchers.Main) { session.conflict = result.current }
                    return false
                }
            }
        }
        close(session)
        // Typed while the save was running: offered again as an unsaved edit.
        val later = session.text
        if (later != applied && target != null) {
            // The item is saved already, so a failure here must not leave the editor stuck open.
            runCatching { app.repository.library.putDraft(target, later.first, later.second, title, body, now) }
                .onFailure { message.value = "Saved, but the last keystrokes could not be kept." }
        }
        return true
    }

    private fun close(session: EditorState) {
        session.close()
        sessions.remove(session.itemId, session)
    }

    private suspend fun leave(session: EditorState) = withContext(Dispatchers.Main) {
        if (editor === session) editor = null
        // Only if that editor is still in front; the owner may have moved on.
        if (stack.value.last() == Route.edit(session.itemId)) back()
    }

    enum class Resolution { MINE, SAVED, BOTH }

    fun resolveConflict(session: EditorState, resolution: Resolution) {
        val current = session.conflict ?: return
        session.conflict = null
        if (resolution == Resolution.MINE) {
            session.baseTitle = current.title
            session.baseBody = current.body
            finishEditing(session, session.title, session.body)
            return
        }
        run {
            draftWrites.withLock {
                if (session.closed) return@run
                if (resolution == Resolution.BOTH) insertNote(session.title, session.body)
                app.repository.library.dropDraft(session.itemId)
                close(session)
            }
            leave(session)
        }
    }

    /** Creates the note now, so files can be added to it, and continues editing it. */
    fun saveNewNoteForAttachments(session: EditorState, title: String, body: String, then: (Long) -> Unit) {
        typed(session, title, body)
        run {
            draftWrites.withLock {
                if (session.closed) return@run
                val item = insertNote(session.title, session.body)
                app.repository.library.dropDraft(EditDraft.NEW_NOTE)
                // Handed over on the main thread, so no keystroke falls between the two sessions.
                val (next, front) = withContext(Dispatchers.Main) {
                    val (title, body) = session.text
                    val next = EditorState(item.id, title.ifEmpty { item.title }, body, item.title, item.body)
                    sessions[item.id] = next
                    close(session)
                    val front = stack.value.last() == Route.edit(EditDraft.NEW_NOTE)
                    if (front) {
                        editor = next
                        saved[STACK] = ArrayList(stack.value.dropLast(1) + Route.edit(item.id))
                    }
                    next to front
                }
                // Anything typed while the note was being created, even if the owner has since left.
                write(next)
                if (front) withContext(Dispatchers.Main) { then(item.id) }
            }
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

    /** [fact] is the suggestion being acted on; it stays open unless a reminder was really set. */
    fun remind(
        itemId: Long, text: String, at: LocalDateTime, recurrence: Recurrence, interval: Int = 1, fact: Long? = null,
        fixed: ZoneId? = null,
    ) = run {
        if (schedule(itemId, text, at, recurrence, interval, fixed) && fact != null) app.repository.decide(fact, FactState.ACCEPTED)
    }

    private suspend fun schedule(
        itemId: Long, text: String, at: LocalDateTime, recurrence: Recurrence, interval: Int, fixed: ZoneId? = null,
    ): Boolean {
        val reminder = app.reminders.create(itemId, text, at, recurrence, interval, fixed)
        message.value = when {
            reminder == null -> "That time has passed. Pick a later one."
            !app.reminders.notificationsEnabled() -> "Saved, but notifications are off, so it cannot alert you."
            !app.reminders.canUseExactAlarms() -> "Reminder set. It may arrive late until exact alarms are allowed."
            else -> "Reminder set."
        }
        return reminder != null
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
                "${report.unsavedDrafts} unsaved draft(s) are not in it.".takeIf { report.unsavedDrafts > 0 },
                "${report.unsavedCaptures} unsaved recording(s) or photo(s) are not in it."
                    .takeIf { report.unsavedCaptures > 0 },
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
            AnalysisWorker.enqueuePending(app)
            app.reminders.reconcile()
            restored.value = RestoreResult("Restored ${report.added}. ${report.alreadyPresent} already present.", report.conflicts)
        } catch (e: BackupException) {
            restored.value = RestoreResult(e.message!!)
        } finally {
            passphrase.fill('\u0000')
        }
    }
}
