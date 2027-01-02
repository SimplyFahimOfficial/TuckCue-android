package dev.tuckcue.app

import android.content.SharedPreferences
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.network.OnlineSettings
import dev.tuckcue.app.network.SendCheck
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Test

/** A preference is visible in memory before its commit returns, so the check is told before and after. */
class SendCheckSettingsTest {
    /** Runs [writing] inside commit, where the new value can already be read. */
    private class Prefs(var writing: () -> Unit = {}) : SharedPreferences {
        override fun getAll() = mutableMapOf<String, Any>()
        override fun getString(key: String?, defValue: String?) = defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String?, defValue: Int) = defValue
        override fun getLong(key: String?, defValue: Long) = defValue
        override fun getFloat(key: String?, defValue: Float) = defValue
        override fun getBoolean(key: String?, defValue: Boolean) = defValue
        override fun contains(key: String?) = false
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?) = this
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = this
            override fun putLong(key: String?, value: Long) = this
            override fun putFloat(key: String?, value: Float) = this
            override fun putBoolean(key: String?, value: Boolean) = this
            override fun remove(key: String?) = this
            override fun clear() = this
            override fun apply() = Unit
            override fun commit(): Boolean {
                writing()
                return true
            }
        }
    }

    @Test
    fun aSettingBeingWrittenAlreadyStopsARequest(): Unit = runBlocking {
        val prefs = Prefs()
        var started: Boolean? = null
        SendCheck { true }.send { begin ->
            if (started == null) {
                prefs.writing = { started = begin() }
                OnlineSettings(prefs).mode = NetworkMode.OFFLINE
                null
            } else {
                Unit
            }
        }
        assertFalse(started!!)
    }
}
