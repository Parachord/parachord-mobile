package com.parachord.shared.store

import com.parachord.shared.platform.Log

import com.russhwolf.settings.ExperimentalSettingsApi
import com.russhwolf.settings.ObservableSettings
import com.russhwolf.settings.coroutines.getBooleanFlow
import com.russhwolf.settings.coroutines.getIntFlow
import com.russhwolf.settings.coroutines.getLongFlow
import com.russhwolf.settings.coroutines.getStringFlow
import com.russhwolf.settings.coroutines.getStringOrNullFlow
import kotlinx.coroutines.flow.Flow

/**
 * KMP-friendly key-value store. Phase 9B foundation.
 *
 * Wraps `multiplatform-settings`' [ObservableSettings] with a typed,
 * Flow-based API that mirrors how the existing DataStore-backed
 * [com.parachord.android.data.store.SettingsStore] is consumed today —
 * `Flow<T>` for reactive reads, suspend setters that block the calling
 * coroutine until the write commits.
 *
 * Backends:
 * - **Android**: `SharedPreferencesSettings` (the multiplatform-settings
 *   Android target). One named `SharedPreferences` file per `KvStore`
 *   instance — production uses `"parachord_kmp_prefs"`.
 * - **iOS**: `NSUserDefaultsSettings` (the multiplatform-settings Darwin
 *   target). Uses the app's standard suite or a named suite name when
 *   provided.
 *
 * Phase 9B sequencing:
 * - Stage 1 (this commit): the abstraction + Android factory + Koin
 *   registration. No consumers yet — `SettingsStore` keeps using
 *   DataStore.
 * - Stage 2: convert `SettingsStore` keys to `KvStore` calls one
 *   surface at a time (sync settings first, since `SyncSettingsProvider`
 *   is the highest-leverage iOS-blocker). One-time migration reads each
 *   key from DataStore and writes through `KvStore` on first launch.
 * - Stage 3: move `SettingsStore` to `shared/commonMain` once all
 *   reads/writes go through `KvStore` and DataStore is gone.
 *
 * **Why a wrapper instead of using `ObservableSettings` directly:**
 * - Consumers want `Flow<T>` for reads — the multiplatform-settings
 *   Flow extensions are correct but live in the `coroutines` artifact
 *   under `com.russhwolf.settings.coroutines.*`. Wrapping keeps
 *   consumer imports stable.
 * - The Phase 9B Stage 2 migration needs a fixed seam to swap from
 *   DataStore-backed reads to KvStore-backed reads without touching
 *   each call site twice.
 * - Tests can substitute an in-memory `MapSettings`-backed `KvStore`
 *   without an Android context.
 */
@OptIn(ExperimentalSettingsApi::class)
class KvStore(
    private val backing: ObservableSettings,
    /**
     * Typed whole-store access, for a backup/restore. Supplied by the
     * platform factory; null in tests that only need typed reads.
     */
    private val snapshotter: KvSnapshotter? = null,
) {

    // ── String ──────────────────────────────────────────────────────

    fun getString(key: String, default: String = ""): String = try {
        backing.getString(key, default)
    } catch (e: Exception) {
        textValue(key) ?: default
    }

    fun getStringOrNull(key: String): String? = try {
        backing.getStringOrNull(key)
    } catch (e: Exception) {
        textValue(key)
    }

    suspend fun setString(key: String, value: String) {
        backing.putString(key, value)
    }

    /** [setString] for a caller that can't suspend (the write is synchronous on both backends). */
    fun setStringNow(key: String, value: String) {
        backing.putString(key, value)
    }

    fun observeString(key: String, default: String = ""): Flow<String> =
        backing.getStringFlow(key, default)

    fun observeStringOrNull(key: String): Flow<String?> =
        backing.getStringOrNullFlow(key)

    // ── Int ─────────────────────────────────────────────────────────

    /**
     * A number read tolerates a nearby numeric type: a restore from another
     * platform can land a whole number as a `Long` where this device stored an
     * `Int`, and Android's `SharedPreferences` throws on the mismatch rather
     * than converting. Only that failure path touches the [snapshotter].
     */
    fun getInt(key: String, default: Int = 0): Int = try {
        backing.getInt(key, default)
    } catch (e: Exception) {
        coerceLong(key)?.toInt() ?: default
    }

    suspend fun setInt(key: String, value: Int) {
        backing.putInt(key, value)
    }

    fun observeInt(key: String, default: Int = 0): Flow<Int> =
        backing.getIntFlow(key, default)

    // ── Long ────────────────────────────────────────────────────────

    fun getLong(key: String, default: Long = 0L): Long = try {
        backing.getLong(key, default)
    } catch (e: Exception) {
        coerceLong(key) ?: default
    }

    suspend fun setLong(key: String, value: Long) {
        backing.putLong(key, value)
    }

    fun observeLong(key: String, default: Long = 0L): Flow<Long> =
        backing.getLongFlow(key, default)

    /**
     * A value read as text whatever the backing store holds it as. A restore
     * from the other platform can leave a whole number where this device stored
     * a string (or the reverse), and Android's `SharedPreferences` throws
     * rather than converting.
     */
    private fun textValue(key: String): String? = when (val value = snapshotter?.get(key)) {
        is KvValue.Text -> value.value
        is KvValue.IntValue -> value.value.toString()
        is KvValue.LongValue -> value.value.toString()
        is KvValue.FloatValue -> value.value.toString()
        is KvValue.DoubleValue -> value.value.toString()
        is KvValue.Flag -> value.value.toString()
        is KvValue.Texts -> value.value.joinToString(",")
        null -> null
    }.also { if (snapshotter != null) Log.w(TAG, "\"$key\" had an unexpected type; read as text") }

    private fun coerceLong(key: String): Long? = when (val value = snapshotter?.get(key)) {
        is KvValue.IntValue -> value.value.toLong()
        is KvValue.LongValue -> value.value
        is KvValue.FloatValue -> value.value.toLong()
        is KvValue.DoubleValue -> value.value.toLong()
        else -> null
    }

    // ── Boolean ─────────────────────────────────────────────────────

    fun getBoolean(key: String, default: Boolean = false): Boolean = try {
        backing.getBoolean(key, default)
    } catch (e: Exception) {
        when (val value = snapshotter?.get(key)) {
            is KvValue.Flag -> value.value
            is KvValue.IntValue -> value.value != 0
            is KvValue.LongValue -> value.value != 0L
            else -> default
        }
    }

    suspend fun setBoolean(key: String, value: Boolean) {
        backing.putBoolean(key, value)
    }

    fun observeBoolean(key: String, default: Boolean = false): Flow<Boolean> =
        backing.getBooleanFlow(key, default)

    // ── Set<String> (encoded as comma-separated string for portability) ─

    /**
     * Read a string-set serialized as a comma-separated value.
     * Many existing `SettingsStore` keys (e.g. `enabled_sync_providers`,
     * `sync_collections_*`) already use this convention; preserving it
     * means the Phase 9B Stage 2 migration only changes the *backing*
     * store, not the wire format. Empty / missing → empty set.
     */
    fun getStringSetCsv(key: String): Set<String> {
        val stored = try {
            backing.getStringOrNull(key)
        } catch (e: Exception) {
            textValue(key)
        }
        val raw = stored ?: return emptySet()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    suspend fun setStringSetCsv(key: String, value: Set<String>) {
        backing.putString(key, value.joinToString(","))
    }

    // ── Generic ─────────────────────────────────────────────────────

    fun contains(key: String): Boolean = backing.hasKey(key)

    suspend fun remove(key: String) {
        backing.remove(key)
    }

    /** Wipe all keys in this KvStore. Equivalent to DataStore's `clear()`. */
    suspend fun clear() {
        backing.clear()
    }

    /**
     * Snapshot of every (key, type) currently stored. Used by the Phase 9B
     * Stage 2 migration to verify a successful DataStore → KvStore copy.
     */
    val keys: Set<String> get() = backing.keys

    // ── Whole-store access (backup / restore) ───────────────────────

    /** True when this store was built with a [KvSnapshotter]. */
    val canSnapshot: Boolean get() = snapshotter != null

    /**
     * Every stored value with its type. Empty when this store has no
     * snapshotter (a test store), never a partial answer.
     */
    fun snapshot(): Map<String, KvValue> = snapshotter?.snapshot() ?: emptyMap()

    /**
     * Replace the whole store with [values], keeping every key [keep] names
     * as the device already has it.
     *
     * Written key by key rather than clearing first, so each write fires the
     * backing store's own change notification and the typed observers
     * ([observeString] and friends) re-emit. Keys the device holds that the
     * backup doesn't are removed last.
     */
    suspend fun replaceAll(values: Map<String, KvValue>, keep: (String) -> Boolean = { false }) {
        val store = requireNotNull(snapshotter) { "KvStore was built without a snapshotter" }
        val before = store.snapshot()
        for ((key, value) in values) {
            if (keep(key)) continue
            store.put(key, value)
        }
        for (key in before.keys) {
            if (key in values || keep(key)) continue
            store.remove(key)
        }
    }

    private companion object {
        const val TAG = "KvStore"
    }
}
