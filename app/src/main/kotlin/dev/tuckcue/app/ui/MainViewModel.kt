package dev.tuckcue.app.ui

import android.app.Application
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

data class ListState(val items: List<Item> = emptyList(), val filters: String = "", val searching: Boolean = false)

data class Draft(val text: String = "", val revision: Long = 0)

private const val DRAFT_TEXT = "draftText"
private const val DRAFT_REVISION = "draftRevision"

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
    }
    val selected = MutableStateFlow<Long?>(null)
    val message = app.message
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

    val list: StateFlow<ListState> = ready.flatMapLatest {
        combine(query, app.repository.items.observeRecent()) { text, recent -> text to recent }
            .mapLatest { (text, recent) ->
                if (text.isBlank()) {
                    ListState(recent)
                } else {
                    val (parsed, results) = app.repository.search(text)
                    ListState(results, parsed.describe(), searching = true)
                }
            }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ListState())

    val detail: StateFlow<DetailState?> = ready.flatMapLatest { selected }.flatMapLatest { id ->
        if (id == null) {
            flowOf(null)
        } else {
            combine(app.repository.items.observe(id), app.repository.reminders.observeFor(id)) { item, reminders ->
                item?.let { DetailState(it, reminders, suggestions(it), SearchQuery.parse(query.value).terms) }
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
        return LocalAnalyzer.analyze(item.body + "\n" + item.extractedText, reference).actions.take(10)
    }

    /** Held in memory only, so it survives rotation but is never written to saved instance state. */
    private var exportPassphrase: CharArray? = null

    // The application scope: leaving the screen must not abandon an import, export or restore.
    private fun run(block: suspend () -> Unit): Job {
        return actions.launch {
            try {
                app.ready.await()
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                message.value = (e as? dev.tuckcue.app.storage.BackupException)?.message
                    ?: "That did not work (${e.javaClass.simpleName})."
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
                val url = dev.tuckcue.app.capture.SharedText.urls(text).firstOrNull()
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

    fun delete(id: Long) = run {
        app.reminders.deleteItem(id) { app.repository.delete(id) }
        // If its file is still arriving, stop waiting for it so the rest of the batch continues.
        app.importer.stop(id)
        selected.update { if (it == id) null else it }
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
            message.value = "Restored ${report.added}. ${report.alreadyPresent} already present."
        } finally {
            passphrase.fill('\u0000')
        }
    }
}
