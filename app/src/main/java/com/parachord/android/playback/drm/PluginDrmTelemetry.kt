package com.parachord.android.playback.drm

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import com.parachord.android.playback.isSilenceKeepAliveUri
import com.parachord.shared.car.CarAudioFormat
import com.parachord.shared.car.carAudioFormatFor
import com.parachord.shared.platform.Log
import com.parachord.shared.playback.drm.PluginPlayerEvents
import com.parachord.shared.playback.drm.qualityLabelFor
import kotlinx.coroutines.launch

/**
 * The plugin's player events from ExoPlayer, for the session the player is
 * on (desktop's element listeners in widevine-player.js): `play-started` the
 * first time it plays, `resume` after that, `pause`, `seek`, `ended`, and
 * `stopped` when the player leaves the session. Registered on the service's
 * ExoPlayer, so it sees the same player the selector and the factory serve,
 * and it tells [PluginDrmSessions] which session is on the player.
 */
@OptIn(UnstableApi::class)
class PluginDrmTelemetry(
    private val player: ExoPlayer,
    private val sessions: PluginDrmSessions,
    scope: kotlinx.coroutines.CoroutineScope,
    /** Now Playing's quality chip for the selected audio format (null off a DRM session). */
    private val onQualityLabel: (String?) -> Unit = {},
    /** Car Now Playing audio-format attribution for the active ExoPlayer track. */
    private val onAudioFormat: (CarAudioFormat) -> Unit = {},
) : Player.Listener, AnalyticsListener {

    private var lastQualityLabel: String? = null
    private var lastAudioFormat: CarAudioFormat = CarAudioFormat.NONE
    /**
     * True after [onMediaItemTransition] until the new item reaches [Player.STATE_READY].
     * Prevents classifying the previous item's stale `player.audioFormat` (still cached
     * on ExoPlayer while the audio renderer disables asynchronously during `STATE_BUFFERING`)
     * against the newly loaded item.
     */
    private var awaitingNewItemFormat: Boolean = false

    private fun emitAudioFormat(format: CarAudioFormat) {
        if (format == lastAudioFormat) return
        lastAudioFormat = format
        onAudioFormat(format)
    }

    /** The label for the audio format the player selected, while it's on a DRM session. */
    private fun publishQualityLabel(audioFormat: Format? = player.audioFormat) {
        val label = if (currentSessionId() == null) {
            null
        } else {
            audioFormat?.let {
                qualityLabelFor(it.codecs, it.sampleMimeType)
            }
        }
        if (label == lastQualityLabel) return
        lastQualityLabel = label
        onQualityLabel(label)
    }

    /** Car Now Playing format attribution for any non-silence ExoPlayer item (DRM, local, or stream). */
    private fun publishAudioFormat(audioFormat: Format? = player.audioFormat) {
        val uri = player.currentMediaItem?.localConfiguration?.uri?.toString()
        val state = player.playbackState
        if (uri == null || isSilenceKeepAliveUri(uri) || state == Player.STATE_IDLE || state == Player.STATE_ENDED) {
            awaitingNewItemFormat = false
            emitAudioFormat(CarAudioFormat.NONE)
            return
        }
        if (awaitingNewItemFormat) {
            if (state != Player.STATE_READY) {
                emitAudioFormat(CarAudioFormat.NONE)
                return
            }
            awaitingNewItemFormat = false
        }
        val format = audioFormat?.let {
            carAudioFormatFor(
                codecs = it.codecs,
                sampleMimeType = it.sampleMimeType,
                bitrate = it.bitrate.takeIf { b -> b > 0 },
            )
        } ?: CarAudioFormat.NONE
        emitAudioFormat(format)
    }


    init {
        // A licence that lands while the player already plays the clear lead:
        // that's when the session starts.
        scope.launch {
            sessions.licenceEvents.collect { event ->
                if (event is PluginDrmSessions.LicenceEvent.Licensed && event.sessionId == currentSessionId() && player.isPlaying) {
                    maybeStarted()
                }
            }
        }
    }

    private var lastPositionMs = 0L

    private fun currentSessionId(): String? =
        PluginDrmUris.sessionIdOf(player.currentMediaItem?.localConfiguration?.uri?.toString())

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        sessions.onPlayerSession(PluginDrmUris.sessionIdOf(mediaItem?.localConfiguration?.uri?.toString()), lastPositionMs)
        lastPositionMs = 0
        awaitingNewItemFormat = mediaItem != null
        emitAudioFormat(CarAudioFormat.NONE)
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        lastPositionMs = player.currentPosition.coerceAtLeast(0)
        if (isPlaying) maybeStarted()
    }

    /**
     * The player plays and the session holds a licence: `play-started` the
     * first time, `resume` after. Playing without a licence (the clear lead)
     * isn't a start.
     */
    private fun maybeStarted() {
        val session = sessions.get(currentSessionId()) ?: return
        if (!session.licensed) {
            Log.d(DRM_TAG, "Session ${session.id} playing its clear lead; no licence yet")
            return
        }
        lastPositionMs = player.currentPosition.coerceAtLeast(0)
        val event = session.tracker.onPlaying(lastPositionMs) {
            val format = player.audioFormat
            PluginPlayerEvents.playStarted(
                asin = session.extras.substituteAsin ?: session.extras.asin,
                albumAsin = session.albumAsin,
                durationMs = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: session.durationMs,
                initialDelaySeconds = sessions.sinceOpenedMs(session) / 1000.0,
                variantFacts = format?.let {
                    PluginPlayerEvents.VariantFacts(
                        codec = it.codecs?.substringBefore('.'),
                        sampleRate = it.sampleRate.takeIf { r -> r > 0 },
                        channels = it.channelCount.takeIf { c -> c > 0 },
                        bandwidth = it.bitrate.takeIf { b -> b > 0 }?.toLong(),
                    )
                },
                cdnType = session.extras.cdnType,
            ).also {
                Log.d(
                    DRM_TAG,
                    "Session ${session.id} playing ${format?.codecs ?: "?"} @ ${(format?.bitrate ?: 0) / 1000} kbps",
                )
            }
        }
        sessions.send(session.id, event)
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (playWhenReady || player.playbackState == Player.STATE_ENDED) return
        val session = sessions.get(currentSessionId()) ?: return
        lastPositionMs = player.currentPosition.coerceAtLeast(0)
        sessions.send(session.id, session.tracker.onPaused(lastPositionMs))
    }

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (reason != Player.DISCONTINUITY_REASON_SEEK) return
        val session = sessions.get(currentSessionId()) ?: return
        lastPositionMs = newPosition.positionMs
        sessions.send(session.id, session.tracker.onSeek(newPosition.positionMs))
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        val session = sessions.get(currentSessionId()) ?: return
        if (playbackState != Player.STATE_ENDED) return
        lastPositionMs = player.currentPosition.coerceAtLeast(0)
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }
        sessions.send(session.id, session.tracker.onEnded(lastPositionMs, duration))
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (currentSessionId() != null) lastPositionMs = player.currentPosition.coerceAtLeast(0)
        // Tracks, the media item, or playback-state transitions.
        publishQualityLabel()
        publishAudioFormat()
    }

    /**
     * ExoPlayer's `ComponentListener.onAudioInputFormatChanged` updates
     * `player.audioFormat` and notifies [AnalyticsListener], NOT [Player.Listener].
     * Listening here ensures adaptive DASH switches and late decoder format
     * reports immediately update Now Playing's quality chip and car attribution.
     */
    override fun onAudioInputFormatChanged(
        eventTime: AnalyticsListener.EventTime,
        format: Format,
        decoderReuseEvaluation: DecoderReuseEvaluation?,
    ) {
        publishQualityLabel(format)
        publishAudioFormat(format)
    }
}
