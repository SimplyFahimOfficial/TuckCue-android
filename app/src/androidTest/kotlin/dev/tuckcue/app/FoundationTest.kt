package dev.tuckcue.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.analysis.AnalysisPipeline
import dev.tuckcue.app.extract.ContentExtractor
import dev.tuckcue.app.extract.Extraction
import dev.tuckcue.app.extract.Ocr
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.Backup
import dev.tuckcue.app.storage.BatchState
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.ChatTurn
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.EncryptedDatabase
import dev.tuckcue.app.storage.Entry
import dev.tuckcue.app.storage.EntryFields
import dev.tuckcue.app.storage.EntryStatus
import dev.tuckcue.app.storage.EntryState
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.ImportBatch
import dev.tuckcue.app.storage.ImportEntry
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.PlanEntry
import dev.tuckcue.app.storage.ReadableExport
import dev.tuckcue.app.storage.Relation
import dev.tuckcue.app.storage.RelationKind
import dev.tuckcue.app.storage.Reminder
import dev.tuckcue.app.storage.Resurfaced
import dev.tuckcue.app.storage.SavedSearch
import dev.tuckcue.app.storage.SegmentKind
import dev.tuckcue.app.storage.StudyCard
import dev.tuckcue.app.storage.putReading
import dev.tuckcue.app.storage.syncTranscript
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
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
import java.util.zip.ZipInputStream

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
        // A removed first file, so the kept one's id differs from the one a restore gives it.
        repository.detach(attach(film.id, "removed").id)
        val file = attach(film.id, "added")
        knowledge.insert(
            ContentSegment(itemId = film.id, attachmentId = file.id, kind = SegmentKind.PAGE, page = 1, text = "from the added file", source = "x", createdAt = 4),
        )
        knowledge.put(Resurfaced(film.id, shownAt = 8, dismissed = true))
        repository.refreshIndex(film.id)
        return film to other
    }

    private suspend fun attach(itemId: Long, content: String) =
        repository.attach(itemId, repository.attachments.write(content.byteInputStream()), "$content.txt", "text/plain")!!

    private fun segment(itemId: Long, kind: SegmentKind, text: String, page: Int? = null, startMs: Long? = null, file: Long = 0) =
        ContentSegment(itemId = itemId, attachmentId = file, kind = kind, page = page, startMs = startMs, text = text, source = "x", createdAt = 4)

    private suspend fun archive() =
        ByteArrayOutputStream().also { Backup(repository, iterations = 10_000).export(it, passphrase) }.toByteArray()

    @Test
    fun differentDetailsBlockAMerge(): Unit = runBlocking {
        val kept = item("Same words")
        val other = item("Same words")
        val knowledge = repository.knowledge
        knowledge.put(Entry(kept.id, EntryType.BOOK, fields = EntryFields.write(mapOf("author" to "One")), updatedAt = 1))
        knowledge.put(Entry(other.id, EntryType.BOOK, fields = EntryFields.write(mapOf("author" to "Two")), updatedAt = 2))
        assertFalse(repository.merge(kept.id, other.id, 9))
        assertEquals(
            listOf("One", "Two"),
            listOf(kept, other).map { EntryFields.read(knowledge.entry(it.id)!!.fields)["author"] },
        )
        // Only when and where they were typed differs: nothing to choose between.
        knowledge.put(knowledge.entry(kept.id)!!.copy(itemId = other.id, updatedAt = 3))
        assertTrue(repository.merge(kept.id, other.id, 9))
    }

    @Test
    fun replacingAFailedCaptureFillsTheBlankDetails(): Unit = runBlocking {
        val failed = repository.insert(Item(kind = Kind.FILE, title = "f", captureStatus = CaptureStatus.FAILED, createdAt = 1))
        val stored = repository.attachments.write("synthetic".byteInputStream())
        val saved = repository.insert(Item(kind = Kind.FILE, title = "s", attachment = stored.name, sha256 = stored.sha256, createdAt = 2))
        val knowledge = repository.knowledge
        knowledge.put(Entry(saved.id, EntryType.BOOK, fields = EntryFields.write(mapOf("author" to "Kept")), updatedAt = 2))
        knowledge.put(
            Entry(failed.id, EntryType.BOOK, EntryStatus.DONE, EntryFields.write(mapOf("author" to "Other", "isbn" to "123")), "manual", 1),
        )
        repository.replaceFailed(failed.id, saved.id, 3)
        val entry = knowledge.entry(saved.id)!!
        assertEquals(EntryStatus.DONE, entry.status)
        assertEquals(mapOf("author" to "Kept", "isbn" to "123"), EntryFields.read(entry.fields))
    }

    @Test
    fun answersAndImportRecordsFollowAMergedItemIntoDeletion(): Unit = runBlocking {
        val kept = item("Same words")
        val other = item("Same words")
        repository.knowledge.insert(
            ChatTurn(question = "q", answer = "quoted", sources = "${other.uuid} ${kept.uuid}", origin = "On this phone", createdAt = 1),
        )
        val batch = repository.online.insert(ImportBatch(name = "b", state = BatchState.DONE, createdAt = 1))
        repository.online.insert(
            listOf(
                ImportEntry(
                    batchId = batch, url = "https://example.invalid/a", title = "a", folder = "", tags = "",
                    state = EntryState.SAVED, itemId = other.id,
                ),
            ),
        )
        assertTrue(repository.merge(kept.id, other.id, 9))
        assertEquals(listOf(kept.uuid), repository.knowledge.turns().map { it.sources })
        assertEquals(listOf(kept.id), repository.online.entries(batch).map { it.itemId })
        repository.delete(kept.id)
        assertEquals(emptyList<Any>(), repository.knowledge.turns())
        assertEquals(emptyList<Any>(), repository.online.entries(batch))
    }

    @Test
    fun restoringAfterAMergeKeepsTheMovedCardAndReminderOnce(): Unit = runBlocking {
        val kept = item("Same words")
        val other = item("Same words")
        repository.knowledge.insert(StudyCard(itemId = other.id, front = "Q", back = "A", dueDay = 10, createdAt = 3))
        repository.reminders.insert(Reminder(itemId = other.id, text = "t", startLocal = "2099-01-01T09:00", nextAt = Long.MAX_VALUE / 2))
        val archive = archive()
        assertTrue(repository.merge(kept.id, other.id, 9))
        assertEquals(1, Backup(repository).restore(archive.inputStream(), passphrase).added)
        assertEquals(1, repository.knowledge.cards(kept.id).size)
        assertEquals(listOf(kept.id), repository.reminders.all().map { it.itemId })
    }

    @Test
    fun aPageReadAfterItsFileWasRemovedIsNotStored(): Unit = runBlocking {
        val holder = item("Holder")
        val file = attach(holder.id, "pages")
        repository.detach(file.id)
        assertFalse(repository.putReading(segment(holder.id, SegmentKind.PAGE, "late words", page = 1, file = file.id)))
        assertEquals(emptyList<Any>(), repository.knowledge.segments(holder.id))
    }

    /** Merges the item holding two added files while the first is being read, then runs [after]. */
    private suspend fun mergedWhileReading(after: () -> Unit): Pair<Item, Result<Unit>> {
        val kept = item("Same words")
        val other = item("Same words")
        attach(other.id, "one")
        attach(other.id, "two")
        var merged = false
        val pipeline = AnalysisPipeline(repository, ContentExtractor(repository.attachments, Ocr(targetContext))) {
            if (!merged) {
                merged = true
                assertTrue(repository.merge(kept.id, other.id, 9))
                after()
            }
            Extraction("read words")
        }
        return kept to runCatching { pipeline.analyze(other.id) }
    }

    @Test
    fun aMergeWhileFilesAreReadDoesNotWriteTheDroppedItemBack(): Unit = runBlocking {
        val (kept, outcome) = mergedWhileReading {}
        outcome.getOrThrow()
        assertEquals(listOf("read words", "read words"), repository.library.attachments(kept.id).map { it.extractedText })
    }

    @Test
    fun aMergeFollowedByCancellationLeavesTheMovedFileWaiting(): Unit = runBlocking {
        val (kept, outcome) = mergedWhileReading { throw CancellationException("stopped") }
        assertTrue("$outcome", outcome.exceptionOrNull() is CancellationException)
        assertEquals(
            List(2) { AnalysisStatus.PENDING to 0 },
            repository.library.attachments(kept.id).map { it.status to it.attempts },
        )
    }

    @Test
    fun anExportSaysHowManyDraftsItLeftOut(): Unit = runBlocking {
        val note = item("Drafted")
        repository.library.putDraft(note.id, note.title, "typed", note.title, note.body, 1)
        val report = Backup(repository, iterations = 10_000).export(ByteArrayOutputStream(), passphrase)
        assertEquals(1, report.unsavedDrafts)
    }

    @Test
    fun matchesInPagesRecordingsAndPicturesAreShownWithTheirPlace(): Unit = runBlocking {
        val holder = item("Synthetic holder")
        val knowledge = repository.knowledge
        knowledge.insert(segment(holder.id, SegmentKind.PAGE, "the zebrafinch appendix", page = 23))
        knowledge.insert(segment(holder.id, SegmentKind.TRANSCRIPT, "a wombatron remark", startMs = 83_000))
        knowledge.insert(segment(holder.id, SegmentKind.VISION, "a quibblesome sign"))
        // Also makes the transcript the item's extracted text, and indexes all of it.
        repository.syncTranscript(holder.id, 0)
        suspend fun snippet(word: String) =
            repository.search(word).let { (query, results) -> repository.snippets(query, results).getValue(holder.id) }
        val page = snippet("zebrafinch")
        assertEquals("Page 23 · the zebrafinch appendix", page.text)
        assertEquals("zebrafinch", page.text.substring(page.highlights.single()))
        assertEquals("1:23 · a wombatron remark", snippet("wombatron").text)
        // An AI's reading says it is one.
        assertEquals("AI reading · a quibblesome sign", snippet("quibblesome").text)
    }

    @Test
    fun theReadableExportHoldsLinksAndSavedSearches(): Unit = runBlocking {
        val (film, other) = everything()
        val bytes = ByteArrayOutputStream().also { ReadableExport(repository).export(it) }.toByteArray()
        val entries = buildMap {
            ZipInputStream(bytes.inputStream()).use { zip ->
                generateSequence { zip.nextEntry }.forEach { put(it.name, zip.readBytes().decodeToString()) }
            }
        }
        assertEquals(
            "${film.title} (item ${film.id}): related: ${other.title} (item ${other.id})",
            entries["links.md"],
        )
        assertEquals("Films: kind:movie", entries["searches.md"])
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
            val file = clean.repository.library.attachments(film.id).single()
            assertEquals(
                listOf("from the added file" to file.id, "quokkaline" to 0L),
                knowledge.segments(film.id).map { it.text to it.attachmentId },
            )
            assertEquals(listOf(Resurfaced(film.id, 8, dismissed = true)), knowledge.resurfaced())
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
        assertEquals(2, knowledge.segments(kept.id).size)
        assertEquals(listOf(Resurfaced(kept.id, 8, dismissed = true)), knowledge.resurfaced())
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
