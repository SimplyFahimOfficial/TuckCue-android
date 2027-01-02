package dev.tuckcue.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import dev.tuckcue.app.App
import dev.tuckcue.app.analysis.AnalysisWorker
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.planning.Catalog
import dev.tuckcue.app.planning.Catalogs
import dev.tuckcue.app.planning.Lookup
import dev.tuckcue.app.planning.Organizer
import dev.tuckcue.app.storage.Entry
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.KnowledgeDao
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Repository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.tuckcue.app.storage.TypeCount

/** Types, links, cards, plans and saved searches, as the screens see them. */
@OptIn(ExperimentalCoroutinesApi::class)
class KnowledgeViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as App

    private val repository: Repository get() = app.repository

    /** Waits for storage, then follows [source]. */
    fun <T> observe(source: KnowledgeDao.() -> Flow<T>): Flow<T> =
        flow { app.ready.await(); emit(Unit) }.flatMapLatest { repository.knowledge.source() }

    /** One read once storage is open. */
    suspend fun <T> read(block: suspend Repository.() -> T): T {
        app.ready.await()
        // Screens call this from the main thread, and some of what they read is slow to work through.
        return withContext(Dispatchers.Default) { repository.block() }
    }

    /** Titles for picking an item: what the search finds, or the newest when nothing is typed. */
    suspend fun find(text: String): List<Pair<Long, String>> = read {
        if (text.isBlank()) {
            items.observePage(30).first().map { it.id to it.title }
        } else {
            search(text, 30).second.map { it.id to it.title }
        }
    }

    /** Outlives the screen, so leaving does not abandon it. A returned string is shown to the owner. */
    fun act(block: suspend Organizer.() -> String?) {
        app.scope.launch {
            try {
                app.ready.await()
                Organizer(repository).block()?.let { app.message.value = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.message.value = "That did not work (${e.javaClass.simpleName})."
            }
        }
    }

    /** Runs [write] on the DAO directly, for changes that need nothing else. */
    fun write(change: suspend KnowledgeDao.() -> Unit) = act { repository.knowledge.change(); null }

    /** The owner confirmed what a picture was read as. */
    fun useReading(itemId: Long, type: EntryType, name: String) = act {
        val now = System.currentTimeMillis()
        if (repository.knowledge.entry(itemId) == null) setEntry(itemId, type, null, emptyMap(), "", now)
        else updateEntry(itemId, now) { it.copy(type = type) }
        if (repository.edit(itemId, now) { it.copy(title = name.take(120), titleEdited = true) } == null) return@act null
        AnalysisWorker.enqueue(app, itemId)
        "Saved as ${type.label}."
    }

    /** Makes a note, queues it for reading like any other, and opens it. */
    fun makeNote(open: (String) -> Unit, nothing: String, make: suspend Organizer.() -> Item?) = act {
        val note = make() ?: return@act nothing
        AnalysisWorker.enqueue(app, note.id)
        withContext(Dispatchers.Main) { open(Route.item(note.id)) }
        null
    }

    suspend fun lookupAllowed(): Boolean = read { app.online.settings.mode != NetworkMode.OFFLINE }

    suspend fun isPrivate(itemId: Long): Boolean = read { items.get(itemId)?.let { effectivePrivacy(it) } == Privacy.PRIVATE }

    /** Sends [query] and nothing else. The gate is checked again by the client. */
    suspend fun lookup(itemId: Long, catalog: Catalog, query: String, type: EntryType): Lookup = read {
        Catalogs.searchFor(this, app.online.settings, app.online.fetcher, itemId, catalog, query, type)
    }

    fun entry(itemId: Long): Flow<Entry?> = observe { observeEntry(itemId) }

    val typeCounts: Flow<List<TypeCount>> = observe { observeTypeCounts() }
}
