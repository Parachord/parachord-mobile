package com.parachord.shared.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Messages raised while nothing may be on screen (a background check found a
 * playlist's source gone, #872), kept until the app shows them. Each app takes
 * them only while a Parachord screen is in front ([take] after the notice went
 * out, or [peek] then [shown]), so a worker's or background task's message is
 * told once, never dropped because nobody was listening. The same message
 * posted twice before it's shown is kept once.
 */
class PendingNotices {
    private val _pending = MutableStateFlow<List<String>>(emptyList())
    val pending: StateFlow<List<String>> = _pending.asStateFlow()

    fun post(message: String) {
        _pending.update { if (message in it) it else it + message }
    }

    /** The oldest message waiting, or null. */
    fun peek(): String? = _pending.value.firstOrNull()

    /** [message] was shown: it no longer waits. */
    fun shown(message: String) {
        _pending.update { list -> list.filterNot { it == message } }
    }

    /** Removes and returns the oldest message waiting, or null. */
    fun take(): String? {
        var taken: String? = null
        _pending.update { list ->
            taken = list.firstOrNull()
            if (list.isEmpty()) list else list.drop(1)
        }
        return taken
    }
}
