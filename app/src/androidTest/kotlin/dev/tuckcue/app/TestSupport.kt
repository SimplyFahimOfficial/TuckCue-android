package dev.tuckcue.app

import android.content.Context
import androidx.room3.useReaderConnection
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.storage.AttachmentStore
import dev.tuckcue.app.storage.EncryptedDatabase
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.Vault
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.UUID

val targetContext: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

val app: App get() = targetContext.applicationContext as App

/** An isolated library: its own database, keys and attachment directory, like a separate install. */
class TestLibrary : AutoCloseable {
    private val id = UUID.randomUUID().toString().take(8)
    private val root = File(targetContext.cacheDir, "test-$id")
    private val context = object : android.content.ContextWrapper(targetContext) {
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
    }
    val vaultDir = File(root, "keys")
    val vault = Vault(vaultDir, alias = "tuckcue.test.$id")
    val databaseName = "test-$id.db"
    var db = EncryptedDatabase.open(targetContext, vault, databaseName)
        private set
    var repository = Repository(db, AttachmentStore(context, vault))
        private set
    val attachmentDir = File(context.filesDir, "attachments")
    val databaseFile: File get() = targetContext.getDatabasePath(databaseName)

    /** Closes and reopens, which is what a new process does. */
    fun reopen() {
        db.close()
        db = EncryptedDatabase.open(targetContext, vault, databaseName)
        repository = Repository(db, AttachmentStore(context, vault))
    }

    override fun close() {
        db.close()
        targetContext.deleteDatabase(databaseName)
        root.deleteRecursively()
    }
}

/** Rows in the search index itself; a search would hide an orphan because it joins the items. */
suspend fun indexRows(library: TestLibrary): Int = library.db.useReaderConnection { connection ->
    connection.usePrepared("SELECT count(*) FROM search_doc") { it.step(); it.getInt(0) }
}

/** Tests that only make sense when a script has prepared the device; the normal run leaves them out. */
annotation class ScriptOnly

suspend fun eventually(timeoutMillis: Long = 15_000, condition: suspend () -> Boolean) = withTimeout(timeoutMillis) {
    while (!condition()) delay(100)
}

fun shell(command: String): String {
    val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    return android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
}

/** Marks the first-launch screen as seen before a test's activity starts, so it opens on Home. */
class Welcomed : org.junit.rules.ExternalResource() {
    override fun before() {
        targetContext.getSharedPreferences("app", Context.MODE_PRIVATE).edit().putBoolean("welcomed", true).commit()
    }
}
