package dev.tuckcue.app.policy

import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Privacy

/** Consent names one destination. PREVIEW items are approved one revision at a time. */
data class Consent(
    val providerId: String,
    val standingForPublic: Boolean = false,
    val approved: Set<Pair<Long, Int>> = emptySet(),
)

enum class Dispatch { SEND, BLOCKED_PRIVATE, NEEDS_CONSENT, WAIT_OFFLINE, WAIT_QUOTA, PAUSED }

/** The single check that runs before any item content may leave the device. */
object Policy {
    /**
     * [reviewedExcerpt] is redacted text the owner read and approved for this revision. It is the only
     * way anything about a private item is sent, and it is never granted by standing consent.
     */
    fun decide(
        item: Item,
        providerId: String,
        consent: Consent?,
        online: Boolean,
        paused: Boolean,
        withinBudget: Boolean,
        reviewedExcerpt: Boolean = false,
    ): Dispatch {
        val approved = consent != null && consent.providerId == providerId && (item.id to item.revision) in consent.approved
        if (item.privacy == Privacy.PRIVATE && !(reviewedExcerpt && approved)) return Dispatch.BLOCKED_PRIVATE
        val standing = consent != null && consent.providerId == providerId &&
            item.privacy == Privacy.PUBLIC && consent.standingForPublic
        return when {
            !approved && !standing -> Dispatch.NEEDS_CONSENT
            paused -> Dispatch.PAUSED
            !online -> Dispatch.WAIT_OFFLINE
            !withinBudget -> Dispatch.WAIT_QUOTA
            else -> Dispatch.SEND
        }
    }
}

/** Daily limits on what TuckCue sends, counted by UTC day. Automatic work leaves a share for the owner. */
object Budget {
    const val DAY = 86_400_000L
    private const val AUTOMATIC_SHARE = 0.8

    fun day(now: Long) = now / DAY

    fun nextDay(now: Long) = (now / DAY + 1) * DAY

    fun allows(usedRequests: Int, usedTokens: Long, estimate: Long, requests: Int, tokens: Int, automatic: Boolean): Boolean {
        val share = if (automatic) AUTOMATIC_SHARE else 1.0
        return usedRequests + 1 <= (requests * share).toInt() && usedTokens + estimate <= (tokens * share).toLong()
    }
}
