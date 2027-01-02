package dev.tuckcue.app

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CoroutineScope
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineDispatcher
import dev.tuckcue.app.network.SendCheck
import dev.tuckcue.app.network.Gate
import dev.tuckcue.app.analysis.AiQueue
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.Usage
import dev.tuckcue.app.storage.OnlineDao
import dev.tuckcue.app.storage.LinkState
import dev.tuckcue.app.storage.Source
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.analysis.Part
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.analysis.Selection
import dev.tuckcue.app.assistant.CloudResult
import dev.tuckcue.app.extract.MediaTemp
import dev.tuckcue.app.network.Fetch
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.planning.Catalog
import dev.tuckcue.app.planning.Catalogs
import dev.tuckcue.app.planning.Lookup
import dev.tuckcue.app.policy.Budget
import dev.tuckcue.app.sources.Retriever
import dev.tuckcue.app.storage.Folder
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Something changes after a request passed its checks and before it starts: nothing may leave, and
 * nothing stays counted. The fakes' `connecting` hook is that moment; no test waits on a clock.
 */
@RunWith(AndroidJUnit4::class)
class SendCheckTest {
    private val url = "https://example.com/post"

    private fun test(block: suspend OnlineFixture.() -> Unit): Unit = runBlocking {
        OnlineFixture().use {
            it.cloud()
            it.block()
        }
    }

    private suspend fun OnlineFixture.used() = repository.online.usage(Budget.day(time), ProviderId.GROQ.name)
        .let { Triple<Int, Long, Long>(it?.requests ?: 0, it?.inputTokens ?: 0, it?.audioSeconds ?: 0) }

    private val nothing = Triple(0, 0L, 0L)

    private suspend fun OnlineFixture.note(): Item =
        repository.insert(Item(kind = Kind.NOTE, title = "Synthetic", body = "Buy a notebook.", privacy = Privacy.PREVIEW, createdAt = time))

    private suspend fun OnlineFixture.approveText(item: Item) =
        assertNull(online.ai.approve(item.id, online.ai.draft(item.id)!!.text, reviewed = false))

    private suspend fun OnlineFixture.privateFolder(itemId: Long) {
        val folder = repository.library.insert(Folder(name = "Synthetic private", isPrivate = true))
        repository.modify(itemId) { it.copy(folderId = folder) }
        // As the screens do after moving something.
        repository.dropChangedJobs()
    }

    @Test
    fun anApprovedTextRequestIsStoppedByEveryKindOfChange() {
        val changes: Map<String, suspend OnlineFixture.(Item) -> Unit> = mapOf(
            "private" to { setPrivacy(it.id, Privacy.PRIVATE) },
            "private folder" to { privateFolder(it.id) },
            "edit" to { repository.edit(it.id, time) { item -> item.copy(body = "Changed.") } },
            "trash" to { repository.trash(it.id, time) },
            "delete" to { repository.delete(it.id) },
            "offline" to { online.setMode(NetworkMode.OFFLINE) },
            "provider" to { settings.provider = ProviderId.CLOUDFLARE },
            "model" to { settings.setModel(ProviderId.GROQ, ProviderId.GROQ.models.last()) },
            "key removed" to { online.removeCredentials(ProviderId.GROQ) },
            "key replaced" to { check(credentials.put(ProviderId.GROQ, "", SYNTHETIC_KEY + "2") == null) },
            "consent withdrawn" to { online.revoke() },
            "queue cleared" to { online.clearPending() },
            "budget lowered" to { settings.setBudget(ProviderId.GROQ, 0, 100_000) },
        )
        for ((name, change) in changes) {
            test {
                val item = note()
                approveText(item)
                transport.connecting = { change(item) }
                online.ai.run()
                assertTrue(name, transport.bodies.isEmpty())
                assertEquals(name, nothing, used())
            }
        }
    }

    @Test
    fun anAutomaticRequestStopsWhenConsentOrPrivacyIsWithdrawn() {
        val changes: List<suspend OnlineFixture.(Long) -> Unit> = listOf(
            { online.revoke() },
            { setPrivacy(it, Privacy.PRIVATE) },
        )
        for (change in changes) {
            test {
                consent()
                fetcher.pages[url] = page(url, html("Public page"))
                val item = link(url)
                online.retriever.run()
                assertTrue(job(item.id)!!.auto)
                time += 120_000
                transport.connecting = { change(item.id) }
                online.ai.run()
                assertTrue(transport.bodies.isEmpty())
                assertEquals(nothing, used())
            }
        }
    }

    @Test
    fun aRetryIsCheckedAgain() = test {
        val item = note()
        approveText(item)
        transport.replies += dev.tuckcue.app.analysis.HttpReply(503, "")
        online.ai.run()
        assertEquals(1, transport.bodies.size)
        time = job(item.id)!!.nextAttemptAt + 1
        transport.connecting = { setPrivacy(item.id, Privacy.PRIVATE) }
        online.ai.run()
        assertEquals(1, transport.bodies.size)
    }

    @Test
    fun cancelledWhileConnectingGivesTheReservationBack() = test {
        val item = note()
        approveText(item)
        val reached = CompletableDeferred<Unit>()
        transport.connecting = {
            reached.complete(Unit)
            awaitCancellation()
        }
        coroutineScope {
            val run = launch { online.ai.run() }
            reached.await()
            run.cancelAndJoin()
        }
        assertEquals(nothing, used())
        assertEquals(0, job(item.id)!!.attempts)
    }

    @Test
    fun aPictureARecordingAndAVideoFrameAreStopped() = test {
        // Vision exists only at Cloudflare.
        settings.provider = ProviderId.CLOUDFLARE
        check(credentials.put(ProviderId.CLOUDFLARE, SYNTHETIC_ACCOUNT, SYNTHETIC_KEY) == null)
        val inputs = listOf(
            repository.media(wav(12), Kind.AUDIO, "audio/wav", privacy = Privacy.PREVIEW) to Selection(0, Part.AUDIO),
            repository.media(words("synthetic").png(), Kind.IMAGE, "image/png", privacy = Privacy.PREVIEW) to Selection(0, Part.IMAGE),
            repository.media(video(words("synthetic", width = 640, height = 368), 1), Kind.VIDEO, "video/mp4", privacy = Privacy.PREVIEW) to
                Selection(0, Part.FRAME, atMs = 0),
        )
        for ((item, selection) in inputs) {
            val hash = online.media.preview(item.id, selection).payload.hash
            assertNull(online.media.approve(item.id, selection, hash, reviewed = false))
            transport.connecting = { setPrivacy(item.id, Privacy.PRIVATE) }
            online.media.run()
        }
        assertTrue(transport.uploads.isEmpty())
        val day = Budget.day(time)
        val used = repository.online.usage(day, ProviderId.CLOUDFLARE.name)!!
        assertEquals(nothing, Triple(used.requests, used.inputTokens, used.audioSeconds))
    }

    @Test
    fun theConnectionTestIsStopped() = test {
        transport.connecting = { settings.mode = NetworkMode.OFFLINE }
        assertEquals("Settings changed, so nothing was sent. Try again.", online.ai.test())
        assertTrue(transport.bodies.isEmpty())
        assertEquals(nothing, used())
    }

    @Test
    fun aCloudAnswerIsStoppedByAPrivateFolderOrCancellation() = test {
        val item = note()
        val preview = online.answers.preview("what", listOf("notebook"), listOf(item.id))
        val reached = CompletableDeferred<Unit>()
        transport.connecting = {
            reached.complete(Unit)
            awaitCancellation()
        }
        coroutineScope {
            val send = launch { online.answers.send(preview, preview.excerpts) }
            reached.await()
            send.cancelAndJoin()
        }
        assertEquals(nothing, used())

        transport.connecting = { privateFolder(item.id) }
        assertTrue(online.answers.send(preview, preview.excerpts) is CloudResult.Refused)
        assertTrue(transport.bodies.isEmpty())
        assertEquals(nothing, used())
    }

    @Test
    fun aPageIsNotRequestedOnceItsLinkTurnsPrivate() = test {
        settings.mode = NetworkMode.LOCAL
        fetcher.pages[url] = page(url, html("Public page"))
        val item = link(url)
        fetcher.connecting = { setPrivacy(item.id, Privacy.PRIVATE) }
        online.retriever.run()
        assertTrue(fetcher.requested.isEmpty())
    }

    @Test
    fun aPreviewPictureIsNotRequestedOnceItsLinkTurnsPrivate() = test {
        settings.mode = NetworkMode.LOCAL
        fetcher.pages[url] = page(url, html("Public page", head = """<meta property="og:image" content="/cover.png">"""))
        fetcher.pages["https://example.com/cover.png"] = Fetch.Ok("https://example.com/cover.png", picture(), null, false)
        val item = link(url)
        fetcher.connecting = { if (it.endsWith("cover.png")) setPrivacy(item.id, Privacy.PRIVATE) }
        online.retriever.run()
        assertEquals(listOf(url), fetcher.requested)
    }

    @Test
    fun aCatalogLookupStopsWhenTheItemChanges() = test {
        val item = note()
        fetcher.connecting = { setPrivacy(item.id, Privacy.PRIVATE) }
        val result = Catalogs.searchFor(repository, settings, fetcher, item.id, Catalog.OPEN_LIBRARY, "synthetic")
        assertTrue(result is Lookup.Failed)
        assertTrue(fetcher.requested.isEmpty())
    }

    @Test
    fun aLinkOnTheShareSheetWaitsUntilItCloses() = test {
        settings.mode = NetworkMode.LOCAL
        fetcher.pages[url] = page(url, html("Public page"))
        val item = importer.saveText(url).item
        online.retriever.hold(listOf(item.id))
        time += Retriever.GRACE * 4
        online.retriever.run()
        assertTrue(fetcher.requested.isEmpty())
        online.retriever.release(listOf(item.id))
        time += Retriever.GRACE
        online.retriever.run()
        assertEquals(listOf(url), fetcher.requested)
    }

    @Test
    fun offlineNothingIsRequestedAndSavingStillWorks() = test {
        settings.mode = NetworkMode.OFFLINE
        connection = dev.tuckcue.app.network.Connection.NONE
        val item = link(url)
        val note = note()
        online.run()
        assertTrue(online.ai.draft(note.id) != null)
        assertFalse(repository.search("notebook").second.isEmpty())
        assertTrue(fetcher.requested.isEmpty() && transport.bodies.isEmpty() && transport.uploads.isEmpty())
        assertNull(source(item.id))
    }

    @Test
    fun stagedBackupsLeftByADeadProcessAreSwept(): Unit = runBlocking {
        val left = listOf("backup123.tcbk", "snapshot456.bin").map { File(targetContext.cacheDir, it).apply { writeText("x") } }
        MediaTemp.sweep(targetContext, System.currentTimeMillis() + 60_000)
        assertTrue(left.none(File::exists))
    }

    /**
     * Starts [change] while another write holds the database, so it commits only after the check has
     * begun. The check must then run again, or the change went unseen.
     */
    private suspend fun OnlineFixture.seenAcrossCommit(change: suspend () -> Unit): Boolean = coroutineScope {
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        launch {
            library.db.withWriteTransaction {
                held.complete(Unit)
                release.await()
            }
        }
        held.await()
        val writing = launch(start = CoroutineStart.UNDISPATCHED) { change() }
        var checks = 0
        SendCheck { checks++; true }.send { begin ->
            if (checks == 1) {
                release.complete(Unit)
                writing.join()
            }
            if (begin()) Unit else null
        }
        checks == 2
    }

    @Test
    fun aWriteThatCommitsDuringTheCheckIsSeen() = test {
        val item = note()
        val other = note()
        approveText(item)
        val request = job(item.id)!!.requestId
        val added = repository.attach(item.id, repository.attachments.write("synthetic".byteInputStream()), "a.txt", "text/plain")!!
        val changes: Map<String, suspend () -> Unit> = linkedMapOf(
            "cancel" to { online.ai.cancel(item.id, request) },
            "clear text queue" to { online.ai.clear() },
            "cancel media" to { online.media.cancel(item.id, "none") },
            "clear media queue" to { online.media.clear() },
            "pause media" to { online.media.pause(item.id, "none") },
            "drop retrieval" to { online.retriever.drop(Source(item.id, LinkState.AWAITING, url = url), "") },
            "move to a folder" to { repository.modify(item.id) { it.copy(folderId = null) }; Unit },
            "folder changed" to { repository.dropChangedJobs() },
            "remove a file" to { repository.detach(added.id) },
            "merge" to { assertTrue(repository.merge(item.id, other.id, time)) },
            "trash" to { repository.trash(item.id, time) },
            "delete" to { repository.delete(item.id) },
        )
        val unseen = changes.filterNot { seenAcrossCommit(it.value) }.keys
        assertEquals(emptySet<String>(), unseen)
    }

    /** The run is cancelled after the reservation commits and before the queue hears that it did. */
    @Test
    fun aReservationInterruptedAsItIsMadeIsGivenBack() = test {
        val item = note()
        approveText(item)
        var run: Job? = null
        var canceller: Job? = null
        val dao = object : OnlineDao by repository.online {
            override suspend fun put(usage: Usage) {
                repository.online.put(usage)
                // Waits for the write lock, so it acts only once the reservation is committed.
                if (canceller == null) canceller = CoroutineScope(Dispatchers.Default).launch {
                    library.db.withWriteTransaction { run!!.cancel() }
                }
            }
        }
        val resuming = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                Dispatchers.Default.dispatch(context) {
                    // Bounded: a step taken inside the reservation must not wait for its own commit.
                    canceller?.let { runBlocking { withTimeoutOrNull(2_000) { it.join() } } }
                    block.run()
                }
            }
        }
        val watched = Repository(library.db, repository.attachments, dao)
        val queue = AiQueue(watched, settings, credentials, { Gate.OPEN }, { _, _, _ -> error("not sent") }, { time })
        coroutineScope {
            run = launch(resuming, CoroutineStart.LAZY) { queue.run() }
            run!!.start()
        }
        assertTrue(run!!.isCancelled)
        assertEquals(nothing, used())
    }
}
