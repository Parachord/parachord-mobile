package com.parachord.shared.loves

import com.parachord.shared.model.Track
import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.plugin.PluginUserConfig
import com.parachord.shared.resolver.ResolverScoring.Companion.MIN_CONFIDENCE_THRESHOLD
import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.resolver.SourceReselection
import com.parachord.shared.resolver.selectBestMatch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** What a plug-in's love provider asks of the host: the plug-in's calls, its config, and the sources the app knows. */
interface PluginLoveCalls {
    suspend fun isSignedIn(pluginId: String): Boolean
    suspend fun isConfigured(pluginId: String): Boolean
    /** The config the plug-in receives. */
    suspend fun config(pluginId: String): JsonObject
    suspend fun loveTrack(pluginId: String, trackJson: String): String
    suspend fun lovedPage(pluginId: String, cursorJson: String?, account: String): String
    /** The plug-in's `search` answer (a JSON array), null when it isn't asked. Throws when it couldn't answer. */
    suspend fun search(pluginId: String, query: String): String?
    /** The sources the app already holds for [track] (its resolver cache, a server's library). */
    suspend fun knownSources(track: Track): List<ResolvedSource>
}

/** [PluginLoveCalls] over the plug-in host. [knownSources] is the platform's resolver cache. */
fun pluginLoveCalls(
    pluginManager: PluginManager,
    pluginUserConfig: PluginUserConfig,
    knownSources: suspend (Track) -> List<ResolvedSource>,
): PluginLoveCalls = object : PluginLoveCalls {
    override suspend fun isSignedIn(pluginId: String) = pluginManager.pluginIsSignedIn(pluginId)
    override suspend fun isConfigured(pluginId: String) = pluginManager.isPluginConfigured(pluginId)
    override suspend fun config(pluginId: String): JsonObject =
        runCatching { Json.parseToJsonElement(pluginUserConfig.configJson(pluginId)) as? JsonObject }.getOrNull()
            ?: JsonObject(emptyMap())
    override suspend fun loveTrack(pluginId: String, trackJson: String) = pluginManager.pluginLoveTrack(pluginId, trackJson)
    override suspend fun lovedPage(pluginId: String, cursorJson: String?, account: String) =
        pluginManager.pluginLovedPage(pluginId, cursorJson, account)
    override suspend fun search(pluginId: String, query: String) = pluginManager.search(pluginId, query)
    override suspend fun knownSources(track: Track) = knownSources(track)
}

/** The love providers of the loaded plug-ins (each [PluginManager.lovePlugins] entry). */
fun pluginLoveProviders(pluginManager: PluginManager, calls: PluginLoveCalls): () -> List<LoveProvider> = {
    pluginManager.lovePlugins().mapNotNull { info ->
        info.loves?.let { PluginLoveProvider(info.id, info.name, it, info.hasLovedPage, info.hasIsSignedIn, calls) }
    }
}

/**
 * A plug-in that implements the love contract in its own `.axe` (#861 step 2,
 * desktop's `pluginLoveProvider`). Signed in is its own `isSignedIn` when it has
 * one, else set up. For `needs: serviceId` it first finds the track on its
 * service ([findLoveSource]) and hands the plug-in the track with that source in
 * `sources[id]`; anything but `{ ok: true }` reads as no match.
 */
class PluginLoveProvider(
    override val id: String,
    override val name: String,
    descriptor: LoveDescriptor,
    hasLovedPage: Boolean,
    private val hasIsSignedIn: Boolean,
    private val calls: PluginLoveCalls,
) : LoveProvider {
    override val loves = if (descriptor.canImport && !hasLovedPage) descriptor.copy(canImport = false) else descriptor
    override val pageSize = descriptor.pageSize ?: 500

    override suspend fun isSignedIn(): Boolean =
        if (hasIsSignedIn) calls.isSignedIn(id) else calls.isConfigured(id)

    override suspend fun loveTrack(track: Track): LoveResult {
        var trackJson = loveTrackJson(track)
        if (loves.needs == LoveNeeds.SERVICE_ID) {
            val source = findLoveSource(track) ?: return LoveResult.NoMatch
            trackJson = JsonObject(trackJson + ("sources" to JsonObject(mapOf(id to source))))
        }
        val answer = runCatching { Json.parseToJsonElement(calls.loveTrack(id, trackJson.toString())) }.getOrNull() as? JsonObject
        if ((answer?.get("ok") as? JsonPrimitive)?.content != "true") return LoveResult.NoMatch
        return LoveResult.Loved((answer["ref"] as? JsonPrimitive)?.contentOrNull)
    }

    /**
     * The track on this plug-in's service: a source the app already verified
     * (not a miss, at or above the confidence floor), or a service id the track
     * carries ([SourceReselection.storedIdSources]), else the plug-in's search,
     * picked by [selectBestMatch] (null when nothing is the track). A search that
     * fails throws, so the push retries later.
     */
    internal suspend fun findLoveSource(track: Track): JsonObject? {
        // The verified sources first, then the service ids the track carries (a
        // synced or saved row's Apple Music catalog id), so a heart on a saved
        // track needs no search.
        (calls.knownSources(track) + SourceReselection.storedIdSources(track, spotifyConnected = true, appleMusicConnected = true))
            .firstOrNull { it.resolver == id && !it.noMatch && (it.confidence ?: 1.0) >= MIN_CONFIDENCE_THRESHOLD }
            ?.let { return sourceJson(it) }
        if (track.artist.isBlank() || track.title.isBlank()) return null
        val raw = calls.search(id, "${track.artist} ${track.title}") ?: return null
        val results = (runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonArray)
            ?.mapNotNull { it as? JsonObject }.orEmpty()
        fun str(o: JsonObject, key: String) = (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return selectBestMatch(
            results, track.title, track.artist,
            titleOf = { str(it, "title") }, artistOf = { str(it, "artist") },
            targetMbid = track.recordingMbid, targetIsrc = track.isrc,
            mbidOf = { str(it, "mbid") ?: str(it, "recordingMbid") }, isrcOf = { str(it, "isrc") },
        )
    }

    /** A known source as the plug-in's own result: its `<id>Id` and the fields it gave. */
    private fun sourceJson(source: ResolvedSource): JsonObject {
        val fields = LinkedHashMap<String, JsonElement>()
        source.pluginFields?.forEach { (k, v) -> fields[k] = JsonPrimitive(v) }
        source.pluginTrackId?.let { fields.getOrPut("${id}Id") { JsonPrimitive(it) } }
        // A native source's service ids, under the names the plug-ins read
        // (applemusic.axe's loveTrack reads `appleMusicId`).
        source.appleMusicId?.let { fields.getOrPut("appleMusicId") { JsonPrimitive(it) } }
        source.spotifyId?.let { fields.getOrPut("spotifyId") { JsonPrimitive(it) } }
        source.spotifyUri?.let { fields.getOrPut("spotifyUri") { JsonPrimitive(it) } }
        source.soundcloudId?.let { fields.getOrPut("soundcloudId") { JsonPrimitive(it) } }
        if (source.url.isNotEmpty()) fields.getOrPut("url") { JsonPrimitive(source.url) }
        return JsonObject(fields)
    }

    override suspend fun getLovedPage(cursor: String?, account: String): LovedPage =
        lovedPageForImport(Json.parseToJsonElement(calls.lovedPage(id, cursor, account)), id)

    override suspend fun importAccount(): String? {
        if (!calls.isConfigured(id)) return null
        val username = (calls.config(id)["username"] as? JsonPrimitive)?.contentOrNull?.ifBlank { null }
        return username ?: id
    }

    override suspend fun rowState(): LoveRowState =
        if (hasIsSignedIn) {
            val signedIn = runCatching { isSignedIn() }.getOrDefault(false)
            LoveRowState(signedIn, signedIn, "Sign in to $name first", "Sign in to $name first", "Signed out")
        } else {
            val ready = calls.isConfigured(id)
            LoveRowState(ready, ready, "Set up $name first", "Set up $name first", "Not set up")
        }
}

/** The track as a plug-in's `loveTrack` reads it. */
internal fun loveTrackJson(track: Track): JsonObject = JsonObject(buildMap {
    put("id", JsonPrimitive(track.id))
    put("title", JsonPrimitive(track.title))
    put("artist", JsonPrimitive(track.artist))
    put("album", track.album?.let { JsonPrimitive(it) } ?: JsonNull)
    track.recordingMbid?.takeIf { isLoveMbid(it) }?.let { put("mbid", JsonPrimitive(it)) }
    track.isrc?.let { put("isrc", JsonPrimitive(it)) }
    track.duration?.let { put("duration", JsonPrimitive(it / 1000)) }
})
