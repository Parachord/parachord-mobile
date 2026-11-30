package com.parachord.shared.playback.scrobbler

import com.parachord.shared.api.LastFmClient
import com.parachord.shared.config.AppConfig
import com.parachord.shared.model.Track
import com.parachord.shared.platform.Log
import com.parachord.shared.settings.SettingsStore
import kotlin.coroutines.cancellation.CancellationException

/**
 * Last.fm scrobbler — signed POSTs through the shared [LastFmClient] (#193, KMP).
 * MD5 `api_sig` signing + the rate-limit gate live in the client; this class
 * just sources credentials (session key from [SettingsStore]; api key + shared
 * secret from [AppConfig]) and forwards. Mirrors the desktop's lastfm-scrobbler.
 *
 * Track.duration is milliseconds; Last.fm wants seconds → divided here.
 */
class LastFmScrobbler(
    private val settingsStore: SettingsStore,
    private val lastFmClient: LastFmClient,
    private val appConfig: AppConfig,
) : Scrobbler {
    companion object {
        private const val TAG = "LastFmScrobbler"
    }

    override val id = "lastfm"
    override val displayName = "Last.fm"

    private val apiKey get() = appConfig.lastFmApiKey
    private val sharedSecret get() = appConfig.lastFmSharedSecret

    override suspend fun isEnabled(): Boolean = settingsStore.getLastFmSessionKey() != null

    override suspend fun sendNowPlaying(track: Track, durationMs: Long?) {
        val sessionKey = settingsStore.getLastFmSessionKey() ?: return
        lastFmClient.updateNowPlaying(
            artist = track.artist,
            title = track.title,
            apiKey = apiKey,
            sessionKey = sessionKey,
            sharedSecret = sharedSecret,
            album = track.album,
            recordingMbid = track.recordingMbid,
            // Engine duration in ms → seconds for Last.fm (#347), not the
            // unreliable metadata track.duration.
            durationSec = durationMs?.let { it / 1000 },
        )
        Log.d(TAG, "Now playing: ${track.artist} - ${track.title}")
    }

    override suspend fun submitScrobble(track: Track, timestamp: Long, durationMs: Long?) {
        val sessionKey = settingsStore.getLastFmSessionKey() ?: return
        try {
            lastFmClient.scrobble(
                artist = track.artist,
                title = track.title,
                timestamp = timestamp,
                apiKey = apiKey,
                sessionKey = sessionKey,
                sharedSecret = sharedSecret,
                album = track.album,
                recordingMbid = track.recordingMbid,
                // Engine duration in ms → seconds for Last.fm (#347).
                durationSec = durationMs?.let { it / 1000 },
            )
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            throw scrobbleFailure(t)
        }
        Log.d(TAG, "Scrobbled: ${track.artist} - ${track.title}")
    }

}
