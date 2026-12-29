package dev.tuckcue.app

import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.capture.Importer
import dev.tuckcue.app.capture.OpenedSource
import dev.tuckcue.app.capture.SharePayload
import dev.tuckcue.app.capture.ShareActivity
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Reminder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.InputStream
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ShareImportTest {
    private fun uri(path: String) = Uri.parse("content://dev.tuckcue.testshare/$path")

    private fun send(mime: String) = Intent(Intent.ACTION_SEND).setType(mime).setClass(targetContext, ShareActivity::class.java)

    private fun importer(library: TestLibrary, analyzed: MutableList<Long> = mutableListOf()) =
        Importer(targetContext, library.repository, { analyzed += it })

    @Test
    fun sendingTextThroughTheShareActivitySavesIt(): Unit = runBlocking {
        app.ready.await()
        val marker = "shared-${UUID.randomUUID()}"
        val text = "Synthetic reel https://www.instagram.com/reel/$marker/?igsh=x"
        ActivityScenario.launch<ShareActivity>(send("text/plain").putExtra(Intent.EXTRA_TEXT, text)).use {
            eventually { app.repository.items.all().any { item -> marker in item.body } }
        }
        val saved = app.repository.items.all().single { marker in it.body }
        assertEquals(Kind.URL, saved.kind)
        assertEquals(text, saved.body)
        assertEquals("https://www.instagram.com/reel/$marker/?igsh=x", saved.sourceUrl)
        app.repository.delete(saved.id)
    }

    @Test
    fun sendMultipleSavesWhatItCanAndReportsTheRest(): Unit = runBlocking {
        app.ready.await()
        val run = UUID.randomUUID().toString().take(8)
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*").setClass(targetContext, ShareActivity::class.java)
            .putParcelableArrayListExtra(
                Intent.EXTRA_STREAM,
                arrayListOf(uri("ok/a-$run.png"), uri("ok/b-$run.pdf"), uri("denied/c-$run.png"), uri("missing/d-$run.mp4")),
            )
        ActivityScenario.launch<ShareActivity>(intent).use {
            eventually(30_000) {
                val mine = app.repository.items.all().filter { item -> run in item.title }
                mine.size == 4 && mine.none { item -> item.captureStatus == CaptureStatus.COPYING }
            }
        }
        val items = app.repository.items.all().filter { run in it.title }.sortedBy { it.title }
        assertEquals(listOf(CaptureStatus.SAVED, CaptureStatus.SAVED, CaptureStatus.FAILED, CaptureStatus.FAILED), items.map { it.captureStatus })
        assertTrue(items[2].analysisNote, "denied" in items[2].analysisNote)
        assertTrue(items[3].analysisNote, "no longer available" in items[3].analysisNote)
        items.forEach { app.repository.delete(it.id) }
    }

    @Test
    fun originalsAreDurableBeforeAnalysisAndDuplicatesAreNotCopied(): Unit = runBlocking {
        TestLibrary().use { library ->
            val atAnalysis = mutableListOf<Item>()
            val importer = Importer(targetContext, library.repository, { id -> runBlocking { atAnalysis += library.repository.items.get(id)!! } })
            val kinds = listOf("x.png" to Kind.IMAGE, "x.pdf" to Kind.PDF, "x.m4a" to Kind.AUDIO, "x.mp4" to Kind.VIDEO, "x.bin" to Kind.FILE)
            for ((name, kind) in kinds) {
                val saved = importer.saveFile(importer.open(listOf(uri("ok/$name"))).single(), "caption")
                assertEquals(kind, saved.item.kind)
                assertEquals(CaptureStatus.SAVED, saved.item.captureStatus)
                assertNotNull(saved.item.attachment)
            }
            assertEquals(5, atAnalysis.count { it.captureStatus == CaptureStatus.SAVED && it.attachment != null })

            val again = importer.saveFile(importer.open(listOf(uri("ok/x.png"))).single(), "a newer note")
            assertTrue(again.duplicate)
            assertEquals("caption\n\na newer note", again.item.body)
            assertEquals(5, library.repository.items.all().size)
            assertEquals(5, library.attachmentDir.listFiles()!!.size)

            val first = importer.saveText("https://youtu.be/dup?si=one")
            assertTrue(importer.saveText("https://youtu.be/dup?si=two").duplicate)
            assertEquals("https://youtu.be/dup?si=one", first.item.body)
        }
    }

    /** A synthetic file whose copy runs [duringCopy] before any byte is read. */
    private fun source(name: String, duringCopy: suspend () -> Unit = {}) = OpenedSource(
        name, "video/mp4", null,
        object : InputStream() {
            private val data = "synthetic $name".byteInputStream()
            private var ran = false
            override fun read() = data.read()
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (!ran) {
                    ran = true
                    runBlocking { duringCopy() }
                }
                return data.read(buffer, offset, length)
            }
        },
        null,
    )

    @Test
    fun everyFileOfABatchHasARowAndChangesMadeDuringTheCopySurvive(): Unit = runBlocking {
        TestLibrary().use { library ->
            val repository = library.repository
            var rowsAtFirstByte = emptyList<CaptureStatus>()
            val first = source("first.mp4") {
                val rows = repository.items.all()
                rowsAtFirstByte = rows.map { it.captureStatus }
                repository.edit(rows.single { it.title == "first.mp4" }.id, 5) { it.copy(body = "typed meanwhile") }
                repository.modify(rows.single { it.title == "first.mp4" }.id) { it.copy(privacy = Privacy.PRIVATE) }
            }
            val saved = importer(library).saveFiles(listOf(first, source("second.mp4")))

            assertEquals(listOf(CaptureStatus.COPYING, CaptureStatus.COPYING), rowsAtFirstByte)
            assertEquals(listOf(CaptureStatus.SAVED, CaptureStatus.SAVED), saved.map { it.item.captureStatus })
            val kept = repository.items.get(saved[0].item.id)!!
            assertEquals("typed meanwhile", kept.body)
            assertEquals(Privacy.PRIVATE, kept.privacy)
            assertTrue(kept.revision > 1)
        }
    }

    @Test
    fun deletingARowMidCopyLeavesNoFileOrIndexEntry(): Unit = runBlocking {
        TestLibrary().use { library ->
            val repository = library.repository
            val doomed = source("doomed.mp4") { repository.delete(repository.items.all().single().id) }
            val saved = importer(library).saveFiles(listOf(doomed)).single()
            assertEquals(CaptureStatus.FAILED, saved.item.captureStatus)
            assertEquals(0, repository.items.all().size)
            assertTrue(library.attachmentDir.listFiles().orEmpty().isEmpty())
            assertEquals(0, indexRows(library))
        }
    }

    @Test
    fun aReminderAddedToADuplicateMovesToTheKeptItem(): Unit = runBlocking {
        TestLibrary().use { library ->
            val repository = library.repository
            val importer = importer(library)
            val original = importer.saveFiles(listOf(source("same.mp4"))).single().item
            val again = source("same.mp4") {
                val row = repository.items.all().single { it.captureStatus == CaptureStatus.COPYING }
                repository.reminders.insert(Reminder(itemId = row.id, text = "keep", startLocal = "2099-01-01T09:00", nextAt = 1))
            }
            assertTrue(importer.saveFiles(listOf(again)).single().duplicate)
            assertEquals(original.id, repository.reminders.all().single().itemId)
        }
    }

    @Test
    fun typedInputIsNeverDeduplicated(): Unit = runBlocking {
        TestLibrary().use { library ->
            val importer = importer(library)
            repeat(2) { assertTrue(!importer.saveText("Pay rent", kind = Kind.TASK).duplicate) }
            assertEquals(2, library.repository.items.all().size)
        }
    }

    @Test
    fun theShareSheetIsOfferedForAnySingleOrMultipleType() {
        for (action in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) {
            for (mime in listOf("text/plain", "image/jpeg", "application/pdf", "application/zip", "application/octet-stream")) {
                val matches = targetContext.packageManager.queryIntentActivities(
                    Intent(action).setType(mime).addCategory(Intent.CATEGORY_DEFAULT).setPackage(targetContext.packageName), 0,
                )
                assertEquals("$action $mime", listOf(ShareActivity::class.java.name), matches.map { it.activityInfo.name })
            }
        }
    }

    @Test
    fun aFileSharedWithATemporaryGrantIsCopied(): Unit = runBlocking {
        app.ready.await()
        val name = "granted-${UUID.randomUUID().toString().take(8)}.png"
        val protected = Uri.parse("content://dev.tuckcue.testshare.protected/ok/$name")
        // Without a grant the provider cannot be read at all.
        assertTrue(runCatching { targetContext.contentResolver.openInputStream(protected)!!.close() }.isFailure)
        val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
        targetContext.startActivity(
            Intent().setClassName(testPackage, "dev.tuckcue.app.GrantingSenderActivity").setData(protected)
                .putExtra("package", targetContext.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        eventually(30_000) { app.repository.items.all().any { it.title == name && it.captureStatus == CaptureStatus.SAVED } }
        val saved = app.repository.items.all().single { it.title == name }
        assertEquals(
            "synthetic bytes of $name",
            app.repository.attachments.read(saved.attachment!!).use { it.readBytes() }.decodeToString(),
        )
        app.repository.delete(saved.id)
    }

    @Test
    fun hostileAndMalformedIntentsAreRefusedWithoutCrashing() {
        fun parse(intent: Intent) = SharePayload.from(targetContext, intent)
        val own = Uri.parse("content://${targetContext.packageName}.androidx-startup/keys")
        val file = Uri.parse("file://${targetContext.noBackupFilesDir}/keys/database.key")
        val refused = parse(
            Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(own, file)),
        )
        assertTrue(refused.isEmpty)
        assertEquals(2, refused.rejected)

        assertTrue(parse(Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, "not a uri")).isEmpty)
        assertTrue(parse(Intent(Intent.ACTION_SEND).setType("text/plain")).isEmpty)
        assertTrue(parse(Intent(Intent.ACTION_VIEW, uri("ok/a.png"))).isEmpty)
        val styled = android.text.SpannableString("styled text")
        assertEquals("styled text", parse(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, styled)).text)
        val many = ArrayList((0 until 80).map { uri("ok/$it.png") })
        val capped = parse(Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, many))
        assertEquals(50 to 30, capped.uris.size to capped.rejected)

        // A link shared with a preview thumbnail stays a link.
        val withPreview = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "https://example.org")
        withPreview.clipData = android.content.ClipData.newRawUri(null, uri("ok/thumbnail.png"))
        assertTrue(parse(withPreview).uris.isEmpty())
        val clipOnly = Intent(Intent.ACTION_SEND).setType("image/png")
        clipOnly.clipData = android.content.ClipData.newRawUri(null, uri("ok/clip.png"))
        assertEquals(1, parse(clipOnly).uris.size)

        val long = parse(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "a".repeat(100_001)))
        assertEquals(100_000 to true, long.text!!.length to long.truncated)
    }

    @Test
    fun copiesInterruptedByProcessDeathAreMarkedFailed(): Unit = runBlocking {
        TestLibrary().use { library ->
            library.repository.insert(Item(kind = Kind.VIDEO, title = "half", captureStatus = CaptureStatus.COPYING, createdAt = 10))
            library.reopen()
            importer(library).failInterrupted(processStart = 100)
            val item = library.repository.items.all().single()
            assertEquals(CaptureStatus.FAILED, item.captureStatus)
            assertTrue("interrupted" in item.analysisNote)
        }
    }
}
