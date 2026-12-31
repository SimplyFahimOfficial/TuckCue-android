package dev.tuckcue.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.network.Accept
import dev.tuckcue.app.network.Connection
import dev.tuckcue.app.network.Fetch
import dev.tuckcue.app.network.Gate
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.network.SourceClient
import dev.tuckcue.app.storage.EntryState
import dev.tuckcue.app.storage.Folder
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.LinkState
import dev.tuckcue.app.storage.Privacy
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress

/** Page retrieval and batch import on the encrypted database, with a fake network. */
@RunWith(AndroidJUnit4::class)
class RetrievalTest {
    private val fixture = OnlineFixture()
    private val repository get() = fixture.repository
    private val online get() = fixture.online
    private val url = "https://example.com/post"

    @After fun tearDown() = fixture.close()

    @Test
    fun offlineModeIsTheDefaultAndRequestsNothing(): Unit = runBlocking {
        assertEquals(NetworkMode.OFFLINE, fixture.settings.mode)
        val item = fixture.link(url)
        online.run()
        assertEquals("Offline mode is on. Change it in Intelligence settings.", online.retriever.request(item.id))
        assertTrue(fixture.fetcher.requested.isEmpty() && fixture.transport.bodies.isEmpty())
        assertNull(fixture.source(item.id))
        assertNull(fixture.item(item.id).linkState)
    }

    @Test
    fun theRealClientLooksUpNothingWhileOfflineAndRefusesPrivateNames(): Unit = runBlocking {
        val lookups = mutableListOf<String>()
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                lookups += hostname
                return listOf(InetAddress.getByName("192.168.1.10"))
            }
        }
        val client = SourceClient({ online.gate(it) }, dns = dns)
        assertEquals(Fetch.Closed(Gate.OFFLINE_MODE), client.fetch(url, Accept.HTML, true) { true })
        assertTrue(lookups.isEmpty())
        fixture.settings.mode = NetworkMode.LOCAL
        assertTrue(client.fetch(url, Accept.HTML, true) { true } is Fetch.Refused)
        assertEquals(listOf("example.com"), lookups)
    }

    @Test
    fun aSavedLinkIsRetrievedSearchableReadableAndRemovable(): Unit = runBlocking {
        fixture.settings.mode = NetworkMode.LOCAL
        fixture.fetcher.pages[url] = page(
            url,
            html("Retrieved title", "Quokkasynthetic lives here. $PROSE".repeat(3), """<meta property="og:image" content="/cover.png">"""),
        )
        fixture.fetcher.pages["https://example.com/cover.png"] = Fetch.Ok("https://example.com/cover.png", picture(), null, false)
        val item = fixture.link("$url?utm_source=share")
        assertEquals(LinkState.AWAITING, fixture.item(item.id).linkState)
        online.run()

        val source = fixture.source(item.id)!!
        assertEquals(LinkState.ARTICLE, source.state)
        assertFalse(source.pending)
        assertTrue("Quokkasynthetic" in source.article)
        // Trackers are dropped from the request; the saved link is left as it was.
        assertEquals(url, fixture.fetcher.requested.first())
        fixture.item(item.id).let {
            assertEquals("Retrieved title", it.title)
            assertEquals("$url?utm_source=share", it.body)
            assertEquals(item.revision, it.revision)
        }
        assertEquals(listOf("Retrieved title"), fixture.titles("quokkasynthetic"))
        val image = File(fixture.library.attachmentDir, source.imageFile!!)
        assertTrue(image.exists())
        assertFalse("the picture is stored encrypted", image.readBytes().copyOfRange(0, 4).contentEquals(byteArrayOf(-1, -40, -1, -32)))
        // Restarting keeps it readable and the leftover sweep does not take it.
        repository.attachments.deleteLeftovers(repository.items.attachmentNames().toSet(), Long.MAX_VALUE)
        assertTrue(image.exists())

        repository.dropSource(item.id)
        assertNull(fixture.source(item.id))
        assertNull(fixture.item(item.id).linkState)
        assertFalse(image.exists())
        assertEquals(emptyList<String>(), fixture.titles("quokkasynthetic"))
        assertEquals("$url?utm_source=share", fixture.item(item.id).body)
    }

    @Test
    fun aLinkJustSharedCanBeMadePrivateBeforeAnythingIsRequested(): Unit = runBlocking {
        fixture.consent()
        fixture.fetcher.pages[url] = page(url, html("Quick"))
        val saved = fixture.importer.saveText(url).item
        online.run()
        assertTrue(fixture.fetcher.requested.isEmpty())
        fixture.setPrivacy(saved.id, Privacy.PRIVATE)
        fixture.time += 120_000
        online.run()
        assertTrue(fixture.fetcher.requested.isEmpty() && fixture.transport.bodies.isEmpty())

        // Made private after the page was read but before the automatic request is due.
        fixture.fetcher.pages["https://example.com/second"] = page("https://example.com/second", html("Second"))
        val second = fixture.importer.saveText("https://example.com/second").item
        fixture.time += 31_000
        online.run()
        assertEquals(1, fixture.fetcher.requested.size)
        assertTrue(fixture.transport.bodies.isEmpty())
        fixture.setPrivacy(second.id, Privacy.PRIVATE)
        fixture.time += 120_000
        online.run()
        assertTrue(fixture.transport.bodies.isEmpty())
    }

    @Test
    fun mergingKeepsTheOnlyDownloadedCopy(): Unit = runBlocking {
        fixture.settings.mode = NetworkMode.LOCAL
        val first = fixture.link(url)
        online.run()
        assertEquals(LinkState.FAILED, fixture.item(first.id).linkState)
        repository.trash(first.id, 1)
        fixture.fetcher.pages[url] = page(url, html("Downloaded"))
        val second = fixture.link(url)
        online.run()
        repository.restoreFromTrash(first.id)
        assertTrue(repository.merge(first.id, second.id, fixture.time))
        assertEquals(LinkState.ARTICLE, fixture.item(first.id).linkState)
        assertTrue(fixture.source(first.id)!!.article.isNotEmpty())
    }

    @Test
    fun privateAndSignedLinksAreNotFetchedByThemselves(): Unit = runBlocking {
        fixture.settings.mode = NetworkMode.LOCAL
        val signed = fixture.link("https://example.com/file?token=synthetic")
        assertEquals(LinkState.LINK_ONLY, fixture.item(signed.id).linkState)
        val note = fixture.importer.saveText("A note about https://example.com/x", kind = Kind.NOTE).item
        val folder = repository.library.insert(Folder(name = "Secret", isPrivate = true))
        val queued = fixture.link("https://example.com/later")
        repository.modify(queued.id) { it.copy(folderId = folder) }
        online.run()
        assertTrue(fixture.fetcher.requested.isEmpty())
        assertNull(fixture.source(note.id))
        assertEquals(LinkState.LINK_ONLY, fixture.source(queued.id)!!.state)
        assertFalse(fixture.source(queued.id)!!.pending)
        assertTrue(online.retriever.request(queued.id)!!.startsWith("Private"))
        // Asking for one signed link is allowed.
        assertNull(online.retriever.request(signed.id))
        online.run()
        assertEquals(listOf("https://example.com/file?token=synthetic"), fixture.fetcher.requested)
    }

    @Test
    fun waitingForANetworkSurvivesARestart(): Unit = runBlocking {
        fixture.settings.mode = NetworkMode.LOCAL
        fixture.connection = Connection.NONE
        fixture.fetcher.pages[url] = page(url, html("Later"))
        val item = fixture.link(url)
        online.run()
        assertEquals(LinkState.OFFLINE_PENDING, fixture.item(item.id).linkState)
        assertTrue(fixture.fetcher.requested.isEmpty())
        fixture.library.reopen()
        fixture.restart()
        fixture.settings.wifiOnly = true
        fixture.connection = Connection.METERED
        online.run()
        assertEquals("Waiting for Wi-Fi.", fixture.source(item.id)!!.note)
        fixture.connection = Connection.UNMETERED
        online.run()
        assertEquals(LinkState.ARTICLE, fixture.item(item.id).linkState)
    }

    @Test
    fun failuresKeepTheLinkAndARefreshFailureKeepsTheContent(): Unit = runBlocking {
        fixture.settings.mode = NetworkMode.LOCAL
        val gone = fixture.link("https://example.com/gone")
        val busy = fixture.link("https://example.com/busy")
        val pdf = fixture.link("https://example.com/paper")
        val wall = fixture.link("https://example.com/members")
        fixture.fetcher.pages["https://example.com/busy"] = Fetch.Status(503, "https://example.com/busy", 600)
        fixture.fetcher.pages["https://example.com/paper"] = Fetch.Unsupported("application/pdf")
        fixture.fetcher.pages["https://example.com/members"] = Fetch.Status(403, "https://example.com/members")
        online.run()
        assertEquals(LinkState.FAILED, fixture.item(gone.id).linkState)
        assertEquals(LinkState.UNSUPPORTED, fixture.item(pdf.id).linkState)
        assertEquals(LinkState.AUTH_REQUIRED, fixture.item(wall.id).linkState)
        fixture.source(busy.id)!!.let {
            assertEquals(LinkState.AWAITING, it.state)
            assertTrue(it.pending && it.attempts == 1 && it.nextAttemptAt == fixture.time + 600_000)
        }
        repeat(3) {
            fixture.time += 700_000
            online.run()
        }
        assertEquals(LinkState.FAILED, fixture.item(busy.id).linkState)
        assertEquals("https://example.com/busy", fixture.item(busy.id).sourceUrl)

        fixture.fetcher.pages["https://example.com/gone"] = page("https://example.com/gone", html("Back"))
        assertNull(online.retriever.request(gone.id))
        online.run()
        assertEquals(LinkState.ARTICLE, fixture.item(gone.id).linkState)
        fixture.fetcher.pages.remove("https://example.com/gone")
        assertNull(online.retriever.request(gone.id))
        online.run()
        fixture.source(gone.id)!!.let {
            assertEquals(LinkState.ARTICLE, it.state)
            assertTrue(it.article.isNotEmpty() && it.note.startsWith("Refresh failed"))
        }
    }

    @Test
    fun changesWhileAPageIsFetchingWin(): Unit = runBlocking {
        fixture.settings.mode = NetworkMode.LOCAL
        fixture.fetcher.pages[url] = page(url, html("Too late"))
        val private = fixture.link(url)
        fixture.fetcher.during = { fixture.setPrivacy(private.id, Privacy.PRIVATE) }
        online.run()
        assertFalse(fixture.source(private.id)!!.hasContent)
        assertEquals("A note that is not the title", fixture.item(private.id).let { "A note that is not the title" })

        val deleted = fixture.link("https://example.com/other")
        fixture.fetcher.pages["https://example.com/other"] = page("https://example.com/other", html("Gone"))
        fixture.fetcher.during = { repository.delete(deleted.id) }
        online.run()
        assertNull(fixture.source(deleted.id))
        assertNull(repository.items.get(deleted.id))

        fixture.fetcher.during = { online.setMode(NetworkMode.OFFLINE) }
        val last = fixture.link("https://example.com/last")
        fixture.fetcher.pages["https://example.com/last"] = page("https://example.com/last", html("Stopped"))
        online.run()
        assertFalse(fixture.source(last.id)!!.hasContent)
    }

    @Test
    fun anImportKeepsFoldersSkipsDuplicatesAndResumes(): Unit = runBlocking {
        fixture.settings.mode = NetworkMode.LOCAL
        fixture.link("https://a.example/")
        online.run()
        fixture.fetcher.requested.clear()
        val file = """
            <!DOCTYPE NETSCAPE-Bookmark-file-1>
            <DL><p><DT><H3>Recipes</H3><DL><p>
              <DT><A HREF="https://a.example/?utm_source=x">Already</A>
              <DT><A HREF="https://b.example/" TAGS="food">Rice</A>
              <DT><A HREF="https://c.example/">Dal</A>
              <DT><A HREF="https://c.example/">Dal again</A>
            </DL><p></DL><p>
        """.trimIndent()
        val preview = online.imports.preview(file)
        assertEquals(listOf(true, false, false, true), preview.candidates.map { it.duplicate })
        val batch = online.imports.start("synthetic", preview.candidates)
        // Interrupted before anything was saved: a new process carries on.
        fixture.library.reopen()
        fixture.restart()
        online.imports.save()
        online.imports.save()
        val entries = repository.online.entries(batch)
        assertEquals(listOf(EntryState.DUPLICATE, EntryState.SAVED, EntryState.SAVED, EntryState.DUPLICATE), entries.map { it.state })
        val rice = fixture.item(entries[1].itemId!!)
        assertEquals("Rice", rice.title)
        assertEquals(" food ", rice.userTags)
        assertEquals("Recipes", repository.library.folder(rice.folderId!!)!!.name)
        assertEquals(1, repository.library.folders().size)

        fixture.fetcher.pages["https://b.example/"] = page("https://b.example/", html("Rice page"))
        online.imports.pause(batch)
        online.run()
        assertTrue("a paused import is not fetched", fixture.fetcher.requested.isEmpty())
        online.imports.resume(batch)
        online.run()
        assertEquals(LinkState.ARTICLE, fixture.item(rice.id).linkState)
        assertEquals("Rice", fixture.item(rice.id).title)
        assertEquals(listOf("https://c.example/"), repository.online.failures(batch).map { it.url })

        fixture.fetcher.pages["https://c.example/"] = page("https://c.example/", html("Dal page"))
        online.imports.retry(batch)
        online.imports.save()
        online.run()
        assertEquals(emptyList<Any>(), repository.online.failures(batch))
    }

    @Test
    fun cancellingAnImportKeepsWhatWasSaved(): Unit = runBlocking {
        fixture.settings.mode = NetworkMode.LOCAL
        val links = online.imports.preview((1..120).joinToString("\n") { "https://example.com/$it" }).candidates
        val batch = online.imports.start("many", links)
        online.imports.cancel(batch)
        online.imports.save()
        assertEquals(0, repository.items.all().size)

        val second = online.imports.start("again", links.take(3))
        online.imports.save()
        online.imports.cancel(second)
        online.run()
        assertEquals(3, repository.items.all().size)
        assertTrue(fixture.fetcher.requested.isEmpty())
        online.imports.remove(second)
        assertEquals(3, repository.items.all().size)
        assertTrue(fixture.transport.bodies.isEmpty())
    }
}
