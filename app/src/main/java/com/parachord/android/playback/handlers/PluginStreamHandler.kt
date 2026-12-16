package com.parachord.android.playback.handlers

import androidx.media3.common.MediaItem
import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.resolver.TrackResolverCache
import com.parachord.android.resolver.trackKey
import com.parachord.shared.playback.PlaybackCacheRules
import com.parachord.shared.playback.PluginStreamUrl
import com.parachord.shared.playback.PreflightResult
import com.parachord.shared.playback.StaleFailure
import com.parachord.shared.playback.StaleStreamRecovery
import com.parachord.shared.playback.StreamFailureKind
import com.parachord.shared.playback.checkPluginSettingsMessage
import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.platform.Log
import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.resolver.pluginTrackIdOf
import com.parachord.shared.resolver.parsePluginTrackUrl

/**
 * Host playback for a plugin resolver that declares
 * `capabilities.html5Stream` (Subsonic; plan parachord-mobile#664): at play
 * time the plugin's `getStreamUrl(track, config)` builds the plain stream URL
 * — fresh credentials baked in, because a token+salt pair replays until the
 * password changes — and ExoPlayer plays it like a direct stream. No
 * Subsonic-specific logic here: any plugin declaring the capability routes
 * through this handler, so a future `widevine` capability slots in beside it,
 * not through it.
 *
 * The credentialed URL lives for THIS play only: it reaches ExoPlayer's
 * [MediaItem] and nothing else — never the track, the resolver cache, the
 * saved queue, sync, or an unredacted log line.
 */
class PluginStreamHandler(
    private val pluginManager: PluginManager,
    private val trackResolverCache: TrackResolverCache,
    private val staleStreamRecovery: StaleStreamRecovery,
) : SourceHandler {

    companion object {
        private const val TAG = "PluginStream"
    }

    /** Capability-driven, never resolver-id: any `html5Stream` plugin routes here. */
    override fun canHandle(track: TrackEntity): Boolean =
        pluginManager.html5StreamPlugin(track.resolver) != null

    override suspend fun createMediaItem(track: TrackEntity): MediaItem {
        val resolver = track.resolver
            ?: throw PluginStreamStartException("The track has no plugin resolver")
        val plugin = pluginManager.html5StreamPlugin(resolver)
            ?: throw PluginStreamStartException("The track has no plugin resolver")
        val settingsMessage = checkPluginSettingsMessage(resolver)

        // The `track` desktop hands the plugin: the plugin's own result
        // record (its fields, e.g. Plex's `plexPartKey`), with the id under
        // the `<resolverId>Id` convention (`subsonicId`). The source may be a
        // library row's (#872), which `trackSources` lays over the resolved
        // ones. Its fields and its id come from the one cache entry; the row's
        // placeholder only when the cache has none for this plug-in.
        val source = cachedSourceFor(track, resolver)
        val trackId = pluginTrackIdOf(source, resolver)
            ?: rowTrackIdFor(track, resolver)
            ?: throw PluginStreamStartException(settingsMessage)

        // A failed getStreamUrl (the plugin threw, timed out) is a resolver
        // that couldn't answer, not a settings problem: the generic
        // start-failed message covers it.
        val url = try {
            pluginManager.getStreamUrl(resolver, streamTrackJson(track, resolver, trackId, source))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "getStreamUrl($resolver) failed for '${track.title}': ${e.message}")
            throw PluginStreamStartException(settingsMessage, e)
        } ?: throw PluginStreamStartException(settingsMessage) // not configured

        // HTTPS-only for now (PluginStreamUrl.isPlayable is the single place a
        // plain-http home-server allowance would go). A non-https URL is a
        // settings problem: the server needs a real certificate.
        if (!PluginStreamUrl.isPlayable(url)) {
            Log.w(TAG, "getStreamUrl($resolver) returned a non-https URL: ${PluginStreamUrl.redact(url)}")
            throw PluginStreamStartException(settingsMessage)
        }

        // A dead id (a server rescan, #980): one HEAD before the player gets
        // the URL; a gone answer re-asks the plug-in once for this track. The
        // failed source names the dead id even with no cache entry (the row's
        // placeholder), so a recovery rewrites the saved rows and the queue.
        val failed = source ?: rowSourceFor(track, resolver, trackId)
        val preflight = staleStreamRecovery.checkBeforePlay(
            url = url,
            trackKey = trackKey(track.title, track.artist),
            failed = failed,
            pluginId = resolver,
            trackId = track.id,
            artist = track.artist,
            title = track.title,
            album = track.album,
        ) { fresh ->
            val freshId = pluginTrackIdOf(fresh, resolver) ?: return@checkBeforePlay null
            try {
                pluginManager.getStreamUrl(resolver, streamTrackJson(track, resolver, freshId, fresh))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "getStreamUrl($resolver) failed for the fresh source of '${track.title}': ${e::class.simpleName}")
                null
            }
        }
        val (playUrl, playId) = when (preflight) {
            is PreflightResult.Play -> preflight.url to (pluginTrackIdOf(preflight.source, resolver) ?: trackId)
            is PreflightResult.Gone -> throw StaleStreamSourceException(plugin.name, resolver, preflight.couldNotAsk)
            is PreflightResult.NoUrlForFresh -> throw PluginStreamStartException(settingsMessage)
        }

        // The credentialed URL, logged redacted only. It lives on the
        // MediaItem, in memory, for this play.
        Log.d(TAG, "Playing '${track.title}' from $resolver (${plugin.version}): ${PluginStreamUrl.redact(playUrl)}")
        val builder = MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(playUrl)
        PlaybackCacheRules.buildStreamCacheKey(resolver, playUrl, playId)?.let {
            builder.setCustomCacheKey(it)
        }
        return builder.build()
    }

    /**
     * ExoPlayer failed [track]'s plug-in stream before it played (#980): the
     * shared [StaleStreamRecovery.onFailure] decides, re-asking the plug-in
     * once for a stale-kind failure. The failed source is the one the play
     * used (the cache entry, else the row's placeholder), so a recovery
     * rewrites the saved rows and the queue. Null leaves the failure to the
     * player's existing handling.
     */
    suspend fun recoverAfterPlayerError(track: TrackEntity, kind: StreamFailureKind, online: Boolean): StaleFailure? {
        val resolver = track.resolver ?: return null
        if (pluginManager.html5StreamPlugin(resolver) == null) return null
        val failed = cachedSourceFor(track, resolver)
            ?: rowTrackIdFor(track, resolver)?.let { rowSourceFor(track, resolver, it) }
        return staleStreamRecovery.onFailure(
            kind = kind,
            online = online,
            trackKey = trackKey(track.title, track.artist),
            failed = failed,
            pluginId = resolver,
            trackId = track.id,
            artist = track.artist,
            title = track.title,
            album = track.album,
        )
    }

    /** [trackId] played: its stale-source attempt is free again. */
    suspend fun trackPlayed(trackId: String) = staleStreamRecovery.attempts.clearTrack(trackId)

    /** The plug-in's name for messages; its id when it isn't an `html5Stream` plug-in. */
    fun serviceName(resolver: String): String = pluginManager.html5StreamPlugin(resolver)?.name ?: resolver

    private fun streamTrackJson(track: TrackEntity, resolver: String, trackId: String, source: ResolvedSource?): String =
        com.parachord.shared.playback.pluginStreamTrackJson(
            trackId = trackId, title = track.title, artist = track.artist, album = track.album,
            durationMs = track.duration, resolverId = resolver,
            pluginTrackId = trackId, source = source,
        ).toString()

    /**
     * A Widevine plugin's plain stream for [track] (desktop's `drmFallback`,
     * parachord#1613): asked when the DRM stream didn't start. A [MediaItem]
     * to play on the same source, or null when the plugin has none (or its
     * call failed), so the DRM failure's own handling and message stand.
     * The URL lives on the item only, logged redacted.
     */
    /** [resolverId]'s plugin plays through Widevine and also implements `getStreamUrl`. */
    fun hasDrmPlainStream(resolverId: String?): Boolean = pluginManager.drmPlainStreamPlugin(resolverId) != null

    suspend fun plainStreamItem(track: TrackEntity, resolverId: String): MediaItem? {
        val plugin = pluginManager.drmPlainStreamPlugin(resolverId) ?: return null
        trackResolverCache.awaitLoaded()
        val source = trackResolverCache.trackSources.value[trackKey(track.title, track.artist)]
            ?.filter { it.resolver == resolverId && !it.noMatch }
            ?.maxByOrNull { if (it.pluginFields != null) 1 else 0 }
        val trackJson = com.parachord.shared.playback.pluginStreamTrackJson(
            trackId = track.id, title = track.title, artist = track.artist, album = track.album,
            durationMs = track.duration, resolverId = resolverId,
            pluginTrackId = source?.pluginTrackId, source = source,
        )
        val reply = try {
            com.parachord.shared.playback.PluginStreamReplies.parse(
                pluginManager.requestStreamUrl(resolverId, trackJson.toString()),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "getStreamUrl($resolverId) failed for '${track.title}': ${e.message?.take(120)}")
            return null
        }
        val outcome = com.parachord.shared.playback.pluginStreamOutcome(reply, resolverId, plugin.name, html5Stream = false)
        val url = (outcome as? com.parachord.shared.playback.PluginStreamOutcome.Play)?.url
        if (url == null) {
            Log.w(TAG, "No plain stream from $resolverId for '${track.title}' (${outcome::class.simpleName})")
            return null
        }
        Log.d(TAG, "Plain stream for '${track.title}' from $resolverId: ${PluginStreamUrl.redact(url)}")
        val builder = MediaItem.Builder().setMediaId(track.id).setUri(url)
        PlaybackCacheRules.buildStreamCacheKey(resolverId, url)?.let {
            builder.setCustomCacheKey(it)
        }
        return builder.build()
    }

    /**
     * The plugin's track id: the cached source's id for [resolver] first, else
     * the placeholder URL the row carries (`subsonic:track:<id>`). The cache
     * comes first because a stale-source recovery updates it (#980); a row may
     * still carry the dead id. iOS reads in the same order.
     */
    @androidx.annotation.VisibleForTesting
    internal suspend fun trackIdFor(track: TrackEntity, resolver: String): String? =
        pluginTrackIdOf(cachedSourceFor(track, resolver), resolver) ?: rowTrackIdFor(track, resolver)

    /**
     * The cache's one source for [resolver] that names a plug-in track id,
     * preferring one carrying the plug-in's own fields; null when it has none.
     */
    private suspend fun cachedSourceFor(track: TrackEntity, resolver: String): ResolvedSource? {
        trackResolverCache.awaitLoaded()
        return trackResolverCache.trackSources.value[trackKey(track.title, track.artist)]
            ?.filter { it.resolver == resolver && !it.noMatch && pluginTrackIdOf(it, resolver) != null }
            ?.maxByOrNull { if (it.pluginFields != null) 1 else 0 }
    }

    private fun rowTrackIdFor(track: TrackEntity, resolver: String): String? =
        parsePluginTrackUrl(track.sourceUrl ?: "")?.let { (r, id) -> id.takeIf { r == resolver } }

    /** The row's placeholder as a source, so a recovery knows which id died; null when the row names none. */
    private fun rowSourceFor(track: TrackEntity, resolver: String, trackId: String): ResolvedSource? {
        val url = track.sourceUrl ?: return null
        if (rowTrackIdFor(track, resolver) != trackId) return null
        return ResolvedSource(url = url, sourceType = resolver, resolver = resolver, pluginTrackId = trackId)
    }
}

/**
 * An `html5Stream` plug-in's stream is gone (#980) and the plug-in had nothing
 * new ([couldNotAsk] when it failed to answer). The controller plays the next
 * source, or tells the person when there is none.
 */
class StaleStreamSourceException(
    val serviceName: String,
    val pluginId: String,
    val couldNotAsk: Boolean,
) : Exception("$serviceName's stream is gone")
