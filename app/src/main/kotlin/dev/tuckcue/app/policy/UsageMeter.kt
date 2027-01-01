package dev.tuckcue.app.policy

import androidx.room3.withWriteTransaction
import dev.tuckcue.app.analysis.AiUsage
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.network.OnlineSettings
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.Usage

/** The one daily count of what TuckCue has sent, shared by every kind of request. */
class UsageMeter(private val repository: Repository, private val settings: OnlineSettings) {
    suspend fun used(day: Long, provider: ProviderId): Usage = repository.online.usage(day, provider.name) ?: Usage(day, provider.name)

    /** Whether one more request of about [estimate] tokens fits today. */
    fun fits(used: Usage, provider: ProviderId, estimate: Long, automatic: Boolean) = Budget.allows(
        used.requests, used.inputTokens + used.outputTokens, estimate,
        settings.requestBudget(provider), settings.tokenBudget(provider), automatic,
    )

    /** Whether a request already counted by [reserve] is still inside the budget, which may have been lowered. */
    suspend fun stillFits(day: Long, provider: ProviderId, estimate: Long, automatic: Boolean): Boolean {
        val used = used(day, provider)
        return fits(used.copy(requests = used.requests - 1, inputTokens = used.inputTokens - estimate), provider, estimate, automatic)
    }

    /** Counts a request, its estimated tokens and any audio before it is sent. */
    suspend fun reserve(day: Long, provider: ProviderId, estimate: Long, audioSeconds: Long = 0) = repository.db.withWriteTransaction {
        val used = used(day, provider)
        repository.online.put(
            used.copy(
                requests = used.requests + 1, inputTokens = used.inputTokens + estimate,
                audioSeconds = used.audioSeconds + audioSeconds,
            ),
        )
    }

    /**
     * Replaces a reservation with what was [spent]. [sent] is false when the request never left;
     * [processed] is false when the provider refused it, so its audio was never worked on.
     */
    suspend fun settle(
        day: Long, provider: ProviderId, estimate: Long, spent: AiUsage, sent: Boolean = true, audioSeconds: Long = 0,
        processed: Boolean = sent,
    ) =
        repository.db.withWriteTransaction {
            val used = used(day, provider)
            repository.online.put(
                used.copy(
                    requests = (used.requests - if (sent) 0 else 1).coerceAtLeast(0),
                    inputTokens = (used.inputTokens - estimate + spent.inputTokens).coerceAtLeast(0),
                    outputTokens = used.outputTokens + spent.outputTokens,
                    audioSeconds = (used.audioSeconds - if (processed) 0 else audioSeconds).coerceAtLeast(0),
                ),
            )
        }
}
