package com.parachord.shared.library

import com.parachord.shared.api.SecretRedaction
import com.parachord.shared.model.Track
import com.parachord.shared.playback.PluginStreamUrl
import com.parachord.shared.plugin.PluginManager.PluginInfo
import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.resolver.pluginResultFields
import com.parachord.shared.resolver.pluginTrackId
import com.parachord.shared.resolver.pluginTrackUrl
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A Collection row for one track of a plug-in's library, with the source its play takes. */
@Serializable
data class LibraryRow(val track: Track, val source: ResolvedSource)

/** A plug-in's cached library (ms timestamps; [configKey] is a hash, never a credential). */
@Serializable
data class LibraryCacheEntry(
    val rows: List<LibraryRow> = emptyList(),
    val configKey: String = "",
    val fullAt: Long = 0,
    val readAt: Long = 0,
)

/** What a refresh reads: everything ([full]) or what is new since [since] (seconds). */
data class LibraryReadPlan(val full: Boolean, val since: Long?)

/** One answer of the plug-in's `getLibrary`: its items and the cursor of the next page. */
data class LibraryPage(val items: List<JsonObject>, val next: String?)

/**
 * Reads a `getLibrary` answer `{ items, next }`. Throws when the answer isn't
 * an object with an `items` array, so a garbled answer never reads as an empty
 * library (the caller keeps its cache); `{"items":[]}` is a real empty one.
 */
fun parseLibraryPage(json: String): LibraryPage {
    val obj = try {
        Json.parseToJsonElement(json) as? JsonObject
    } catch (_: Exception) {
        null
    } ?: throw IllegalStateException("library answer was not a JSON object")
    val items = (obj["items"] as? JsonArray)?.mapNotNull { it as? JsonObject }
        ?: throw IllegalStateException("library answer had no items array")
    val next = (obj["next"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.takeIf { it.isNotEmpty() }
    return LibraryPage(items, next)
}

/**
 * A plug-in's library in the Collection (#872), a port of desktop's
 * `plugin-library.js`: shown, never saved. Pure rules; see the design in
 * `docs/superpowers/specs/2026-11-30-plugin-library-design.md`.
 */
object PluginLibrary {
    const val INCREMENTAL_EVERY_MS = 6 * 3_600_000L
    const val FULL_EVERY_MS = 24 * 3_600_000L
    const val MAX_PAGES = 500

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.takeIf { it.isNotEmpty() }

    private fun JsonObject.number(key: String): Double? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull && !it.isString }?.content?.toDoubleOrNull()

    private val SECRET_KEY_WORDS = listOf("token", "password", "secret", "apikey")
    private val SECRET_QUERY_NAMES = setOf("u", "p", "x-plex-token", "password", "passwd")

    /** Whether a source field (never kept when it might hold a credential) does: by its key, or its value's query, user-info or known secret shapes. */
    private fun carriesCredential(key: String, value: String): Boolean {
        val k = key.lowercase()
        if (SECRET_KEY_WORDS.any { k.contains(it) }) return true
        if (PluginStreamUrl.redact(value) != value || SecretRedaction.redactSecrets(value) != value) return true
        val afterScheme = value.substringAfter("://", "")
        if (afterScheme.isNotEmpty() && afterScheme.substringBefore('/').substringBefore('?').contains('@')) return true
        val query = value.substringAfter('?', "").substringBefore('#')
        return query.split('&').any { it.substringBefore('=').lowercase() in SECRET_QUERY_NAMES }
    }

    /** An item as a Collection row, or null when it lacks a title, artist, source or source id. */
    fun libraryRow(pluginId: String, item: JsonObject): LibraryRow? {
        val title = item.text("title") ?: return null
        val artist = item.text("artist") ?: return null
        val sourceObj = item["source"] as? JsonObject ?: return null
        val sourceId = sourceObj.text("id") ?: return null
        val sourceJson = sourceObj.toString()
        val trackId = pluginTrackId(sourceJson, pluginId) ?: sourceId

        val fields = pluginResultFields(sourceJson)
            ?.filter { (k, v) -> k != "albumArt" && !carriesCredential(k, v) }
            ?.takeIf { it.isNotEmpty() }

        val addedAtSec = item.number("addedAt")?.takeIf { it > 0 }
        val durationSec = item.number("duration")?.takeIf { it > 0 }
        val url = pluginTrackUrl(pluginId, trackId)
        val track = Track(
            id = "library:$pluginId:$sourceId",
            title = title,
            artist = artist,
            album = item.text("album") ?: "",
            duration = durationSec?.let { (it * 1000).toLong() } ?: 0L,
            sourceType = pluginId,
            sourceUrl = url,
            addedAt = addedAtSec?.let { (it * 1000).toLong() } ?: 0L,
            resolver = pluginId,
            inCollection = false,
            fileAlbumArtist = item.text("albumArtist") ?: artist,
            trackNumber = item.number("trackNumber")?.toInt()?.takeIf { it > 0 } ?: 0,
            discNumber = item.number("discNumber")?.toInt()?.takeIf { it > 0 } ?: 1,
            year = item.number("year")?.toInt()?.takeIf { it > 0 },
        )
        val source = ResolvedSource(
            url = url,
            sourceType = pluginId,
            resolver = pluginId,
            pluginTrackId = trackId,
            confidence = 1.0,
            fromLibrary = true,
            pluginFields = fields,
        )
        return LibraryRow(track, source)
    }

    /** A page of rows into the cached list: [replace] starts over, else rows update by id and new ones append. Never mutates. */
    fun applyLibraryPage(rows: List<LibraryRow>, page: List<LibraryRow>, replace: Boolean = false): List<LibraryRow> {
        val out = if (replace) mutableListOf() else rows.toMutableList()
        val at = HashMap<String, Int>()
        out.forEachIndexed { i, r -> at[r.track.id] = i }
        for (r in page) {
            val i = at[r.track.id]
            if (i != null) out[i] = r else { at[r.track.id] = out.size; out.add(r) }
        }
        return out
    }

    /** What a cached entry needs next: a full read, a read of what is new, or null. */
    fun refreshPlan(entry: LibraryCacheEntry?, now: Long, configKey: String, force: Boolean = false): LibraryReadPlan? {
        if (entry == null || force || entry.configKey != configKey || entry.fullAt == 0L || now - entry.fullAt >= FULL_EVERY_MS) {
            return LibraryReadPlan(full = true, since = null)
        }
        if (entry.readAt == 0L || now - entry.readAt >= INCREMENTAL_EVERY_MS) {
            val base = if (entry.readAt != 0L) entry.readAt else entry.fullAt
            return LibraryReadPlan(full = false, since = base / 1000)
        }
        return null
    }

    /** A short stable hash of a plug-in's config (desktop's `configKey`, output for output), so no credential is stored. */
    fun configKey(config: JsonObject): String {
        val s = stable(config)
        var h = 5381L
        for (c in s) h = ((h * 33) xor c.code.toLong()) and 0xFFFFFFFFL
        return h.toString(36)
    }

    private fun stable(v: kotlinx.serialization.json.JsonElement): String = when (v) {
        is JsonArray -> "[" + v.joinToString(",") { stable(it) } + "]"
        is JsonObject -> "{" + v.keys.sorted().joinToString(",") { k -> jsString(k) + ":" + stable(v.getValue(k)) } + "}"
        is JsonNull -> "null"
        is JsonPrimitive -> when {
            v.isString -> jsString(v.content)
            v.content == "true" || v.content == "false" -> v.content
            else -> jsNumber(v.content)
        }
    }

    private fun jsNumber(content: String): String {
        val d = content.toDoubleOrNull() ?: return "null"
        if (d.isNaN() || d.isInfinite()) return "null"
        return if (d == kotlin.math.floor(d) && kotlin.math.abs(d) < 1e15) d.toLong().toString() else content
    }

    /** `JSON.stringify` of a string. */
    private fun jsString(s: String): String = buildString {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c == '\b' -> append("\\b")
            c == '\u000C' -> append("\\f")
            c == '\n' -> append("\\n")
            c == '\r' -> append("\\r")
            c == '\t' -> append("\\t")
            c.code < 0x20 -> append("\\u" + c.code.toString(16).padStart(4, '0'))
            else -> append(c)
        }
        append('"')
    }

    /** Whether the Collection shows the plug-in's library: capability, on, switch not off, set up, not known signed out. */
    fun showsLibrary(plugin: PluginInfo, active: Boolean, libraryOff: Boolean, configured: Boolean, signedIn: Boolean?): Boolean {
        if (plugin.capabilities["library"] != true) return false
        return active && !libraryOff && configured && signedIn != false
    }

    /**
     * Reads every page by [plan] and applies it to [previous]. Throws when a
     * page fails (the caller keeps its cache) or after [maxPages] pages.
     */
    suspend fun readLibrary(
        pluginId: String,
        plan: LibraryReadPlan,
        previous: List<LibraryRow>,
        fetchPage: suspend (since: Long?, cursor: String?) -> LibraryPage,
        maxPages: Int = MAX_PAGES,
    ): List<LibraryRow> {
        var rows = if (plan.full) emptyList() else previous
        var cursor: String? = null
        repeat(maxPages) {
            val answer = fetchPage(if (plan.full) null else plan.since, cursor)
            rows = applyLibraryPage(rows, answer.items.mapNotNull { libraryRow(pluginId, it) })
            cursor = answer.next
            if (cursor == null) return rows
        }
        throw IllegalStateException("$pluginId library read stopped after $maxPages pages")
    }
}
