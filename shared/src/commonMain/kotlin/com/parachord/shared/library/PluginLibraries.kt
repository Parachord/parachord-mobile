package com.parachord.shared.library

import com.parachord.shared.platform.Log
import com.parachord.shared.platform.currentTimeMillis
import com.parachord.shared.plugin.PluginManager.PluginInfo
import com.parachord.shared.resolver.ResolvedSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * A plug-in's config as `resolverConfigProvider` supplies it (one JSON string
 * per plug-in id), as an object for [PluginLibraries]' `config`; empty when
 * it's missing or doesn't parse. Only ever hashed: never log or store it.
 */
fun pluginConfigObject(raw: String?): JsonObject {
    if (raw.isNullOrBlank()) return JsonObject(emptyMap())
    return try {
        Json.parseToJsonElement(raw) as? JsonObject ?: JsonObject(emptyMap())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        JsonObject(emptyMap())
    }
}

/** The overlay's key for a song: title and artist, lowercased and trimmed. */
fun libraryTrackKey(title: String, artist: String): String = "${title.lowercase().trim()}|${artist.lowercase().trim()}"

/**
 * A track's cached sources with its library sources added: a library source
 * whose resolver the cache already has is left out (the cached one stays).
 * With no library sources, [cached] is returned as it is: an empty entry (the
 * resolvers answered with nothing) stays empty, never null, so the track still
 * reads as resolved. Null only when [cached] is null and there's no library source.
 */
fun withLibrarySources(cached: List<ResolvedSource>?, library: List<ResolvedSource>): List<ResolvedSource>? {
    if (library.isEmpty()) return cached
    val have = cached.orEmpty()
    val resolvers = have.mapTo(HashSet()) { it.resolver }
    val out = have + library.filter { it.resolver !in resolvers }
    return out.ifEmpty { null }
}

/**
 * The host of the music-server plug-ins' libraries (#872): keeps each one's
 * cached rows, refreshes them, and shows the shown plug-ins' rows as Collection
 * feeds plus a source overlay. Never saves anything: it takes no DAO, and its
 * only persistence is each plug-in's cache file through [cacheRead] / [cacheWrite],
 * written only after a read completes.
 *
 * A plug-in is shown while it's loaded with `capabilities.library`, on, its
 * "Show my library" switch not off, configured and not known signed out
 * ([PluginLibrary.showsLibrary]). Which plug-ins show is worked out again when
 * the switch, the loaded plug-ins or [shownInputs] change, on a config save
 * and every [TICK_MS]. When [isConfigured] can't answer (null) its
 * cached rows still show but it isn't read. A plug-in that stops showing leaves
 * [feeds] and [sourceIndex] but keeps its cache, so it comes back at once.
 */
class PluginLibraries(
    private val libraryPlugins: () -> List<PluginInfo>,
    private val pluginsChanged: Flow<List<PluginInfo>>,
    private val libraryOff: Flow<Set<String>>,
    private val resolverOrder: Flow<List<String>>,
    private val isOn: suspend (PluginInfo) -> Boolean,
    private val isConfigured: suspend (String) -> Boolean?,
    private val signedIn: (String) -> Boolean?,
    private val config: suspend (String) -> JsonObject,
    private val fetchPage: suspend (pluginId: String, since: Long?, cursor: String?) -> String,
    private val cacheRead: suspend (pluginId: String) -> String?,
    private val cacheWrite: suspend (pluginId: String, json: String) -> Unit,
    private val scope: CoroutineScope,
    private val now: () -> Long = ::currentTimeMillis,
    /**
     * Emits whenever something [isOn] or [signedIn] reads changes (the active
     * and disabled plug-in lists, the plug-ins' sign-in statuses), so turning
     * a plug-in off or signing out drops its library at once, not at the next tick.
     */
    private val shownInputs: Flow<Any?> = flowOf(Unit),
    /**
     * A streaming read of the cache file, used in place of [cacheRead] when set
     * (Android: decoded from the file's stream with [cacheJson], so a 50,000-row
     * library isn't held as one string). Null when there's no file or it can't
     * be decoded; throws when the file couldn't be read (tried again later).
     */
    private val cacheReadEntry: (suspend (pluginId: String) -> LibraryCacheEntry?)? = null,
    /** A streaming write of the cache file, used in place of [cacheWrite] when set (encode with [cacheJson]). */
    private val cacheWriteEntry: (suspend (pluginId: String, entry: LibraryCacheEntry) -> Unit)? = null,
) {
    private val _feeds = MutableStateFlow<List<LibraryFeed>>(emptyList())
    val feeds: StateFlow<List<LibraryFeed>> = _feeds.asStateFlow()

    private val _sourceIndex = MutableStateFlow<Map<String, List<ResolvedSource>>>(emptyMap())
    val sourceIndex: StateFlow<Map<String, List<ResolvedSource>>> = _sourceIndex.asStateFlow()

    private val state = Mutex()
    private val entries = mutableMapOf<String, LibraryCacheEntry>()
    private val loaded = mutableSetOf<String>()
    private val readLocks = mutableMapOf<String, Mutex>()
    /** Pending full reads asked for by [configChanged]: id → how many times; a read clears only the request it saw. */
    private val forced = mutableMapOf<String, Int>()
    private var shown: List<String> = emptyList()
    private var order: List<String> = emptyList()
    private var off: Set<String> = emptySet()
    /** Each shown-set computation takes a number; an older one never lands over a newer one. */
    private var shownAsked = 0L
    private var shownApplied = 0L
    /** start() is called once, from app startup, so a plain flag guards it. */
    private var started = false

    /** Loads the caches, then refreshes; ticks every 30 minutes; follows the plug-ins, the switches and the order. Idempotent. */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            combine(libraryOff, pluginsChanged, shownInputs) { o, _, _ -> o }.collect { o ->
                state.withLock { off = o }
                // What shows changes at once; reads run on their own so a switch-off never waits behind one.
                runCatchingLogged("refresh") {
                    for (id in updateShown()) scope.launch { runCatchingLogged("read") { read(id, false) } }
                }
            }
        }
        scope.launch {
            resolverOrder.collect { o ->
                state.withLock {
                    order = o
                    publishLocked()
                }
            }
        }
        scope.launch {
            while (isActive) {
                delay(TICK_MS)
                runCatchingLogged("tick") { refresh() }
            }
        }
    }

    /** After a plug-in's config is saved: read that plug-in again in full. */
    fun configChanged(pluginId: String) {
        scope.launch {
            state.withLock { forced[pluginId] = (forced[pluginId] ?: 0) + 1 }
            runCatchingLogged("config") { refresh() }
        }
    }

    fun sourcesFor(title: String, artist: String): List<ResolvedSource> =
        _sourceIndex.value[libraryTrackKey(title, artist)].orEmpty()

    /** Works out which plug-ins show, shows their cached rows, then reads the ones due ([force]: every shown one in full). */
    suspend fun refresh(force: Boolean = false) {
        for (id in updateShown()) read(id, force)
    }

    /** Recomputes and publishes which plug-ins show; returns the ones that can be read. */
    private suspend fun updateShown(): List<String> {
        val (ticket, offNow) = state.withLock { ++shownAsked to off }
        val plugins = libraryPlugins().filter { it.capabilities["library"] == true }
        val nowShown = mutableListOf<String>()
        val readable = mutableListOf<String>()
        for (p in plugins) {
            loadCache(p.id)
            val active = try { isOn(p) } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            val configured = try { isConfigured(p.id) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            val shows = PluginLibrary.showsLibrary(p, active, p.id in offNow, configured ?: true, signedIn(p.id))
            if (shows) {
                nowShown += p.id
                if (configured == true) readable += p.id
            }
        }
        state.withLock {
            if (ticket > shownApplied) {
                shownApplied = ticket
                shown = nowShown
                publishLocked()
            }
        }
        return readable
    }

    private suspend fun loadCache(id: String) {
        if (state.withLock { id in loaded }) return
        val entry = try {
            val streamed = cacheReadEntry
            if (streamed != null) {
                streamed(id)
            } else {
                cacheRead(id)?.let {
                    try {
                        cacheJson.decodeFromString(LibraryCacheEntry.serializer(), it)
                    } catch (_: Exception) {
                        Log.w(TAG, "$id library cache unreadable")
                        null
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Not marked loaded: the next refresh tries the file again.
            Log.w(TAG, "$id library cache not read (${e::class.simpleName})")
            return
        }
        state.withLock {
            if (id !in loaded) {
                loaded += id
                if (entry != null && id !in entries) entries[id] = entry
            }
        }
    }

    private suspend fun read(id: String, force: Boolean) {
        val lock = state.withLock { readLocks.getOrPut(id) { Mutex() } }
        lock.withLock {
            val cfg = try { config(id) } catch (e: CancellationException) { throw e } catch (_: Exception) {
                Log.w(TAG, "$id library config unavailable")
                return
            }
            val key = PluginLibrary.configKey(cfg)
            val (entry, forcedSeen) = state.withLock { entries[id] to (forced[id] ?: 0) }
            val readStart = now()
            val plan = PluginLibrary.refreshPlan(entry, readStart, key, force || forcedSeen > 0) ?: return
            val rows = try {
                PluginLibrary.readLibrary(id, plan, entry?.rows.orEmpty(), { since, cursor ->
                    parseLibraryPage(fetchPage(id, since, cursor))
                })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "$id library read failed (${e::class.simpleName})")
                return
            }
            val next = LibraryCacheEntry(
                rows = rows,
                configKey = key,
                fullAt = if (plan.full) readStart else entry?.fullAt ?: readStart,
                readAt = readStart,
            )
            state.withLock {
                entries[id] = next
                // Clear only the requests this read saw; one made while it ran forces the next read.
                val pending = (forced[id] ?: 0) - forcedSeen
                if (pending > 0) forced[id] = pending else forced.remove(id)
                publishLocked()
            }
            try {
                val streamed = cacheWriteEntry
                if (streamed != null) streamed(id, next) else cacheWrite(id, cacheJson.encodeToString(LibraryCacheEntry.serializer(), next))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "$id library cache not written (${e::class.simpleName})")
            }
        }
    }

    /** Sets [feeds] and [sourceIndex] together from the shown plug-ins; call with [state] held, so publishes never interleave. */
    private fun publishLocked() {
        val rank = order.withIndex().associate { (i, r) -> r to i }
        val ids = shown.filter { it in entries }
            .sortedWith(compareBy<String>({ rank[it] ?: Int.MAX_VALUE }, { it }))
        _feeds.value = ids.map { id -> LibraryFeed(id, entries.getValue(id).rows.map { it.track }) }
        val index = LinkedHashMap<String, MutableList<ResolvedSource>>()
        for (id in ids) for (row in entries.getValue(id).rows) {
            val list = index.getOrPut(libraryTrackKey(row.track.title, row.track.artist)) { mutableListOf() }
            if (list.none { it.resolver == row.source.resolver }) list += row.source
        }
        _sourceIndex.value = index
    }

    private suspend fun runCatchingLogged(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "library $what failed (${e::class.simpleName})")
        }
    }

    companion object {
        private const val TAG = "PluginLibraries"
        const val TICK_MS = 30 * 60_000L
        /**
         * The cache file's format: fields at their default and nulls are left
         * out (a row was ~1.2 KB with them, ~61 MB at 50,000 rows), and unknown
         * keys are ignored, so files written before, with every field, still read.
         */
        val cacheJson = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }
    }
}
