package dev.tuckcue.app.assistant

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.tuckcue.app.App
import androidx.room3.withWriteTransaction
import dev.tuckcue.app.analysis.AnalysisWorker
import dev.tuckcue.app.extract.LocalFacts
import dev.tuckcue.app.planning.Organizer
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.storage.ChatTurn
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Resurfaced
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

data class AssistantState(
    val question: String = "",
    val answer: Answer? = null,
    val collectionId: Long? = null,
    val searching: Boolean = false,
    /** Open while the owner reads what would be sent. */
    val preview: CloudPreview? = null,
    /** Excerpt ids ticked for sending. Private ones start unticked. */
    val included: Set<String> = emptySet(),
    val sending: Boolean = false,
    val cloud: CloudAnswer? = null,
    val cloudError: String? = null,
    /** Items picked in the Library or on an item's screen; questions read only these. */
    val scope: List<Long> = emptyList(),
)

/** A past turn with the items it rested on that still exist. */
data class TurnView(val turn: ChatTurn, val sources: List<Item>)

class AssistantViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as App
    val state = MutableStateFlow(AssistantState())
    val picks = MutableStateFlow<List<Pick>>(emptyList())
    private var working: Job? = null
    private var sending: Job? = null

    /** False when the library cannot be opened; the main screen already says why. */
    private suspend fun open() = runCatching { app.ready.await() }.isSuccess

    @OptIn(ExperimentalCoroutinesApi::class)
    val turns = flow { if (open()) emit(Unit) }
        .flatMapLatest { app.repository.knowledge.observeTurns(30) }
        .map { turns ->
            turns.map { turn ->
                val sources = turn.sources.split(' ').filter { it.isNotEmpty() }.take(SOURCES_SHOWN)
                    .mapNotNull { app.repository.items.byUuid(it) }.filter { it.deletedAt == null }
                TurnView(turn, sources)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        // Turning the cloud off or removing the key cancels a request in flight.
        viewModelScope.launch {
            if (!open()) return@launch
            app.online.settings.version.collect {
                val preview = state.value.preview ?: return@collect
                if (state.value.sending && (app.online.settings.mode != NetworkMode.CLOUD || !app.online.credentials.has(preview.provider))) {
                    cancelSending("Cancelled because the cloud was turned off or the key removed.")
                }
            }
        }
    }

    private fun work(block: suspend () -> Unit) {
        working?.cancel()
        working = viewModelScope.launch {
            state.update { it.copy(searching = true) }
            try {
                withContext(Dispatchers.Default) {
                    app.ready.await()
                    block()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Type only: messages may contain content.
                Log.e("TuckCue", "Assistant failed: ${e.javaClass.simpleName}")
                app.message.value = "That did not work (${e.javaClass.simpleName})."
            }
            state.update { it.copy(searching = false) }
        }
    }

    fun ask(question: String) {
        val text = question.trim().take(500)
        if (text.isEmpty()) return
        val previous = state.value.answer?.request
        val scope = state.value.scope
        work { run(text, Interpreter.interpret(text, LocalDate.now(), previous).copy(only = scope), record = true) }
    }

    /** Starts over with only [ids] to answer from. */
    fun askAbout(ids: List<Long>) {
        sending?.cancel()
        val chosen = ids.take(MAX_SCOPE)
        state.update { AssistantState(collectionId = it.collectionId, scope = chosen) }
        work { run(if (chosen.size == 1) "About one item" else "About ${chosen.size} items", Request(only = chosen), record = false) }
    }

    /** Keeps the answer on screen as a note of its own, linked to the items it cites. */
    fun saveAsNote(open: (Long) -> Unit) {
        val current = state.value
        val answer = current.answer ?: return
        work {
            val cited = current.cloud?.cited?.map { it.itemId } ?: answer.hits.map { it.item.id }
            // Marked in the same transaction, so analysis never sees the quotations as the owner's own words.
            val note = app.repository.db.withWriteTransaction {
                val saved = Organizer(app.repository).noteFrom(current.question, noteText(answer, current.cloud), cited, System.currentTimeMillis())
                saved.copy(meta = LocalFacts.SAVED_ANSWER).also { app.repository.update(it) }
            }
            AnalysisWorker.enqueue(app, note.id)
            withContext(Dispatchers.Main) { open(note.id) }
        }
    }

    /** Runs the same question without one filter the owner says was misread. */
    fun remove(chip: Chip) {
        if (chip.type == Chip.Type.SCOPE) state.update { it.copy(scope = emptyList()) }
        val current = state.value
        val request = current.answer?.request?.without(chip) ?: return
        work { run(current.question, request, record = false) }
    }

    fun chooseCollection(id: Long) {
        val current = state.value
        val request = current.answer?.request?.takeIf { it.thisCollection }
            ?: Request(thisCollection = true, intent = Intent.SUMMARIZE)
        val question = current.question.takeIf { current.answer?.request?.thisCollection == true } ?: "Summarise this collection"
        state.update { it.copy(collectionId = id) }
        work { run(question, request, record = true) }
    }

    private suspend fun run(question: String, request: Request, record: Boolean) {
        val answer = Assistant(app.repository).answer(request, state.value.collectionId)
        show(question, answer, record)
    }

    fun summarize(itemId: Long) = work {
        val answer = Assistant(app.repository).summarize(itemId)
        show("Summarise " + (answer.hits.firstOrNull()?.item?.title ?: "item"), answer, record = true)
    }

    private suspend fun show(question: String, answer: Answer, record: Boolean) {
        sending?.cancel()
        state.update {
            it.copy(question = question, answer = answer, preview = null, sending = false, cloud = null, cloudError = null)
        }
        // Only the headline is kept: titles and quotes are read from the items, so they go when the items do.
        if (record && !answer.chooseCollection) {
            app.repository.knowledge.insert(
                ChatTurn(
                    question = question, answer = answer.headline, sources = answer.hits.joinToString(" ") { it.item.uuid },
                    origin = ON_PHONE, createdAt = System.currentTimeMillis(),
                ),
            )
        }
    }

    fun preview() {
        val current = state.value
        val answer = current.answer ?: return
        if (answer.hits.isEmpty()) return
        work {
            val preview = app.online.answers.preview(current.question, answer.request.terms, answer.hits.map { it.item.id })
            state.update {
                it.copy(
                    preview = preview, included = preview.defaultIncluded, cloud = null, cloudError = null,
                )
            }
        }
    }

    fun include(id: String, on: Boolean) = state.update { it.copy(included = if (on) it.included + id else it.included - id) }

    fun closePreview() {
        sending?.cancel()
        state.update { it.copy(preview = null, sending = false, cloudError = null) }
    }

    /** One press, at most one request. */
    fun send() {
        val current = state.value
        val preview = current.preview ?: return
        if (current.sending) return
        val chosen = preview.excerpts.filter { it.id in current.included }
        state.update { it.copy(sending = true, cloudError = null) }
        sending = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.Default) { app.online.answers.send(preview, chosen) }
                when (result) {
                    is CloudResult.Refused -> state.update { it.copy(sending = false, cloudError = result.reason) }
                    is CloudResult.Answered -> {
                        state.update { it.copy(sending = false, preview = null, cloud = result.answer) }
                        app.repository.knowledge.insert(
                            ChatTurn(
                                // Everything sent, so deleting any of it also deletes the answer.
                                question = preview.question, answer = result.answer.text, sources = chosen.joinToString(" ") { it.uuid },
                                origin = result.answer.origin, createdAt = System.currentTimeMillis(),
                            ),
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("TuckCue", "Cloud answer failed: ${e.javaClass.simpleName}")
                state.update { it.copy(sending = false, cloudError = "That did not work (${e.javaClass.simpleName}).") }
            }
        }
    }

    fun cancelSending(reason: String = "Cancelled. A request already received by the provider cannot be recalled.") {
        sending?.cancel()
        state.update { it.copy(sending = false, cloudError = reason) }
    }

    fun deleteTurn(id: Long) = viewModelScope.launch { app.repository.knowledge.dropTurn(id) }

    fun clearHistory() = viewModelScope.launch {
        app.repository.knowledge.clearTurns()
        state.update { AssistantState(collectionId = it.collectionId) }
    }

    fun refreshPicks() = viewModelScope.launch {
        if (!open()) return@launch
        picks.value = if (!ResurfacingPrefs(app).on) emptyList() else withContext(Dispatchers.Default) {
            Resurfacing.load(app.repository.db, PICKS)
        }
    }

    /** [offerUndo] is handed the way back once the dismissal is stored. */
    fun dismissPick(itemId: Long, offerUndo: (() -> Unit) -> Unit = {}) = viewModelScope.launch {
        val knowledge = app.repository.knowledge
        // Never shown reads the same as no row at all.
        val before = knowledge.resurfaced().find { it.itemId == itemId } ?: Resurfaced(itemId, 0)
        knowledge.put(Resurfaced(itemId, System.currentTimeMillis(), dismissed = true))
        picks.update { list -> list.filterNot { it.id == itemId } }
        refreshPicks()
        offerUndo {
            viewModelScope.launch {
                // The item may have been deleted since, and its row with it.
                if (app.repository.items.get(itemId) != null) knowledge.put(before)
                refreshPicks()
            }
        }
    }

    companion object {
        const val ON_PHONE = "On this phone"
        private const val PICKS = 4
        private const val SOURCES_SHOWN = 5
        private const val MAX_SCOPE = 200

        /**
         * The answer with the words it rests on, so the note stands by itself. A cloud answer keeps only the
         * sources it cites.
         */
        fun noteText(answer: Answer, cloud: CloudAnswer?): String = buildString {
            appendLine(answer.headline)
            answer.note?.let { appendLine(it) }
            cloud?.let {
                appendLine("\nFrom ${it.origin}. Check it against the sources.\n${it.text}")
                if (!it.enough) appendLine("The provider said the excerpts do not fully answer this.")
            }
            val cited = cloud?.cited?.mapTo(HashSet()) { it.itemId }
            val hits = answer.hits.filter { cited == null || it.item.id in cited }
            answer.summary.filter { it.sentences.isNotEmpty() && (cited == null || it.item.id in cited) }.forEach { part ->
                appendLine("\n${part.item.title}")
                part.sentences.forEach { appendLine("• $it") }
            }
            answer.planned.forEach { appendLine("• $it") }
            if (hits.isNotEmpty()) appendLine("\nSources")
            hits.forEach { hit ->
                appendLine("• ${hit.item.title}")
                hit.quote?.let { appendLine("  “${it.trim()}”") }
            }
        }.trim()
    }
}
