package com.parachord.shared.store

/**
 * One value as a [KvStore] really stores it, with its type kept.
 *
 * `ObservableSettings` (what [KvStore] wraps) only offers typed getters per
 * key — it can't say what type a key holds. A backup has to rebuild the exact
 * same value on another device, so the platform's backing store is read
 * directly (see [KvSnapshotter]) and each value is tagged here.
 *
 * The numeric types are kept apart on purpose: Android's `SharedPreferences`
 * *throws* when a key stored as a `Long` is read with `getInt`, so a restore
 * that turned every number into a `Long` would break settings on the next
 * read. iOS's `NSUserDefaults` only distinguishes a whole number from a float,
 * so its snapshotter tags small wholes as [IntValue] and bigger ones as
 * [LongValue].
 */
sealed interface KvValue {
    data class Text(val value: String) : KvValue

    data class IntValue(val value: Int) : KvValue

    data class LongValue(val value: Long) : KvValue

    data class FloatValue(val value: Float) : KvValue

    data class DoubleValue(val value: Double) : KvValue

    data class Flag(val value: Boolean) : KvValue

    /** A `Set<String>` (stored as an string array by the backing store). */
    data class Texts(val value: List<String>) : KvValue
}

/**
 * Whole-store access to a [KvStore]'s backing storage: read every value with
 * its type, read one, write one, remove one. The platform factory that builds
 * a store also builds this for it (`KvStoreFactory.create`), so knowledge of
 * the backend (a `SharedPreferences` file / an `NSUserDefaults` suite) stays
 * in one place per platform.
 *
 * Only backup/restore uses it; ordinary settings reads and writes go through
 * [KvStore]'s typed API.
 */
interface KvSnapshotter {
    fun snapshot(): Map<String, KvValue>

    fun get(key: String): KvValue?

    fun put(key: String, value: KvValue)

    fun remove(key: String)
}
