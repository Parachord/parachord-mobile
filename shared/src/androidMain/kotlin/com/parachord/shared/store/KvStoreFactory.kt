package com.parachord.shared.store

import android.content.Context
import android.content.SharedPreferences
import com.russhwolf.settings.SharedPreferencesSettings

/**
 * Android-side factory for [KvStore]. Wraps a named `SharedPreferences` file
 * via `multiplatform-settings`' `SharedPreferencesSettings`.
 *
 * The default file name `"parachord_kmp_prefs"` is intentionally distinct
 * from the DataStore preferences file (`"parachord_settings"`) so the
 * Phase 9B Stage 2 migration can run safely — read from the old DataStore,
 * write through `KvStore` into the new file. Each user gets exactly one
 * migration pass; subsequent launches read the new file directly.
 *
 * iOS has its own `KvStoreFactory` in `iosMain` backed by
 * `NSUserDefaultsSettings`.
 */
object KvStoreFactory {

    /** The standard shared-preferences file name for production. */
    const val DEFAULT_FILE_NAME = "parachord_kmp_prefs"

    /**
     * Build a [KvStore] backed by Android `SharedPreferences`.
     *
     * @param context any `Context` — we use `applicationContext` internally.
     * @param fileName the SharedPreferences file name. Defaults to
     *   [DEFAULT_FILE_NAME]; tests pass a per-test name to isolate state.
     */
    fun create(context: Context, fileName: String = DEFAULT_FILE_NAME): KvStore {
        val prefs = context.applicationContext.getSharedPreferences(
            fileName,
            Context.MODE_PRIVATE,
        )
        return KvStore(SharedPreferencesSettings(prefs), SharedPreferencesSnapshotter(prefs))
    }
}

/**
 * Reads and writes a `SharedPreferences` file value by value, keeping each
 * value's own type — a backup must not turn an `Int` into a `Long`, because
 * `SharedPreferences.getInt` throws on a `Long` it finds under the key.
 */
internal class SharedPreferencesSnapshotter(private val prefs: SharedPreferences) : KvSnapshotter {

    override fun snapshot(): Map<String, KvValue> {
        val values = mutableMapOf<String, KvValue>()
        for ((key, value) in prefs.all) {
            toKvValue(value)?.let { values[key] = it }
        }
        return values
    }

    override fun get(key: String): KvValue? = toKvValue(prefs.all[key])

    override fun put(key: String, value: KvValue) {
        val editor = prefs.edit()
        when (value) {
            is KvValue.Text -> editor.putString(key, value.value)
            is KvValue.IntValue -> editor.putInt(key, value.value)
            is KvValue.LongValue -> editor.putLong(key, value.value)
            is KvValue.FloatValue -> editor.putFloat(key, value.value)
            is KvValue.DoubleValue -> editor.putFloat(key, value.value.toFloat())
            is KvValue.Flag -> editor.putBoolean(key, value.value)
            is KvValue.Texts -> editor.putStringSet(key, value.value.toSet())
        }
        // `commit`, not `apply`: this writer only ever runs during a restore,
        // and the app restarts right afterwards — an `apply` still queued would
        // be lost with the process, leaving the settings half-restored.
        editor.commit()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).commit()
    }

    private fun toKvValue(value: Any?): KvValue? = when (value) {
        is String -> KvValue.Text(value)
        is Int -> KvValue.IntValue(value)
        is Long -> KvValue.LongValue(value)
        is Float -> KvValue.FloatValue(value)
        is Boolean -> KvValue.Flag(value)
        // `SharedPreferences` has no Double; this is the unencrypted fallback
        // path only, kept for completeness.
        is Double -> KvValue.DoubleValue(value)
        is Set<*> -> KvValue.Texts(value.mapNotNull { it as? String })
        else -> null
    }
}
