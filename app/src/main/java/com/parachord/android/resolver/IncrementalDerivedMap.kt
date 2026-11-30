package com.parachord.android.resolver

/**
 * A map derived entry by entry from another map, recomputing only what changed.
 *
 * The resolver cache's sources map holds tens of thousands of keys once a
 * music server's library is laid over it (#872), and a store replaces one
 * entry while keeping every other entry's list instance. So when [settings]
 * are the same as last time, only keys whose value instance changed (or that
 * appeared or went) are recomputed; a settings change recomputes everything.
 * [compute] returning null leaves the key out. Thread-safe.
 */
internal class IncrementalDerivedMap<V : Any, R : Any>(
    private val compute: (key: String, value: V, settings: Any?) -> R?,
) {
    private var lastSources: Map<String, V>? = null
    private var lastSettings: Any? = null
    private var lastOut: Map<String, R> = emptyMap()

    @Synchronized
    fun derive(sources: Map<String, V>, settings: Any?): Map<String, R> {
        val prev = lastSources
        val out: Map<String, R> = when {
            prev == null || settings != lastSettings -> {
                val full = HashMap<String, R>(sources.size)
                for ((k, v) in sources) compute(k, v, settings)?.let { full[k] = it }
                full
            }
            prev === sources -> return lastOut
            else -> {
                val next = HashMap(lastOut)
                for ((k, v) in sources) {
                    if (prev[k] === v) continue
                    val r = compute(k, v, settings)
                    if (r != null) next[k] = r else next.remove(k)
                }
                for (k in prev.keys) if (k !in sources) next.remove(k)
                next
            }
        }
        lastSources = sources
        lastSettings = settings
        lastOut = out
        return out
    }
}
