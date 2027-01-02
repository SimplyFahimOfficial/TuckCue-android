package dev.tuckcue.app.network

import android.content.SharedPreferences
import dev.tuckcue.app.analysis.ProviderId
import kotlinx.coroutines.flow.MutableStateFlow

/** What a retrieved page is, for choosing which may be analysed automatically. */
enum class Category(val label: String) { ARTICLE("Articles"), RECIPE("Recipes"), VIDEO("Video pages"), WEBPAGE("Other web pages") }

/**
 * The owner's network and AI choices. Nothing secret is kept here: keys live in [Credentials].
 * Preferences are not part of a backup, so a restore never turns networking on.
 */
class OnlineSettings(private val prefs: SharedPreferences) {
    /** Goes up with every change, so screens can redraw. */
    val version = MutableStateFlow(0)

    private fun edit(change: SharedPreferences.Editor.() -> Unit) {
        // Told before as well: the new value can be read before commit returns.
        SendCheck.changed()
        // commit, not apply: a withdrawn consent must survive the process ending right after.
        prefs.edit().apply(change).commit()
        SendCheck.changed()
        version.value++
    }

    var mode: NetworkMode
        get() = NetworkMode.entries.find { it.name == prefs.getString("mode", null) } ?: NetworkMode.OFFLINE
        set(value) = edit { putString("mode", value.name) }

    var wifiOnly: Boolean
        get() = prefs.getBoolean("wifiOnly", false)
        set(value) = edit { putBoolean("wifiOnly", value) }

    /** New bare web links start as public, which is what makes them eligible for automatic analysis. */
    var publicLinks: Boolean
        get() = prefs.getBoolean("publicLinks", false)
        set(value) = edit { putBoolean("publicLinks", value) }

    var provider: ProviderId
        get() = ProviderId.entries.find { it.name == prefs.getString("provider", null) } ?: ProviderId.CLOUDFLARE
        set(value) = edit { putString("provider", value.name) }

    fun model(of: ProviderId = provider): String = prefs.getString("model.${of.name}", null)?.takeIf { it in of.models } ?: of.models.first()

    fun setModel(of: ProviderId, model: String) {
        require(model in of.models)
        edit { putString("model.${of.name}", model) }
    }

    var categories: Set<Category>
        get() = prefs.getStringSet("categories", null)?.mapNotNull { name -> Category.entries.find { it.name == name } }?.toSet()
            ?: setOf(Category.ARTICLE, Category.RECIPE)
        set(value) = edit { putStringSet("categories", value.map { it.name }.toSet()) }

    /** The provider the owner agreed may receive public pages automatically, or null. */
    val consent: ProviderId?
        get() = ProviderId.entries.find { it.name == prefs.getString("consent", null) }

    /** Only links saved after this are analysed automatically; nothing already in the library is. */
    val consentSince: Long get() = prefs.getLong("consentSince", Long.MAX_VALUE)

    fun allowAutomatic(provider: ProviderId, now: Long) = edit {
        putString("consent", provider.name)
        putLong("consentSince", now)
    }

    fun revokeAutomatic() = edit {
        remove("consent")
        remove("consentSince")
    }

    fun requestBudget(of: ProviderId): Int = prefs.getInt("requests.${of.name}", of.defaultRequests)

    fun tokenBudget(of: ProviderId): Int = prefs.getInt("tokens.${of.name}", of.defaultTokens)

    /** Minutes of audio a day that may be sent for transcription. */
    var audioMinutes: Int
        get() = prefs.getInt("audioMinutes", 30)
        set(value) = edit { putInt("audioMinutes", value.coerceIn(0, 480)) }

    fun setBudget(of: ProviderId, requests: Int, tokens: Int) = edit {
        putInt("requests.${of.name}", requests.coerceIn(0, 10_000))
        putInt("tokens.${of.name}", tokens.coerceIn(0, 10_000_000))
    }

    /** Why the provider is not being called until the owner does something, or null. */
    fun paused(of: ProviderId): String? = prefs.getString("paused.${of.name}", null)

    fun pause(of: ProviderId, reason: String?) = edit {
        if (reason == null) remove("paused.${of.name}") else putString("paused.${of.name}", reason)
    }

    /** No request before this, after a rate limit. */
    fun coolUntil(of: ProviderId): Long = prefs.getLong("cool.${of.name}", 0)

    fun cool(of: ProviderId, until: Long) = edit { putLong("cool.${of.name}", until) }
}
