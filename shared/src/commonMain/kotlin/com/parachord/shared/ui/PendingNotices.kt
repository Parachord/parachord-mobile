package com.parachord.shared.ui

import com.parachord.shared.platform.Log
import com.parachord.shared.store.KvStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Messages raised while nothing may be on screen (a background check found a
 * playlist's source gone, #872), kept until the app shows them, so a
 * worker's or background task's message is told once and never dropped
 * because nobody was listening. The same message posted twice before it's
 * shown is kept once.
 *
 * With [kv], the list is also saved (one JSON key, [KEY]), so a message
 * survives the process ending before a screen showed it: the playlist it
 * speaks of is a snapshot by then and is never checked again. At most [MAX]
 * are kept, newest last. Messages are copy strings, never credentials.
 *
 * A screen shows them with [deliver] (Android: the snackbar, while the
 * activity is started), or takes one with [take] when it shows it at once (iOS).
 */
class PendingNotices(private val kv: KvStore? = null) {
    private val _pending = MutableStateFlow(load())
    val pending: StateFlow<List<String>> = _pending.asStateFlow()

    fun post(message: String) {
        change { if (message in it) it else (it + message).takeLast(MAX) }
    }

    /** The oldest message waiting, or null. */
    fun peek(): String? = _pending.value.firstOrNull()

    /** [message] was shown: it no longer waits. */
    fun shown(message: String) {
        change { list -> list.filterNot { it == message } }
    }

    /** Removes and returns the oldest message waiting, or null. */
    fun take(): String? {
        val first = peek() ?: return null
        shown(first)
        return first
    }

    /**
     * Shows each waiting message through [show] as it arrives, oldest first,
     * and removes it only once [show] returned, so a message is never dropped
     * unseen (a cancelled show leaves it waiting). Runs until cancelled.
     */
    suspend fun deliver(show: suspend (String) -> Unit) {
        pending.collect {
            while (true) {
                val message = peek() ?: break
                show(message)
                shown(message)
            }
        }
    }

    private fun change(transform: (List<String>) -> List<String>) {
        var next: List<String> = emptyList()
        _pending.update { list -> transform(list).also { next = it } }
        val store = kv ?: return
        try {
            store.setStringNow(KEY, json.encodeToString(serializer, next))
        } catch (e: Exception) {
            Log.w(TAG, "pending notices not saved (${e::class.simpleName})")
        }
    }

    private fun load(): List<String> {
        val raw = kv?.getStringOrNull(KEY) ?: return emptyList()
        return try {
            json.decodeFromString(serializer, raw).takeLast(MAX)
        } catch (_: Exception) {
            emptyList()
        }
    }

    companion object {
        const val KEY = "pending_notices"
        const val MAX = 20
        private const val TAG = "PendingNotices"
        private val json = Json { ignoreUnknownKeys = true }
        private val serializer = ListSerializer(String.serializer())
    }
}
