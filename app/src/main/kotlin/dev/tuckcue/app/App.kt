package dev.tuckcue.app

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.util.Log
import dev.tuckcue.app.analysis.AnalysisPipeline
import dev.tuckcue.app.analysis.AnalysisWorker
import dev.tuckcue.app.capture.Importer
import dev.tuckcue.app.extract.ContentExtractor
import dev.tuckcue.app.extract.MediaTemp
import dev.tuckcue.app.extract.Ocr
import dev.tuckcue.app.network.UrlRules
import dev.tuckcue.app.search.Multilingual
import dev.tuckcue.app.security.AppLock
import dev.tuckcue.app.storage.AttachmentStore
import dev.tuckcue.app.storage.Backup
import dev.tuckcue.app.storage.EncryptedDatabase
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.Vault
import dev.tuckcue.app.tasks.Briefing
import dev.tuckcue.app.tasks.ReminderScheduler
import dev.tuckcue.app.ui.SharedGrants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File

/** Manual dependency wiring. Fields after [ready] exist only when storage opened successfully. */
class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Outcome of the last action, held here so work that outlives its screen can still report it. */
    val message = MutableStateFlow<String?>(null)

    /** Completes once storage is open, or fails with the reason it cannot be. */
    val ready = CompletableDeferred<Unit>()

    /** Held for the process, so rotation does not ask again and process death does. */
    lateinit var lock: AppLock
        private set

    lateinit var repository: Repository
        private set
    /** Read grants on picked files, for as long as an import needs them. */
    val importGrants = SharedGrants<Uri>(
        take = { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) },
        release = { contentResolver.releasePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) },
    )
    lateinit var importer: Importer
        private set
    lateinit var reminders: ReminderScheduler
        private set
    lateinit var pipeline: AnalysisPipeline
        private set
    /** Shared, so two readers never install or use the language data at once. */
    val ocr by lazy { Ocr(this) }
    lateinit var backup: Backup
        private set
    lateinit var online: Online
        private set

    override fun onCreate() {
        super.onCreate()
        lock = AppLock(this)
        lock.onEnabled = {
            scope.launch {
                ready.await()
                reminders.redactPosted()
                Briefing.redact(this@App)
            }
        }
        val processStart = System.currentTimeMillis()
        scope.launch(Dispatchers.IO) {
            // First, so it runs even when the library cannot be opened.
            releaseAbandonedGrants(processStart)
            // Plaintext recordings, video sound and old camera files left by a killed process.
            MediaTemp.sweep(this@App, processStart)
            try {
                val vault = Vault(File(noBackupFilesDir, "keys"))
                val db = EncryptedDatabase.open(this@App, vault)
                // Force the open now so a wrong or lost key surfaces here, not in a later screen.
                db.items().needingAnalysis()
                repository = Repository(db, AttachmentStore(this@App, vault))
                online = Online.create(this@App, repository)
                importer = Importer(
                    this@App, repository, { AnalysisWorker.enqueue(this@App, it) },
                    publicLink = { online.settings.publicLinks && !UrlRules.sensitive(it) },
                    linkSaved = { if (online.retriever.captured(it)) online.kick() },
                )
                reminders = ReminderScheduler(this@App, repository.reminders, quiet = repository.items::isQuiet)
                pipeline = AnalysisPipeline(repository, ContentExtractor(repository.attachments, ocr, repository))
                backup = Backup(repository, pending = MediaTemp.pending(this@App))
                ready.complete(Unit)
            } catch (e: Throwable) {
                // Type only: messages may contain paths or content.
                Log.e("TuckCue", "Storage unavailable: ${e.javaClass.simpleName}")
                ready.completeExceptionally(e)
                return@launch
            }
            try {
                importer.failInterrupted(processStart)
                importer.saveWaitingCaptures(MediaTemp.pending(this@App))?.let { message.value = it }
                repository.attachments.deleteLeftovers(repository.items.attachmentNames().toSet(), processStart)
                if (repository.items.needingAnalysis().isNotEmpty()) AnalysisWorker.enqueuePending(this@App)
                repository.repairIndexIfDamaged()
                reminders.reconcile()
                if (lock.enabled) {
                    reminders.redactPosted()
                    Briefing.redact(this@App)
                }
                Briefing.schedule(this@App)
                online.resume()
                reminders.purgeTrash(repository, processStart - TRASH_DAYS * 86_400_000L)
                // Items indexed by an older version lack the sound keys used to search across scripts.
                val search = getSharedPreferences("search", MODE_PRIVATE)
                if (search.getInt("index", 1) < Multilingual.INDEX_VERSION) {
                    repository.rebuildIndex()
                    search.edit().putInt("index", Multilingual.INDEX_VERSION).apply()
                }
            } catch (e: Exception) {
                // Recovery runs again next launch; a failure here must not crash the app.
                Log.e("TuckCue", "Startup recovery failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * TuckCue keeps no document access between runs. Grants an import or export persisted for its
     * own length are left behind only if the process died, so any from before this start goes.
     */
    private fun releaseAbandonedGrants(processStart: Long) {
        val grants = runCatching { contentResolver.persistedUriPermissions }.getOrDefault(emptyList())
        for (grant in grants) {
            if (grant.persistedTime >= processStart) continue
            val flags = (if (grant.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                (if (grant.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            runCatching { contentResolver.releasePersistableUriPermission(grant.uri, flags) }
        }
    }

    companion object {
        const val TRASH_DAYS = 30
    }
}
