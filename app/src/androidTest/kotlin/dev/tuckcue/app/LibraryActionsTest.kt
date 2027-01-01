package dev.tuckcue.app

import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.sources.BatchImport
import dev.tuckcue.app.sources.LinkTables
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.ItemCollection
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.PlanEntry
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.ReadableExport
import dev.tuckcue.app.storage.SavedSearch
import dev.tuckcue.app.ui.MainViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

/** Bulk actions, their undo, and exporting a selection. */
@RunWith(AndroidJUnit4::class)
class LibraryActionsTest {
    private val job = Job()
    private val model by lazy { MainViewModel(app, SavedStateHandle(), CoroutineScope(job + Dispatchers.Default)) }

    private fun act(block: MainViewModel.() -> Unit) = runBlocking {
        model.block()
        job.children.toList().joinAll()
    }

    private fun undo() = act { undoable.value!!.second() }

    private suspend fun note(title: String, change: Item.() -> Item = { this }) =
        app.repository.insert(Item(kind = Kind.NOTE, title = title, createdAt = 1).change())

    private suspend fun get(item: Item) = app.repository.items.get(item.id)!!

    private suspend fun removing(vararg items: Item, block: suspend () -> Unit) {
        try {
            block()
        } finally {
            items.forEach { app.repository.delete(it.id) }
        }
    }

    @Test
    fun undoingArchiveAndFavouriteLeavesAlreadyChangedItemsAlone(): Unit = runBlocking {
        app.ready.await()
        val plain = note("Synthetic plain")
        val done = note("Synthetic done") { copy(archivedAt = 5, favorite = true) }
        removing(plain, done) {
            act { setArchived(listOf(plain.id, done.id), true) }
            assertNotNull(get(plain).archivedAt)
            assertEquals(5L, get(done).archivedAt)
            undo()
            assertNull(get(plain).archivedAt)
            assertEquals("it was archived before", 5L, get(done).archivedAt)

            act { setFavorite(listOf(plain.id, done.id), true) }
            undo()
            assertEquals(false, get(plain).favorite)
            assertEquals(true, get(done).favorite)
        }
    }

    @Test
    fun undoingTrashRestoresOnlyWhatThisMoved(): Unit = runBlocking {
        app.ready.await()
        val kept = note("Synthetic kept")
        val gone = note("Synthetic gone") { copy(deletedAt = 7) }
        removing(kept, gone) {
            act { trashAll(listOf(kept.id, gone.id)) }
            assertNotNull(get(kept).deletedAt)
            assertEquals(7L, get(gone).deletedAt)
            undo()
            // The restore runs as its own action.
            eventually { get(kept).deletedAt == null }
            assertEquals(7L, get(gone).deletedAt)
        }
    }

    @Test
    fun removingFromACollectionCanBeUndone(): Unit = runBlocking {
        app.ready.await()
        val item = note("Synthetic member")
        val collection = app.repository.library.insert(ItemCollection(name = "Synthetic"))
        try {
            removing(item) {
                act { addToCollection(listOf(item.id), collection) }
                act { removeFromCollection(listOf(item.id), collection) }
                assertTrue(app.repository.library.collectionsOf(item.id).isEmpty())
                undo()
                eventually { app.repository.library.collectionsOf(item.id).size == 1 }
            }
        } finally {
            app.repository.library.deleteCollection(collection)
        }
    }

    @Test
    fun aMappedTableIsCheckedAgainstTheLibraryWithoutSaving(): Unit = runBlocking {
        app.ready.await()
        TestLibrary().use { library ->
            val repository = library.repository
            repository.insert(
                Item(kind = Kind.URL, title = "Held", body = "https://example.com/a", sourceUrl = "https://example.com/a", createdAt = 1),
            )
            val table = LinkTables.csv("url,title\nhttps://example.com/a,A\nhttps://example.com/b,B\nftp://example.com/c,C")
            val imports = BatchImport(repository, app.online.retriever)
            val parsed = imports.mark(LinkTables.read(table, LinkTables.guess(table)))
            assertEquals(listOf(true, false), parsed.candidates.map { it.duplicate })
            assertEquals(1, parsed.problems.size)
            assertEquals(1, repository.items.all().size)
        }
    }

    @Test
    fun linksInAPrivateNoteAreSavedOnceAndStayPrivate(): Unit = runBlocking {
        TestLibrary().use { library ->
            val repository = library.repository
            val body = "See https://example.com/a and https://example.com/b, again https://example.com/a?utm_source=x"
            val note = repository.insert(Item(kind = Kind.NOTE, title = "Synthetic", body = body, sourceUrl = "https://example.com/a", createdAt = 1))
            val added = repository.saveLinks(note.id, 2)
            assertEquals(listOf("https://example.com/a", "https://example.com/b"), added.map { it.sourceUrl })
            assertTrue(added.all { it.kind == Kind.URL && it.privacy == Privacy.PRIVATE && it.sourceUuid == note.uuid })
            assertTrue("a second time adds nothing", repository.saveLinks(note.id, 3).isEmpty())
        }
    }

    @Test
    fun aSelectionExportHoldsOnlyWhatWasChosen(): Unit = runBlocking {
        TestLibrary().use { library ->
            val repository = library.repository
            val chosen = repository.insert(Item(kind = Kind.NOTE, title = "Chosen", body = "chosen words", createdAt = 1))
            val other = repository.insert(Item(kind = Kind.NOTE, title = "Other", body = "other words", createdAt = 1))
            repository.knowledge.insert(SavedSearch(name = "Everything", query = "other"))
            repository.knowledge.insert(PlanEntry(plan = "Week", itemId = other.id, note = "other plan"))
            val bytes = ByteArrayOutputStream().also { ReadableExport(repository).export(it, setOf(chosen.id)) }.toByteArray()
            val files = buildMap {
                ZipInputStream(bytes.inputStream()).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        put(entry.name, zip.readBytes().decodeToString())
                    }
                }
            }
            assertEquals(setOf("items/${chosen.id}-Chosen.md", "index.json"), files.keys)
            assertTrue(files.values.none { "other" in it.lowercase() })
        }
    }
}
