package dev.tuckcue.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.tuckcue.app.analysis.AiQueue
import dev.tuckcue.app.analysis.ChatCompletionsProvider
import dev.tuckcue.app.analysis.GatedTransport
import dev.tuckcue.app.extract.MediaTemp
import dev.tuckcue.app.analysis.HttpTransport
import dev.tuckcue.app.analysis.MediaClient
import dev.tuckcue.app.analysis.MediaQueue
import dev.tuckcue.app.analysis.UrlConnectionTransport
import dev.tuckcue.app.assistant.CloudAnswers
import dev.tuckcue.app.network.Connection
import dev.tuckcue.app.network.Credentials
import dev.tuckcue.app.network.Fetcher
import dev.tuckcue.app.network.Gate
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.network.NetworkPolicy
import dev.tuckcue.app.network.OnlineSettings
import dev.tuckcue.app.network.Purpose
import dev.tuckcue.app.network.SourceClient
import dev.tuckcue.app.sources.BatchImport
import dev.tuckcue.app.sources.Retriever
import dev.tuckcue.app.sources.thumbnail
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.Vault
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Everything that can use the network: page retrieval, imports and AI requests, all behind one
 * policy. Tests pass their own [fetcher] and [transport].
 */
class Online(
    private val context: Context,
    repository: Repository,
    val settings: OnlineSettings,
    val credentials: Credentials,
    fetcher: Fetcher? = null,
    transport: HttpTransport = UrlConnectionTransport(),
    connection: (() -> Connection)? = null,
    private val schedule: Boolean = true,
    now: () -> Long = System::currentTimeMillis,
) {
    private val connectionNow: () -> Connection = connection ?: { current(context) }

    fun gate(purpose: Purpose): Gate = NetworkPolicy.check(purpose, settings.mode, settings.wifiOnly, connectionNow())

    val ai: AiQueue = AiQueue(
        repository, settings, credentials, { gate(Purpose.AI) },
        providerFor = { provider, model, credential ->
            ChatCompletionsProvider.create(
                provider, model, credential.accountId, credential.key, GatedTransport(transport) { gate(Purpose.AI) }, now,
            )
        },
        now = now,
    )

    val media = MediaQueue(
        repository, settings, credentials, { gate(Purpose.AI) },
        clientFor = { provider, credential ->
            MediaClient(provider, credential.accountId, credential.key, GatedTransport(transport) { gate(Purpose.AI) }, now)
        },
        tmp = MediaTemp.tracks(context), now = now,
    )

    /** Also used for catalog lookups the owner asks for. */
    val fetcher: Fetcher = fetcher ?: SourceClient(::gate)

    val retriever = Retriever(
        repository, settings, this.fetcher, ::thumbnail, { gate(Purpose.PAGE) },
        retrieved = { ai.considerAuto(it) }, now = now,
    )

    val imports = BatchImport(repository, retriever, now)

    /** Cloud answers for the assistant, through the same gate. */
    val answers = CloudAnswers(
        repository, settings, credentials, { gate(Purpose.AI) }, GatedTransport(transport) { gate(Purpose.AI) }, now,
    )

    private val repository = repository
    private val clock = now

    /** Does whatever is waiting, then arranges to be woken again only if something is. */
    suspend fun run() {
        if (settings.mode == NetworkMode.OFFLINE) {
            retriever.stopAll()
            return
        }
        // Approved requests are not held behind a long retrieval queue.
        val next = listOfNotNull(retriever.run { ai.run(); media.run() }, ai.run(), media.run()).minOrNull()
        if (!schedule) return
        val open = gate(Purpose.PAGE)
        val waiting = repository.online.pendingSources().isNotEmpty() || repository.online.jobs().isNotEmpty() ||
            repository.knowledge.mediaJobs().isNotEmpty()
        if ((open == Gate.NO_NETWORK || open == Gate.METERED) && waiting) {
            // Runs when the connection Android reports meets the constraint; the delay keeps a disagreement from spinning.
            later(TimeUnit.MINUTES.toMillis(1))
        } else {
            next?.takeIf { it != AiQueue.NEVER }?.let { later((it - clock()).coerceAtLeast(10_000)) }
        }
    }

    /** Asks for [run] as soon as the connection allows. Does nothing in Offline mode. */
    fun kick() {
        if (!schedule || settings.mode == NetworkMode.OFFLINE) return
        WorkManager.getInstance(context).enqueueUniqueWork(
            WORK, ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<OnlineWorker>().setConstraints(constraints()).build(),
        )
    }

    /** A separate, single trigger, so scheduling from inside a run never cancels that run. */
    private fun later(millis: Long) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            LATER, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<OnlineWorker>().setConstraints(constraints())
                .setInitialDelay(millis, TimeUnit.MILLISECONDS).setInputData(workDataOf(TRIGGER to true)).build(),
        )
    }

    private fun constraints() = Constraints.Builder()
        .setRequiredNetworkType(if (settings.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED).build()

    /** Stops running and scheduled network work, cancelling any request in flight. */
    fun stop() {
        if (!schedule) return
        val work = WorkManager.getInstance(context)
        work.cancelUniqueWork(WORK)
        work.cancelUniqueWork(LATER)
    }

    suspend fun setMode(mode: NetworkMode) {
        stop()
        settings.mode = mode
        // A recording or picture approved under Protected cloud is approved again after leaving it.
        if (mode != NetworkMode.CLOUD) media.clear()
        // Offline forgets the queue; approved AI requests wait until Protected cloud is on again.
        if (mode == NetworkMode.OFFLINE) retriever.stopAll() else kick()
    }

    suspend fun setWifiOnly(on: Boolean) {
        stop()
        settings.wifiOnly = on
        kick()
    }

    /** Withdraws consent: cancels the request in flight and everything waiting. */
    suspend fun revoke() {
        stop()
        ai.revoke()
        media.clear()
        kick()
    }

    /** Cancels everything waiting to be sent, including a request in flight. Consent stays. */
    suspend fun clearPending() {
        stop()
        ai.clear()
        media.clear()
        kick()
    }

    suspend fun removeCredentials(provider: dev.tuckcue.app.analysis.ProviderId) {
        stop()
        credentials.remove(provider)
        settings.pause(provider, null)
        if (settings.consent == provider) settings.revokeAutomatic()
        repository.online.jobs().filter { it.provider == provider.name }.forEach { ai.cancel(it.itemId, it.requestId) }
        repository.knowledge.mediaJobs().filter { it.provider == provider.name }.forEach { media.cancel(it.itemId, it.requestId) }
        kick()
    }

    fun startImport() {
        if (schedule) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                IMPORT, ExistingWorkPolicy.APPEND_OR_REPLACE, OneTimeWorkRequestBuilder<ImportWorker>().build(),
            )
        }
    }

    /** At start: resume anything a restart interrupted. Cheap when there is nothing. */
    suspend fun resume() {
        if (repository.online.pendingEntries(1).isNotEmpty()) startImport()
        if (repository.online.pendingSources().isNotEmpty() || repository.online.jobs().isNotEmpty() ||
            repository.knowledge.mediaJobs().isNotEmpty()
        ) {
            kick()
        }
    }

    companion object {
        private const val WORK = "online"
        private const val LATER = "online-later"
        private const val IMPORT = "import"
        internal const val TRIGGER = "trigger"

        fun create(context: Context, repository: Repository) = Online(
            context, repository,
            OnlineSettings(context.getSharedPreferences("online", Context.MODE_PRIVATE)),
            Credentials(Vault(File(context.noBackupFilesDir, "credentials"), alias = "tuckcue.provider.v1")),
        )

        private fun current(context: Context): Connection {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return Connection.NONE
            val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return Connection.NONE
            return when {
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> Connection.NONE
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> Connection.UNMETERED
                else -> Connection.METERED
            }
        }
    }
}

class OnlineWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as App
        app.ready.await()
        if (inputData.getBoolean(Online.TRIGGER, false)) app.online.kick() else app.online.run()
        return Result.success()
    }
}

/** Saving an import needs no network, so it is not tied to a connection. */
class ImportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as App
        app.ready.await()
        app.online.imports.save()
        app.online.kick()
        return Result.success()
    }
}
