package dev.tuckcue.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.OnlineDao
import dev.tuckcue.app.storage.AiJob
import dev.tuckcue.app.network.Gate
import androidx.room3.useReaderConnection
import androidx.room3.Transactor
import dev.tuckcue.app.analysis.AiQueue
import dev.tuckcue.app.analysis.HttpReply
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.network.Fetch
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.policy.Budget
import dev.tuckcue.app.storage.AiResult
import dev.tuckcue.app.storage.EntryState
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.LinkState
import dev.tuckcue.app.storage.Privacy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Stale operations, replacement requests and timing windows in the AI and retrieval queues. Races are
 * made deterministic by holding the database's write transaction while the competing call starts.
 */
@RunWith(AndroidJUnit4::class)
class StabilizationTest {
    private val fixture = OnlineFixture()
    private val repository get() = fixture.repository
    private val online get() = fixture.online
    private val ai get() = fixture.online.ai
    private val transport get() = fixture.transport
    private val outside = CoroutineScope(Dispatchers.Default)

    @After fun tearDown() = fixture.close()

    private suspend fun text(body: String, privacy: Privacy = Privacy.PREVIEW): Item =
        repository.insert(Item(kind = Kind.TEXT, title = "t", body = body, privacy = privacy, createdAt = fixture.time))

    private suspend fun approve(item: Item) = ai.approve(item.id, ai.draft(item.id)!!.text, false)

    /** A request that gave up, as the item screen shows it with Retry. */
    private suspend fun givenUp(body: String): Item {
        fixture.cloud()
        val saved = text(body)
        assertNull(approve(saved))
        transport.replies.add(HttpReply(400, "bad"))
        online.run()
        assertEquals(AiQueue.NEVER, fixture.job(saved.id)!!.nextAttemptAt)
        return saved
    }

    /**
     * Calls [act] on a queue in which [competing] runs straight after the job is read. Outside a
     * transaction it finishes there and then, before any write; inside one it can only run after the
     * commit. No timing is involved either way.
     */
    private suspend fun interleaved(competing: suspend () -> Unit, act: suspend (AiQueue) -> Unit) {
        var other: Job? = null
        val dao = object : OnlineDao by repository.online {
            override suspend fun job(itemId: Long): AiJob? {
                val read = repository.online.job(itemId)
                if (other == null) {
                    val inside = fixture.library.db.useReaderConnection { (it as Transactor).inTransaction() }
                    other = outside.launch { competing() }
                    if (!inside) other!!.join()
                }
                return read
            }
        }
        val watched = Repository(fixture.library.db, repository.attachments, dao)
        act(AiQueue(watched, fixture.settings, fixture.credentials, { Gate.OPEN }, { _, _, _ -> error("not sent") }, { fixture.time }))
        other!!.join()
    }

    @Test
    fun retryRacingCancellationDoesNotRestoreTheJob(): Unit = runBlocking {
        val saved = givenUp("retry against cancel")
        val shown = fixture.job(saved.id)!!.requestId
        interleaved({ repository.online.dropJob(saved.id) }) { it.retry(saved.id, shown) }
        assertNull(fixture.job(saved.id))
        online.run()
        assertEquals(1, transport.bodies.size)
    }

    @Test
    fun retryRacingConsentWithdrawalDoesNotRestoreTheJob(): Unit = runBlocking {
        val saved = givenUp("retry against revoke")
        val shown = fixture.job(saved.id)!!.requestId
        interleaved({ fixture.settings.revokeAutomatic(); repository.online.clearJobs() }) { it.retry(saved.id, shown) }
        assertNull(fixture.job(saved.id))
    }

    @Test
    fun aStaleRetryOrCancelLeavesAReplacementAlone(): Unit = runBlocking {
        val saved = givenUp("first approval")
        val shown = fixture.job(saved.id)!!.requestId
        ai.cancel(saved.id, shown)
        fixture.connection = dev.tuckcue.app.network.Connection.NONE
        assertNull(ai.approve(saved.id, "second approval", false))
        online.run()
        val replacement = fixture.job(saved.id)!!
        assertNotEquals(shown, replacement.requestId)
        assertFalse(ai.retry(saved.id, shown))
        ai.cancel(saved.id, shown)
        assertEquals(replacement, fixture.job(saved.id))
    }

    @Test
    fun anOldReplyAfterAReplacementApprovalNeitherWinsNorDeletesIt(): Unit = runBlocking {
        fixture.cloud()
        val saved = text("first version of the words")
        assertNull(approve(saved))
        // Replaced within the same millisecond, while the first request is out.
        transport.during = {
            transport.during = {}
            ai.cancel(saved.id)
            assertNull(ai.approve(saved.id, "replacement words", false))
        }
        transport.replies.add(reply(summary = "OLD REPLY"))
        online.run()
        val replacement = fixture.job(saved.id)
        assertNotNull("the replacement request is still queued", replacement)
        assertEquals("replacement words", replacement!!.payload)
        assertTrue(fixture.result(saved.id)?.json?.contains("OLD REPLY") != true)
        online.run()
        assertEquals("replacement words", transport.sent())
        assertNotNull(fixture.result(saved.id))
    }

    @Test
    fun aReplyFromAModelChangedMidRequestIsDiscarded(): Unit = runBlocking {
        fixture.cloud()
        val saved = text("model change")
        assertNull(approve(saved))
        transport.during = { fixture.settings.setModel(ProviderId.GROQ, "openai/gpt-oss-120b") }
        online.run()
        assertNull(fixture.result(saved.id))
    }

    @Test
    fun removingDownloadedContentOrAFileCancelsApprovedRequests(): Unit = runBlocking {
        fixture.cloud(NetworkMode.CLOUD)
        val url = "https://example.com/approved"
        fixture.fetcher.pages[url] = page(url, html("Approved page"))
        fixture.connection = dev.tuckcue.app.network.Connection.UNMETERED
        val link = fixture.link(url)
        online.retriever.run()
        fixture.connection = dev.tuckcue.app.network.Connection.NONE
        assertNull(approve(fixture.item(link.id)))
        repository.dropSource(link.id)
        assertNull(fixture.job(link.id))

        val note = text("with a file")
        val stored = repository.attachments.write("attached words".byteInputStream())
        val file = repository.attach(note.id, stored, "a.txt", "text/plain")!!
        repository.setAttachmentText(file.id, "attached words")
        assertNull(approve(note))
        repository.detach(file.id)
        assertNull(fixture.job(note.id))
        fixture.connection = dev.tuckcue.app.network.Connection.UNMETERED
        online.run()
        assertTrue(transport.bodies.isEmpty())
    }

    @Test
    fun theSyntheticTestRespectsBudgetAndCooldown(): Unit = runBlocking {
        fixture.cloud()
        fixture.settings.setBudget(ProviderId.GROQ, 0, 100_000)
        assertFalse(ai.test().startsWith("Connection works"))
        assertTrue(transport.bodies.isEmpty())
        fixture.settings.setBudget(ProviderId.GROQ, 10, 100_000)
        fixture.settings.cool(ProviderId.GROQ, fixture.time + 60_000)
        assertFalse(ai.test().startsWith("Connection works"))
        assertTrue(transport.bodies.isEmpty())
        fixture.settings.cool(ProviderId.GROQ, 0)
        transport.replies.add(HttpReply(429, "", retryAfterSeconds = 120))
        ai.test()
        assertTrue(fixture.settings.coolUntil(ProviderId.GROQ) >= fixture.time + 120_000)
    }

    @Test
    fun theBudgetReservesTheWholeOutputAllowance(): Unit = runBlocking {
        fixture.cloud()
        fixture.settings.setBudget(ProviderId.GROQ, 10, 3_000)
        val saved = text("short")
        assertNull(approve(saved))
        online.run()
        assertTrue(transport.bodies.isEmpty())
    }

    @Test
    fun spendingIsCountedEvenIfTheWorkerStopsMidRequest(): Unit = runBlocking {
        fixture.cloud()
        val saved = text("stopped mid request")
        assertNull(approve(saved))
        transport.during = { throw CancellationException("worker stopped") }
        runCatching { online.run() }
        val used = repository.online.usage(Budget.day(fixture.time), "GROQ")
        assertEquals(1, used?.requests)
        assertTrue((used!!.inputTokens + used.outputTokens) > 0)
        // A new process carries on from the same queue.
        transport.during = {}
        fixture.restart()
        online.run()
        assertNotNull(fixture.result(saved.id))
    }

    @Test
    fun anApprovedTextIsSentExactlyOrRefused(): Unit = runBlocking {
        fixture.cloud()
        val saved = text("long")
        assertNotNull(ai.approve(saved.id, "word ".repeat(20_000), false))
        assertNull(fixture.job(saved.id))
    }

    @Test
    fun previewImagesAreNeverLetPastTheSensitiveLinkCheck(): Unit = runBlocking {
        fixture.settings.mode = NetworkMode.LOCAL
        val url = "https://example.com/with-image"
        fixture.fetcher.pages[url] = page(url, html("Page", head = """<meta property="og:image" content="https://cdn.example.com/i.png">"""))
        fixture.fetcher.pages["https://cdn.example.com/i.png"] = Fetch.Ok("https://cdn.example.com/i.png", picture(), null, false)
        assertNull(online.retriever.request(fixture.link(url).id))
        online.run()
        assertEquals(false, fixture.fetcher.manualFlags["https://cdn.example.com/i.png"])
    }

    private suspend fun pageWithImage(url: String) {
        fixture.settings.mode = NetworkMode.LOCAL
        fixture.fetcher.pages[url] = page(url, html("Page", head = """<meta property="og:image" content="https://cdn.example.com/p.png">"""))
        fixture.fetcher.pages["https://cdn.example.com/p.png"] = Fetch.Ok("https://cdn.example.com/p.png", picture(), null, false)
    }

    @Test
    fun trashingWhileAPageLoadsStopsThePictureAndTheWrite(): Unit = runBlocking {
        val url = "https://example.com/trashed"
        pageWithImage(url)
        val link = fixture.link(url)
        fixture.fetcher.during = { if (it == url) repository.trash(link.id, fixture.time) }
        online.run()
        assertFalse("https://cdn.example.com/p.png" in fixture.fetcher.requested)
        assertTrue(fixture.source(link.id)?.hasContent != true)
    }

    @Test
    fun removingTheSourceWhileAPageLoadsStopsThePicture(): Unit = runBlocking {
        val url = "https://example.com/removed"
        pageWithImage(url)
        val link = fixture.link(url)
        fixture.fetcher.during = { if (it == url) repository.dropSource(link.id) }
        online.run()
        assertFalse("https://cdn.example.com/p.png" in fixture.fetcher.requested)
        assertNull(fixture.source(link.id))
    }

    @Test
    fun aRefreshAskedForDuringAFetchIsNotSwallowedByIt(): Unit = runBlocking {
        fixture.settings.mode = NetworkMode.LOCAL
        val url = "https://example.com/refreshed"
        fixture.fetcher.pages[url] = page(url, html("Old version"))
        val link = fixture.link(url)
        fixture.fetcher.during = {
            fixture.fetcher.during = {}
            assertNull(online.retriever.request(link.id))
            fixture.fetcher.pages[url] = page(url, html("New version"))
        }
        online.run()
        online.run()
        assertEquals("New version", fixture.source(link.id)!!.title)
        assertEquals(2, fixture.fetcher.requested.count { it == url })
    }

    @Test
    fun pausingAnImportStopsPagesNotYetStarted(): Unit = runBlocking {
        fixture.settings.mode = NetworkMode.LOCAL
        val urls = (1..6).map { "https://example.com/import/$it" }
        urls.forEach { fixture.fetcher.pages[it] = page(it, html("Page $it")) }
        val batch = online.imports.start("six", online.imports.preview(urls.joinToString("\n")).candidates)
        online.imports.save()
        fixture.fetcher.during = { if (it == urls.first()) online.imports.pause(batch) }
        online.run()
        assertTrue("${fixture.fetcher.requested}", fixture.fetcher.requested.size <= 3)
        val sources = repository.online.entries(batch).map { fixture.source(it.itemId!!)!! }
        assertTrue(sources.none { it.state == LinkState.FAILED || it.state == LinkState.UNSUPPORTED })
        fixture.fetcher.during = {}
        online.imports.resume(batch)
        online.run()
        assertTrue(repository.online.entries(batch).all { fixture.item(it.itemId!!).linkState == LinkState.ARTICLE })
    }

    @Test
    fun aManualRetryOfAnImportedLinkStaysPartOfTheImport(): Unit = runBlocking {
        fixture.settings.mode = NetworkMode.LOCAL
        val url = "https://example.com/flaky"
        val batch = online.imports.start("one", online.imports.preview(url).candidates)
        online.imports.save()
        online.run()
        val id = repository.online.entries(batch).single().itemId!!
        assertNull(online.retriever.request(id))
        online.run()
        assertEquals(listOf(url), repository.online.failures(batch).map { it.url })
        fixture.fetcher.pages[url] = page(url, html("Works now"))
        online.imports.retry(batch)
        online.run()
        assertEquals(LinkState.ARTICLE, fixture.item(id).linkState)
        assertEquals(emptyList<Any>(), repository.online.failures(batch))
    }

    @Test
    fun aBulkImportRetryDoesNotInheritOneLinksManualPermission(): Unit = runBlocking {
        fixture.settings.mode = NetworkMode.LOCAL
        val url = "https://example.com/members?token=synthetic"
        val batch = online.imports.start("signed", online.imports.preview(url).candidates)
        online.imports.save()
        val id = repository.online.entries(batch).single().itemId!!
        assertNull(online.retriever.request(id))
        fixture.fetcher.pages[url] = Fetch.Status(403, url)
        online.run()
        assertEquals(LinkState.AUTH_REQUIRED, fixture.item(id).linkState)
        fixture.fetcher.requested.clear()
        online.imports.retry(batch)
        assertFalse(fixture.source(id)!!.manual)
        online.run()
        assertEquals(emptyList<String>(), fixture.fetcher.requested)
        assertEquals(LinkState.LINK_ONLY, fixture.item(id).linkState)
    }

    @Test
    fun aSignedVideoLinkIsNeverWrappedForTheVideoSiteWithoutBeingAskedFor(): Unit = runBlocking {
        fixture.settings.mode = NetworkMode.LOCAL
        val signed = listOf(
            "https://www.youtube.com/watch?v=abc&signature=synthetic",
            "https://youtu.be/abc?token=synthetic",
            "https://www.tiktok.com/@a/video/1?token=synthetic",
        )
        val batch = online.imports.start("videos", online.imports.preview(signed.joinToString("\n")).candidates)
        online.imports.save()
        val ids = repository.online.entries(batch).map { it.itemId!! }
        ids.forEach { assertNull(online.retriever.request(it)) }
        online.run()
        // Asked for one by one, so each was sent, and failed.
        assertEquals(3, fixture.fetcher.requested.size)
        fixture.fetcher.requested.clear()
        online.imports.retry(batch)
        online.run()
        assertEquals(emptyList<String>(), fixture.fetcher.requested)
        ids.forEach { assertEquals(LinkState.LINK_ONLY, fixture.item(it).linkState) }
        // Asking again for one link still works.
        assertNull(online.retriever.request(ids.first()))
        online.run()
        assertEquals(1, fixture.fetcher.requested.size)
    }

    @Test
    fun mergingKeepsTheSearchableAiSummary(): Unit = runBlocking {
        val kept = text("identical words")
        val other = text("identical words")
        repository.modify(other.id) { it.copy(summary = "Zanzibarsynthetic summary", tags = "isle", aiRevision = it.revision) }
        repository.online.put(AiResult(other.id, other.revision, "GROQ", "openai/gpt-oss-20b", 2, "h", false, false, false, 0, "{}", 1))
        assertTrue(repository.merge(kept.id, other.id, fixture.time))
        assertNotNull(fixture.result(kept.id))
        assertEquals(listOf(kept.id), repository.search("zanzibarsynthetic").second.map { it.id })
    }

    @Test
    fun aTimeoutOrUnreadableReplyStillCountsItsTokens(): Unit = runBlocking {
        fixture.cloud()
        val saved = text("timed out")
        assertNull(approve(saved))
        transport.replies.add(HttpReply(503, ""))
        online.run()
        val used = repository.online.usage(Budget.day(fixture.time), "GROQ")!!
        assertTrue(used.inputTokens > 0)
    }

    @Test
    fun aRequestLargerThanTheDailyBudgetStopsInsteadOfWaitingForever(): Unit = runBlocking {
        fixture.cloud()
        fixture.settings.setBudget(ProviderId.GROQ, 10, 3_000)
        val saved = text("too big for the budget")
        assertNull(approve(saved))
        online.run()
        assertTrue(transport.bodies.isEmpty())
        assertEquals(AiQueue.NEVER, fixture.job(saved.id)!!.nextAttemptAt)
    }

    @Test
    fun aCancelledImportsQueuedPageIsDroppedNotSpunOn(): Unit = runBlocking {
        fixture.settings.mode = NetworkMode.LOCAL
        val url = "https://example.com/orphan"
        val batch = online.imports.start("gone", online.imports.preview(url).candidates)
        online.imports.save()
        val id = repository.online.entries(batch).single().itemId!!
        // As after a merge moved the request away from the item the import record names.
        repository.online.dropEntries(id)
        online.imports.cancel(batch)
        kotlinx.coroutines.withTimeout(20_000) { online.run() }
        assertFalse(fixture.source(id)!!.pending)
        assertTrue(fixture.fetcher.requested.isEmpty())
    }

    @Test
    fun aResultIsRemovedWithTheWordsItCameFrom(): Unit = runBlocking {
        fixture.cloud()
        val note = text("with a file to remove")
        val stored = repository.attachments.write("file words".byteInputStream())
        val file = repository.attach(note.id, stored, "a.txt", "text/plain")!!
        repository.setAttachmentText(file.id, "file words")
        assertNull(approve(note))
        online.run()
        assertNotNull(fixture.result(note.id))
        repository.detach(file.id)
        assertNull(fixture.result(note.id))
        assertEquals("", fixture.item(note.id).summary)

        val url = "https://example.com/noted"
        fixture.fetcher.pages[url] = page(url, html("Noted"))
        val link = fixture.link(url)
        online.retriever.run()
        repository.edit(link.id, 1) { it.copy(body = "${it.body}\n\nmy note") }
        assertNull(ai.approve(link.id, ai.draft(link.id, includeNotes = true)!!.text, false))
        online.run()
        assertNotNull(fixture.result(link.id))
        repository.edit(link.id, 2) { it.copy(body = it.body.replace("my note", "changed")) }
        assertNull(fixture.result(link.id))
    }

    @Test
    fun deletingALinkForGoodRemovesItsImportRecord(): Unit = runBlocking {
        val url = "https://example.com/secret-bookmark"
        val batch = online.imports.start("bookmarks", online.imports.preview("Private title $url").candidates)
        online.imports.save()
        val id = repository.online.entries(batch).single().itemId!!
        repository.delete(id)
        assertTrue(repository.online.entries(batch).none { it.url == url || it.title.contains("Private") })
        assertTrue(repository.online.entries(batch).none { it.state == EntryState.SAVED && it.itemId == id })
    }
}
