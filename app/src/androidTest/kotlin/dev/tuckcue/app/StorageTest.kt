package dev.tuckcue.app

import android.util.Log
import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Database
import androidx.room3.Entity
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.analysis.AiExtraction
import dev.tuckcue.app.analysis.AiOutcome
import dev.tuckcue.app.analysis.AiProvider
import dev.tuckcue.app.analysis.AiUsage
import dev.tuckcue.app.analysis.AnalysisPipeline
import dev.tuckcue.app.analysis.Segment
import dev.tuckcue.app.extract.ContentExtractor
import dev.tuckcue.app.extract.Ocr
import dev.tuckcue.app.policy.Consent
import dev.tuckcue.app.policy.UsageLedger
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.Backup
import dev.tuckcue.app.storage.BackupException
import dev.tuckcue.app.storage.FileTooLargeException
import dev.tuckcue.app.storage.EncryptedDatabase
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.Reminder
import dev.tuckcue.app.storage.Vault
import dev.tuckcue.app.storage.VaultUnavailableException
import kotlinx.coroutines.runBlocking
import net.zetetic.database.sqlcipher.SQLiteDatabase
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class StorageTest {
    private lateinit var library: TestLibrary
    private val repository get() = library.repository

    @Before fun setUp() { library = TestLibrary() }

    @After fun tearDown() = library.close()

    private fun item(body: String, kind: Kind = Kind.NOTE, title: String = body.take(30), url: String? = null) =
        Item(kind = kind, title = title, body = body, sourceUrl = url, createdAt = System.currentTimeMillis())

    private fun pipeline(provider: AiProvider? = null, consent: () -> Consent? = { null }) = AnalysisPipeline(
        repository, ContentExtractor(repository.attachments, Ocr(targetContext)), provider, consent, online = { true },
    )

    private suspend fun titles(query: String) = repository.search(query).second.map { it.title }

    private fun ByteArray.contains(text: String) = String(this, Charsets.ISO_8859_1).contains(text)

    @Test
    fun databaseIsEncryptedOnDiskAndReopens(): Unit = runBlocking {
        repository.insert(item("SYNTHETICMARKER note"))
        val files = File(library.databaseFile.parent!!).listFiles { f -> f.name.startsWith(library.databaseName) }!!
        assertTrue(files.isNotEmpty())
        files.forEach {
            val bytes = it.readBytes()
            assertFalse(it.name, bytes.contains("SYNTHETICMARKER"))
            assertFalse(it.name, bytes.contains("SQLite format 3"))
        }
        library.reopen()
        assertEquals(listOf("SYNTHETICMARKER note"), titles("syntheticmarker"))
    }

    @Test
    fun wrongKeyFailsAndLeavesTheDatabaseInPlace(): Unit = runBlocking {
        repository.insert(item("keep me"))
        library.db.close()
        val before = library.databaseFile.length()
        assertThrows(Exception::class.java) {
            EncryptedDatabase.driver(ByteArray(32) { 1 }).open(library.databaseFile.path).use { connection ->
                connection.prepare("SELECT count(*) FROM items").use { it.step() }
            }
        }
        assertEquals(before, library.databaseFile.length())
        library.reopen()
        assertEquals(1, repository.items.all().size)
    }

    @Test
    fun missingOrForeignKeysAreReportedNeverReplaced(): Unit = runBlocking {
        // Room creates the file on first use; the guard only matters once data exists.
        repository.insert(item("existing data"))
        assertTrue(library.databaseFile.exists())
        val keyFile = File(library.vaultDir, "database.key")
        assertTrue(keyFile.exists())
        // A copied key file is useless without the Keystore entry that wrapped it.
        val elsewhere = Vault(library.vaultDir, alias = "tuckcue.test.other-device")
        assertThrows(VaultUnavailableException::class.java) { elsewhere.secret("database", mayCreate = false) }
        keyFile.delete()
        assertThrows(VaultUnavailableException::class.java) {
            EncryptedDatabase.open(targetContext, library.vault, library.databaseName)
        }
        assertFalse(keyFile.exists())
    }

    @Test
    fun packagedSqliteTokenizers() {
        System.loadLibrary("sqlcipher")
        val db = SQLiteDatabase.openOrCreateDatabase(":memory:", "k", null, null)
        fun strings(sql: String) = db.rawQuery(sql).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        fun count(table: String, term: String) =
            strings("SELECT count(*) FROM $table WHERE $table MATCH '\"$term\"'").single().toInt()

        Log.i(TAG, "sqlite ${strings("SELECT sqlite_version()")} cipher ${strings("PRAGMA cipher_version")}")
        Log.i(TAG, "compile options ${strings("PRAGMA compile_options").filter { "FTS" in it || "ICU" in it }}")
        db.execSQL("CREATE VIRTUAL TABLE four USING fts4(t, tokenize=unicode61)")
        db.execSQL("CREATE VIRTUAL TABLE five USING fts5(t)")
        db.execSQL("CREATE VIRTUAL TABLE marks USING fts5(t, tokenize=\"unicode61 categories 'L* M* N* Co'\")")
        listOf("four", "five", "marks").forEach { db.execSQL("INSERT INTO $it(t) VALUES ('किताब কিনতে cafe café')") }
        // Default categories treat vowel signs as separators, so a bare consonant matches inside a word.
        assertEquals(1, count("five", "क"))
        assertEquals(0, count("marks", "क"))
        listOf("four", "five", "marks").forEach {
            assertEquals(it, 1, count(it, "किताब"))
            assertEquals(it, 1, count(it, "কিনতে"))
            assertEquals(it, 1, count(it, "cafe"))
        }
        val trigram = runCatching { db.execSQL("CREATE VIRTUAL TABLE tri USING fts5(t, tokenize='trigram')") }
        Log.i(TAG, "fts4 default splits क=${count("four", "क")} trigram=${trigram.isSuccess}")
        db.close()
    }

    @Test
    fun searchWorksOfflineAcrossScriptsFiltersAndTypos(): Unit = runBlocking {
        val note = repository.insert(item("Potato recipe with cumin", title = "Dinner"))
        repository.insert(item("किताब खरीदनी है", title = "Hindi"))
        repository.insert(item("বই কিনতে হবে", title = "Bengali"))
        repository.insert(item("Lamp ₹850 due 2027-01-05", title = "Cheap", kind = Kind.TASK))
        repository.insert(item("Desk ₹4,500", title = "Costly"))
        repository.insert(item("Cable \$9", title = "Dollar"))
        val image = repository.insert(item("", title = "Screenshot", kind = Kind.IMAGE))
        repository.modify(image.id) { it.copy(extractedText = "Exam timetable Physics") }
        repository.insert(item("https://youtu.be/SYNTHETIC1", kind = Kind.URL, title = "Video", url = "https://youtu.be/SYNTHETIC1"))
        repository.items.all().forEach { pipelineFacts(it) }

        assertEquals(listOf("Dinner"), titles("potat"))
        assertEquals(listOf("Dinner"), titles("recpie potatoe"))
        assertEquals(listOf("Hindi"), titles("किताब"))
        assertEquals(listOf("Bengali"), titles("কিনতে"))
        assertEquals(emptyList<String>(), titles("zzzzzz"))
        assertEquals(listOf("Cheap"), titles("amount<1000"))
        assertEquals(listOf("Dollar"), titles("amount<1000usd"))
        assertEquals(listOf("Costly"), titles("desk amount>1000"))
        assertEquals(listOf("Cheap"), titles("date:2027-01-05"))
        assertEquals(listOf("Screenshot"), titles("physics timet"))
        assertEquals(listOf("Video"), titles("youtu type:url"))
        assertEquals(listOf("Cheap"), titles("type:task"))
        assertEquals(listOf("Cheap"), titles("850"))
        // FTS operators typed by the user are ordinary words.
        assertEquals(emptyList<String>(), titles("\"NEAR( OR *"))

        val before = indexRows(library)
        repository.delete(note.id)
        assertEquals(emptyList<String>(), titles("potato"))
        assertEquals(before - 1, indexRows(library))
    }

    private suspend fun pipelineFacts(item: Item) {
        if (item.kind != Kind.IMAGE) pipeline().analyze(item.id)
    }

    @Test
    fun indexRebuildsFromStoredRows(): Unit = runBlocking {
        repository.insert(item("rebuildable entry"))
        repository.items.clearIndex()
        assertEquals(emptyList<String>(), titles("rebuildable"))
        repository.rebuildIndex()
        assertEquals(listOf("rebuildable entry"), titles("rebuildable"))
    }

    @Test
    fun attachmentsAreAuthenticatedCiphertext(): Unit = runBlocking {
        val content = "ATTACHMENTMARKER".repeat(20_000).toByteArray()
        val stored = repository.attachments.write(content.inputStream())
        val file = File(library.attachmentDir, stored.name)
        assertFalse(file.readBytes().contains("ATTACHMENTMARKER"))
        assertArrayEquals(content, repository.attachments.read(stored.name).use { it.readBytes() })
        val bytes = file.readBytes().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }
        file.writeBytes(bytes)
        assertThrows(Exception::class.java) { repository.attachments.read(stored.name).use { it.readBytes() } }
    }

    @Test
    fun failedProcessingKeepsTheOriginal(): Unit = runBlocking {
        val stored = repository.attachments.write("not an image".byteInputStream())
        val saved = repository.insert(
            item("caption", kind = Kind.IMAGE).copy(attachment = stored.name, sizeBytes = stored.size, mime = "image/png"),
        )
        pipeline().analyze(saved.id)
        val after = repository.items.get(saved.id)!!
        assertEquals(AnalysisStatus.FAILED, after.analysisStatus)
        assertEquals("caption", after.body)
        assertEquals("not an image", repository.attachments.read(stored.name).use { it.readBytes() }.decodeToString())
    }

    @Test
    fun aReadThatKeepsKillingTheProcessStops(): Unit = runBlocking {
        val saved = repository.insert(item("crashes the parser"))
        repository.modify(saved.id) { it.copy(analysisStatus = AnalysisStatus.RUNNING, analysisNote = AnalysisPipeline.RETRYING) }
        pipeline().analyze(saved.id)
        assertEquals(AnalysisStatus.FAILED, repository.items.get(saved.id)!!.analysisStatus)
        assertFalse(saved.id in repository.items.needingAnalysis())
    }

    private class FakeProvider(val during: suspend () -> Unit = {}) : AiProvider {
        var calls = 0
        override val id = "fake"
        override val paused = false
        override suspend fun extract(segments: List<Segment>): AiOutcome {
            calls++
            during()
            return AiOutcome.Success(AiExtraction("AI title", "AI summary", listOf("tag"), emptyList(), emptyList()), AiUsage(1, 1))
        }
    }

    @Test
    fun aiResultsRespectPrivacyRevisionsAndCorrections(): Unit = runBlocking {
        val consent = { Consent("fake", standingForPublic = true) }
        val provider = FakeProvider()
        val private = repository.insert(item("secret note"))
        // Even an explicit approval of this revision does not release a private item.
        pipeline(provider, { Consent("fake", true, setOf(private.id to private.revision)) }).analyze(private.id)
        assertEquals(0, provider.calls)

        val public = repository.insert(item("public article").copy(privacy = Privacy.PUBLIC, title = "Mine", titleEdited = true))
        pipeline(provider, consent).analyze(public.id)
        pipeline(provider, consent).analyze(public.id)
        assertEquals("unchanged revisions are not resent", 1, provider.calls)
        repository.items.get(public.id)!!.let {
            assertEquals("Mine", it.title)
            assertEquals("AI summary", it.summary)
            assertEquals(AnalysisStatus.AI_COMPLETE, it.analysisStatus)
        }

        val edited = repository.insert(item("draft one").copy(privacy = Privacy.PUBLIC))
        val racing = FakeProvider { repository.edit(edited.id, 1) { it.copy(body = "draft two") } }
        pipeline(racing, consent).analyze(edited.id)
        repository.items.get(edited.id)!!.let {
            assertEquals("draft two", it.body)
            assertEquals("outdated response is discarded", "", it.summary)
        }
    }

    @Test
    fun backupRestoresIntoACleanLibraryWithoutTheOriginalKeys(): Unit = runBlocking {
        val bytes = "PLAINBACKUPMARKER file".toByteArray()
        val stored = repository.attachments.write(bytes.inputStream())
        val file = repository.insert(
            item("PLAINBACKUPMARKER caption", kind = Kind.FILE).copy(
                attachment = stored.name, sizeBytes = stored.size, sha256 = stored.sha256, titleEdited = true,
            ),
        )
        repository.reminders.insert(
            Reminder(itemId = file.id, text = "weekly", startLocal = "2099-01-01T09:00", recurrence = Recurrence.WEEKLY, nextAt = Long.MAX_VALUE / 2),
        )
        val passphrase = "synthetic passphrase".toCharArray()
        val archive = ByteArrayOutputStream().also { Backup(repository, iterations = 10_000).export(it, passphrase) }.toByteArray()
        assertFalse(archive.contains("PLAINBACKUPMARKER"))

        TestLibrary().use { clean ->
            val backup = Backup(clean.repository)
            val tampered = archive.copyOf().also { it[it.size - 40] = (it[it.size - 40].toInt() xor 1).toByte() }
            val truncated = archive.copyOf(archive.size - 20)
            listOf(tampered, truncated, "junk".repeat(20).toByteArray()).forEach { bad ->
                assertThrows(BackupException::class.java) { runBlocking { backup.restore(bad.inputStream(), passphrase) } }
            }
            // Damage and a wrong passphrase are still reported as such.
            listOf(tampered to passphrase, truncated to passphrase, archive to "wrong passphrase!".toCharArray()).forEach { (bad, phrase) ->
                val failure = assertThrows(BackupException::class.java) { runBlocking { backup.restore(bad.inputStream(), phrase) } }
                assertEquals("Wrong passphrase or damaged backup. Nothing was changed.", failure.message)
            }
            assertEquals(0, clean.repository.items.all().size)
            assertTrue(clean.attachmentDir.listFiles().orEmpty().isEmpty())

            val report = backup.restore(archive.inputStream(), passphrase)
            assertEquals(1, report.added)
            val restored = clean.repository.items.all().single()
            assertEquals(file.uuid, restored.uuid)
            assertArrayEquals(bytes, clean.repository.attachments.read(restored.attachment!!).use { it.readBytes() })
            assertEquals(listOf(restored.title), clean.repository.search("plainbackupmarker").second.map { it.title })
            assertEquals("weekly", clean.repository.reminders.all().single().text)

            assertEquals(1, backup.restore(archive.inputStream(), passphrase).alreadyPresent)
            assertEquals(1, clean.repository.items.all().size)
            assertEquals(1, clean.attachmentDir.listFiles()!!.size)
        }
    }

    @Test
    fun oneUnreadableFileDoesNotBlockTheBackup(): Unit = runBlocking {
        val good = repository.attachments.write("good".byteInputStream())
        repository.insert(item("fine", kind = Kind.FILE).copy(attachment = good.name, sha256 = good.sha256))
        repository.insert(item("lost", kind = Kind.FILE).copy(attachment = "no-such-file", sha256 = "0"))
        val passphrase = "synthetic passphrase".toCharArray()
        val archive = ByteArrayOutputStream()
        assertEquals(1, Backup(repository, iterations = 10_000).export(archive, passphrase).unreadableFiles)
        TestLibrary().use { clean ->
            assertEquals(2, Backup(clean.repository).restore(archive.toByteArray().inputStream(), passphrase).added)
            val restored = clean.repository.items.all().associateBy { it.body }
            assertEquals(null, restored.getValue("lost").attachment)
            assertEquals("good", clean.repository.attachments.read(restored.getValue("fine").attachment!!).use { it.readBytes() }.decodeToString())
        }
    }

    @Test
    fun oversizedFilesAreRefusedAndKilledCopiesAreCollected(): Unit = runBlocking {
        assertThrows(FileTooLargeException::class.java) { repository.attachments.write(ByteArray(100).inputStream(), limit = 10) }
        assertTrue(library.attachmentDir.listFiles().orEmpty().isEmpty())
        val kept = repository.attachments.write("kept".byteInputStream())
        repository.attachments.write("orphan".byteInputStream())
        File(library.attachmentDir, "killed.part").writeText("x")
        repository.attachments.deleteLeftovers(setOf(kept.name), olderThan = System.currentTimeMillis() + 1_000)
        assertEquals(listOf(kept.name), library.attachmentDir.listFiles()!!.map { it.name })
    }

    @Test
    fun anEditClearsTheCrashMarker(): Unit = runBlocking {
        val saved = repository.insert(item("first"))
        repository.modify(saved.id) { it.copy(analysisStatus = AnalysisStatus.RUNNING, analysisNote = AnalysisPipeline.RETRYING) }
        repository.edit(saved.id, 1) { it.copy(body = "second") }
        pipeline().analyze(saved.id)
        assertEquals(AnalysisStatus.LOCAL_COMPLETE, repository.items.get(saved.id)!!.analysisStatus)
    }

    @Test
    fun anOfflineRequestStaysQueuedAndRunsLater(): Unit = runBlocking {
        val saved = repository.insert(item("public article").copy(privacy = Privacy.PUBLIC))
        val provider = FakeProvider()
        var online = false
        val ledger = UsageLedger(dailyLimit = 1_000_000)
        val pipeline = AnalysisPipeline(
            repository, ContentExtractor(repository.attachments, Ocr(targetContext)), provider,
            { Consent("fake", standingForPublic = true) }, { online }, ledger,
        )
        pipeline.analyze(saved.id)
        assertEquals(AnalysisStatus.QUEUED, repository.items.get(saved.id)!!.analysisStatus)
        assertTrue(saved.id in repository.items.needingAnalysis())
        online = true
        pipeline.analyze(saved.id)
        assertEquals(AnalysisStatus.AI_COMPLETE, repository.items.get(saved.id)!!.analysisStatus)
        assertEquals(999_998, ledger.remaining())
    }

    @Test
    fun encryptedDatabaseMigrates(): Unit = runBlocking {
        val name = "migration.db"
        val file = targetContext.getDatabasePath(name).apply { parentFile!!.mkdirs(); delete() }
        val key = ByteArray(32) { 7 }
        EncryptedDatabase.driver(key).open(file.path).use {
            it.execSQL("CREATE TABLE notes (id INTEGER PRIMARY KEY NOT NULL, body TEXT NOT NULL)")
            it.execSQL("INSERT INTO notes VALUES (1, 'written by version 1')")
            it.execSQL("PRAGMA user_version = 1")
        }
        val migration = object : Migration(1, 2) {
            override suspend fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE notes ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
            }
        }
        val db = Room.databaseBuilder<MigrationDatabase>(targetContext, file.path)
            .setDriver(EncryptedDatabase.driver(key))
            .addMigrations(migration)
            .build()
        assertEquals(listOf(MigrationNote(1, "written by version 1", false)), db.notes().all())
        db.close()
        assertFalse(file.readBytes().contains("written by version 1"))
        targetContext.deleteDatabase(name)
    }

    @Test
    fun aVersionOneLibraryUpgradesWithItsData(): Unit = runBlocking {
        val name = "schema1-${System.nanoTime()}.db"
        val file = targetContext.getDatabasePath(name).apply { parentFile!!.mkdirs() }
        val key = library.vault.secret("database", mayCreate = false)
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val schema = JSONObject(assets.open("dev.tuckcue.app.storage.TuckCueDatabase/1.json").bufferedReader().readText())
            .getJSONObject("database")
        EncryptedDatabase.driver(key).open(file.path).use { db ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = entity.optJSONArray("indices") ?: continue
                for (j in 0 until indices.length()) {
                    db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            db.execSQL(
                "INSERT INTO items VALUES (1,'u1','NOTE','Kept',0,'written by version one',NULL,NULL,NULL,0,NULL,'','','',''," +
                    "'SAVED','LOCAL_COMPLETE','','PRIVATE',1,1,0,5,5)",
            )
            db.execSQL("INSERT INTO reminders VALUES (1,'r1',1,'old reminder','2099-01-01T09:00',NULL,'DAILY',0,42,NULL,'SCHEDULED')")
            db.execSQL("PRAGMA user_version = 1")
        }
        val upgraded = EncryptedDatabase.open(targetContext, library.vault, name)
        assertEquals("written by version one", upgraded.items().get(1)!!.body)
        upgraded.reminders().get(1)!!.let {
            assertEquals("old reminder" to 42L, it.text to it.nextAt)
            assertEquals(null, it.deliveredAt)
        }
        upgraded.close()
        targetContext.deleteDatabase(name)
    }

    private companion object {
        const val TAG = "TuckCueEvidence"
    }
}

@Entity(tableName = "notes")
data class MigrationNote(
    @PrimaryKey val id: Long,
    val body: String,
    @ColumnInfo(defaultValue = "0") val pinned: Boolean,
)

@Dao
interface MigrationDao {
    @Query("SELECT * FROM notes")
    suspend fun all(): List<MigrationNote>
}

@Database(entities = [MigrationNote::class], version = 2, exportSchema = false)
abstract class MigrationDatabase : RoomDatabase() {
    abstract fun notes(): MigrationDao
}
