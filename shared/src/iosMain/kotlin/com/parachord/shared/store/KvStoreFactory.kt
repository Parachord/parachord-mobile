package com.parachord.shared.store

import com.russhwolf.settings.NSUserDefaultsSettings
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.reinterpret
import platform.CoreFoundation.CFBooleanGetTypeID
import platform.CoreFoundation.CFGetTypeID
import platform.CoreFoundation.CFNumberIsFloatType
import platform.CoreFoundation.CFRelease
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSArray
import platform.Foundation.NSNumber
import platform.Foundation.NSString
import platform.Foundation.NSUserDefaults

/**
 * iOS-side factory for [KvStore]. Wraps a named `NSUserDefaults` suite
 * via `multiplatform-settings`' `NSUserDefaultsSettings`.
 *
 * The default suite name `"parachord_kmp_prefs"` matches the Android
 * SharedPreferences file name for symmetry — keeps mental model identical
 * across platforms when reasoning about Phase 9B's KvStore-backed settings.
 *
 * Note: NSUserDefaults suite names with dots (e.g. `"com.parachord.prefs"`)
 * are valid and conventional, but there's no benefit to changing the
 * scheme since this store is per-app anyway. Plain `parachord_kmp_prefs`
 * keeps the file/log identifiers identical to Android.
 */
object KvStoreFactory {

    /** Suite name matching Android's SharedPreferences file name. */
    const val DEFAULT_SUITE_NAME = "parachord_kmp_prefs"

    /**
     * Build a [KvStore] backed by a named `NSUserDefaults` suite.
     *
     * @param suiteName the suite name. Defaults to [DEFAULT_SUITE_NAME];
     *   tests pass a per-test name to isolate state.
     */
    fun create(suiteName: String = DEFAULT_SUITE_NAME): KvStore {
        val defaults = NSUserDefaults(suiteName = suiteName)
        return KvStore(NSUserDefaultsSettings(defaults), UserDefaultsSnapshotter(defaults, suiteName))
    }
}

/**
 * Reads and writes one `NSUserDefaults` suite value by value.
 *
 * Reads come from [NSUserDefaults.persistentDomainForName] — exactly the
 * suite's own stored keys. `dictionaryRepresentation()` would be wrong here:
 * it merges the global and registration domains, so a backup would carry
 * Apple's own keys (`AppleLanguages`, `NSInterfaceStyle`, …) too.
 *
 * `NSUserDefaults` keeps only whole numbers versus floats apart, so a whole
 * number is tagged [KvValue.IntValue] or [KvValue.LongValue] by size. A
 * boolean is stored as an `NSNumber` whose CoreFoundation type is
 * `CFBoolean`, which is how it's told apart from the number 1.
 */
@OptIn(ExperimentalForeignApi::class)
internal class UserDefaultsSnapshotter(
    private val defaults: NSUserDefaults,
    private val suiteName: String,
) : KvSnapshotter {

    override fun snapshot(): Map<String, KvValue> {
        val domain = defaults.persistentDomainForName(suiteName) ?: return emptyMap()
        val values = mutableMapOf<String, KvValue>()
        for ((key, value) in domain) {
            val name = key as? String ?: continue
            toKvValue(value)?.let { values[name] = it }
        }
        return values
    }

    override fun get(key: String): KvValue? = toKvValue(defaults.objectForKey(key))

    override fun put(key: String, value: KvValue) {
        when (value) {
            is KvValue.Text -> defaults.setObject(value.value, forKey = key)
            is KvValue.IntValue -> defaults.setInteger(value.value.toLong(), forKey = key)
            is KvValue.LongValue -> defaults.setInteger(value.value, forKey = key)
            is KvValue.FloatValue -> defaults.setDouble(value.value.toDouble(), forKey = key)
            is KvValue.DoubleValue -> defaults.setDouble(value.value, forKey = key)
            is KvValue.Flag -> defaults.setBool(value.value, forKey = key)
            // Nothing in this app stores a real set on iOS (string sets are
            // kept as CSV by `KvStore.getStringSetCsv`); written as one so an
            // Android `SharedPreferences` string set still lands readably.
            is KvValue.Texts -> defaults.setObject(value.value.joinToString(","), forKey = key)
        }
    }

    override fun remove(key: String) {
        defaults.removeObjectForKey(key)
    }

    private fun toKvValue(value: Any?): KvValue? = when (value) {
        null -> null
        is String -> KvValue.Text(value)
        is NSString -> KvValue.Text(value as String)
        is NSArray -> {
            val items = (0 until value.count.toInt()).mapNotNull { index ->
                value.objectAtIndex(index.toULong()) as? String
            }
            KvValue.Texts(items)
        }
        is NSNumber -> {
            val ref = CFBridgingRetain(value)
            try {
                when {
                    ref != null && CFGetTypeID(ref) == CFBooleanGetTypeID() ->
                        KvValue.Flag(value.boolValue)
                    ref != null && CFNumberIsFloatType(ref.reinterpret()) ->
                        KvValue.DoubleValue(value.doubleValue)
                    else -> {
                        val whole = value.longLongValue
                        if (whole in Int.MIN_VALUE..Int.MAX_VALUE) KvValue.IntValue(whole.toInt())
                        else KvValue.LongValue(whole)
                    }
                }
            } finally {
                if (ref != null) CFRelease(ref)
            }
        }
        else -> null
    }
}
