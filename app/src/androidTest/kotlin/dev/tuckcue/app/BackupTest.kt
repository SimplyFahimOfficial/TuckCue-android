package dev.tuckcue.app

import dev.tuckcue.app.storage.PlanEntry
import dev.tuckcue.app.storage.StudyCard
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.serialization.json.Json
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.KSerializer
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.capture.Importer
import dev.tuckcue.app.storage.Backup
import dev.tuckcue.app.storage.BackupException
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Reminder
import dev.tuckcue.app.storage.isOutOfSpace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class BackupTest {
    private lateinit var library: TestLibrary
    private val repository get() = library.repository
    private val passphrase = "synthetic passphrase".toCharArray()

    @Before fun setUp() { library = TestLibrary() }

    @After fun tearDown() = library.close()

    private suspend fun note(body: String) = repository.insert(Item(kind = Kind.NOTE, title = body, body = body, createdAt = 1))

    private suspend fun remind(itemId: Long, text: String) =
        repository.reminders.insert(Reminder(itemId = itemId, text = text, startLocal = "2099-01-01T09:00", nextAt = Long.MAX_VALUE / 2))

    private fun backup() = Backup(repository, iterations = 10_000)

    private suspend fun restoredContents(archive: ByteArray): Pair<List<String>, List<String>> = TestLibrary().use { clean ->
        Backup(clean.repository).restore(archive.inputStream(), passphrase)
        clean.repository.items.all().map { it.body } to clean.repository.reminders.all().map { it.text }
    }

    @Test
    fun anExportDuringAnImportIsRefusedAndWritesNothing(): Unit = runBlocking {
        val importer = Importer(targetContext, repository, {})
        var refusal: Throwable? = null
        var written = -1
        importer.saveFiles(
            listOf(
                syntheticSource("video.mp4") {
                    remind(repository.items.all().single().id, "on the copying file")
                    val out = ByteArrayOutputStream()
                    refusal = runCatching { backup().export(out, passphrase) }.exceptionOrNull()
                    written = out.size()
                },
            ),
            "caption",
        )
        assertTrue(refusal.toString(), refusal is BackupException && "still being imported" in refusal!!.message!!)
        assertEquals(0, written)

        val archive = ByteArrayOutputStream().also { backup().export(it, passphrase) }.toByteArray()
        assertEquals(listOf("caption") to listOf("on the copying file"), restoredContents(archive))
    }

    /** Runs [duringExport] on another thread once the archive has started to be written. */
    private class Interfering(private val duringExport: suspend () -> Unit) : OutputStream() {
        val bytes = ByteArrayOutputStream()
        private var job: Job? = null
        val finished = CountDownLatch(1)

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (job == null) {
                job = GlobalScope.launch(Dispatchers.Default) {
                    duringExport()
                    finished.countDown()
                }
                // Later writes must not be held up by the export.
                assertTrue("a write was blocked by the export", finished.await(20, TimeUnit.SECONDS))
            }
            bytes.write(b, off, len)
        }
    }

    @Test
    fun theArchiveIsOneSnapshotAndReportsWhatWasAddedLater(): Unit = runBlocking {
        val kept = note("kept")
        remind(kept.id, "original reminder")
        val doomed = note("deleted during export")
        remind(doomed.id, "reminder of the deleted one")
        val out = Interfering {
            repository.delete(doomed.id)
            val late = note("added during export")
            remind(late.id, "late reminder")
            repository.edit(kept.id, 99) { it.copy(body = "edited during export") }
        }
        val report = backup().export(out, passphrase)

        assertEquals(1, report.addedSinceStart)
        val (bodies, reminders) = restoredContents(out.bytes.toByteArray())
        assertEquals(listOf("kept", "deleted during export"), bodies)
        assertEquals(listOf("original reminder", "reminder of the deleted one"), reminders)
    }

    @Test
    fun aFileDeletedDuringTheExportIsNotRestoredAsABrokenItem(): Unit = runBlocking {
        note("stays")
        val stored = repository.attachments.write("deleted bytes".byteInputStream())
        val doomed = repository.insert(
            Item(kind = Kind.FILE, title = "doomed", body = "doomed", attachment = stored.name, sha256 = stored.sha256, createdAt = 1),
        )
        val out = Interfering { repository.delete(doomed.id) }
        assertEquals(0, backup().export(out, passphrase).unreadableFiles)
        assertEquals(listOf("stays") to emptyList<String>(), restoredContents(out.bytes.toByteArray()))
    }

    private val limit = Backup.MAX_RECORD_BYTES

    private fun <T> size(serializer: KSerializer<T>, value: T) = Json.encodeToString(serializer, value).toByteArray().size

    /** ASCII words, exactly [length] characters, so one character is one byte of the record. */
    private fun filler(length: Int) = "word ".repeat(length / 5) + "w".repeat(length % 5)

    /** An item whose exported record is exactly [bytes] long. */
    private suspend fun itemOfSize(bytes: Int) {
        val id = repository.items.insert(Item(kind = Kind.NOTE, title = "big note", createdAt = 1))
        val empty = repository.items.get(id)!!
        val overhead = size(Item.serializer(), empty.copy(body = "x")) - 1
        repository.items.update(empty.copy(body = filler(bytes - overhead)))
        assertEquals(bytes, size(Item.serializer(), repository.items.get(id)!!))
    }

    /** Many ordinary reminders whose single combined record is exactly [bytes] long. */
    private suspend fun remindersOfSize(bytes: Int) {
        val item = note("has many reminders")
        fun reminder(text: String) =
            Reminder(itemId = item.id, text = text, startLocal = "2099-01-01T09:00", nextAt = Long.MAX_VALUE / 2)
        repeat(200) { repository.reminders.insert(reminder(filler(100_000))) }
        val existing = repository.reminders.all()
        val last = reminder("x").copy(id = existing.last().id + 1)
        val serializer = ListSerializer(Reminder.serializer())
        val overhead = size(serializer, existing + last) - 1
        repository.reminders.insert(last.copy(text = filler(bytes - overhead)))
        assertEquals(bytes, size(serializer, repository.reminders.all()))
    }

    /** Exports, and if that succeeds proves the result restores. Returns the refusal, if any. */
    private suspend fun roundTrip(): String? {
        val archive = ByteArrayOutputStream()
        try {
            backup().export(archive, passphrase)
        } catch (e: BackupException) {
            return e.message
        }
        TestLibrary().use { clean ->
            Backup(clean.repository).restore(archive.toByteArray().inputStream(), passphrase)
            assertEquals(repository.items.all().map { it.body.length }, clean.repository.items.all().map { it.body.length })
            assertEquals(repository.reminders.all().size, clean.repository.reminders.all().size)
        }
        return null
    }

    @Test fun anItemJustBelowTheRecordLimitRoundTrips(): Unit = runBlocking {
        itemOfSize(limit - 1)
        assertEquals(null, roundTrip())
    }

    @Test fun anItemAtTheRecordLimitRoundTrips(): Unit = runBlocking {
        itemOfSize(limit)
        assertEquals(null, roundTrip())
    }

    @Test fun anItemAboveTheRecordLimitIsRefusedByExport(): Unit = runBlocking {
        itemOfSize(limit + 1)
        assertTrue(roundTrip()!!.contains("big note"))
    }

    @Test fun remindersJustBelowTheRecordLimitRoundTrip(): Unit = runBlocking {
        remindersOfSize(limit - 1)
        assertEquals(null, roundTrip())
    }

    @Test fun remindersAtTheRecordLimitRoundTrip(): Unit = runBlocking {
        remindersOfSize(limit)
        assertEquals(null, roundTrip())
    }

    @Test fun remindersAboveTheRecordLimitAreRefusedByExport(): Unit = runBlocking {
        remindersOfSize(limit + 1)
        assertTrue(roundTrip()!!.contains("too many reminders"))
    }

    /** Written by the build at commit 537c4a0, before export checked record sizes. */
    @Test
    fun aBackupFromAnEarlierBuildStillRestores(): Unit = runBlocking {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val report = assets.open("backup-537c4a0.tcbk").use {
            backup().restore(it, "synthetic fixture passphrase".toCharArray())
        }
        assertEquals(2, report.added)
        val (note, file) = repository.items.all()
        assertEquals("written by 537c4a0 किताब", note.body)
        assertEquals("fixture attachment bytes", repository.attachments.read(file.attachment!!).use { it.readBytes() }.decodeToString())
        assertEquals("fixture reminder", repository.reminders.all().single().text)
    }

    @Test
    fun aFailedCaptureKeepsItsNoteAndReminder(): Unit = runBlocking {
        val failed = repository.insert(
            Item(kind = Kind.VIDEO, title = "lost", body = "its caption", captureStatus = CaptureStatus.FAILED, createdAt = 1),
        )
        remind(failed.id, "still wanted")
        val archive = ByteArrayOutputStream().also { backup().export(it, passphrase) }.toByteArray()
        assertEquals(listOf("its caption") to listOf("still wanted"), restoredContents(archive))
    }

    @Test
    fun anInterruptedExportIsNotRestorableAndLeavesNoScratchFile(): Unit = runBlocking {
        // Random, so the ZIP cannot compress it below the point where the output fails.
        val stored = repository.attachments.write(java.util.Random(1).let { r -> ByteArray(600_000).also(r::nextBytes) }.inputStream())
        repository.insert(Item(kind = Kind.FILE, title = "big", attachment = stored.name, sha256 = stored.sha256, createdAt = 1))
        val partial = ByteArrayOutputStream()
        val breaking = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (partial.size() + len > 100_000) throw IOException("synthetic: storage full")
                partial.write(b, off, len)
            }
        }
        assertThrows(IOException::class.java) { runBlocking { backup().export(breaking, passphrase) } }
        assertTrue(targetContext.cacheDir.listFiles().orEmpty().none { it.name.startsWith("snapshot") })
        assertEquals(1, repository.items.all().size)

        TestLibrary().use { clean ->
            assertThrows(BackupException::class.java) {
                runBlocking { Backup(clean.repository).restore(partial.toByteArray().inputStream(), passphrase) }
            }
            assertEquals(0, clean.repository.items.all().size)
            assertTrue(clean.attachmentDir.listFiles().orEmpty().isEmpty())
        }
    }

    @Test
    fun aFutureFloatingReminderStaysScheduledWhenRestoredInAnotherZone(): Unit = runBlocking {
        val zone = java.time.ZoneId.systemDefault()
        val start = java.time.LocalDateTime.now(zone).plusHours(2).withNano(0)
        // Stored as a phone 5:30 ahead of this one computed it: already past here.
        val draft = Reminder(itemId = 0, text = "floating", startLocal = start.toString(), nextAt = 0)
        val ahead = java.time.ZoneOffset.ofTotalSeconds(zone.rules.getOffset(java.time.Instant.now()).totalSeconds + 19_800)
        val storedAt = dev.tuckcue.app.tasks.Schedule.instant(draft, 0, ahead)
        assertTrue(storedAt < System.currentTimeMillis())
        val item = note("trip")
        repository.reminders.insert(draft.copy(itemId = item.id, nextAt = storedAt))
        // And one genuinely past here, which must not ring after the restore.
        repository.reminders.insert(draft.copy(uuid = java.util.UUID.randomUUID().toString(), itemId = item.id, text = "past", startLocal = start.minusHours(4).toString(), nextAt = 1))
        val archive = ByteArrayOutputStream().also { backup().export(it, passphrase) }.toByteArray()
        TestLibrary().use { clean ->
            Backup(clean.repository).restore(archive.inputStream(), passphrase)
            val restored = clean.repository.reminders.all().associateBy { it.text }
            assertEquals(dev.tuckcue.app.storage.ReminderState.SCHEDULED, restored.getValue("floating").state)
            assertEquals(start.atZone(zone).toInstant().toEpochMilli(), restored.getValue("floating").nextAt)
            assertEquals(dev.tuckcue.app.storage.ReminderState.FIRED, restored.getValue("past").state)
        }
    }

    @Test
    fun aKeyThatCannotBeUnlockedIsNotReportedAsAWrongPassphrase(): Unit = runBlocking {
        val stored = repository.attachments.write("bytes".byteInputStream())
        repository.insert(Item(kind = Kind.FILE, title = "f", attachment = stored.name, sha256 = stored.sha256, createdAt = 1))
        val archive = ByteArrayOutputStream().also { backup().export(it, passphrase) }.toByteArray()
        TestLibrary().use { target ->
            // Files exist but the key that encrypts them is gone, as after a Keystore failure.
            target.attachmentDir.mkdirs()
            java.io.File(target.attachmentDir, "existing").writeText("x")
            val failure = assertThrows(BackupException::class.java) {
                runBlocking { Backup(target.repository).restore(archive.inputStream(), passphrase) }
            }
            assertTrue(failure.message, "cannot unlock" in failure.message!!)
            assertEquals(0, target.repository.items.all().size)
        }
        // A wrong passphrase still says so.
        TestLibrary().use { clean ->
            val failure = assertThrows(BackupException::class.java) {
                runBlocking { Backup(clean.repository).restore(archive.inputStream(), "not it".toCharArray()) }
            }
            assertTrue(failure.message, "Wrong passphrase" in failure.message!!)
        }
    }

    @Test
    fun storageFullIsRecognisedThroughWrappedErrors() {
        val full = android.system.ErrnoException("write", android.system.OsConstants.ENOSPC)
        assertTrue(IOException("write failed", full).isOutOfSpace())
        assertTrue(IOException("write failed: ENOSPC (No space left on device)").isOutOfSpace())
        assertTrue(!IOException("Tag mismatch").isOutOfSpace())
    }

    /** An archive with one file, so restore writes to the database and to attachment storage. */
    private suspend fun archiveWithAFile(): ByteArray {
        val stored = repository.attachments.write(java.util.Random(2).let { r -> ByteArray(300_000).also(r::nextBytes) }.inputStream())
        repository.insert(Item(kind = Kind.FILE, title = "f", attachment = stored.name, sha256 = stored.sha256, createdAt = 1))
        note("a note")
        return ByteArrayOutputStream().also { backup().export(it, passphrase) }.toByteArray()
    }

    private fun restoreFailure(target: TestLibrary, input: java.io.InputStream): String {
        val failure = assertThrows(BackupException::class.java) {
            runBlocking { Backup(target.repository).restore(input, passphrase) }
        }
        runBlocking { assertEquals("nothing was restored", 0, target.repository.items.all().size) }
        assertTrue(target.attachmentDir.listFiles().orEmpty().none { !it.isDirectory })
        return failure.message!!
    }

    @Test
    fun aBackupFileThatCannotBeReadIsNotCalledAWrongPassphrase(): Unit = runBlocking {
        val archive = archiveWithAFile()
        // A provider that fails part-way, as a cloud file can when the connection drops.
        val failing = object : java.io.InputStream() {
            private val data = archive.inputStream()
            private var sent = 0
            override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (sent > archive.size / 2) throw IOException("synthetic: provider disconnected")
                return data.read(b, off, len).also { if (it > 0) sent += it }
            }
        }
        TestLibrary().use { target ->
            val message = restoreFailure(target, failing)
            assertTrue(message, "could not be read" in message)
        }
    }

    @Test
    fun aDatabaseFailureIsNotCalledAWrongPassphrase(): Unit = runBlocking {
        val archive = archiveWithAFile()
        TestLibrary().use { target ->
            target.failOn("INSERT ON items WHEN NEW.title = 'a note'")
            val message = restoreFailure(target, archive.inputStream())
            assertTrue(message, "Restore did not finish" in message && "passphrase" !in message)
        }
    }

    @Test
    fun aLocalFileWriteFailureIsNotCalledAWrongPassphrase(): Unit = runBlocking {
        val archive = archiveWithAFile()
        TestLibrary().use { target ->
            // A file where the attachment directory should be: every write there fails.
            target.attachmentDir.parentFile!!.mkdirs()
            target.attachmentDir.writeText("not a directory")
            val failure = assertThrows(BackupException::class.java) {
                runBlocking { Backup(target.repository).restore(archive.inputStream(), passphrase) }
            }
            assertTrue(failure.message, "Restore did not finish" in failure.message!! && "passphrase" !in failure.message!!)
            assertEquals(0, target.repository.items.all().size)
        }
    }

    @Test
    fun restoredStudyCardsAndPlanLinesAreSearchable(): Unit = runBlocking {
        val item = note("synthetic owner")
        repository.knowledge.insert(StudyCard(itemId = item.id, front = "quokkaline", back = "answer", dueDay = 1, createdAt = 1))
        repository.knowledge.insert(PlanEntry(plan = "Meals", itemId = item.id, note = "zebrafinch"))
        val out = ByteArrayOutputStream()
        backup().export(out, passphrase)
        TestLibrary().use { clean ->
            Backup(clean.repository).restore(out.toByteArray().inputStream(), passphrase)
            assertEquals(1, clean.repository.search("quokkaline", literal = true).second.size)
            assertEquals(1, clean.repository.search("zebrafinch", literal = true).second.size)
        }
    }

    @Test
    fun aCoverChangedDuringTheExportDoesNotFailIt(): Unit = runBlocking {
        // Enough text that hardly compresses for the archive to be written out between the cover's check and its entry.
        val item = note((1..8_000).joinToString(" ") { java.util.UUID.randomUUID().toString() })
        repository.setCover(item.id, "first cover".toByteArray())
        val bytes = ByteArrayOutputStream()
        var changed = false
        val out = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                bytes.write(b, off, len)
                if (!changed && len > 1_000) {
                    changed = true
                    runBlocking(Dispatchers.Default) { repository.setCover(item.id, "second cover".toByteArray()) }
                }
            }
        }
        backup().export(out, passphrase)
        assertTrue(changed)
        TestLibrary().use { clean ->
            Backup(clean.repository).restore(bytes.toByteArray().inputStream(), passphrase)
            val cover = clean.repository.items.all().single().cover!!
            assertEquals("first cover", clean.repository.attachments.read(cover).use { it.readBytes().decodeToString() })
        }
    }
}
