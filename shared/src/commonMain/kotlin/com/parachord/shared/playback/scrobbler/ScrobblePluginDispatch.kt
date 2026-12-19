package com.parachord.shared.playback.scrobbler

import com.parachord.shared.model.Track
import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.resolver.parsePluginTrackUrl
import com.parachord.shared.resolver.pluginTrackIdKey
import com.parachord.shared.resolver.pluginTrackIdOf
import com.parachord.shared.resolver.pluginTrackUrl
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Builds the native → JS hand-off for the `window.scrobbleManager` registry
 * (achordion playback telemetry, the canonical consumer). Shared so iOS's JSC
 * runtime gets the same dispatch Android's WebView does (#193 follow-up).
 *
 * Both apps build the payload here, each passing the sources it resolved. It's
 * the desktop-shaped object documented in `assets/js/bootstrap.html`:
 * `id`/`title`/`artist`/`album`/`duration`(seconds)/`mbid`/`isrc`/`_activeResolver` +
 * a per-resolver `sources` map.
 */
@OptIn(ExperimentalEncodingApi::class)
object ScrobblePluginDispatch {

    /**
     * Desktop-shaped track JSON. [sources] are the played track's resolved
     * sources when the platform knows them (iOS pushes them at play start,
     * a music server's library source among them, #872), each with its own
     * confidence, so the played source reads as itself; then the track's own
     * IDs fill in any service they don't cover.
     *
     * A source carries its plug-in's own track id under `<resolverId>Id`
     * (`subsonicId`), which Subsonic needs to report a play to the user's
     * server (#728). The plug-in's other fields stay out: every registered
     * plug-in receives this payload.
     *
     * [rowNamesPlayed]: which id is the one that played when the row's own
     * placeholder (`subsonic:track:<id>`) and the source name different copies
     * of the song. Android plays the row's (`PluginStreamHandler.playSourceFor`),
     * so it passes true; iOS plays the resolved source. The other id is only a
     * fallback.
     */
    fun buildTrackJson(
        track: Track,
        sources: List<ResolvedSource> = emptyList(),
        rowNamesPlayed: Boolean = false,
    ): JsonObject = buildJsonObject {
        put("id", track.id)
        put("title", track.title)
        put("artist", track.artist)
        track.album?.let { put("album", it) }
        // Track.duration is milliseconds; the plugin contract is seconds.
        track.duration?.let { put("duration", it / 1000.0) }
        track.recordingMbid?.let { put("mbid", it) }
        // Parallel to `mbid` — the achordion `.axe` tier-2 keys its submit on
        // EITHER, and logs "no MBID or ISRC — cannot key submit" when both are
        // absent from THIS payload. Omitting `isrc` here made that path unable to
        // submit ISRC-only tracks (e.g. Apple-Music-streamed, mapper down) even
        // when the native Track carried one. Mirrors the native submit gate (#216).
        track.isrc?.let { put("isrc", it) }
        track.resolver?.let { put("_activeResolver", it) }
        putJsonObject("sources") {
            val given = LinkedHashMap<String, ResolvedSource>()
            for (source in sources) given.getOrPut(source.resolver) { source }
            val playedRow = track.sourceUrl?.let(::parsePluginTrackUrl)?.takeIf { it.first == track.resolver }
            for ((resolver, source) in given) {
                putJsonObject(resolver) {
                    val rowId = playedRow?.takeIf { it.first == resolver }?.second
                    val sourceId = pluginTrackIdOf(source, resolver)
                    (if (rowNamesPlayed) rowId ?: sourceId else sourceId ?: rowId)?.let { put(pluginTrackIdKey(resolver), it) }
                    source.confidence?.let { put("confidence", it) }
                    if (source.noMatch) put("noMatch", true)
                    source.streamable?.let { put("streamable", it) }
                    source.spotifyId?.let { put("spotifyId", it) }
                    source.spotifyUri?.let { put("spotifyUri", it) }
                    source.appleMusicId?.let { put("appleMusicId", it) }
                    source.soundcloudId?.let { put("soundcloudId", it) }
                    source.soundcloudUrl?.let { put("soundcloudUrl", it) }
                    source.isrc?.let { put("isrc", it) }
                    put("url", source.url)
                }
            }
            if (playedRow != null && playedRow.first !in given) {
                val (resolver, pluginId) = playedRow
                putJsonObject(resolver) {
                    put("confidence", 0.95)
                    put(pluginTrackIdKey(resolver), pluginId)
                    put("url", pluginTrackUrl(resolver, pluginId))
                }
            }
            if ("spotify" !in given && (!track.spotifyId.isNullOrBlank() || !track.spotifyUri.isNullOrBlank())) {
                putJsonObject("spotify") {
                    put("confidence", 0.95)
                    track.spotifyId?.let { put("spotifyId", it) }
                    track.spotifyUri?.let { put("spotifyUri", it) }
                    put("url", track.spotifyUri ?: "spotify:track:${track.spotifyId}")
                }
            }
            if ("applemusic" !in given && !track.appleMusicId.isNullOrBlank()) {
                putJsonObject("applemusic") {
                    put("confidence", 0.95)
                    put("appleMusicId", track.appleMusicId!!)
                    put("url", "applemusic:song:${track.appleMusicId}")
                }
            }
            if ("soundcloud" !in given && !track.soundcloudId.isNullOrBlank()) {
                putJsonObject("soundcloud") {
                    put("confidence", 0.95)
                    put("soundcloudId", track.soundcloudId!!)
                    put("url", "https://api.soundcloud.com/tracks/${track.soundcloudId}")
                }
            }
        }
    }

    /**
     * The JS to evaluate to fire [eventName] (`updateNowPlaying` | `scrobble`)
     * for [track] into the registry. JSON is passed base64 to dodge the JS
     * string-escaping minefield (matches Android's dispatcher), decoded with
     * `atob` at the JS boundary. The <30s filter + per-plugin `isEnabled()`
     * gate run JS-side in `__scrobbleManagerDispatch`.
     */
    fun dispatchScript(
        eventName: String,
        track: Track,
        sources: List<ResolvedSource> = emptyList(),
        rowNamesPlayed: Boolean = false,
    ): String {
        val json = buildTrackJson(track, sources, rowNamesPlayed).toString()
        val b64 = Base64.encode(json.encodeToByteArray())
        val safeEvent = eventName.replace("'", "")
        return "window.__scrobbleManagerDispatch && window.__scrobbleManagerDispatch('$safeEvent', atob('$b64'))"
    }
}
