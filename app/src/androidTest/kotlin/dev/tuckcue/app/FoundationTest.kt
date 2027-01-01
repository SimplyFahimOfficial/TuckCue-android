package dev.tuckcue.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.storage.Backup
import dev.tuckcue.app.storage.ChatTurn
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.EncryptedDatabase
import dev.tuckcue.app.storage.Entry
import dev.tuckcue.app.storage.EntryFields
import dev.tuckcue.app.storage.EntryStatus
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.PlanEntry
import dev.tuckcue.app.storage.Relation
import dev.tuckcue.app.storage.RelationKind
import dev.tuckcue.app.storage.SavedSearch
import dev.tuckcue.app.storage.SegmentKind
import dev.tuckcue.app.storage.StudyCard
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/** The tables M7 to M9 add: they survive upgrade, backup, restore, merge and deletion. */
@RunWith(AndroidJUnit4::class)
class FoundationTest {
    private val library = TestLibrary()
    private val repository get() = library.repository
    private val passphrase = "synthetic passphrase".toCharArray()

    @After fun tearDown() = library.close()

    private suspend fun item(body: String, title: String = body) =
        repository.insert(Item(kind = Kind.NOTE, title = title, body = body, createdAt = 1))

    private suspend fun everything(): Pair<Item, Item> {
        val film = item("Synthetic film note")
        val other = item("Companion note")
        val knowledge = repository.knowledge
        knowledge.put(Entry(film.id, EntryType.MOVIE, EntryStatus.WANT, EntryFields.write(mapOf("director" to "Zebradirector")), "manual", 5))
        knowledge.insert(Relation(fromId = film.id, toId = other.id, kind = RelationKind.RELATED, createdAt = 2))
        knowledge.insert(SavedSearch(name = "Films", query = "kind:movie"))
        knowledge.insert(StudyCard(itemId = film.id, front = "Q", back = "A", dueDay = 10, createdAt = 3))
        knowledge.insert(PlanEntry(plan = "Weekend", itemId = film.id, day = 20_000, note = "watch"))
        knowledge.insert(PlanEntry(plan = "Weekend", note = "popcorn"))
        knowledge.insert(ContentSegment(itemId = film.id, kind = SegmentKind.TRANSCRIPT, startMs = 1_000, text = "quokkaline", source = "x", createdAt = 4))
        knowledge.insert(ChatTurn(question = "what", answer = "this", sources = film.uuid, origin = "On this phone", createdAt = 6))
        repository.refreshIndex(film.id)
        return film to other
    }

    @Test
    fun segmentsAndDetailsAreSearchable(): Unit = runBlocking {
        val (film, _) = everything()
        assertEquals(listOf(film.id), repository.search("quokkaline").second.map { it.id })
        assertEquals(listOf(film.id), repository.search("zebradirector").second.map { it.id })
    }

    @Test
    fun aBackupCarriesEverythingOnce(): Unit = runBlocking {
        everything()
        val archive = ByteArrayOutputStream().also { Backup(repository, iterations = 10_000).export(it, passphrase) }.toByteArray()
        TestLibrary().use { clean ->
            val backup = Backup(clean.repository)
            backup.restore(archive.inputStream(), passphrase)
            // A second restore of the same file adds nothing.
            backup.restore(archive.inputStream(), passphrase)
            val knowledge = clean.repository.knowledge
            val film = clean.repository.items.all().single { it.title == "Synthetic film note" }
            assertEquals(EntryType.MOVIE, knowledge.entry(film.id)!!.type)
            assertEquals(1, knowledge.relations().size)
            assertEquals(1, knowledge.savedSearches().size)
            assertEquals(1, knowledge.cards(film.id).size)
            assertEquals(2, knowledge.planEntries().size)
            assertEquals("quokkaline", knowledge.segments(film.id).single().text)
            assertEquals(1, knowledge.turns().size)
            assertEquals(listOf(film.id), clean.repository.search("quokkaline").second.map { it.id })
        }
    }

    @Test
    fun aMergeMovesWhatTheOwnerBuiltAndDeletionRemovesIt(): Unit = runBlocking {
        val kept = item("Synthetic film note")
        val (film, other) = everything()
        assertEquals(true, repository.merge(kept.id, film.id, 100))
        val knowledge = repository.knowledge
        assertEquals(EntryType.MOVIE, knowledge.entry(kept.id)!!.type)
        assertEquals(other.id, knowledge.observeRelated(kept.id).first().single().itemId)
        assertEquals(1, knowledge.cards(kept.id).size)
        assertEquals(1, knowledge.segments(kept.id).size)
        assertEquals(kept.id, knowledge.planEntries().first { it.note == "watch" }.itemId)
        repository.delete(kept.id)
        assertNull(knowledge.entry(kept.id))
        assertEquals(emptyList<Any>(), knowledge.relations())
        assertEquals(listOf("popcorn"), knowledge.planEntries().map { it.note })
    }

    @Test
    fun aVersionSixLibraryUpgradesWithItsData(): Unit = runBlocking {
        val name = "schema6-${System.nanoTime()}.db"
        val file = targetContext.getDatabasePath(name).apply { parentFile!!.mkdirs() }
        val key = library.vault.secret("database", mayCreate = true)
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val schema = JSONObject(assets.open("dev.tuckcue.app.storage.TuckCueDatabase/6.json").bufferedReader().readText())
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
                    "VALUES (1,'u6','NOTE','Old',0,'kept words',0,'','','','','SAVED','LOCAL_COMPLETE','','PRIVATE',1,1,0,5,5)",
            )
            run("INSERT INTO usage (day, provider, requests, inputTokens, outputTokens) VALUES (1,'GROQ',2,30,4)")
            run("PRAGMA user_version = 6")
        }
        val upgraded = EncryptedDatabase.open(targetContext, library.vault, name)
        assertEquals("kept words", upgraded.items().get(1)!!.body)
        assertNull(upgraded.items().get(1)!!.lastOpenedAt)
        assertEquals(2 to 0L, upgraded.online().usage(1, "GROQ")!!.let { it.requests to it.audioSeconds })
        assertEquals(emptyList<Any>(), upgraded.knowledge().planEntries())
        upgraded.close()
        targetContext.deleteDatabase(name)
    }
}
