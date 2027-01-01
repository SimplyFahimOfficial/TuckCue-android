package dev.tuckcue.app.sources

import androidx.room3.withWriteTransaction
import dev.tuckcue.app.capture.SharedText
import dev.tuckcue.app.network.Accept
import dev.tuckcue.app.network.Fetch
import dev.tuckcue.app.network.Fetcher
import dev.tuckcue.app.network.Gate
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.network.OnlineSettings
import dev.tuckcue.app.network.SendCheck
import dev.tuckcue.app.network.UrlRules
import dev.tuckcue.app.storage.BatchState
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.LinkState
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.Source
import dev.tuckcue.app.storage.StoredFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.URLEncoder
import kotlin.random.Random

/**
 * Fetches the public page behind saved links, a few at a time. The queue is in the database, so it
 * survives process death. A failure never touches the saved link, notes or earlier content.
 */
class Retriever(
    private val repository: Repository,
    private val settings: OnlineSettings,
    private val fetcher: Fetcher,
    /** Re-encodes a downloaded picture smaller, or null if it is not one. */
    private val shrink: (ByteArray) -> ByteArray?,
    private val gate: () -> Gate,
    private val retrieved: suspend (itemId: Long) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val random: () -> Double = Random::nextDouble,
) {
    private val online = repository.online
    private val running = Mutex()

    private suspend fun private(item: Item) = repository.privacyToSend(item) == Privacy.PRIVATE

    private fun link(item: Item) = item.sourceUrl?.takeIf { item.kind == Kind.URL && item.captureStatus == CaptureStatus.SAVED }

    /**
     * Queues a link the owner just saved or imported, if the mode and its privacy allow fetching it
     * without being asked. A link just saved waits [GRACE], so the share sheet's Private switch or a
     * private folder still comes before any request. An import is never analysed automatically.
     */
    suspend fun captured(itemId: Long, batch: Long? = null): Boolean = repository.db.withWriteTransaction {
        val item = repository.items.get(itemId) ?: return@withWriteTransaction false
        val url = link(item) ?: return@withWriteTransaction false
        if (settings.mode == NetworkMode.OFFLINE || private(item) || online.source(itemId) != null) return@withWriteTransaction false
        if (UrlRules.sensitive(url)) {
            repository.putSource(
                Source(itemId, LinkState.LINK_ONLY, "This looks like a signed or private link, so it was not fetched.", url),
            )
            return@withWriteTransaction false
        }
        repository.putSource(
            Source(
                itemId, LinkState.AWAITING, url = url, pending = true, auto = batch == null, batchId = batch,
                nextAttemptAt = if (batch == null) now() + GRACE else 0, requestId = newRequest(),
            ),
        )
    }

    /** The owner asked to fetch or refresh this link. Returns why it cannot be, or null. */
    suspend fun request(itemId: Long): String? = repository.db.withWriteTransaction {
        val item = repository.items.get(itemId) ?: return@withWriteTransaction "This item no longer exists."
        val url = link(item) ?: return@withWriteTransaction "This item has no link to fetch."
        val unsafe = UrlRules.parse(url)?.let(UrlRules::unsafe) ?: if (UrlRules.parse(url) == null) "This is not a web link." else null
        when {
            settings.mode == NetworkMode.OFFLINE -> "Offline mode is on. Change it in Intelligence settings."
            private(item) -> "Private links are not fetched. Change the item's privacy first."
            unsafe != null -> unsafe
            else -> {
                val old = online.source(itemId) ?: Source(itemId, LinkState.AWAITING, url = url)
                repository.putSource(
                    old.copy(
                        state = if (old.hasContent) old.state else LinkState.AWAITING, note = "", url = url,
                        pending = true, manual = true, auto = false, attempts = 0, nextAttemptAt = 0, batchId = null,
                        requestId = newRequest(),
                    ),
                )
                null
            }
        }
    }

    /** Takes everything out of the queue, as when networking is turned off. Content already held stays. */
    suspend fun stopAll() = repository.db.withWriteTransaction {
        online.pendingSources().forEach { drop(it, "Not fetched.") }
    }

    suspend fun drop(source: Source, note: String) {
        SendCheck.changed()
        repository.putSource(source.dropped(note))
    }

    /**
     * Fetches what is due, calling [between] after each few so a long queue does not hold up other
     * work. Returns when to look again, or null if nothing is waiting on time.
     */
    suspend fun run(between: suspend () -> Unit = {}): Long? = running.withLock {
        if (settings.mode == NetworkMode.OFFLINE) {
            stopAll()
            return@withLock null
        }
        while (true) {
            val open = gate()
            if (open != Gate.OPEN) {
                waitForNetwork(open)
                return@withLock null
            }
            val due = online.dueSources(now(), BATCH)
            if (due.isEmpty()) break
            val permits = Semaphore(PARALLEL)
            coroutineScope {
                due.forEach { source -> launch { permits.withPermit { fetchOne(source) } } }
            }
            between()
        }
        online.nextRetrieval()
    }

    private suspend fun waitForNetwork(gate: Gate) = repository.db.withWriteTransaction {
        val note = if (gate == Gate.METERED) "Waiting for Wi-Fi." else "Waiting for a connection."
        online.pendingSources().forEach {
            repository.putSource(it.copy(state = if (it.hasContent) it.state else LinkState.OFFLINE_PENDING, note = note))
        }
    }

    private sealed interface Outcome {
        class Content(val page: Page, val finalUrl: String, val truncated: Boolean) : Outcome
        class End(val state: LinkState, val note: String) : Outcome
        class Later(val note: String, val afterSeconds: Long? = null) : Outcome
        class Waiting(val gate: Gate) : Outcome
    }

    /**
     * Whether [request] may still use the network or write: the same request is still queued, its item
     * exists outside the trash and is not private, networking is on and its import is not paused.
     * Asked before the page, before every redirect, before the picture and before keeping anything.
     */
    private suspend fun wanted(request: Source): Boolean = repository.db.withWriteTransaction {
        val current = online.source(request.itemId) ?: return@withWriteTransaction false
        if (!current.pending || current.requestId != request.requestId) return@withWriteTransaction false
        val item = repository.items.get(request.itemId) ?: return@withWriteTransaction false
        if (item.deletedAt != null || private(item) || settings.mode == NetworkMode.OFFLINE) return@withWriteTransaction false
        val batch = current.batchId?.let { online.batch(it)?.state }
        batch != BatchState.PAUSED && batch != BatchState.CANCELLED
    }

    private suspend fun fetchOne(queued: Source) {
        // Read again: it may have been removed, paused or refreshed since the list was made.
        val source = online.source(queued.itemId)?.takeIf { it.pending && it.requestId == queued.requestId } ?: return
        val item = repository.items.get(source.itemId) ?: return
        val url = link(item)
        if (url == null || item.deletedAt != null) return finish(source) { it.dropped("Not fetched.") }
        if (private(item)) return finish(source) { it.dropped("Private links are not fetched.") }
        if (source.batchId?.let { online.batch(it)?.state } == BatchState.CANCELLED) {
            return finish(source) { it.dropped("Import cancelled before it was fetched.") }
        }
        // Paused: left queued, untouched, for when the import resumes.
        if (!wanted(source)) return
        val outcome = try {
            retrieve(url, source.manual) { wanted(source) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Outcome.End(LinkState.FAILED, "The page could not be read (${e.javaClass.simpleName}).")
        }
        // Removed, refreshed, paused or made private meanwhile: this answer is no longer anyone's.
        if (!wanted(source)) return
        when (outcome) {
            is Outcome.Content -> keep(source, item, outcome)
            is Outcome.End -> finish(source) {
                // A failed refresh keeps what was read before.
                if (it.hasContent) it.copy(note = "Refresh failed: ${outcome.note}", pending = false)
                else it.copy(state = outcome.state, note = outcome.note, pending = false, auto = false)
            }
            is Outcome.Later -> finish(source) {
                val attempts = it.attempts + 1
                if (attempts >= MAX_ATTEMPTS) {
                    it.copy(state = if (it.hasContent) it.state else LinkState.FAILED, note = outcome.note, pending = false, attempts = attempts)
                } else {
                    val backoff = (60_000L shl (attempts - 1)) * (0.5 + random())
                    val wait = outcome.afterSeconds?.coerceIn(1, 86_400)?.times(1000) ?: backoff.toLong()
                    it.copy(
                        state = if (it.hasContent) it.state else LinkState.AWAITING, note = "${outcome.note} Will retry.",
                        attempts = attempts, nextAttemptAt = now() + wait,
                    )
                }
            }
            is Outcome.Waiting -> waitForNetwork(outcome.gate)
        }
    }

    /** Applies [change] only if the same request is still queued, so a removal, cancel or refresh made meanwhile wins. */
    private suspend fun finish(source: Source, change: (Source) -> Source) = repository.db.withWriteTransaction {
        online.source(source.itemId)?.takeIf { it.pending && it.requestId == source.requestId }?.let { repository.putSource(change(it)) }
        Unit
    }

    private fun Source.dropped(note: String) = copy(
        state = if (hasContent) state else LinkState.LINK_ONLY, note = if (hasContent) "" else note, pending = false, auto = false,
    )

    private suspend fun retrieve(url: String, manual: Boolean, allowed: suspend () -> Boolean): Outcome {
        // Checked on the saved link itself, before it can be wrapped in an embed request that hides it.
        val sensitive = UrlRules.sensitive(url)
        if (sensitive && !manual) {
            return Outcome.End(LinkState.LINK_ONLY, "This looks like a signed or private link. Use Retrieve on the item if you want it fetched.")
        }
        // Trackers are removed, but a signed link is requested exactly as saved.
        val target = if (sensitive) url else SharedText.comparisonUrl(url)
        val embed = oembedUrl(target)
        val accept = if (embed != null) Accept.JSON else Accept.HTML
        return when (val fetched = fetcher.fetch(embed ?: target, accept, manual, allowed)) {
            is Fetch.Ok -> {
                val page = if (embed != null) {
                    WebExtractor.oembed(fetched.bytes.decodeToString())
                } else {
                    WebExtractor.extract(fetched.bytes, fetched.charset, fetched.url)
                }
                when {
                    page == null -> Outcome.End(LinkState.UNSUPPORTED, "The site's description could not be read.")
                    page.loginWall -> Outcome.End(LinkState.AUTH_REQUIRED, "The site asks you to sign in. Only the link is saved.")
                    page.empty -> Outcome.End(LinkState.UNSUPPORTED, "Nothing readable was found on the page.")
                    else -> Outcome.Content(page, if (embed != null) target else fetched.url, fetched.truncated)
                }
            }
            is Fetch.Status -> when (fetched.code) {
                401, 402, 403, 451 -> Outcome.End(LinkState.AUTH_REQUIRED, "The site did not allow reading it without signing in.")
                404, 410 -> Outcome.End(LinkState.FAILED, "The page no longer exists (${fetched.code}).")
                408, 425, 429, in 500..599 -> Outcome.Later("The site is busy (${fetched.code}).", fetched.retryAfterSeconds)
                else -> Outcome.End(LinkState.FAILED, "The site answered with error ${fetched.code}.")
            }
            is Fetch.Unsupported -> Outcome.End(
                LinkState.UNSUPPORTED, "This link is a file (${fetched.contentType}), not a page. Download it and share the file.",
            )
            is Fetch.Refused -> Outcome.End(LinkState.UNSUPPORTED, fetched.reason)
            is Fetch.Closed -> Outcome.Waiting(fetched.gate)
            is Fetch.Failed -> Outcome.Later(fetched.reason)
        }
    }

    private suspend fun keep(queued: Source, item: Item, content: Outcome.Content) {
        val page = content.page
        val image = page.image?.let { picture(queued, it) }
        var replaced: String? = null
        val fetchedAt = now()
        val kept = try {
            repository.db.withWriteTransaction {
                val current = online.source(queued.itemId)?.takeIf { it.pending && it.requestId == queued.requestId }
                    ?: return@withWriteTransaction false
                val latest = repository.items.get(item.id) ?: return@withWriteTransaction false
                if (latest.deletedAt != null || private(latest)) return@withWriteTransaction false
                replaced = current.imageFile
                val full = page.article.isNotEmpty() || page.recipe != null
                val partial = full && (page.paywalled || content.truncated)
                val source = current.copy(
                    state = when {
                        partial -> LinkState.PARTIAL
                        full -> LinkState.ARTICLE
                        else -> LinkState.METADATA
                    },
                    note = when {
                        partial && page.paywalled -> "The site says the full article is not free. This is what it sent."
                        partial -> "The page is very long. Only its start was read."
                        page.video && !full -> "Title and description only. The video and captions are not read."
                        else -> ""
                    },
                    finalUrl = content.finalUrl, canonicalUrl = page.canonical, title = page.title,
                    description = page.description, siteName = page.siteName, author = page.author,
                    published = page.published, readingMinutes = page.readingMinutes, article = page.article,
                    recipe = page.recipe?.let { Json.encodeToString(Recipe.serializer(), it) }.orEmpty(), video = page.video,
                    imageFile = image?.name ?: current.imageFile, fetchedAt = fetchedAt, pending = false,
                    attempts = 0, nextAttemptAt = 0,
                )
                repository.putSource(source) {
                    val title = page.title.take(120)
                    if (!it.titleEdited && title.isNotEmpty()) it.copy(title = title) else it
                }
            }
        } finally {
            image?.let { repository.discardIfUnused(it.name) }
        }
        replaced?.let { repository.discardIfUnused(it) }
        if (kept && queued.auto) retrieved(item.id)
    }

    /**
     * A preview picture is a nicety: any failure leaves the page without one. The owner never saw its
     * address, so it gets no exemption from the sensitive-link check, even when the page was asked for.
     */
    private suspend fun picture(request: Source, url: String): StoredFile? = try {
        val fetched = if (wanted(request)) fetcher.fetch(url, Accept.IMAGE, manual = false) { wanted(request) } else null
        (fetched as? Fetch.Ok)?.let { shrink(it.bytes) }?.let { repository.attachments.write(it.inputStream()) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /**
     * While the share sheet is up its links wait, so its Private switch and folder come before the
     * request however long it stays open. The limit is for a process killed with the sheet up.
     */
    suspend fun hold(itemIds: List<Long>) = reschedule(itemIds) { now() + HOLD }

    /** The sheet is gone. The short wait lets a choice just made on it be written first. */
    suspend fun release(itemIds: List<Long>) = reschedule(itemIds) { maxOf(it.createdAt + GRACE, now() + SETTLE) }

    private suspend fun reschedule(itemIds: List<Long>, at: (Item) -> Long) = repository.db.withWriteTransaction {
        SendCheck.changed()
        for (id in itemIds) {
            val source = online.source(id)?.takeIf { it.pending && it.auto } ?: continue
            val item = repository.items.get(id) ?: continue
            repository.putSource(source.copy(nextAttemptAt = at(item)))
        }
    }

    companion object {
        fun newRequest(): String = java.util.UUID.randomUUID().toString()

        /** How long after saving a link before anything is requested for it. */
        const val GRACE = 30_000L
        const val HOLD = 10 * 60_000L
        private const val SETTLE = 5_000L
        private const val PARALLEL = 3
        private const val BATCH = 12
        private const val MAX_ATTEMPTS = 4
    }
}

/** Sites that publish a documented embed description, which needs no page scraping. */
fun oembedUrl(url: String): String? {
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    val host = uri.host?.lowercase()?.removePrefix("www.")?.removePrefix("m.") ?: return null
    val path = uri.path.orEmpty()
    val endpoint = when {
        host == "youtu.be" && path.length > 1 -> "https://www.youtube.com/oembed"
        host == "youtube.com" && (path == "/watch" || path == "/playlist" || path.startsWith("/shorts/") || path.startsWith("/live/")) ->
            "https://www.youtube.com/oembed"
        host == "tiktok.com" && "/video/" in path -> "https://www.tiktok.com/oembed"
        else -> return null
    }
    return "$endpoint?format=json&url=${URLEncoder.encode(url, "UTF-8")}"
}
