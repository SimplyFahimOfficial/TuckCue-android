package dev.tuckcue.app

import androidx.room3.useWriterConnection
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.capture.Importer
import dev.tuckcue.app.capture.OpenedSource
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.Backup
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.EditDraft
import dev.tuckcue.app.storage.EncryptedDatabase
import dev.tuckcue.app.storage.Folder
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.ItemCollection
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.ReadableExport
import dev.tuckcue.app.storage.Reminder
import dev.tuckcue.app.storage.ReminderState
import dev.tuckcue.app.storage.isOutOfSpace
import dev.tuckcue.app.storage.Repository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

/** Trash, folders, collections, added files, drafts and their backup, on the encrypted database. */
@RunWith(AndroidJUnit4::class)
class LibraryTest {
    private lateinit var library: TestLibrary
    private val repository get() = library.repository
    private val passphrase = "synthetic passphrase".toCharArray()

    @Before fun setUp() { library = TestLibrary() }

    @After fun tearDown() = library.close()

    private suspend fun note(body: String, kind: Kind = Kind.NOTE) =
        repository.insert(Item(kind = kind, title = body, body = body, createdAt = 1))

    private fun source(name: String, content: String) =
        OpenedSource(name, "text/plain", content.length.toLong(), ByteArrayInputStream(content.toByteArray()), null)

    private fun files() = library.attachmentDir.listFiles().orEmpty().size

    private suspend fun attach(itemId: Long, name: String, content: String) =
        repository.attach(itemId, repository.attachments.write(content.byteInputStream()), name, "text/plain")!!

    private suspend fun found(word: String) = repository.search(word).second.map { it.id }

    @Test
    fun trashHidesAnItemAndRestoreBringsItBack(): Unit = runBlocking {
        val item = note("quartz receipt")
        repository.reminders.insert(Reminder(itemId = item.id, text = "pay", startLocal = "2099-01-01T09:00", nextAt = Long.MAX_VALUE / 2))
        repository.trash(item.id, now = 5)
        assertEquals(emptyList<Long>(), found("quartz"))
        assertEquals(emptyList<Item>(), repository.items.observePage(200).first())
        assertEquals("a trashed item's reminder is not scheduled", 0, repository.reminders.scheduled().size)
        assertTrue(repository.items.isQuiet(item.id))
        assertNull("a new identical note must not merge into the trash", repository.items.sameText(Kind.NOTE, item.body))
        library.reopen()
        repository.restoreFromTrash(item.id)
        assertEquals(listOf(item.id), found("quartz"))
        assertEquals(1, repository.reminders.scheduled().size)
    }

    @Test
    fun aFailedCaptureGoesToTheTrashAndARestoreBringsBackADeletedItem(): Unit = runBlocking {
        val failed = repository.insert(
            Item(kind = Kind.VIDEO, title = "lost", body = "my note", captureStatus = CaptureStatus.FAILED, createdAt = 1),
        )
        repository.trash(failed.id, now = 5)
        assertEquals("my note", repository.items.get(failed.id)!!.body)

        val item = note("wanted back")
        val archive = ByteArrayOutputStream().also { Backup(repository, iterations = 10_000).export(it, passphrase) }.toByteArray()
        repository.trash(item.id, now = 6)
        assertEquals(1, Backup(repository).restore(archive.inputStream(), passphrase).added)
        assertNull(repository.items.get(item.id)!!.deletedAt)
    }

    @Test
    fun permanentDeletionRemovesEveryFileAndSearchRow(): Unit = runBlocking {
        val item = note("with files")
        attach(item.id, "a.txt", "alpha")
        attach(item.id, "b.txt", "beta")
        assertEquals(2, files())
        repository.delete(item.id)
        assertEquals(0, files())
        assertEquals(0, indexRows(library))
    }

    @Test
    fun addedFilesAreSearchableAndSurviveReopen(): Unit = runBlocking {
        val item = note("holder")
        val file = attach(item.id, "menu.txt", "x")
        repository.setAttachmentText(file.id, "saffron risotto")
        library.reopen()
        assertEquals(listOf(item.id), found("saffron"))
        repository.detach(file.id)
        assertEquals(emptyList<Long>(), found("saffron"))
        assertEquals(0, files())
    }

    @Test
    fun aFileThatCannotBeAddedLeavesTheItemUnchanged(): Unit = runBlocking {
        val importer = Importer(targetContext, repository, {})
        val item = note("unchanged")
        val problems = importer.attach(item.id, listOf(android.net.Uri.parse("content://dev.tuckcue.testshare/denied/x.png")))
        assertEquals(1, problems.size)
        assertEquals(item, repository.items.get(item.id))
        assertEquals(0, files())
    }

    @Test
    fun aPrivateFolderOrCollectionMakesItsContentsPrivate(): Unit = runBlocking {
        val parent = repository.library.insert(Folder(name = "medical", isPrivate = true))
        val child = repository.library.insert(Folder(name = "scans", parentId = parent))
        val url = repository.insert(Item(kind = Kind.URL, title = "u", privacy = Privacy.PUBLIC, createdAt = 1))
        repository.modify(url.id) { it.copy(folderId = child) }
        assertEquals(Privacy.PRIVATE, repository.effectivePrivacy(repository.items.get(url.id)!!))
        repository.deleteFolder(parent)
        assertEquals(Privacy.PUBLIC, repository.effectivePrivacy(repository.items.get(url.id)!!))
        assertNull(repository.library.folder(child)!!.parentId)
        val collection = repository.library.insert(ItemCollection(name = "secret", isPrivate = true))
        repository.library.join(collection, url.id)
        assertEquals(Privacy.PRIVATE, repository.effectivePrivacy(repository.items.get(url.id)!!))
    }

    private fun draft(item: Item, title: String = item.title, body: String = item.body) =
        EditDraft(item.id, title, body, item.title, item.body, 1)

    @Test
    fun aDraftSurvivesReopenAndAConflictNeverOverwrites(): Unit = runBlocking {
        val item = note("first")
        val edit = draft(item, body = "mine")
        repository.library.putDraft(edit.itemId, edit.title, edit.body, edit.baseTitle, edit.baseBody, 1)
        library.reopen()
        assertEquals("mine", repository.library.draft(item.id)!!.body)

        repository.edit(item.id, 2) { it.copy(body = "theirs") }
        val result = repository.commit(edit, 3)
        assertTrue(result is Repository.Commit.Conflict)
        assertEquals("theirs", repository.items.get(item.id)!!.body)
        assertNotNull("the draft is kept until the owner chooses", repository.library.draft(item.id))

        val current = repository.items.get(item.id)!!
        assertEquals(Repository.Commit.Saved, repository.commit(draft(current, body = "mine"), 4))
        assertEquals("mine", repository.items.get(item.id)!!.body)
        assertNull(repository.library.draft(item.id))
        assertEquals(Repository.Commit.Gone, repository.commit(draft(current.copy(id = 999)), 5))
    }

    @Test
    fun pickingAFailedFileAgainKeepsWhatWasAddedToIt(): Unit = runBlocking {
        val importer = Importer(targetContext, repository, {})
        val failed = repository.insert(
            Item(kind = Kind.FILE, title = "lost", body = "my caption", captureStatus = CaptureStatus.FAILED, createdAt = 1),
        )
        val folder = repository.library.insert(Folder(name = "kept"))
        repository.modify(failed.id) { it.copy(folderId = folder) }
        val saved = importer.saveFile(source("again.txt", "recovered content")).item
        repository.replaceFailed(failed.id, saved.id, 2)
        assertNull(repository.items.get(failed.id))
        val result = repository.items.get(saved.id)!!
        assertEquals("my caption", result.body)
        assertEquals(folder, result.folderId)
    }

    @Test
    fun aBackupCarriesFoldersCollectionsFilesAndTrashAndReportsConflicts(): Unit = runBlocking {
        val parent = repository.library.insert(Folder(name = "home"))
        val child = repository.library.insert(Folder(name = "bills", parentId = parent, isPrivate = true))
        val collection = repository.library.insert(ItemCollection(name = "2027"))
        val item = note("water bill")
        repository.modify(item.id) { it.copy(folderId = child) }
        repository.library.join(collection, item.id)
        val file = attach(item.id, "bill.txt", "amount due")
        repository.setAttachmentText(file.id, "amount due")
        val gone = note("old idea")
        repository.trash(gone.id, now = 7)
        val archive = ByteArrayOutputStream().also { Backup(repository, iterations = 10_000).export(it, passphrase) }.toByteArray()

        TestLibrary().use { clean ->
            val backup = Backup(clean.repository)
            val report = backup.restore(archive.inputStream(), passphrase)
            assertEquals(2, report.added)
            val restored = clean.repository.items.byUuid(item.uuid)!!
            val folder = clean.repository.library.folder(restored.folderId!!)!!
            assertEquals("bills" to true, folder.name to folder.isPrivate)
            assertEquals("home", clean.repository.library.folder(folder.parentId!!)!!.name)
            assertEquals(listOf("2027"), clean.repository.library.collectionsOf(restored.id).map { it.name })
            val copy = clean.repository.library.attachments(restored.id).single()
            assertEquals("amount due", clean.repository.attachments.read(copy.file).use { it.readBytes().decodeToString() })
            assertEquals(listOf(restored.id), clean.repository.search("due").second.map { it.id })
            assertTrue("the purge clock restarts", clean.repository.items.byUuid(gone.uuid)!!.deletedAt!! > 7)

            clean.repository.edit(restored.id, 9) { it.copy(body = "changed here") }
            val again = backup.restore(archive.inputStream(), passphrase)
            assertEquals(2 to 1, again.alreadyPresent to again.conflicts.size)
            assertEquals("changed here", clean.repository.items.get(restored.id)!!.body)
            assertEquals("nothing is duplicated", 2, clean.repository.library.folders().size)
            assertEquals(1, clean.repository.library.attachments(restored.id).size)
        }
    }

    @Test
    fun theReadableExportHoldsNotesAndFilesButNotTheTrash(): Unit = runBlocking {
        val item = note("readable words")
        attach(item.id, "../../escape.txt", "attached")
        val gone = note("thrown away")
        repository.trash(gone.id, now = 7)
        val bytes = ByteArrayOutputStream().also { ReadableExport(repository).export(it) }.toByteArray()
        val entries = buildMap {
            ZipInputStream(bytes.inputStream()).use { zip ->
                generateSequence { zip.nextEntry }.forEach { put(it.name, zip.readBytes().decodeToString()) }
            }
        }
        assertTrue(entries.values.any { "readable words" in it })
        assertTrue(entries.values.any { it == "attached" })
        assertFalse(entries.values.any { "thrown away" in it })
        assertTrue(entries.keys.none { ".." in it.split('/') })
    }

    @Test
    fun aTrashedItemsDraftWaitsWithIt(): Unit = runBlocking {
        val item = note("drafted")
        repository.library.putDraft(item.id, item.title, "typed", item.title, item.body, 1)
        repository.trash(item.id, 5)
        assertEquals(0, repository.library.observeDrafts(-1).first().size)
        repository.restoreFromTrash(item.id)
        assertEquals("typed", repository.library.observeDrafts(-1).first().single().body)
    }

    @Test
    fun aBackupThatBringsAnItemOutOfTheTrashDoesNotLeaveAMissedAlertDue(): Unit = runBlocking {
        val item = note("old reminder")
        repository.reminders.insert(Reminder(itemId = item.id, text = "t", startLocal = "2020-01-01T09:00", nextAt = 1))
        val archive = ByteArrayOutputStream().also { Backup(repository, iterations = 10_000).export(it, passphrase) }.toByteArray()
        repository.trash(item.id, 5)
        Backup(repository).restore(archive.inputStream(), passphrase)
        assertEquals(ReminderState.FIRED, repository.reminders.forItem(item.id).single().state)
    }

    @Test
    fun aRestoreReportsAFileThatIsNoLongerOnThePhone(): Unit = runBlocking {
        val item = note("had a file")
        val file = attach(item.id, "x.txt", "x")
        val archive = ByteArrayOutputStream().also { Backup(repository, iterations = 10_000).export(it, passphrase) }.toByteArray()
        assertEquals(0, Backup(repository).restore(archive.inputStream(), passphrase).conflicts.size)
        repository.detach(file.id)
        assertEquals(listOf(item.title), Backup(repository).restore(archive.inputStream(), passphrase).conflicts)
    }

    @Test
    fun foldingARowOutOfAPrivateFolderKeepsTheResultPrivate(): Unit = runBlocking {
        val secret = repository.library.insert(Folder(name = "secret", isPrivate = true))
        val open = repository.library.insert(Folder(name = "open"))
        val failed = repository.insert(
            Item(kind = Kind.FILE, title = "f", body = "note", captureStatus = CaptureStatus.FAILED, folderId = secret, createdAt = 1),
        )
        val stored = repository.attachments.write("y".byteInputStream())
        val saved = repository.insert(
            Item(kind = Kind.FILE, title = "s", attachment = stored.name, sha256 = stored.sha256, folderId = open, createdAt = 2),
        )
        repository.replaceFailed(failed.id, saved.id, 3)
        assertEquals(Privacy.PRIVATE, repository.effectivePrivacy(repository.items.get(saved.id)!!))
    }

    @Test
    fun aFullDatabaseIsReportedAsFullStorage(): Unit = runBlocking {
        val item = note("fits")
        library.db.useWriterConnection { connection ->
            // Free pages left by schema setup would let the large write succeed.
            connection.usePrepared("VACUUM") { it.step() }
            val pages = connection.usePrepared("PRAGMA page_count") { it.step(); it.getLong(0) }
            connection.usePrepared("PRAGMA max_page_count = $pages") { it.step() }
        }
        val failure = runCatching { repository.edit(item.id, 2) { it.copy(body = "word ".repeat(200_000)) } }.exceptionOrNull()
        assertTrue("$failure", failure!!.isOutOfSpace())
        assertEquals("fits", repository.items.get(item.id)!!.body)
    }

    @Test
    fun aVersionTwoLibraryUpgradesWithItsData(): Unit = runBlocking {
        val name = "schema2-${System.nanoTime()}.db"
        val file = targetContext.getDatabasePath(name).apply { parentFile!!.mkdirs() }
        val key = library.vault.secret("database", mayCreate = false)
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val schema = JSONObject(assets.open("dev.tuckcue.app.storage.TuckCueDatabase/2.json").bufferedReader().readText())
            .getJSONObject("database")
        EncryptedDatabase.driver(key).open(file.path).use { db ->
            fun run(sql: String) = db.prepare(sql).use { it.step() }
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                run(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = entity.optJSONArray("indices") ?: continue
                for (j in 0 until indices.length()) {
                    run(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) run(setup.getString(i))
            run(
                "INSERT INTO items (id,uuid,kind,title,titleEdited,body,sizeBytes,meta,extractedText,summary,tags,captureStatus," +
                    "analysisStatus,analysisNote,privacy,revision,analyzedRevision,aiRevision,createdAt,updatedAt) VALUES " +
                    "(1,'u2','TASK','Kept',0,'from version two',0,'','','','','SAVED','LOCAL_COMPLETE','','PRIVATE',1,1,0,5,5)",
            )
            run("PRAGMA user_version = 2")
        }
        val upgraded = EncryptedDatabase.open(targetContext, library.vault, name)
        val item = upgraded.items().get(1)!!
        assertEquals("from version two", item.body)
        assertNull(item.folderId)
        assertNull(item.deletedAt)
        upgraded.library().join(upgraded.library().insert(ItemCollection(name = "new")), 1)
        upgraded.close()
        targetContext.deleteDatabase(name)
    }

    @Test
    fun aVersionThreeLibraryReadsItsHalfReadFilesAgain(): Unit = runBlocking {
        val name = "schema3-${System.nanoTime()}.db"
        val file = targetContext.getDatabasePath(name).apply { parentFile!!.mkdirs() }
        val key = library.vault.secret("database", mayCreate = false)
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val schema = JSONObject(assets.open("dev.tuckcue.app.storage.TuckCueDatabase/3.json").bufferedReader().readText())
            .getJSONObject("database")
        EncryptedDatabase.driver(key).open(file.path).use { db ->
            fun run(sql: String) = db.prepare(sql).use { it.step() }
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                run(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = entity.optJSONArray("indices") ?: continue
                for (j in 0 until indices.length()) {
                    run(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) run(setup.getString(i))
            run(
                "INSERT INTO items (id,uuid,kind,title,titleEdited,body,sizeBytes,meta,extractedText,summary,tags,captureStatus," +
                    "analysisStatus,analysisNote,privacy,revision,analyzedRevision,aiRevision,createdAt,updatedAt) VALUES " +
                    "(1,'u3','NOTE','Kept',0,'from version three',0,'','','','','SAVED','LOCAL_COMPLETE','','PRIVATE',1,1,0,5,5)",
            )
            run("INSERT INTO attachments (id,uuid,itemId,file,name,sizeBytes,sha256,extractedText) VALUES (1,'a',1,'f1','n',1,'s','read')")
            run("INSERT INTO attachments (id,uuid,itemId,file,name,sizeBytes,sha256,extractedText) VALUES (2,'b',1,'f2','n',1,'s','')")
            run("PRAGMA user_version = 3")
        }
        val upgraded = EncryptedDatabase.open(targetContext, library.vault, name)
        assertEquals(
            listOf(AnalysisStatus.LOCAL_COMPLETE, AnalysisStatus.PENDING),
            upgraded.library().attachments(1).map { it.status },
        )
        assertEquals(listOf(1L), upgraded.items().needingAnalysis())
        upgraded.close()
        targetContext.deleteDatabase(name)
    }
}
