package dev.tuckcue.app

import androidx.room3.useWriterConnection
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.storage.Backup
import dev.tuckcue.app.storage.BackupException
import dev.tuckcue.app.storage.ChatTurn
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.Folder
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.ItemCollection
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.ReadableExport
import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.Relation
import dev.tuckcue.app.storage.RelationKind
import dev.tuckcue.app.storage.Reminder
import dev.tuckcue.app.storage.ReminderState
import dev.tuckcue.app.storage.SegmentKind
import dev.tuckcue.app.storage.StudyCard
import dev.tuckcue.app.storage.isOutOfSpace
import dev.tuckcue.app.storage.streamingAead
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.LocalDate
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Backup and restore of everything schema 8 holds, and the ways a restore or export can go wrong. */
@RunWith(AndroidJUnit4::class)
class BackupMatrixTest {
    private val library = TestLibrary()
    private val repository get() = library.repository
    private val passphrase = "synthetic passphrase".toCharArray()
    private val day = LocalDate.of(2027, 3, 10).toEpochDay()

    @After fun tearDown() = library.close()

    private class Made(
        val note: Item, val task: Item, val blocker: Item, val trashed: Item, val file: Item, val collection: Long,
    )

    /** One of everything: covers, fields, order, blockers, a recurring task and reminder, trash and privacy classes. */
    private suspend fun everything(): Made {
        val secret = repository.library.insert(Folder(name = "secret", isPrivate = true))
        val collection = repository.library.insert(ItemCollection(name = "trip", isPrivate = true))
        val note = repository.insert(Item(kind = Kind.TEXT, title = "note", body = "public words", privacy = Privacy.PUBLIC, createdAt = 1))
        val task = repository.insert(
            Item(
                kind = Kind.TASK, title = "task", body = "task", createdAt = 2, startDay = day - 1, dueDay = day,
                recurrence = Recurrence.MONTHLY, repeatFrom = day, priority = 1, folderId = secret,
            ),
        )
        val blocker = repository.insert(Item(kind = Kind.TASK, title = "blocker", body = "blocker", createdAt = 3))
        assertNull(repository.block(task.id, blocker.id, 4))
        val trashed = repository.insert(Item(kind = Kind.NOTE, title = "trashed", body = "trashed", createdAt = 4))
        repository.setCover(trashed.id, "trashed cover".toByteArray())
        repository.trash(trashed.id, 5)
        val stored = repository.attachments.write("original bytes".byteInputStream())
        val file = repository.insert(
            Item(kind = Kind.FILE, title = "file", attachment = stored.name, sha256 = stored.sha256, privacy = Privacy.PREVIEW, createdAt = 5),
        )
        val added = repository.attachments.write("added bytes".byteInputStream())
        repository.attach(file.id, added, "added.txt", "text/plain")
        repository.setCover(note.id, "note cover".toByteArray())
        repository.setCollectionCover(collection, "collection cover".toByteArray())
        repository.setCustom(note.id, "Serial", "Zebrasynthetic")
        repository.library.join(collection, note.id)
        repository.library.join(collection, file.id)
        repository.reorder(collection, listOf(note.id, file.id))
        repository.reminders.insert(
            Reminder(itemId = task.id, text = "monthly", startLocal = "2099-01-31T09:00", recurrence = Recurrence.MONTHLY, interval = 2, nextAt = 1),
        )
        val knowledge = repository.knowledge
        knowledge.insert(Relation(fromId = note.id, toId = file.id, kind = RelationKind.RELATED, createdAt = 6))
        knowledge.insert(StudyCard(itemId = note.id, front = "q", back = "a", box = 2, dueDay = day, createdAt = 7))
        knowledge.insert(ContentSegment(itemId = file.id, kind = SegmentKind.PAGE, page = 2, text = "segment words", source = "t", createdAt = 8))
        knowledge.insert(ChatTurn(question = "where", answer = "here", sources = note.uuid, origin = "On this phone", createdAt = 9))
        return Made(
            repository.items.get(note.id)!!, task, blocker, repository.items.get(trashed.id)!!,
            repository.items.get(file.id)!!, collection,
        )
    }

    private suspend fun export(): ByteArray =
        ByteArrayOutputStream().also { Backup(repository, iterations = 10_000).export(it, passphrase) }.toByteArray()

    private suspend fun TestLibrary.restore(archive: ByteArray) = Backup(repository).restore(archive.inputStream(), passphrase)

    private suspend fun TestLibrary.text(name: String) = repository.attachments.read(name).use { it.readBytes().decodeToString() }

    private fun TestLibrary.files() = attachmentDir.listFiles().orEmpty().filter { it.isFile }.map { it.name }.toSet()

    private fun assertRefused(target: TestLibrary, input: InputStream): BackupException {
        val before = runBlocking { target.repository.items.all() } to target.files()
        val failure = assertThrows(BackupException::class.java) {
            runBlocking { Backup(target.repository).restore(input, passphrase) }
        }
        assertEquals("nothing changed", before, runBlocking { target.repository.items.all() } to target.files())
        return failure
    }

    @Test
    fun aCleanInstallGetsEverythingBackAndQueuesNothing(): Unit = runBlocking {
        val made = everything()
        val archive = export()
        TestLibrary().use { clean ->
            assertEquals(5, clean.restore(archive).added)
            val items = clean.repository.items
            val note = items.byUuid(made.note.uuid)!!
            val task = items.byUuid(made.task.uuid)!!
            val file = items.byUuid(made.file.uuid)!!
            val trashed = items.byUuid(made.trashed.uuid)!!

            assertEquals(Triple(day - 1, day, Recurrence.MONTHLY), Triple(task.startDay, task.dueDay, task.recurrence))
            assertEquals(day to 1, task.repeatFrom to task.priority)
            assertEquals(Privacy.PUBLIC to Privacy.PREVIEW, note.privacy to file.privacy)
            assertEquals(Privacy.PRIVATE, clean.repository.effectivePrivacy(note))
            assertEquals(Privacy.PRIVATE, clean.repository.effectivePrivacy(task))
            assertEquals("note cover", clean.text(note.cover!!))
            assertEquals("original bytes", clean.text(file.attachment!!))
            assertEquals("added bytes", clean.text(clean.repository.library.attachments(file.id).single().file))
            assertTrue(trashed.deletedAt != null)
            assertEquals("trashed cover", clean.text(trashed.cover!!))
            assertEquals(listOf(note.id), clean.repository.search("zebrasynthetic").second.map { it.id })

            val collection = clean.repository.library.collections().single()
            assertEquals("collection cover", clean.text(collection.cover!!))
            assertEquals(mapOf(note.id to 1, file.id to 2), clean.repository.library.memberships().associate { it.itemId to it.position })
            assertEquals(listOf(task.id to items.byUuid(made.blocker.uuid)!!.id), clean.repository.knowledge.dependencies().map { it.fromId to it.toId })
            assertEquals(2, clean.repository.knowledge.relations().size)
            assertEquals(2, clean.repository.knowledge.cards(note.id).single().box)
            assertEquals("segment words", clean.repository.knowledge.segments(file.id).single().text)
            assertEquals(listOf(note.uuid), clean.repository.knowledge.turns().map { it.sources })
            clean.repository.reminders.forItem(task.id).single().let {
                assertEquals(Triple(Recurrence.MONTHLY, 2, ReminderState.SCHEDULED), Triple(it.recurrence, it.interval, it.state))
            }

            assertEquals(emptyList<Any>(), clean.repository.online.jobs())
            assertEquals(emptyList<Any>(), clean.repository.online.pendingSources())
            assertEquals(emptyList<Any>(), clean.repository.knowledge.mediaJobs())
            assertEquals("no stray files", items.attachmentNames().toSet(), clean.files())
        }
    }

    @Test
    fun restoringOntoAnExistingLibraryKeepsThePhonesCopyAndReportsTheDifference(): Unit = runBlocking {
        val made = everything()
        val archive = export()
        TestLibrary().use { other ->
            other.restore(archive)
            val note = other.repository.items.byUuid(made.note.uuid)!!
            val task = other.repository.items.byUuid(made.task.uuid)!!
            val blocker = other.repository.items.byUuid(made.blocker.uuid)!!
            val collection = other.repository.library.collections().single()
            other.repository.setCustom(note.id, "Serial", "changed here")
            other.repository.setCover(note.id, "phone cover".toByteArray())
            other.repository.setCollectionCover(collection.id, "phone collection cover".toByteArray())
            other.repository.reorder(collection.id, listOf(other.repository.items.byUuid(made.file.uuid)!!.id, note.id))
            // Reversed since the backup: restoring the old direction too would leave both waiting.
            other.repository.knowledge.dependencies().forEach { other.repository.knowledge.dropRelation(it.id) }
            assertNull(other.repository.block(blocker.id, task.id, 10))
            val files = other.files()

            val report = other.restore(archive)

            assertEquals(0 to 5, report.added to report.alreadyPresent)
            assertEquals(listOf("note"), report.conflicts)
            assertTrue("changed here" in other.repository.items.get(note.id)!!.custom)
            assertEquals("phone cover", other.text(other.repository.items.get(note.id)!!.cover!!))
            assertEquals("phone collection cover", other.text(other.repository.library.collection(collection.id)!!.cover!!))
            assertEquals(2, other.repository.library.memberships().single { it.itemId == note.id }.position)
            assertEquals(listOf(blocker.id to task.id), other.repository.knowledge.dependencies().map { it.fromId to it.toId })
            assertEquals("no file staged and kept", files, other.files())
        }
    }

    @Test
    fun anItemBroughtBackIntoAFolderThatIsNoLongerPrivateStaysPrivate(): Unit = runBlocking {
        val folder = Folder(name = "f", isPrivate = true)
        val collection = ItemCollection(name = "c", isPrivate = true)
        val folderId = repository.library.insert(folder)
        val collectionId = repository.library.insert(collection)
        val filed = repository.insert(Item(kind = Kind.TEXT, title = "filed", privacy = Privacy.PUBLIC, folderId = folderId, createdAt = 1))
        val grouped = repository.insert(Item(kind = Kind.TEXT, title = "grouped", privacy = Privacy.PUBLIC, createdAt = 1))
        repository.library.join(collectionId, grouped.id)
        val archive = export()
        TestLibrary().use { other ->
            other.repository.library.insert(folder.copy(isPrivate = false))
            other.repository.library.insert(collection.copy(isPrivate = false))
            other.restore(archive)
            for (uuid in listOf(filed.uuid, grouped.uuid)) {
                val restored = other.repository.items.byUuid(uuid)!!
                assertEquals(restored.title, Privacy.PRIVATE, other.repository.effectivePrivacy(restored))
            }
        }
    }

    @Test
    fun aPermanentlyDeletedItemLeavesNoCoverFieldOrBlockerInALaterBackup(): Unit = runBlocking {
        val made = everything()
        val note = repository.items.get(made.note.id)!!
        repository.delete(note.id)
        repository.delete(made.blocker.id)
        assertTrue(note.cover !in library.files())
        assertEquals(emptyList<Any>(), repository.knowledge.dependencies())
        assertEquals("the answer drawn from it goes", emptyList<Any>(), repository.knowledge.turns())
        TestLibrary().use { clean ->
            clean.restore(export())
            assertNull(clean.repository.items.byUuid(note.uuid))
            assertEquals(emptyList<Any>(), clean.repository.search("zebrasynthetic").second)
            assertEquals(emptyList<Any>(), clean.repository.knowledge.dependencies())
        }
    }

    @Test
    fun missingFilesAreCountedAndEverythingElseIsRestored(): Unit = runBlocking {
        val made = everything()
        val note = repository.items.get(made.note.id)!!
        val collection = repository.library.collection(made.collection)!!
        val added = repository.library.attachments(made.file.id).single()
        listOf(note.cover!!, collection.cover!!, added.file, made.file.attachment!!).forEach(repository.attachments::delete)
        val out = ByteArrayOutputStream()
        assertEquals(4, Backup(repository, iterations = 10_000).export(out, passphrase).unreadableFiles)
        TestLibrary().use { clean ->
            assertEquals(5, clean.restore(out.toByteArray()).added)
            assertNull(clean.repository.items.byUuid(note.uuid)!!.cover)
            assertNull(clean.repository.library.collections().single().cover)
            val file = clean.repository.items.byUuid(made.file.uuid)!!
            assertNull(file.attachment)
            assertEquals(dev.tuckcue.app.storage.CaptureStatus.FAILED, file.captureStatus)
            assertEquals(emptyList<Any>(), clean.repository.library.attachments(file.id))
        }
    }

    @Test
    fun aDamagedOrCutShortArchiveRestoresNothing(): Unit = runBlocking {
        everything()
        val archive = export()
        TestLibrary().use { clean ->
            // Magic, salt, rounds, the first and a middle byte of the ciphertext, and the final tag.
            for (at in listOf(0, 7, 24, 30, archive.size / 2, archive.size - 1)) {
                val damaged = archive.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }
                assertRefused(clean, damaged.inputStream())
            }
            for (length in listOf(0, 3, 25, 26, 80, archive.size / 2, archive.size - 1)) {
                assertRefused(clean, archive.copyOf(length).inputStream())
            }
        }
    }

    @Test
    fun anExportThatRunsOutOfSpaceLeavesNoScratchFileOrRestorableArchive(): Unit = runBlocking {
        everything()
        val written = ByteArrayOutputStream()
        val full = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (written.size() + len > 600) {
                    throw IOException("write failed", android.system.ErrnoException("write", android.system.OsConstants.ENOSPC))
                }
                written.write(b, off, len)
            }
        }
        val before = repository.items.all() to library.files()
        val failure = runCatching { Backup(repository, iterations = 10_000).export(full, passphrase) }.exceptionOrNull()
        assertTrue("$failure", failure!!.isOutOfSpace())
        assertTrue(targetContext.cacheDir.listFiles().orEmpty().none { it.name.startsWith("snapshot") })
        assertEquals(before, repository.items.all() to library.files())
        TestLibrary().use { assertRefused(it, written.toByteArray().inputStream()) }
    }

    @Test
    fun aRestoreThatFillsTheDatabaseSaysSoAndKeepsNothing(): Unit = runBlocking {
        everything()
        repository.insert(Item(kind = Kind.NOTE, title = "large", body = "word ".repeat(200_000), createdAt = 20))
        val archive = export()
        TestLibrary().use { target ->
            target.db.useWriterConnection { connection ->
                // Free pages left by schema setup would let the large write succeed.
                connection.usePrepared("VACUUM") { it.step() }
                val pages = connection.usePrepared("PRAGMA page_count") { it.step(); it.getLong(0) }
                connection.usePrepared("PRAGMA max_page_count = ${pages + 20}") { it.step() }
            }
            val failure = assertRefused(target, archive.inputStream())
            assertTrue(failure.message, "Not enough free storage" in failure.message!!)
        }
    }

    @Test
    fun filesStagedByARestoreThatWasKilledAreRemovedAtTheNextStart(): Unit = runBlocking {
        everything()
        val kept = library.files()
        // A killed process leaves staged files that no row names.
        repository.attachments.write("staged".byteInputStream())
        File(library.attachmentDir, "half.part").writeText("x")
        repository.attachments.deleteLeftovers(repository.items.attachmentNames().toSet(), Long.MAX_VALUE)
        assertEquals(kept, library.files())
    }

    @Test
    fun anEditAndAnImportMadeDuringARestoreAreBothKept(): Unit = runBlocking {
        everything()
        val archive = export()
        TestLibrary().use { target ->
            val mine = target.repository.insert(Item(kind = Kind.NOTE, title = "mine", body = "before", createdAt = 1))
            var writes: Deferred<Unit>? = null
            val meanwhile = object : InputStream() {
                private val data = archive.inputStream()
                override fun read() = data.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    // Not awaited here: these wait for the restore's transaction.
                    if (writes == null && data.available() < archive.size / 2) {
                        writes = GlobalScope.async(Dispatchers.Default) {
                            target.repository.edit(mine.id, 9) { it.copy(body = "during") }
                            target.repository.insert(Item(kind = Kind.NOTE, title = "imported", createdAt = 9))
                            Unit
                        }
                    }
                    return data.read(b, off, minOf(len, 256))
                }
                override fun available() = data.available()
            }
            Backup(target.repository).restore(meanwhile, passphrase)
            writes!!.await()
            assertEquals("during", target.repository.items.get(mine.id)!!.body)
            assertEquals(7, target.repository.items.all().size)
        }
    }

    @Test
    fun theReadableCopyHoldsFieldsStartDaysCoversBlockersAndOrderButNoTrash(): Unit = runBlocking {
        everything()
        val bytes = ByteArrayOutputStream().also { assertEquals(0, ReadableExport(repository).export(it)) }.toByteArray()
        val entries = buildMap {
            ZipInputStream(bytes.inputStream()).use { zip ->
                generateSequence { zip.nextEntry }.forEach { put(it.name, zip.readBytes().decodeToString()) }
            }
        }
        val all = entries.values.joinToString("\n")
        assertTrue("Serial: Zebrasynthetic" in all)
        assertTrue("\"start\":\"${LocalDate.ofEpochDay(day - 1)}\"" in entries.getValue("index.json"))
        assertTrue("blocked by" in entries.getValue("links.md"))
        assertTrue("note cover" in entries.values)
        assertTrue("collection cover" in entries.values)
        assertTrue("trashed cover" !in entries.values)
        val order = entries.getValue("collections.md")
        assertTrue(order, order.indexOf("- note") in 0 until order.indexOf("- file"))
    }

    /** An archive as an older version wrote it: same envelope, that version's entries and none of the newer keys. */
    private fun oldArchive(version: Int, entries: List<Pair<String, String>>): ByteArray {
        val salt = ByteArray(16) { version.toByte() }
        val header = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).run { write("TCBK1".toByteArray()); write(salt); writeInt(10_000) }
        }.toByteArray()
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(passphrase, salt, 10_000, 256)).encoded
        val out = ByteArrayOutputStream()
        out.write(header)
        ZipOutputStream(streamingAead(key).newEncryptingStream(out, header)).use { zip ->
            (listOf("version.json" to "$version") + entries).forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun formatsOneToFiveStillRestore(): Unit = runBlocking {
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest("old bytes".toByteArray())
            .joinToString("") { "%02x".format(it) }
        for (version in 1..5) {
            val library = """{"folders":[],"collections":[{"id":1,"uuid":"c$version","name":"old"}],"memberships":[{"first":"u$version","second":"c$version"}]}"""
            val item = """{"id":1,"uuid":"u$version","kind":"FILE","title":"old $version","attachment":"x","sha256":"$sha","createdAt":1}"""
            val entries = listOfNotNull(
                ("library.json" to library).takeIf { version >= 2 },
                "item/1" to item,
                "files/x" to "old bytes",
                ("facts.json" to "[]").takeIf { version >= 3 },
                ("knowledge/0" to """{"card":{"uuid":"card$version","itemId":1,"front":"q","back":"a","dueDay":1,"createdAt":1}}""")
                    .takeIf { version >= 5 },
                "reminders.json" to """[{"uuid":"r$version","itemId":1,"text":"t","startLocal":"2099-01-01T09:00","nextAt":1}]""",
            )
            TestLibrary().use { clean ->
                assertEquals("version $version", 1, clean.restore(oldArchive(version, entries)).added)
                val restored = clean.repository.items.all().single()
                assertEquals("old bytes", clean.text(restored.attachment!!))
                assertEquals(Triple(null, "", null), Triple(restored.startDay, restored.custom, restored.cover))
                assertEquals(1, clean.repository.reminders.forItem(restored.id).size)
                assertEquals(if (version >= 2) 1 else 0, clean.repository.library.memberships().size)
                assertEquals(if (version >= 5) 1 else 0, clean.repository.knowledge.cards(restored.id).size)
            }
        }
        TestLibrary().use { assertTrue("version 7" in assertRefused(it, oldArchive(7, emptyList()).inputStream()).message!!) }
    }
}
