package com.parachord.shared.sync

/**
 * Which copy of a playlist is the original (parachord#1707). A port of
 * desktop's `sync-engine/playlist-source-rule.js`; both run desktop's shared
 * cases (`tests/fixtures/playlist-source-rule-cases.json`, copied to
 * `commonTest/fixtures`), so change both together, desktop first.
 *
 * Each client keeps its own links (which service a playlist comes from, which
 * it's copied to), and those never leave the device. Two clients that meet the
 * same playlist on two services must still agree which one is the source, or
 * each reads the other's pushes as remote edits (parachord#1705: desktop held a
 * playlist as Spotify's while mobile held its Apple Music copy as the source).
 * So the answer comes only from what every client can see on the services:
 *
 *  1. A playlist carrying Parachord's marker is a copy of the playlist the
 *     marker names ([markerLine] writes it into a copy's description when a
 *     client creates one).
 *  2. A playlist you don't own is the source: no Parachord client can have
 *     created it, so a same-name playlist you own elsewhere is its copy.
 *  3. You own both: the providers' [ProviderFeatures.sourceRank] decides (lower
 *     wins; Spotify 1, Apple Music 2, ListenBrainz 3). Arbitrary, but every
 *     client gets the same answer whatever order it synced in.
 *
 * Pure: no store, no network, no provider names. Nothing calls it yet; the pull,
 * the marker on create and the repair come next (parachord-mobile#884).
 */
object PlaylistSourceRule {

    const val MARKER_PREFIX = "Synced by Parachord from "
    private const val MARKER_SEPARATOR = " · "

    /** The marker a description carries: the source's service name and its public link, if it has one. */
    data class Marker(val serviceName: String, val link: String?)

    /** What a marker names, resolved by the caller (the plug-in registry) to a provider and, with a link, a playlist. */
    data class MarkedFrom(val providerId: String, val externalId: String?)

    /**
     * One playlist on one service.
     * @property isOwnedByUser false only when someone else owns it; null (unknown) counts as yours.
     * @property rank the provider's [ProviderFeatures.sourceRank] (lower wins); null comes after every rank.
     */
    data class Candidate(
        val providerId: String,
        val externalId: String,
        val isOwnedByUser: Boolean? = null,
        val rank: Int? = null,
        val markedFrom: MarkedFrom? = null,
    )

    enum class Reason(val wire: String) { ONLY("only"), MARKER("marker"), NOT_OWNED("not-owned"), ORDER("order") }

    /**
     * The answer: the [source]; the [copies] (the rest you own); and the
     * [others], playlists someone else owns that aren't the source, never a copy
     * (Parachord can't have made them). Both lists in rank order.
     */
    data class Pick(
        val source: Candidate,
        val copies: List<Candidate>,
        val others: List<Candidate>,
        val reason: Reason,
    )

    /**
     * The marker line for a copy: "Synced by Parachord from <Service> · <link>".
     * [serviceName] is the source plug-in's manifest name; [link] its public link,
     * left out when it has none (an Apple Music library playlist).
     */
    fun markerLine(serviceName: String, link: String?): String {
        val name = serviceName.trim()
        require(name.isNotEmpty()) { "markerLine needs the source service name" }
        val url = link?.trim().orEmpty()
        return if (url.isNotEmpty()) "$MARKER_PREFIX$name$MARKER_SEPARATOR$url" else "$MARKER_PREFIX$name"
    }

    /** The marker a description carries, or null. Reads the last one, after undoing a service's HTML escaping. */
    fun parseMarker(description: String?): Marker? {
        if (description.isNullOrEmpty()) return null
        val text = decodeEntities(description)
        val at = text.lastIndexOf(MARKER_PREFIX)
        if (at < 0) return null
        val rest = text.substring(at + MARKER_PREFIX.length).trim()
        if (rest.isEmpty()) return null
        val sep = rest.indexOf(MARKER_SEPARATOR.trim())
        val serviceName = (if (sep < 0) rest else rest.substring(0, sep)).trim()
        val tail = if (sep < 0) "" else rest.substring(sep + 1).trim()
        val link = tail.takeIf { LINK.matches(it) }
        if (serviceName.isEmpty()) return null
        return Marker(serviceName, link)
    }

    /** The description without its marker, for showing a copy's description. */
    fun withoutMarker(description: String?): String {
        if (description == null) return ""
        val text = decodeEntities(description)
        val at = text.lastIndexOf(MARKER_PREFIX)
        return (if (at < 0) text else text.substring(0, at)).trim()
    }

    /**
     * A copy's description: its own text, then the marker, replacing a marker it
     * already had. With [maxLength] (Spotify allows 300), the text is shortened
     * with "…" so the marker always fits whole.
     */
    fun withMarker(description: String?, marker: String, maxLength: Int? = null): String {
        var own = withoutMarker(description)
        if (maxLength != null && maxLength > 0) {
            if (marker.length >= maxLength) return marker.substring(0, maxLength)
            val room = maxLength - marker.length - 1 // the space between
            if (own.length > room) own = if (room > 1) "${own.substring(0, room - 1).trimEnd()}…" else ""
        }
        return if (own.isNotEmpty()) "$own $marker" else marker
    }

    /** The key two services' copies of one playlist share by name: trimmed and lowercased. */
    fun playlistNameKey(name: String?): String = name?.trim()?.lowercase().orEmpty()

    /** Given the playlists that are one playlist on different services, which is the source. Null for none. */
    fun pickPlaylistSource(candidates: List<Candidate>): Pick? {
        val all = candidates.filter { it.providerId.isNotEmpty() && it.externalId.isNotEmpty() }
        if (all.isEmpty()) return null
        fun result(source: Candidate, reason: Reason) = Pick(
            source = source,
            copies = all.filter { it !== source && it.isOwnedByUser != false }.sortedWith(BY_RANK),
            others = all.filter { it !== source && it.isOwnedByUser == false }.sortedWith(BY_RANK),
            reason = reason,
        )
        if (all.size == 1) return result(all[0], Reason.ONLY)

        // 1. A marked playlist you own is a copy of the one its marker names, when
        //    that one is here. If every playlist is marked (copies of copies, or a
        //    marker pointing round in a circle), the markers decide nothing.
        fun names(c: Candidate): Boolean {
            val from = c.markedFrom ?: return false
            return all.any { o ->
                o !== c && o.providerId == from.providerId &&
                    (from.externalId.isNullOrEmpty() || o.externalId == from.externalId)
            }
        }
        val marked = all.filter { c ->
            !c.markedFrom?.providerId.isNullOrEmpty() && c.isOwnedByUser != false && names(c)
        }
        var pool = all.filter { c -> marked.none { it === c } }
        if (pool.isEmpty()) pool = all else if (pool.size == 1) return result(pool[0], Reason.MARKER)

        // 2. Someone else's playlist is the source.
        val notOwned = pool.filter { it.isOwnedByUser == false }.sortedWith(BY_RANK)
        if (notOwned.isNotEmpty()) return result(notOwned[0], Reason.NOT_OWNED)

        // 3. You own them all: the service order.
        return result(pool.sortedWith(BY_RANK)[0], Reason.ORDER)
    }

    private val BY_RANK = compareBy<Candidate>({ it.rank ?: Int.MAX_VALUE }, { it.providerId }, { it.externalId })

    private val LINK = Regex("^https?://\\S+$", RegexOption.IGNORE_CASE)

    // What a service may have done to the marker's characters on the way back:
    // Spotify returns descriptions HTML-escaped ("&#x2F;" for "/").
    private val ENTITY = Regex("&(#[xX][0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);")
    private val NAMED = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ", "middot" to "·",
    )

    private fun decodeEntities(text: String): String = ENTITY.replace(text) { m ->
        val code = m.groupValues[1]
        if (code[0] == '#') {
            val n = if (code.length > 1 && (code[1] == 'x' || code[1] == 'X')) {
                code.substring(2).toIntOrNull(16)
            } else {
                code.substring(1).toIntOrNull()
            }
            codePointString(n) ?: m.value
        } else {
            NAMED[code.lowercase()] ?: m.value
        }
    }

    /**
     * The character for code point [n], or null (keep the entity as written). JS's
     * `String.fromCodePoint` throws past U+10FFFF; keeping the text is safer here.
     */
    private fun codePointString(n: Int?): String? {
        if (n == null || n <= 0 || n > 0x10FFFF) return null
        if (n < 0x10000) return n.toChar().toString()
        val v = n - 0x10000
        return charArrayOf((0xD800 + (v shr 10)).toChar(), (0xDC00 + (v and 0x3FF)).toChar()).concatToString()
    }
}
