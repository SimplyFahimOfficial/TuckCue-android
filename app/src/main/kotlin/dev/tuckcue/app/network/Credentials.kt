package dev.tuckcue.app.network

import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.storage.Vault
import dev.tuckcue.app.storage.VaultUnavailableException

class Credential(val accountId: String, val key: String) {
    override fun toString() = "Credential(hidden)"
}

/**
 * Provider keys, each encrypted with its own Keystore key, in a directory Android never backs up.
 * They are not in the database, preferences, logs or any export.
 */
class Credentials(private val vault: Vault) {
    fun get(provider: ProviderId): Credential? = try {
        vault.load(name(provider))?.decodeToString()?.split('\n', limit = 2)?.takeIf { it.size == 2 }?.let { Credential(it[0], it[1]) }
    } catch (_: VaultUnavailableException) {
        null
    }

    /** Returns why the values were refused, or null when saved. */
    fun put(provider: ProviderId, accountId: String, key: String): String? {
        val account = accountId.trim().lowercase()
        val secret = key.trim()
        if (provider == ProviderId.CLOUDFLARE && !account.matches(Regex("[0-9a-f]{32}"))) {
            return "A Cloudflare account ID is 32 characters, 0–9 and a–f."
        }
        // Header values: anything else could break the request or smuggle in another header.
        if (secret.length !in 20..256 || !secret.all { it in '!'..'~' }) return "That does not look like an API key."
        SendCheck.changed()
        vault.store(name(provider), "${if (provider == ProviderId.CLOUDFLARE) account else ""}\n$secret".toByteArray())
        SendCheck.changed()
        return null
    }

    fun remove(provider: ProviderId) {
        SendCheck.changed()
        vault.delete(name(provider))
        SendCheck.changed()
    }

    fun has(provider: ProviderId) = get(provider) != null

    /** Whether [used] is still the saved key, for the last check before it is sent. */
    fun current(provider: ProviderId, used: Credential) = get(provider).let { it?.accountId == used.accountId && it.key == used.key }

    private fun name(provider: ProviderId) = "provider-${provider.name.lowercase()}"
}
