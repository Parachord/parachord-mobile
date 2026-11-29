package com.parachord.shared.api

import com.parachord.shared.platform.currentTimeMillis
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Whether Last.fm is usable right now (#718): its API key refused, or the user's session
 * invalid (3 `error 9` answers in a row on signed calls). Both apps draw it; replies feed it.
 */
class LastFmStatus(@Suppress("unused") private val nowMs: () -> Long = ::currentTimeMillis) {
    private val _keyRefused = MutableStateFlow(false)
    val keyRefused: StateFlow<Boolean> = _keyRefused.asStateFlow()

    private val _sessionInvalid = MutableStateFlow(false)
    val sessionInvalid: StateFlow<Boolean> = _sessionInvalid.asStateFlow()

    private val invalidCount = MutableStateFlow(0)
    private val noticed = MutableStateFlow(emptySet<String>())

    fun record(reply: LastFmReplyClass, signed: Boolean) {
        when (reply) {
            LastFmReplyClass.KEY_REFUSED -> _keyRefused.value = true
            LastFmReplyClass.SESSION_INVALID -> if (signed) {
                var count = 0
                invalidCount.update { count = it + 1; count }
                if (count >= SESSION_INVALID_LIMIT) _sessionInvalid.value = true
            }
            LastFmReplyClass.OK -> {
                _keyRefused.value = false
                if (signed) {
                    invalidCount.value = 0
                    _sessionInvalid.value = false
                }
            }
            LastFmReplyClass.RATE_LIMITED, LastFmReplyClass.FAILED -> Unit
        }
    }

    /** A new sign-in clears the session state. */
    fun signedIn() {
        invalidCount.value = 0
        _sessionInvalid.value = false
    }

    /** The copy for the current state, the first time it is entered this session; else null. */
    fun takeNotice(): String? {
        val (key, copy) = when {
            _keyRefused.value -> "key" to LastFmCopy.KEY_REFUSED
            _sessionInvalid.value -> "session" to LastFmCopy.SESSION_INVALID
            else -> return null
        }
        var first = false
        noticed.update { if (key in it) it else { first = true; it + key } }
        return if (first) copy else null
    }

    private companion object {
        const val SESSION_INVALID_LIMIT = 3
    }
}
