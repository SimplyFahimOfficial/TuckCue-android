package dev.tuckcue.app.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.tuckcue.app.App
import dev.tuckcue.app.Online
import dev.tuckcue.app.analysis.AiExtraction
import dev.tuckcue.app.analysis.AiFact
import dev.tuckcue.app.analysis.AnalysisWorker
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.policy.Budget
import dev.tuckcue.app.sources.LinkTable
import dev.tuckcue.app.sources.LinkTables
import dev.tuckcue.app.sources.Mapping
import dev.tuckcue.app.sources.TableProblem
import dev.tuckcue.app.sources.Parsed
import dev.tuckcue.app.storage.AiJob
import dev.tuckcue.app.storage.AiResult
import dev.tuckcue.app.storage.BatchProgress
import dev.tuckcue.app.storage.Failure
import dev.tuckcue.app.storage.ImportEntry
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.PastResult
import dev.tuckcue.app.storage.PendingRequest
import dev.tuckcue.app.storage.Source
import dev.tuckcue.app.storage.Tags
import dev.tuckcue.app.storage.Usage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.time.LocalDate

/** Page retrieval, AI requests and imports, as the screens see them. */
@OptIn(ExperimentalCoroutinesApi::class)
class OnlineViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as App

    /** False until storage is open; screens wait for it. */
    val ready = flow {
        runCatching { app.ready.await() }.onSuccess { emit(true) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val online: Online get() = app.online

    /** Goes up whenever a setting changes. */
    val settingsVersion = ready.flatMapLatest { open -> if (open) online.settings.version else MutableStateFlow(0) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    private fun <T> whenReady(source: () -> Flow<T>): Flow<T> = flow { app.ready.await(); emit(Unit) }.flatMapLatest { source() }

    fun item(id: Long): Flow<Item?> = whenReady { app.repository.items.observe(id) }

    fun source(id: Long): Flow<Source?> = whenReady { app.repository.online.observeSource(id) }

    fun result(id: Long): Flow<AiResult?> = whenReady { app.repository.online.observeResult(id) }

    fun history(id: Long): Flow<List<PastResult>> = whenReady { app.repository.online.observeHistory(id) }

    fun deletePast(id: Long) = act {
        app.repository.online.dropPast(id)
        null
    }

    fun job(id: Long): Flow<AiJob?> = whenReady { app.repository.online.observeJob(id) }

    fun usage(provider: ProviderId): Flow<Usage?> =
        whenReady { app.repository.online.observeUsage(Budget.day(System.currentTimeMillis()), provider.name) }

    val batches: Flow<List<BatchProgress>> = whenReady { app.repository.online.observeBatches() }

    val pending: Flow<List<PendingRequest>> = whenReady { app.repository.online.observePending() }

    fun extraction(result: AiResult): AiExtraction? = extraction(result.json)

    fun extraction(json: String): AiExtraction? = runCatching { Json.decodeFromString(AiExtraction.serializer(), json) }.getOrNull()

    /** Outlives the screen, so leaving does not abandon it. A returned string is shown to the owner. */
    fun act(block: suspend Online.() -> String?) {
        app.scope.launch {
            try {
                app.ready.await()
                online.block()?.let { app.message.value = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.message.value = "That did not work (${e.javaClass.simpleName})."
            }
        }
    }

    fun retrieve(id: Long) = act { retriever.request(id).also { if (it == null) kick() } }

    fun removeContent(id: Long) = act {
        app.repository.dropSource(id)
        "Downloaded content removed. The link is still saved."
    }

    /** Words to show in the reader, set when a fact's source is opened. */
    var highlight: String? = null

    fun addTags(id: Long, tags: List<String>) = act {
        app.repository.modify(id) { it.copy(userTags = Tags.store(Tags.list(it.userTags) + tags)) }
        "Tags added."
    }

    fun useTitle(id: Long, title: String) = act {
        app.repository.edit(id, System.currentTimeMillis()) { it.copy(title = title.take(120), titleEdited = true) }
        AnalysisWorker.enqueue(app, id)
        "Title changed."
    }

    /** A task the owner asked for from a suggestion, pointing back at its source. */
    fun addTask(id: Long, fact: AiFact) = act {
        val source = app.repository.items.get(id) ?: return@act "This item no longer exists."
        val due = fact.date?.let { runCatching { LocalDate.parse(it).toEpochDay() }.getOrNull() }
        app.repository.taskFrom(source, fact.text, due, System.currentTimeMillis())
        "Task added."
    }

    // ---- Import

    val importPreview = MutableStateFlow<Parsed?>(null)
    val pasted = mutableStateOf("")

    /** Positions in the preview that the owner unticked. */
    val excluded = mutableStateOf(emptySet<Int>())

    /** A CSV or JSON list waiting for its columns to be chosen. */
    val table = MutableStateFlow<LinkTable?>(null)
    val mapping = mutableStateOf(Mapping(-1))

    private fun show(found: LinkTable) {
        mapping.value = LinkTables.guess(found)
        table.value = found
    }

    /** The dry run: what [mapping] would import, checked against the library. Nothing is saved. */
    suspend fun dryRun(found: LinkTable, mapping: Mapping): Parsed {
        app.ready.await()
        return withContext(Dispatchers.Default) { online.imports.mark(LinkTables.read(found, mapping)) }
    }

    /** From the column choice to the list of links to tick. */
    fun choose(parsed: Parsed) = show(parsed)

    private fun show(parsed: Parsed) {
        table.value = null
        excluded.value = emptySet()
        importPreview.value = parsed
    }
    var importName = "Pasted links"
        private set

    fun showFiles(batch: Long, show: (List<ImportEntry>) -> Unit) {
        viewModelScope.launch {
            app.ready.await()
            show(app.repository.online.entries(batch))
        }
    }

    fun showReport(batch: Long, show: (List<Failure>) -> Unit) {
        viewModelScope.launch {
            app.ready.await()
            show(app.repository.online.failures(batch))
        }
    }

    fun preview(text: String, name: String = "Pasted links") = act {
        importName = name
        // Pasted JSON gets the column choice too; anything that only looks like it is read as a list.
        val json = text.trimStart().let { it.startsWith("[") || it.startsWith("{") }
        val found = if (json) runCatching { LinkTables.json(text) }.getOrNull() else null
        if (found != null) {
            show(found)
            null
        } else {
            val parsed = imports.preview(text)
            show(parsed)
            if (parsed.candidates.isEmpty()) "No web links were found." else null
        }
    }

    /** Reads a bookmark export, a CSV or JSON list, or a text file of links, up to 10 MB. */
    fun previewFile(uri: Uri) = act {
        val (name, text) = withContext(Dispatchers.IO) {
            val resolver = app.contentResolver
            val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: "Imported file"
            val bytes = resolver.openInputStream(uri)?.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(1 shl 16)
                while (out.size() <= MAX_IMPORT_BYTES) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            } ?: error("No input")
            require(bytes.size <= MAX_IMPORT_BYTES) { "too large" }
            name to bytes.decodeToString()
        }
        importName = name
        val extension = name.substringAfterLast('.', "").lowercase()
        if (extension in setOf("csv", "tsv", "json")) {
            try {
                show(if (extension == "json") LinkTables.json(text) else LinkTables.csv(text))
                null
            } catch (e: TableProblem) {
                e.message
            }
        } else {
            val parsed = imports.preview(text)
            show(parsed)
            if (parsed.candidates.isEmpty()) "No web links were found in that file." else null
        }
    }

    private companion object {
        const val MAX_IMPORT_BYTES = 10 shl 20
    }
}
