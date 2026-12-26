package com.parachord.android.playback.handlers

import androidx.media3.common.MediaItem
import com.parachord.android.data.db.entity.TrackEntity

/**
 * Routes resolved sources to appropriate playback mechanisms.
 *
 * Each handler knows how to create a MediaItem (or trigger an external app)
 * for its source type:
 * - DirectStreamHandler: ExoPlayer with URL + headers
 * - LocalFileHandler: ExoPlayer with content:// URI
 * - SpotifyPlaybackHandler: Spotify Web API (Spotify Connect)
 * - SoundCloudPlaybackHandler: SoundCloud's embeddable widget (hidden WebView)
 * - BandcampPlaybackHandler: Bandcamp's embedded player (hidden WebView)
 */
interface SourceHandler {
    /** Whether this handler can play the given source type or resolver. */
    fun canHandle(track: TrackEntity): Boolean

    /** Create a MediaItem for ExoPlayer, or null if playback is external (e.g. Spotify App Remote). */
    suspend fun createMediaItem(track: TrackEntity): MediaItem?
}

/** Result of preparing playback — either ExoPlayer-based or externally managed. */
sealed class PlaybackAction {
    /** Play through ExoPlayer with this MediaItem. */
    data class ExoPlayerItem(val mediaItem: MediaItem) : PlaybackAction()
    /** Playback is managed externally (e.g. Spotify App Remote). Position/state updates come from the handler. */
    data class ExternalPlayback(val handler: ExternalPlaybackHandler) : PlaybackAction()
    /** Open URL in the system browser (for non-streaming resolvers like Bandcamp). */
    data class BrowserPlayback(val url: String, val track: com.parachord.android.data.db.entity.TrackEntity) : PlaybackAction()
}

/**
 * Extended handler for sources that manage their own playback lifecycle
 * (e.g. Spotify App Remote, which controls the Spotify app directly).
 */
interface ExternalPlaybackHandler {
    suspend fun play(track: TrackEntity)

    /**
     * Start the next [play] [positionMs] into the track, if this engine can
     * (a resumed track, #657). True means it will, so no seek is needed after
     * it starts; false (the default) means play from the top, then seek.
     */
    fun startsAt(positionMs: Long): Boolean = false
    suspend fun pause()
    suspend fun resume()
    suspend fun seekTo(positionMs: Long)
    suspend fun stop()
    val isConnected: Boolean

    /** Position of the current track, in ms. */
    fun getPosition(): Long

    /** Whether the service reports the current track playing. */
    fun isPlaying(): Boolean
}

/**
 * An external handler whose page takes a volume (a media element's `volume`):
 * the embeds, and Apple Music's MusicKit JS page. The controller sets the
 * resolver's dB offset as a gain.
 */
interface PageVolumeHandler {
    /** Gain (0..1) for the next [play]: the resolver's dB offset, set by the controller. */
    var volumeFraction: Float

    /** Re-apply [fraction] to the playing page now (a changed offset); [volumeFraction] is for the next play. */
    suspend fun setVolume(fraction: Float) {}
}

/**
 * An external handler playing through a service's embedded player in a hidden
 * WebView (SoundCloud's widget, Bandcamp's embed). The controller mirrors these
 * the same way and treats their refusals as failed sources.
 */
interface EmbedPlaybackHandler : ExternalPlaybackHandler, PageVolumeHandler {

    /** Length of the current track in ms, from the player; 0 when unknown. */
    fun getDuration(): Long

    /** Called (on a background thread) when the current track finishes. */
    var onFinished: (() -> Unit)?
}

class DirectStreamHandler : SourceHandler {
    override fun canHandle(track: TrackEntity): Boolean =
        track.resolver == null && (track.sourceType == "direct" || track.sourceType == "stream")

    override suspend fun createMediaItem(track: TrackEntity): MediaItem =
        MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(track.sourceUrl ?: "")
            .build()
}

class LocalFileHandler : SourceHandler {
    override fun canHandle(track: TrackEntity): Boolean =
        track.sourceType == "local" || track.resolver == "localfiles"

    override suspend fun createMediaItem(track: TrackEntity): MediaItem =
        MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(track.sourceUrl ?: "")
            .build()
}

/**
 * Plays a downloaded offline audio file directly from persistent device storage
 * (`file://` URI). Explicitly sets NO `customCacheKey` so ExoPlayer plays it
 * straight from disk and never double-caches it in `ExoPlayerStreamCache`.
 */
class OfflineFileHandler : SourceHandler {
    override fun canHandle(track: TrackEntity): Boolean =
        track.sourceType == "offline" && track.sourceUrl?.startsWith("file://", ignoreCase = true) == true

    override suspend fun createMediaItem(track: TrackEntity): MediaItem =
        MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(track.sourceUrl ?: "")
            .build()
}

/**
 * A handler's play didn't start within its time limit: usually the network
 * dropped mid-start. [com.parachord.android.playback.PlaybackController]
 * catches it, stops the spinner and says so, instead of holding the playback
 * lock until the app is killed.
 */
class PlaybackStartTimeoutException(message: String) : Exception(message)

/**
 * A handler gave up without starting the track (Apple Music offline: MusicKit
 * didn't load, or its play failed through every retry; Spotify Connect failure).
 * [com.parachord.android.playback.PlaybackController] falls back to other sources
 * and, if exhausted, leaves the track on screen for Play. [alreadyReported] means
 * the handler has told the user why (credentials/settings prompt) so no fallback
 * runs; [userMessage] carries a specific failure reason (e.g. "Spotify Premium
 * is required for playback") to surface if fallback sources are also exhausted.
 */
class PlaybackStartFailedException(
    message: String,
    val alreadyReported: Boolean = false,
    val userMessage: String? = null,
) : Exception(message)

/**
 * An `html5Stream` plugin's stream couldn't be built or played for a settings
 * reason: not configured, a wrong password, or a plain-`http://` server the
 * host won't play (plan parachord-mobile#664). Like
 * [PlaybackStartFailedException] the track stays on screen and Play loads it
 * again, but [userMessage] ("Check Subsonic's settings…") replaces the generic
 * connection message.
 */
class PluginStreamStartException(
    /** What the person is told (the shared `checkPluginSettingsMessage`). */
    val userMessage: String,
    cause: Throwable? = null,
    /**
     * True when the failure is a plugin configuration/settings problem
     * (missing config, plain HTTP URL) rather than a transient request/reachability failure.
     */
    val isSettingsError: Boolean = true,
    /** How a non-settings failure should be classified (`NETWORK` when a request failed). */
    val failureKind: com.parachord.shared.playback.StreamFailureKind =
        if (isSettingsError) com.parachord.shared.playback.StreamFailureKind.AUTH
        else com.parachord.shared.playback.StreamFailureKind.NETWORK,
) : Exception(userMessage, cause)

/**
 * A service's embedded player won't play this track here (SoundCloud's widget
 * loads a track SoundCloud won't let it embed and never starts it, desktop
 * parachord#1209; Bandcamp's embed doesn't start, #513). [com.parachord.android.playback.PlaybackController] treats
 * it as a failed source: another source plays, the queue moves on, or the user
 * is offered [pageUrl].
 */
class EmbedPlaybackRefusedException(
    val serviceName: String,
    /** The track's page on the service, for "Open in …"; null when unknown. */
    val pageUrl: String?,
    /** `preview` (only a 30-second preview plays), or why it won't play at all. */
    val reason: String,
) : Exception("$serviceName won't play this track here ($reason)")
