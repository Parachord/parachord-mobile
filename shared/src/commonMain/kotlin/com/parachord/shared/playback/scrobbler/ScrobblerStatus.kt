package com.parachord.shared.playback.scrobbler

import com.parachord.shared.api.LastFmCopy
import com.parachord.shared.api.LastFmStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update

/** A scrobbler status notice (#718): kept until dismissed; its action opens [pluginId]'s settings. */
data class ScrobblerStatusNotice(val message: String, val actionLabel: String, val pluginId: String)

/** What the apps draw for Last.fm's and ListenBrainz's status (#718, desktop parachord#1696). */
object ScrobblerStatus {
    const val LASTFM = "lastfm"
    const val LISTENBRAINZ = "listenbrainz"
    const val OPEN_LASTFM = "Open Last.fm"
    const val OPEN_LISTENBRAINZ = "Open ListenBrainz"

    /** Last.fm's settings line, null while it works: the key's refusal wins over the session's. */
    fun lastFmLine(keyRefused: Boolean, sessionInvalid: Boolean): String? = when {
        keyRefused -> LastFmCopy.KEY_REFUSED
        sessionInvalid -> LastFmCopy.SESSION_INVALID
        else -> null
    }

    /**
     * Whether Last.fm's settings offer "Sign in again" (and hide "Last.fm connected"): only
     * while the session is invalid and the key works, since a sign-in can't help a refused key.
     */
    fun offersLastFmSignIn(keyRefused: Boolean, sessionInvalid: Boolean): Boolean = sessionInvalid && !keyRefused

    /** ListenBrainz's settings line while it turns the sign-in down, else null. */
    fun listenBrainzLine(rejected: Set<String>): String? =
        if (LISTENBRAINZ in rejected) ScrobblerSignInCopy.signedOut("ListenBrainz") else null

    /**
     * The notices to show now, each at most once per session (Last.fm's first). Call it
     * whenever either status changes; it returns nothing for a state already noticed.
     */
    fun takeNotices(lastFm: LastFmStatus, signIn: ScrobblerSignInNotices): List<ScrobblerStatusNotice> =
        listOfNotNull(
            lastFm.takeNotice()?.let { ScrobblerStatusNotice(it, OPEN_LASTFM, LASTFM) },
            signIn.takeNotice(LISTENBRAINZ)?.let { ScrobblerStatusNotice(it, OPEN_LISTENBRAINZ, LISTENBRAINZ) },
        )
}

/**
 * The status notices waiting to be shown (#718), one instance per app. It watches the
 * statuses from creation, so a notice raised before any screen collects is kept; each
 * stays in [notices] until [dismiss]. The apps show the first one.
 */
class ScrobblerStatusNotices(
    private val lastFm: LastFmStatus,
    private val signIn: ScrobblerSignInNotices,
    scope: CoroutineScope,
) {
    private val _notices = MutableStateFlow(emptyList<ScrobblerStatusNotice>())
    val notices: StateFlow<List<ScrobblerStatusNotice>> = _notices.asStateFlow()

    init {
        combine(lastFm.keyRefused, lastFm.sessionInvalid, signIn.rejected) { _, _, _ -> }
            .onEach {
                val new = ScrobblerStatus.takeNotices(lastFm, signIn)
                if (new.isNotEmpty()) _notices.update { it + new }
            }
            .launchIn(scope)
    }

    /** Dismissed or acted on: removes only [notice]. */
    fun dismiss(notice: ScrobblerStatusNotice) {
        _notices.update { list -> list.filterNot { it == notice } }
    }
}
