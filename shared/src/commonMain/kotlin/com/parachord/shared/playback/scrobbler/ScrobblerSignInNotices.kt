package com.parachord.shared.playback.scrobbler

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** The words for a service that turned down the user's sign-in (#718). */
object ScrobblerSignInCopy {
    fun signedOut(displayName: String): String =
        "$displayName signed you out. Sign in again to keep scrobbling. Your scrobbles are saved."
}

/**
 * Scrobblers whose sign-in the service turned down (#718), for a service other
 * than Last.fm (its state is `LastFmStatus`). Set when a submit is refused as
 * not signed in, cleared by a submit that goes through or a new sign-in. Both
 * apps draw [rejected]; [takeNotice] gives the message once per session per id.
 */
class ScrobblerSignInNotices {
    private val _rejected = MutableStateFlow(emptySet<String>())
    val rejected: StateFlow<Set<String>> = _rejected.asStateFlow()

    private val noticed = MutableStateFlow(emptySet<String>())

    fun markRejected(scrobblerId: String) {
        _rejected.update { it + scrobblerId }
    }

    fun clear(scrobblerId: String) {
        _rejected.update { it - scrobblerId }
    }

    /** The copy for [scrobblerId] the first time it is rejected this session; else null. */
    fun takeNotice(scrobblerId: String): String? {
        if (scrobblerId !in _rejected.value) return null
        var first = false
        noticed.update { first = scrobblerId !in it; it + scrobblerId }
        return if (first) ScrobblerSignInCopy.signedOut(displayName(scrobblerId)) else null
    }

    private fun displayName(id: String): String = when (id) {
        "listenbrainz" -> "ListenBrainz"
        "librefm" -> "Libre.fm"
        else -> id.replaceFirstChar { it.uppercase() }
    }
}
