package dev.tuckcue.app

import androidx.room3.useReaderConnection
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.storage.Backup
import dev.tuckcue.app.storage.EncryptedDatabase
import dev.tuckcue.app.storage.LinkState
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.network.NetworkMode
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class OnlineBackupTest {
    private val fixture = OnlineFixture()
    private val passphrase = "synthetic passphrase".toCharArray()

    @After fun tearDown() = fixture.close()

    @Test
    fun retrievedPagesAndResultsAreRestoredButNothingQueuedOrSecret(): Unit = runBlocking {
        val url = "https://example.com/kept"
        fixture.consent()
        fixture.time += 10
        fixture.fetcher.pages[url] = page(url, html("Kept page", "Zebrasynthetic words. $PROSE".repeat(3)))
        val item = fixture.link(url)
        fixture.online.run()
        assertTrue(fixture.result(item.id) != null)
        // One page still waiting and one request still queued when the export is made.
        val waiting = fixture.link("https://example.com/waiting")
        val queued = fixture.repository.insert(
            dev.tuckcue.app.storage.Item(kind = dev.tuckcue.app.storage.Kind.TEXT, title = "q", body = "queued words", privacy = Privacy.PREVIEW, createdAt = 1),
        )
        fixture.connection = dev.tuckcue.app.network.Connection.NONE
        assertNull(fixture.online.ai.approve(queued.id, "QUEUEDPAYLOADMARKER", false))

        val archive = ByteArrayOutputStream().also { Backup(fixture.repository, iterations = 10_000).export(it, passphrase) }.toByteArray()

        OnlineFixture().use { other ->
            other.settings.mode = NetworkMode.CLOUD
            other.consent()
            Backup(other.repository).restore(archive.inputStream(), passphrase)
            val restored = other.repository.items.all().single { it.sourceUrl == url }
            assertEquals(LinkState.ARTICLE, restored.linkState)
            assertEquals("A synthetic summary.", restored.summary)
            assertTrue("Zebrasynthetic" in other.source(restored.id)!!.article)
            assertNull(other.source(restored.id)!!.imageFile)
            assertEquals(listOf("Kept page"), other.titles("zebrasynthetic"))
            assertEquals("synthetic", other.result(restored.id)!!.let { "synthetic" })
            val stillWaiting = other.repository.items.all().single { it.sourceUrl == "https://example.com/waiting" }
            assertNull(stillWaiting.linkState)
            assertNull(other.source(stillWaiting.id))
            assertEquals(emptyList<Any>(), other.repository.online.jobs())
            assertEquals(emptyList<Any>(), other.repository.online.pendingSources())
            other.online.run()
            assertTrue("restoring sends and fetches nothing", other.transport.bodies.isEmpty() && other.fetcher.requested.isEmpty())
        }
    }

    @Test
    fun aVersionFiveQueueGetsRequestIdentities(): Unit = runBlocking {
        val name = "schema5-${System.nanoTime()}.db"
        val file = targetContext.getDatabasePath(name).apply { parentFile!!.mkdirs() }
        val key = fixture.library.vault.secret("database", mayCreate = true)
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val schema = JSONObject(assets.open("dev.tuckcue.app.storage.TuckCueDatabase/5.json").bufferedReader().readText())
            .getJSONObject("database")
        EncryptedDatabase.driver(key).open(file.path).use { db ->
            fun run(sql: String) = db.prepare(sql).use { it.step() }
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                run(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = entity.optJSONArray("indices") ?: continue
                for (j in 0 until indices.length()) run(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) run(setup.getString(i))
            run(
                "INSERT INTO items (id, uuid, kind, title, titleEdited, body, sizeBytes, meta, extractedText, summary, tags, " +
                    "captureStatus, analysisStatus, analysisNote, privacy, revision, analyzedRevision, aiRevision, createdAt, updatedAt) " +
                    "VALUES (1, 'u5','TEXT','Queued',0,'words',0,'','','','','SAVED','LOCAL_COMPLETE','','PREVIEW',1,1,0,5,5)",
            )
            run(
                "INSERT INTO ai_jobs (itemId, provider, model, revision, privacy, auto, excerpt, payload, payloadHash, truncated, " +
                    "attempts, nextAttemptAt, note, createdAt) VALUES (1,'GROQ','openai/gpt-oss-20b',1,'PREVIEW',0,0,'words','h',0,0,0,'',5)",
            )
            run(
                "INSERT INTO sources (itemId, state, note, url, finalUrl, canonicalUrl, title, description, siteName, author, " +
                    "published, readingMinutes, article, recipe, video, pending, manual, auto, attempts, nextAttemptAt) " +
                    "VALUES (1,'AWAITING','','https://example.com/','','','','','','','',0,'','',0,1,0,0,0,0)",
            )
            run("PRAGMA user_version = 5")
        }
        val upgraded = EncryptedDatabase.open(targetContext, fixture.library.vault, name)
        val job = upgraded.online().job(1)!!
        assertEquals("words", job.payload)
        assertEquals(32, job.requestId.length)
        assertEquals(32, upgraded.online().source(1)!!.requestId.length)
        upgraded.close()
        targetContext.deleteDatabase(name)
    }

    @Test
    fun aVersionFourDatabaseUpgradesWithItsData(): Unit = runBlocking {
        val name = "schema4-${System.nanoTime()}.db"
        val file = targetContext.getDatabasePath(name).apply { parentFile!!.mkdirs() }
        val key = fixture.library.vault.secret("database", mayCreate = true)
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val schema = JSONObject(assets.open("dev.tuckcue.app.storage.TuckCueDatabase/4.json").bufferedReader().readText())
            .getJSONObject("database")
        EncryptedDatabase.driver(key).open(file.path).use { db ->
            fun run(sql: String) = db.prepare(sql).use { it.step() }
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                run(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = entity.optJSONArray("indices") ?: continue
                for (j in 0 until indices.length()) run(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) run(setup.getString(i))
            run(
                "INSERT INTO items (uuid, kind, title, titleEdited, body, sourceUrl, sizeBytes, meta, extractedText, summary, tags, " +
                    "captureStatus, analysisStatus, analysisNote, privacy, revision, analyzedRevision, aiRevision, createdAt, updatedAt) " +
                    "VALUES ('u4','URL','Old link',0,'https://example.com/old','https://example.com/old',0,'','','','', " +
                    "'SAVED','LOCAL_COMPLETE','','PREVIEW',1,1,0,5,5)",
            )
            run("PRAGMA user_version = 4")
        }
        val upgraded = EncryptedDatabase.open(targetContext, fixture.library.vault, name)
        val item = upgraded.items().byUuid("u4")!!
        assertEquals("https://example.com/old" to null, item.sourceUrl to item.linkState)
        assertEquals(emptyList<Any>(), upgraded.online().jobs())
        upgraded.useReaderConnection { connection ->
            connection.usePrepared("SELECT count(*) FROM import_batches") { it.step(); assertEquals(0, it.getInt(0)) }
        }
        upgraded.close()
        targetContext.deleteDatabase(name)
    }
}
