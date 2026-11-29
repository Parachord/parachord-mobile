package com.parachord.shared.playback.scrobbler

import com.parachord.shared.api.LastFmCopy
import com.parachord.shared.api.LastFmStatus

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
