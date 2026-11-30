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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** The overlay's key for a song: title and artist, lowercased and trimmed. */
fun libraryTrackKey(title: String, artist: String): String = "${title.lowercase().trim()}|${artist.lowercase().trim()}"

/**
 * A track's cached sources with its library sources added: a library source
 * whose resolver the cache already has is left out (the cached one stays).
 * Null when both are empty.
 */
fun withLibrarySources(cached: List<ResolvedSource>?, library: List<ResolvedSource>): List<ResolvedSource>? {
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
 * ([PluginLibrary.showsLibrary]). When [isConfigured] can't answer (null) its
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
) {
    private val _feeds = MutableStateFlow<List<LibraryFeed>>(emptyList())
    val feeds: StateFlow<List<LibraryFeed>> = _feeds.asStateFlow()

    private val _sourceIndex = MutableStateFlow<Map<String, List<ResolvedSource>>>(emptyMap())
    val sourceIndex: StateFlow<Map<String, List<ResolvedSource>>> = _sourceIndex.asStateFlow()

    private val state = Mutex()
    private val entries = mutableMapOf<String, LibraryCacheEntry>()
    private val loaded = mutableSetOf<String>()
    private val readLocks = mutableMapOf<String, Mutex>()
    private val forced = mutableSetOf<String>()
    private var shown: List<String> = emptyList()
    private var order: List<String> = emptyList()
    private var off: Set<String> = emptySet()
    private var started = false

    /** Loads the caches, then refreshes; ticks every 30 minutes; follows the plug-ins, the switches and the order. Idempotent. */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            combine(libraryOff, pluginsChanged) { o, _ -> o }.collect { o ->
                state.withLock { off = o }
                runCatchingLogged("refresh") { refresh() }
            }
        }
        scope.launch {
            resolverOrder.collect { o ->
                state.withLock { order = o }
                publish()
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
            state.withLock { forced.add(pluginId) }
            runCatchingLogged("config") { refresh() }
        }
    }

    fun sourcesFor(title: String, artist: String): List<ResolvedSource> =
        _sourceIndex.value[libraryTrackKey(title, artist)].orEmpty()

    /** Works out which plug-ins show, shows their cached rows, then reads the ones due ([force]: every shown one in full). */
    suspend fun refresh(force: Boolean = false) {
        val plugins = libraryPlugins().filter { it.capabilities["library"] == true }
        val offNow = state.withLock { off }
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
        state.withLock { shown = nowShown }
        publish()
        for (id in readable) read(id, force)
    }

    private suspend fun loadCache(id: String) {
        if (state.withLock { id in loaded }) return
        val text = try { cacheRead(id) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        val entry = text?.let {
            try {
                json.decodeFromString(LibraryCacheEntry.serializer(), it)
            } catch (_: Exception) {
                Log.w(TAG, "$id library cache unreadable")
                null
            }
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
            val (entry, forceThis) = state.withLock { entries[id] to (id in forced) }
            val readStart = now()
            val plan = PluginLibrary.refreshPlan(entry, readStart, key, force || forceThis) ?: return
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
                forced.remove(id)
            }
            publish()
            try {
                cacheWrite(id, json.encodeToString(LibraryCacheEntry.serializer(), next))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "$id library cache not written (${e::class.simpleName})")
            }
        }
    }

    private suspend fun publish() {
        val (ids, byId) = state.withLock {
            val rank = order.withIndex().associate { (i, r) -> r to i }
            val sorted = shown.filter { it in entries }
                .sortedWith(compareBy<String>({ rank[it] ?: Int.MAX_VALUE }, { it }))
            sorted to sorted.associateWith { entries.getValue(it).rows }
        }
        _feeds.value = ids.map { id -> LibraryFeed(id, byId.getValue(id).map { it.track }) }
        val index = LinkedHashMap<String, MutableList<ResolvedSource>>()
        for (id in ids) for (row in byId.getValue(id)) {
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
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}
