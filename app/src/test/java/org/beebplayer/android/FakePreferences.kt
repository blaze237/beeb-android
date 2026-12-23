package org.beebplayer.android

import android.content.SharedPreferences

/** In-memory SharedPreferences that counts writes. */
internal class FakePreferences : SharedPreferences {
    val values = java.util.concurrent.ConcurrentHashMap<String, Any>()
    @Volatile var writes = 0
    override fun getAll(): Map<String, *> = values.toMap()
    override fun getString(key: String, fallback: String?) = values[key] as String? ?: fallback
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, fallback: Set<String>?) = values[key] as Set<String>? ?: fallback
    override fun getInt(key: String, fallback: Int) = values[key] as Int? ?: fallback
    override fun getLong(key: String, fallback: Long) = values[key] as Long? ?: fallback
    override fun getFloat(key: String, fallback: Float) = values[key] as Float? ?: fallback
    override fun getBoolean(key: String, fallback: Boolean) = values[key] as Boolean? ?: fallback
    override fun contains(key: String) = values.containsKey(key)
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun edit() = object : SharedPreferences.Editor {
        private val changes = linkedMapOf<String, Any?>()
        private var clear = false
        private fun set(key: String, value: Any?) = apply { changes[key] = value }
        override fun putString(key: String, value: String?) = set(key, value)
        override fun putStringSet(key: String, value: Set<String>?) = set(key, value)
        override fun putInt(key: String, value: Int) = set(key, value)
        override fun putLong(key: String, value: Long) = set(key, value)
        override fun putFloat(key: String, value: Float) = set(key, value)
        override fun putBoolean(key: String, value: Boolean) = set(key, value)
        override fun remove(key: String) = set(key, null)
        override fun clear() = apply { clear = true }
        override fun commit(): Boolean { apply(); return true }
        override fun apply() {
            if (clear) values.clear()
            changes.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
            writes++
        }
    }
}
