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
    fun decide(
        item: Item,
        providerId: String,
        consent: Consent?,
        online: Boolean,
        paused: Boolean,
        withinBudget: Boolean,
    ): Dispatch {
        if (item.privacy == Privacy.PRIVATE) return Dispatch.BLOCKED_PRIVATE
        val allowed = consent != null && consent.providerId == providerId &&
            ((item.privacy == Privacy.PUBLIC && consent.standingForPublic) || (item.id to item.revision) in consent.approved)
        return when {
            !allowed -> Dispatch.NEEDS_CONSENT
            paused -> Dispatch.PAUSED
            !online -> Dispatch.WAIT_OFFLINE
            !withinBudget -> Dispatch.WAIT_QUOTA
            else -> Dispatch.SEND
        }
    }
}

/** Daily allowance that resets at 00:00 UTC, keeping a share back for interactive work. */
class UsageLedger(private val dailyLimit: Long, reserve: Double = 0.2, private val now: () -> Long = System::currentTimeMillis) {
    private val spendable = (dailyLimit * (1 - reserve)).toLong()
    private var day = 0L
    private var used = 0L

    private fun roll() {
        val today = now() / 86_400_000
        if (today != day) {
            day = today
            used = 0
        }
    }

    @Synchronized fun canSpend(estimate: Long): Boolean {
        roll()
        return used + estimate <= spendable
    }

    @Synchronized fun record(amount: Long) {
        roll()
        used += amount
    }

    @Synchronized fun remaining(): Long {
        roll()
        return (dailyLimit - used).coerceAtLeast(0)
    }
}
