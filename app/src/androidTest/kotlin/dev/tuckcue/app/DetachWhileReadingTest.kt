package dev.tuckcue.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.analysis.AnalysisPipeline
import dev.tuckcue.app.extract.ContentExtractor
import dev.tuckcue.app.extract.Ocr
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DetachWhileReadingTest {
    private val ocr = Ocr(targetContext)

    @Test
    fun aPictureRemovedDuringItsReadingLeavesNoTextOnTheItem(): Unit = runBlocking {
        TestLibrary().use { library ->
            val repository = library.repository
            val item = repository.insert(Item(kind = Kind.NOTE, title = "Holder", body = "", createdAt = 1))
            val picture = repository.attachments.write(words("Synthetic wombatron receipt").png().inputStream())
            val added = repository.attach(item.id, picture, "receipt.png", "image/png")!!
            val pipeline = AnalysisPipeline(repository, ContentExtractor(repository.attachments, ocr, repository))
            // Recognitions run one at a time, so holding the engine keeps this one back while its file goes.
            lateinit var analysis: Job
            ocr.holding {
                analysis = launch { pipeline.analyze(item.id) }
                eventually { repository.library.attachment(added.id)?.status == AnalysisStatus.RUNNING }
                // Long enough for the file to be opened and decoded.
                delay(1_000)
                repository.detach(added.id)
                assertTrue("the picture must still be waiting to be read", analysis.isActive)
            }
            analysis.join()
            assertEquals(emptyList<Any>(), repository.knowledge.segments(item.id))
            assertEquals(emptyList<Long>(), repository.search("wombatron").second.map { it.id })
        }
    }
}
