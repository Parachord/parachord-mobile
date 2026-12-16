package com.parachord.shared.home

import com.parachord.shared.platform.currentTimeMillis
import com.parachord.shared.settings.SettingsStore
import com.parachord.shared.store.KvStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement

/**
 * The saved record of started, unfinished playlists, albums and mixes (#977), under
 * [SettingsStore.RECENT_PLAY_CONTEXTS] (never backed up: it is device state).
 * Port of desktop's `use-recent-contexts.js` store half. Read once when created
 * and pruned; every change goes through [update].
 */
class RecentContextsStore(
    private val kv: KvStore,
    private val now: () -> Long = ::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val _entries = MutableStateFlow(RecentContexts.pruneRecentContexts(load(), now()))

    val entries: StateFlow<List<RecentContext>> = _entries.asStateFlow()

    /** Applies [change] to the list, prunes, publishes and saves. Serialized. */
    suspend fun update(change: (List<RecentContext>) -> List<RecentContext>) {
        mutex.withLock {
            val next = RecentContexts.pruneRecentContexts(change(_entries.value), now())
            if (next == _entries.value) return
            _entries.value = next
            try {
                kv.setString(
                    SettingsStore.RECENT_PLAY_CONTEXTS,
                    json.encodeToString(ListSerializer(RecentContext.serializer()), next),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // The list stays published; the next change saves it again.
            }
        }
    }

    /** A saved list that won't decode reads as empty; an entry that won't decode is dropped. */
    private fun load(): List<RecentContext> {
        val raw = kv.getStringOrNull(SettingsStore.RECENT_PLAY_CONTEXTS) ?: return emptyList()
        return try {
            val array: JsonElement = json.parseToJsonElement(raw)
            (array as? JsonArray).orEmpty().mapNotNull {
                try {
                    json.decodeFromJsonElement(RecentContext.serializer(), it)
                } catch (_: Exception) {
                    null
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
}
