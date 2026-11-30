package com.parachord.shared.loves

import com.parachord.shared.model.Track
import com.parachord.shared.platform.nfkd
import com.parachord.shared.recommendations.slug
import com.parachord.shared.resolver.normalizeStr
import com.parachord.shared.sync.Tombstone
import com.parachord.shared.sync.TombstoneEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The loved-tracks import (#861 / #669, a port of desktop's `love-import.js`,
 * parachord#1071): pure helpers. The pages come from a [LoveProvider]; the run
 * is [LovesService.runImport].
 *
 * - No ISRC matching: neither service returns one on a love. Identity is the
 *   recording MBID, then the name key ([loveNameKey]).
 * - Last.fm's `mbid` is ignored (often stale); ListenBrainz's is kept.
 * - One tombstone bucket for the import, [LOVE_IMPORT_BUCKET], keyed by the name
 *   key, plus the recording-MBID bucket [MBID_TOMBSTONE_BUCKET]. A track loved on
 *   both services and removed once doesn't come back from either.
 * - A love newer than the removal (by more than [LOVE_TOMBSTONE_GRACE_MS]) is a
 *   fresh decision and gets through.
 * - Loves already in the collection are marked as pushed too, so Send never
 *   offers a service a love it already has.
 */

/** A love read from a service. [lovedAt] is in seconds; null when unknown. */
data class Love(
    val artist: String,
    val title: String,
    val album: String = "",
    val mbid: String? = null,
    val lovedAt: Long? = null,
    val service: String,
    /** A recording MBID with no names: the import looks the names up first. */
    val needsLookup: Boolean = false,
    /** The love's own record on its service (a server's starred song). Never a credential. */
    val source: JsonObject? = null,
)

/** One page of loves, as the walk reads it. [next] is null after the last page. */
data class LovedPage(
    val loves: List<Love>,
    val skipped: Int = 0,
    /** The account's total, 0 when unknown. */
    val total: Int = 0,
    val totalPages: Int? = null,
    /** Rows on the page before the unnameable ones were dropped. */
    val returned: Int = loves.size,
    val next: String? = null,
)

/** What a push stored for a service: when, and the recording MBID it loved (ListenBrainz's). */
data class LoveMark(val at: Long, val mbid: String? = null)

/** The tombstone bucket every removal writes for the import, keyed by [loveNameKey]. */
const val LOVE_IMPORT_BUCKET = "love-import"

/**
 * The tombstone bucket for a removed track's recording MBID. Named for
 * ListenBrainz, whose sync surface wrote it first; it's MusicBrainz identity, so
 * the import checks it for a love from any service.
 */
const val MBID_TOMBSTONE_BUCKET = "listenbrainz"

/**
 * How much newer than the removal a love must be to count as a fresh decision:
 * clock skew, and a love push in flight when the removal happened, both land a
 * love dated seconds after it.
 */
const val LOVE_TOMBSTONE_GRACE_MS = 5L * 60L * 1000L

private val MBID = Regex("^[a-fA-F0-9-]{36}$")

/** A 36-character recording MBID. */
fun isLoveMbid(value: String?): Boolean = value != null && MBID.matches(value)

/** The recording MBID a push mark stored for any service, or null. */
fun markedMbid(entry: Map<String, LoveMark>?): String? =
    entry?.values?.firstNotNullOfOrNull { mark -> mark.mbid?.takeIf { isLoveMbid(it) } }

// ── Parsing ──────────────────────────────────────────────────────────────────

private fun JsonElement?.obj(): JsonObject? = this as? JsonObject
private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/** A loved-at time in seconds: a string or a number; 0, negative or unreadable is unknown. */
private fun lovedAtSecs(value: JsonElement?): Long? {
    val p = value as? JsonPrimitive ?: return null
    val n = if (p.isString) p.content.trim().toDoubleOrNull() else p.doubleOrNull
    return if (n != null && n.isFinite() && n > 0) kotlin.math.round(n).toLong() else null
}

private fun intOf(value: JsonElement?): Int? {
    val p = value as? JsonPrimitive ?: return null
    val n = if (p.isString) p.content.trim().toDoubleOrNull() else p.doubleOrNull
    return if (n != null && n.isFinite()) n.toInt() else null
}

/**
 * `user.getLovedTracks` → a page. A page with exactly one track has `track` as an
 * object, not a list. Last.fm's `mbid` is dropped on purpose (stale).
 */
fun parseLastfmLovedPage(json: JsonElement?): LovedPage {
    val loved = json.obj()?.get("lovedtracks").obj()
    val attr = loved?.get("@attr").obj()
    val raw = loved?.get("track")
    val list: List<JsonElement> = when (raw) {
        is JsonArray -> raw
        is JsonObject -> listOf(raw)
        else -> emptyList()
    }
    val loves = mutableListOf<Love>()
    var skipped = 0
    for (t in list) {
        val o = t as? JsonObject
        if (o == null) { skipped++; continue }
        val artistObj = o["artist"].obj()
        val artist = (artistObj?.get("name").str() ?: artistObj?.get("#text").str())?.trim().orEmpty()
        val title = o["name"].str()?.trim().orEmpty()
        if (artist.isEmpty() || title.isEmpty()) { skipped++; continue }
        loves += Love(artist, title, "", null, lovedAtSecs(o["date"].obj()?.get("uts")), "lastfm")
    }
    val total = intOf(attr?.get("total"))
    val totalPages = intOf(attr?.get("totalPages"))
    return LovedPage(
        loves = loves,
        skipped = skipped,
        total = if (total != null && total >= 0) total else loves.size,
        totalPages = if (totalPages != null && totalPages >= 1) totalPages else null,
        returned = list.size,
    )
}

/**
 * `GET /1/feedback/user/<user>/get-feedback` (metadata=true) → a page:
 * MBID + names is a full love, MBID alone needs a lookup, names alone are matched
 * by name, neither is skipped. An MBID that isn't 36 characters reads as none.
 */
fun parseListenbrainzFeedbackPage(json: JsonElement?): LovedPage {
    val list = (json.obj()?.get("feedback") as? JsonArray).orEmpty()
    val loves = mutableListOf<Love>()
    var skipped = 0
    for (f in list) {
        val o = f as? JsonObject
        if (o == null) { skipped++; continue }
        val mbid = o["recording_mbid"].str()?.takeIf { isLoveMbid(it) }
        val md = o["track_metadata"].obj()
        val artist = md?.get("artist_name").str()?.trim().orEmpty()
        val title = md?.get("track_name").str()?.trim().orEmpty()
        val album = md?.get("release_name").str()?.trim().orEmpty()
        if (mbid == null && (artist.isEmpty() || title.isEmpty())) { skipped++; continue }
        loves += Love(
            artist, title, album, mbid, lovedAtSecs(o["created"]), "listenbrainz",
            needsLookup = mbid != null && (artist.isEmpty() || title.isEmpty()),
        )
    }
    val total = intOf(json.obj()?.get("total_count"))
    return LovedPage(
        loves = loves,
        skipped = skipped,
        total = if (total != null && total >= 0) total else loves.size,
        returned = list.size,
    )
}

/**
 * A love provider's page in the shape the walk reads (desktop's
 * `lovedPageForImport`): items `{ artist, title, album?, mbid?, lovedAt (seconds),
 * source? }`, each named for [serviceId]; one with an MBID and no names waits for
 * a lookup, one with neither is skipped. A provider that doesn't know its total
 * says 0, and the walk goes on until `next` is null. [LovedPage.next] holds the
 * cursor as JSON text.
 */
fun lovedPageForImport(page: JsonElement?, serviceId: String): LovedPage {
    val o = page.obj()
    val items = (o?.get("items") as? JsonArray).orEmpty()
    val loves = mutableListOf<Love>()
    var skipped = intOf(o?.get("skipped"))?.coerceAtLeast(0) ?: 0
    for (item in items) {
        val it = item as? JsonObject
        val artist = it?.get("artist").str()?.trim().orEmpty()
        val title = it?.get("title").str()?.trim().orEmpty()
        val mbid = it?.get("mbid").str()?.takeIf { m -> isLoveMbid(m) }
        if (it == null || (mbid == null && (artist.isEmpty() || title.isEmpty()))) { skipped++; continue }
        val lovedAt = (it["lovedAt"] as? JsonPrimitive)?.takeIf { p -> !p.isString }?.doubleOrNull
            ?.takeIf { n -> n.isFinite() && n > 0 }?.let { n -> kotlin.math.round(n).toLong() }
        loves += Love(
            artist = artist,
            title = title,
            album = it["album"].str()?.trim().orEmpty(),
            mbid = mbid,
            lovedAt = lovedAt,
            service = serviceId,
            needsLookup = mbid != null && (artist.isEmpty() || title.isEmpty()),
            source = it["source"] as? JsonObject,
        )
    }
    val total = intOf(o?.get("total"))
    // The cursor as JSON text, so a number or an object goes back to the plugin as it came.
    val next = when (val n = o?.get("next")) {
        null, is kotlinx.serialization.json.JsonNull -> null
        else -> n.toString()
    }
    return LovedPage(
        loves = loves,
        skipped = skipped,
        total = if (total != null && total >= 0) total else 0,
        returned = intOf(o?.get("returned")) ?: items.size,
        next = next,
    )
}

// ── The name key and row ids ─────────────────────────────────────────────────

/**
 * The normalized `artist|title`: "Björk"/"Bjork", "AC/DC"/"ACDC" and case fold
 * together, non-Latin names stay distinct. A name [normalizeStr] empties (the band
 * "!!!") falls back to its trimmed lowercase self. Null when either is blank.
 */
fun loveNameKey(artist: String?, title: String?): String? {
    fun clean(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        return normalizeStr(s).ifEmpty { s.lowercase() }
    }
    val a = clean(artist) ?: return null
    val t = clean(title) ?: return null
    return "$a|$t"
}

fun loveNameKey(track: Track): String? = loveNameKey(track.artist, track.title)

private val LEGACY_NOT_ID = Regex("[^a-z0-9]")
private val DASHES = Regex("-+")
private val COMBINING = Regex("\\p{M}")

private fun legacyNormalizeForId(s: String?): String =
    s.orEmpty().lowercase().replace(LEGACY_NOT_ID, "-").replace(DASHES, "-").trim('-')

private fun isLetterOrNumber(c: Char): Boolean = c.isLetter() ||
    c.category == CharCategory.DECIMAL_DIGIT_NUMBER || c.category == CharCategory.LETTER_NUMBER ||
    c.category == CharCategory.OTHER_NUMBER

/**
 * Desktop's `normalizeForId` (`collection-id.js`): the ASCII form while the name is
 * Latin, else its own letters kept. Desktop applies NFKC to a non-Latin name first;
 * Kotlin common has no NFKC, so full-width forms stay as written here (an id only
 * this device reads).
 */
internal fun normalizeForId(s: String?): String {
    val folded = nfkd(s.orEmpty()).replace(COMBINING, "")
    val legacy = legacyNormalizeForId(s)
    val nonLatin = folded.any { it.code > 0x7F && isLetterOrNumber(it) }
    if (!nonLatin && (legacy.isNotEmpty() || folded.none(::isLetterOrNumber))) return legacy
    val sb = StringBuilder()
    var dash = false
    for (c in s.orEmpty().lowercase()) {
        if (isLetterOrNumber(c) || c.category.code.startsWith("M")) { sb.append(c); dash = false }
        else if (!dash) { sb.append('-'); dash = true }
    }
    return sb.toString().trim('-')
}

/** Desktop's `generateTrackId`. */
internal fun generateTrackId(artist: String?, title: String?, album: String?): String =
    "${normalizeForId(artist?.ifEmpty { null } ?: "unknown")}-" +
        "${normalizeForId(title?.ifEmpty { null } ?: "untitled")}-" +
        normalizeForId(album?.ifEmpty { null } ?: "noalbum")

/** Desktop's three-part `trackSlug`. */
internal fun trackSlug3(artist: String?, title: String?, album: String?): String =
    "${slug(artist)}-${slug(title)}-${slug(album)}"

/** The id for an imported row: [generateTrackId] while both names leave something, else [trackSlug3]. */
fun loveRowId(love: Love): String =
    if (normalizeForId(love.artist).isNotEmpty() && normalizeForId(love.title).isNotEmpty()) {
        generateTrackId(love.artist, love.title, love.album)
    } else {
        trackSlug3(love.artist, love.title, love.album)
    }

// ── Tombstones ───────────────────────────────────────────────────────────────

/** Tombstones as the store holds them: bucket → external id → when removed. */
typealias TombstoneSnapshot = Map<String, Map<String, Tombstone>>

/**
 * What a removal of [track] writes for the import: its name key, the recording
 * MBID on the row, and the one a push stored on its mark ([markEntry]).
 */
fun loveRemovalTombstones(track: Track, markEntry: Map<String, LoveMark>?): List<TombstoneEntry> {
    val out = linkedSetOf<TombstoneEntry>()
    loveNameKey(track)?.let { out += TombstoneEntry(LOVE_IMPORT_BUCKET, it) }
    track.recordingMbid?.takeIf { isLoveMbid(it) }?.let { out += TombstoneEntry(MBID_TOMBSTONE_BUCKET, it) }
    markedMbid(markEntry)?.let { out += TombstoneEntry(MBID_TOMBSTONE_BUCKET, it) }
    return out.toList()
}

/**
 * The newest removal recorded for [love] (name key or recording MBID), or null
 * when no entry exists at all.
 */
fun loveTombstoneAt(tombstones: TombstoneSnapshot?, love: Love): Long? {
    if (tombstones == null) return null
    fun read(bucket: String, id: String?): Long? = id?.let { tombstones[bucket]?.get(it)?.removedAt }
    val name = read(LOVE_IMPORT_BUCKET, loveNameKey(love.artist, love.title))
    val mbid = read(MBID_TOMBSTONE_BUCKET, love.mbid?.takeIf { isLoveMbid(it) })
    if (name == null && mbid == null) return null
    return maxOf(name ?: 0L, mbid ?: 0L)
}

/** Is [love] blocked by a removal? A love newer than the removal (plus the grace) gets through. */
fun isLoveTombstoned(tombstones: TombstoneSnapshot?, love: Love): Boolean {
    val removedAt = loveTombstoneAt(tombstones, love) ?: return false
    val lovedAtMs = (love.lovedAt ?: 0L) * 1000L
    return lovedAtMs <= removedAt + LOVE_TOMBSTONE_GRACE_MS
}

/**
 * A removal from before tombstones existed: a push mark whose row is gone from the
 * collection. Exact ids only (an id's album part is free text, so a prefix match
 * would block other songs). Use only where [loveTombstoneAt] finds no entry.
 */
fun isOrphanedLovePush(orphanIds: Set<String>, rowId: String): Boolean = rowId in orphanIds

// ── The plan ─────────────────────────────────────────────────────────────────

/** What an import adds: new rows, the collection rows it matched, and what was dropped. */
data class LoveImportPlan(
    val add: List<Track>,
    val matchedIds: List<String>,
    val tombstoned: Int,
    val merged: Int,
)

private fun rowMbids(row: Track, markMbids: Map<String, String>): List<String> =
    listOfNotNull(row.recordingMbid, markMbids[row.id]).filter { isLoveMbid(it) }

/** Recording MBID → row, over [rows] and the MBIDs their marks stored. */
fun rowMbidIndex(rows: List<Track>, markMbids: Map<String, String> = emptyMap()): Map<String, Track> {
    val byMbid = LinkedHashMap<String, Track>()
    for (row in rows) for (m in rowMbids(row, markMbids)) byMbid.getOrPut(m.lowercase()) { row }
    return byMbid
}

/**
 * Plan an import of [loves] against the collection's [rows]: match by recording
 * MBID (a row's own, or the one its push mark stored, [markMbids]) then by name;
 * add the rest as rows dated when they were loved. Two loves of one track in a
 * batch add one row with the earlier date. Loves still waiting for a name lookup
 * are ignored here. A new row whose id another song already has takes the
 * [trackSlug3] id instead.
 */
fun planLoveImport(
    loves: List<Love>,
    rows: List<Track>,
    tombstones: TombstoneSnapshot?,
    markMbids: Map<String, String> = emptyMap(),
    nowMs: Long,
): LoveImportPlan {
    val byMbid = rowMbidIndex(rows, markMbids)
    val byName = HashMap<String, Track>()
    val byId = HashMap<String, Track>()
    for (row in rows) {
        loveNameKey(row)?.let { byName.getOrPut(it) { row } }
        if (row.id.isNotEmpty()) byId.getOrPut(row.id) { row }
    }

    val add = LinkedHashMap<String, Track>()
    val addedByMbid = HashMap<String, String>()
    val addedByName = HashMap<String, String>()
    val matched = mutableListOf<String>()
    var tombstoned = 0
    var merged = 0

    for (love in loves) {
        if (love.needsLookup) continue
        if (isLoveTombstoned(tombstones, love)) { tombstoned++; continue }
        val addedAt = love.lovedAt?.let { it * 1000L } ?: nowMs
        val nameKey = loveNameKey(love.artist, love.title)
        val mbid = love.mbid?.takeIf { isLoveMbid(it) }?.lowercase()
        val batchId = mbid?.let { addedByMbid[it] } ?: nameKey?.let { addedByName[it] }
        if (batchId != null) {
            val row = add.getValue(batchId)
            if (addedAt < row.addedAt) add[batchId] = row.copy(addedAt = addedAt)
            merged++
            continue
        }
        val hit = mbid?.let { byMbid[it] } ?: nameKey?.let { byName[it] }
        if (hit != null) { matched += hit.id; continue }
        var rowId = loveRowId(love)
        val owner = add[rowId] ?: byId[rowId]
        if (owner != null && loveNameKey(owner) != nameKey) rowId = trackSlug3(love.artist, love.title, love.album)
        add[rowId] = Track(
            id = rowId,
            title = love.title,
            artist = love.artist,
            album = love.album.ifEmpty { null },
            addedAt = addedAt,
            recordingMbid = love.mbid?.takeIf { isLoveMbid(it) },
            inCollection = true,
        )
        mbid?.let { addedByMbid[it] = rowId }
        nameKey?.let { addedByName[it] = rowId }
    }
    return LoveImportPlan(add.values.toList(), matched, tombstoned, merged)
}

// ── The page walk ────────────────────────────────────────────────────────────

/** What a walk read: [complete] only when it reached the end (or the cursor) without failing. */
data class LoveWalk(
    val loves: List<Love>,
    val skipped: Int,
    val needsLookup: Int,
    val complete: Boolean,
    val error: String?,
    val capped: Boolean,
    val total: Int,
)

/** A failure no retry heals: a missing sign-in or a wrong username. */
private val PERMANENT = Regex("not connected|user not found", RegexOption.IGNORE_CASE)

/**
 * Walk a service's pages newest first until [cursor] (seconds) is passed. Loves
 * equal to the cursor are kept (the overlap is absorbed by dedupe); a love with
 * no date can't be ordered and is kept. A failed page is retried after each of
 * [retryDelaysMs]; once those are spent the walk stops WITHOUT throwing, with
 * what it read, so the caller can commit it and hold the cursor.
 */
suspend fun collectLoves(
    fetchPage: suspend (pageCursor: String?) -> LovedPage,
    cursor: Long = 0,
    pageSize: Int = 200,
    onProgress: (seen: Int, total: Int) -> Unit = { _, _ -> },
    retryDelaysMs: List<Long> = listOf(2000, 4000),
    pageGapMs: Long = 300,
    maxPages: Int = 500,
): LoveWalk {
    val loves = mutableListOf<Love>()
    var skipped = 0
    var needsLookup = 0
    var seen = 0
    var total = 0
    var page = 1
    var pageCursor: String? = null
    while (true) {
        val parsed: LovedPage = try {
            fetchWithRetries(retryDelaysMs) { fetchPage(pageCursor) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return LoveWalk(loves, skipped, needsLookup, false, e.message ?: e.toString(), false, total)
        }
        if (page == 1 && parsed.total > 0) total = parsed.total
        seen += parsed.returned
        skipped += parsed.skipped
        onProgress(seen, if (total > 0) total else seen)

        val cut = if (cursor > 0) parsed.loves.indexOfFirst { it.lovedAt != null && it.lovedAt < cursor } else -1
        val pageLoves = if (cut == -1) parsed.loves else parsed.loves.subList(0, cut)
        needsLookup += pageLoves.count { it.needsLookup }
        loves += pageLoves

        val lastPage = cut != -1 || parsed.returned == 0 ||
            (parsed.total > 0 && seen >= parsed.total) ||
            (parsed.totalPages != null && page >= parsed.totalPages) ||
            parsed.next == null || page >= maxPages
        if (lastPage) {
            val moreRemained = if (parsed.total > 0) seen < parsed.total else parsed.returned >= pageSize
            return LoveWalk(loves, skipped, needsLookup, true, null, page >= maxPages && moreRemained, total)
        }
        page++
        pageCursor = parsed.next
        if (pageGapMs > 0) delay(pageGapMs)
    }
}

private suspend fun fetchWithRetries(retryDelaysMs: List<Long>, fetch: suspend () -> LovedPage): LovedPage {
    var attempt = 0
    while (true) {
        try {
            return fetch()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (attempt >= retryDelaysMs.size || PERMANENT.containsMatchIn(e.message.orEmpty())) throw e
            delay(retryDelaysMs[attempt])
            attempt++
        }
    }
}

// ── The cursor and the marks ─────────────────────────────────────────────────

/** The next cursor: only a complete walk moves it, and never backwards. */
fun nextLoveCursor(previous: Long, loves: List<Love>, complete: Boolean): Long {
    if (!complete) return previous
    return maxOf(previous, loves.maxOfOrNull { it.lovedAt ?: 0L } ?: 0L)
}

/**
 * [marks] with [trackIds] marked as pushed to [service] (one write for a batch).
 * A re-mark keeps the MBID an earlier push stored.
 */
fun withLovesPushed(
    marks: Map<String, Map<String, LoveMark>>,
    trackIds: Collection<String>,
    service: String,
    now: Long,
): Map<String, Map<String, LoveMark>> {
    val next = marks.toMutableMap()
    for (id in trackIds) {
        if (id.isEmpty()) continue
        val prev = next[id]?.get(service)
        next[id] = (next[id] ?: emptyMap()) + (service to LoveMark(now, prev?.mbid?.takeIf { isLoveMbid(it) }))
    }
    return next
}

/** Reads a mark as either shape desktop and older builds stored: a number, or `{ at, mbid }`. */
fun loveMarkOf(element: JsonElement): LoveMark? = when (element) {
    is JsonPrimitive -> element.longOrNull?.let { LoveMark(it) } ?: element.doubleOrNull?.let { LoveMark(it.toLong()) }
    is JsonObject -> {
        val at = (element["at"] as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }
        at?.let { LoveMark(it, element["mbid"].str()?.takeIf { m -> isLoveMbid(m) }) }
    }
    else -> null
}

/** A mark as stored: a plain timestamp, or `{ at, mbid }` when it carries an MBID (desktop's shape). */
fun loveMarkJson(mark: LoveMark): JsonElement =
    if (mark.mbid != null) JsonObject(mapOf("at" to JsonPrimitive(mark.at), "mbid" to JsonPrimitive(mark.mbid)))
    else JsonPrimitive(mark.at)
