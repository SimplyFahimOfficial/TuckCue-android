package dev.tuckcue.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.capture.SharePayload
import dev.tuckcue.app.capture.ShareViewModel
import dev.tuckcue.app.storage.ItemCollection
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ShareCollectionTest {
    @Test
    fun theChosenCollectionHoldsWhatThisShareSaved(): Unit = runBlocking {
        app.ready.await()
        val library = app.repository.library
        val first = library.insert(ItemCollection(name = "Synthetic first"))
        val second = library.insert(ItemCollection(name = "Synthetic second"))
        val model = ShareViewModel(app)
        model.start(SharePayload(text = "https://example.org/${UUID.randomUUID()}"))
        eventually(60_000) { model.state.value.done }
        val id = model.state.value.results.single().item.id
        try {
            suspend fun memberOf() = library.collectionsOf(id).map { it.id }
            model.setCollection(first)
            model.setCollection(second)
            eventually { memberOf() == listOf(second) }
            model.setCollection(null)
            eventually { memberOf().isEmpty() }
            assertEquals(null, model.state.value.collectionId)
        } finally {
            app.repository.delete(id)
            library.deleteCollection(first)
            library.deleteCollection(second)
        }
    }
}
