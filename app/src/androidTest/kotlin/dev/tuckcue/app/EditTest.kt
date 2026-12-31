package dev.tuckcue.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.analysis.AnalysisPipeline
import dev.tuckcue.app.extract.ContentExtractor
import dev.tuckcue.app.extract.LocalFacts
import dev.tuckcue.app.extract.Ocr
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Search follows the owner's edits at once, before and whatever the analysis does afterwards. */
@RunWith(AndroidJUnit4::class)
class EditTest {
    private lateinit var library: TestLibrary
    private val repository get() = library.repository

    @Before fun setUp() { library = TestLibrary() }

    @After fun tearDown() = library.close()

    private suspend fun analysedNote(body: String): Item {
        val item = repository.insert(Item(kind = Kind.NOTE, title = "fee", body = body, createdAt = 1))
        AnalysisPipeline(repository, ContentExtractor(repository.attachments, Ocr(targetContext))).analyze(item.id)
        return repository.items.get(item.id)!!
    }

    private suspend fun found(query: String) = repository.search(query).second.map { it.id }

    private suspend fun edit(id: Long, body: String) = repository.edit(id, 2) { it.copy(body = body) }!!

    @Test
    fun anEditedAmountIsFoundByTheNewValueOnly(): Unit = runBlocking {
        val item = analysedNote("Pay ₹500 fee")
        assertEquals(listOf(item.id), found("amount<1000"))
        edit(item.id, "Pay ₹1500 fee")
        // No analysis has run since the edit.
        assertEquals(emptyList<Long>(), found("amount<1000"))
        assertEquals(listOf(item.id), found("amount>1000"))
    }

    @Test
    fun aRemovedAmountOrDateIsNoLongerFound(): Unit = runBlocking {
        val item = analysedNote("Pay ₹500 by 2027-02-05")
        assertEquals(listOf(item.id), found("date:2027-02-05"))
        edit(item.id, "Paid")
        assertEquals(emptyList<Long>(), found("amount<1000"))
        assertEquals(emptyList<Long>(), found("date:2027-02-05"))
    }

    @Test
    fun aChangedDateIsFoundByTheNewDate(): Unit = runBlocking {
        val item = analysedNote("Exam on 2027-02-05")
        edit(item.id, "Exam on 2027-03-09")
        assertEquals(emptyList<Long>(), found("date:2027-02-05"))
        assertEquals(listOf(item.id), found("date:2027-03-09"))
    }

    @Test
    fun anAnalysisOfTheOldTextFinishingLateIsDiscarded(): Unit = runBlocking {
        val item = analysedNote("Pay ₹500 fee")
        val oldFacts = LocalFacts.of(item)
        edit(item.id, "Pay ₹1500 fee")
        // What a run that started before the edit tries to write when it finishes.
        assertFalse(repository.applyAnalysis(item.id, item.revision, oldFacts) { it.copy(summary = "about ₹500") })
        assertEquals(emptyList<Long>(), found("amount<1000"))
        assertEquals("", repository.items.get(item.id)!!.summary)
    }

    @Test
    fun aFailedReanalysisLeavesTheEditedFacts(): Unit = runBlocking {
        val item = analysedNote("Pay ₹500 fee")
        val edited = edit(item.id, "Pay ₹1500 fee")
        repository.applyAnalysis(item.id, edited.revision, null) {
            it.copy(analysisStatus = AnalysisStatus.FAILED, analyzedRevision = it.revision)
        }
        assertEquals(listOf(item.id), found("amount>1000"))
        assertEquals(emptyList<Long>(), found("amount<1000"))
    }

    @Test
    fun rapidEditsLeaveOnlyTheLastText(): Unit = runBlocking {
        val item = analysedNote("Pay ₹100 fee")
        listOf("Pay ₹200 fee", "Pay ₹300 fee", "Pay ₹4000 fee").forEach { edit(item.id, it) }
        assertEquals(emptyList<Long>(), found("amount<1000"))
        assertEquals(listOf(item.id), found("amount>3000"))
    }

    @Test
    fun aBodyEditDropsAiOutputButATitleEditKeepsIt(): Unit = runBlocking {
        val item = analysedNote("Pay ₹500 fee")
        repository.modify(item.id) { it.copy(summary = "AI summary", tags = "finance", aiRevision = it.revision) }
        val renamed = repository.edit(item.id, 2) { it.copy(title = "renamed", titleEdited = true) }!!
        assertEquals("AI summary" to "finance", renamed.summary to renamed.tags)
        assertEquals(listOf(item.id), found("amount<1000"))
        val rewritten = edit(item.id, "Pay ₹1500 fee")
        assertEquals(Triple("", "", 0), Triple(rewritten.summary, rewritten.tags, rewritten.aiRevision))
        assertEquals(AnalysisStatus.PENDING, rewritten.analysisStatus)
    }

    @Test
    fun editingAFailedCaptureKeepsItsReason(): Unit = runBlocking {
        val failed = repository.insert(
            Item(
                kind = Kind.VIDEO, title = "lost", captureStatus = CaptureStatus.FAILED, analysisStatus = AnalysisStatus.UNSUPPORTED,
                analysisNote = "Access to the file was denied or has expired. Share it again.", createdAt = 1,
            ),
        )
        val edited = edit(failed.id, "caption ₹50")
        assertEquals(failed.analysisNote, edited.analysisNote)
        assertEquals(AnalysisStatus.UNSUPPORTED, edited.analysisStatus)
        assertEquals(listOf(failed.id), found("amount<100"))
    }
}
