package com.mexcai.trader

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.File

/** Just enough of a Context for the app core: files in a temp folder and preferences in memory. */
class FakeContext(private val dir: File) : ContextWrapper(null) {
    val stored = FakePrefs()
    override fun getApplicationContext(): Context = this
    override fun getFilesDir(): File = dir
    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = stored
}

class FakePrefs : SharedPreferences {
    val map = HashMap<String, Any?>()
    override fun getAll(): MutableMap<String, *> = map
    override fun getString(k: String, d: String?): String? = map[k] as String? ?: d
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(k: String, d: MutableSet<String>?): MutableSet<String>? = map[k] as MutableSet<String>? ?: d
    override fun getInt(k: String, d: Int): Int = map[k] as Int? ?: d
    override fun getLong(k: String, d: Long): Long = map[k] as Long? ?: d
    override fun getFloat(k: String, d: Float): Float = map[k] as Float? ?: d
    override fun getBoolean(k: String, d: Boolean): Boolean = map[k] as Boolean? ?: d
    override fun contains(k: String): Boolean = map.containsKey(k)
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun edit(): SharedPreferences.Editor = Editor()

    inner class Editor : SharedPreferences.Editor {
        private val changes = LinkedHashMap<String, Any?>()
        private fun put(k: String, v: Any?): Editor { changes[k] = v; return this }
        override fun putString(k: String, v: String?) = put(k, v)
        override fun putStringSet(k: String, v: MutableSet<String>?) = put(k, v)
        override fun putInt(k: String, v: Int) = put(k, v)
        override fun putLong(k: String, v: Long) = put(k, v)
        override fun putFloat(k: String, v: Float) = put(k, v)
        override fun putBoolean(k: String, v: Boolean) = put(k, v)
        override fun remove(k: String): Editor { changes[k] = null; return this }
        override fun clear(): Editor { map.clear(); return this }
        override fun commit(): Boolean { apply(); return true }
        override fun apply() { synchronized(map) { for ((k, v) in changes) if (v == null) map.remove(k) else map[k] = v } }
    }
}

/** AppRuntime is initialised once per test run, so all test classes share one fake phone. */
object TestPhone {
    val dir: File = java.nio.file.Files.createTempDirectory("mexcai").toFile()
    val ctx = FakeContext(dir)
}
