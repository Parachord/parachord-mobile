package com.parachord.shared.metadata

import com.parachord.shared.api.MbArtist
import com.parachord.shared.api.MbRelease
import com.parachord.shared.api.MbReleaseGroup
import com.parachord.shared.api.MbReleaseGroupEntry
import com.parachord.shared.api.MusicBrainzClient
import com.parachord.shared.api.orderReleaseSearchHits
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * MusicBrainz metadata provider.
 *
 * Free, no auth needed. Primary source for MBIDs and structured
 * metadata (discography, tracklists). Highest priority — tried first
 * because it's always available.
 *
 * Carries an in-memory artist-search cache with in-flight deduplication.
 * MusicBrainz rate limits at 1 req/s, so when multiple providers
 * (this one, [WikipediaProvider]) resolve the same artist concurrently
 * the deduplication saves seconds on artist-page loads. The cache
 * lives for the JVM-process / app-process lifetime — there's no
 * eviction; the artist-id space is small enough that unbounded growth
 * doesn't matter in practice.
 */
class MusicBrainzProvider(
    private val api: MusicBrainzClient,
) : MetadataProvider {

    /**
     * In-memory artist-search cache with in-flight deduplication.
     * Mutex-guarded `MutableMap` rather than a `ConcurrentHashMap` so
     * the class compiles on KMP common — no `java.util.concurrent` in
     * shared code. Lock scope is tiny (only the put-or-get window),
     * so contention is negligible compared to the network call itself.
     */
    private val cacheMutex = Mutex()
    private val artistSearchCache = mutableMapOf<String, CompletableDeferred<MbArtist?>>()

    /**
     * Resolve an artist name to their MusicBrainz artist record, with caching.
     * Safe to call concurrently — duplicate in-flight requests are coalesced.
     *
     * Only an ANSWER is cached (an artist, or null for "MusicBrainz has no such
     * artist"). A failed request (503/429 throttle, network) throws to every
     * waiter and is dropped from the cache, so the next call asks again. It used
     * to be cached as null, which left that artist's discography and bio blank
     * until the app restarted.
     */
    suspend fun resolveArtist(artistName: String): MbArtist? {
        val key = artistName.lowercase().trim()

        // Acquire-or-create the in-flight deferred under the lock; resolve
        // outside the lock so a slow network call never blocks the cache.
        val (deferred, isOwner) = cacheMutex.withLock {
            val existing = artistSearchCache[key]
            if (existing != null) {
                existing to false
            } else {
                val fresh = CompletableDeferred<MbArtist?>()
                artistSearchCache[key] = fresh
                fresh to true
            }
        }

        if (!isOwner) return deferred.await()

        return try {
            val result = api.searchArtists(artistName, limit = 1).artists.firstOrNull()
            deferred.complete(result)
            result
        } catch (e: Exception) {
            cacheMutex.withLock { if (artistSearchCache[key] === deferred) artistSearchCache.remove(key) }
            deferred.completeExceptionally(e)
            throw e
        }
    }

    /**
     * Answers [resolveArtist] for [artistName] with [mbid] without a search, so
     * the artist page's discography, bio and Wikipedia lookups all skip it
     * (#478, desktop parachord#1188). The record has no tags; the bio's tags
     * then come from Last.fm. Replaces a cached search answer naming a
     * different artist: the caller's id says which one is meant.
     */
    override suspend fun useArtistMbid(artistName: String, mbid: String) {
        val key = artistName.lowercase().trim()
        cacheMutex.withLock {
            val existing = artistSearchCache[key]
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            if (existing != null && existing.isCompleted &&
                existing.getCompletionExceptionOrNull() == null && existing.getCompleted()?.id == mbid
            ) return
            artistSearchCache[key] = CompletableDeferred(MbArtist(id = mbid, name = artistName))
        }
    }

    /**
     * The release group or release each album seen in a discography or a search
     * stands for, so opening it costs one request instead of a search plus a
     * lookup (#1199 / #1202 on desktop). Keyed by [albumKey]; the oldest
     * entries go past [ALBUM_HINT_LIMIT].
     */
    private class AlbumHint(
        val releaseGroupId: String?,
        val releaseId: String?,
        val releaseType: String?,
        /** The group of [releaseId], kept for a save only (it doesn't change which lookup opens the album). */
        val groupOfRelease: String? = null,
    )
    private val albumHints = LinkedHashMap<String, AlbumHint>()

    private suspend fun rememberAlbums(hints: List<Pair<String, AlbumHint>>) = cacheMutex.withLock {
        for ((key, hint) in hints) {
            // A release group (from a discography) beats a release (from a search).
            if (hint.releaseGroupId == null && albumHints[key]?.releaseGroupId != null) continue
            albumHints.remove(key)
            albumHints[key] = hint
        }
        while (albumHints.size > ALBUM_HINT_LIMIT) albumHints.remove(albumHints.keys.first())
    }

    /**
     * Release groups another screen already knows (Fresh Drops' releases,
     * with their type), so their album page opens that group, as desktop
     * opens a Fresh Drops card by its release group, instead of searching.
     */
    suspend fun rememberReleaseGroups(groups: List<KnownReleaseGroup>) =
        rememberAlbums(groups.map { albumKey(it.artist, it.title) to AlbumHint(it.releaseGroupId, null, it.releaseType) })

    /** The release type a discography, search or [rememberReleaseGroups] gave this album, if any. */
    suspend fun knownReleaseType(albumTitle: String, artistName: String): String? =
        cacheMutex.withLock { albumHints[albumKey(artistName, albumTitle)]?.releaseType }

    override val name = "musicbrainz"
    override val priority = 0

    override suspend fun isAvailable(): Boolean = true

    override suspend fun searchTracks(query: String, limit: Int): List<TrackSearchResult> =
        try {
            api.searchRecordings(query, limit).recordings.map { rec ->
                val release = rec.releases.firstOrNull()
                TrackSearchResult(
                    title = rec.title,
                    artist = rec.artistName,
                    album = rec.albumTitle,
                    duration = rec.length,
                    mbid = rec.id,
                    provider = name,
                    score = rec.score,
                    artistMbid = rec.artistCredit.firstOrNull()?.artist?.id,
                    // Its album's cover, if one was uploaded (desktop fetchCoverArtByIds).
                    artworkCandidates = listOfNotNull(
                        release?.releaseGroup?.id?.let(::releaseGroupArtUrl),
                        release?.id?.let(::coverArtUrl),
                    ),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }

    override suspend fun searchAlbums(query: String, limit: Int): List<AlbumSearchResult> =
        try {
            val releases = api.searchReleases(query, limit).releases
            // The best-scored release per album, first seen wins.
            rememberAlbums(
                releases.distinctBy { albumKey(it.artistName, it.title) }.map {
                    albumKey(it.artistName, it.title) to AlbumHint(null, it.id, normalizeReleaseType(it.releaseGroup), it.releaseGroup?.id)
                },
            )
            releases.map { rel ->
                // The release group's cover first: any edition's upload counts,
                // where this one release often has none (desktop uses the group).
                val groupArt = rel.releaseGroup?.id?.let(::releaseGroupArtUrl)
                AlbumSearchResult(
                    title = rel.title,
                    artist = rel.artistName,
                    artworkUrl = groupArt ?: coverArtUrl(rel.id),
                    artworkCandidates = if (groupArt != null) listOf(coverArtUrl(rel.id)) else emptyList(),
                    year = rel.year,
                    trackCount = rel.trackCount,
                    mbid = rel.id,
                    releaseType = normalizeReleaseType(rel.releaseGroup),
                    provider = name,
                    score = rel.score,
                    releaseGroupMbid = rel.releaseGroup?.id,
                )
            }
        } catch (_: Exception) {
            emptyList()
        }

    override suspend fun searchArtists(query: String, limit: Int): List<ArtistInfo> =
        try {
            api.searchArtists(query, limit).artists.map { a ->
                ArtistInfo(
                    name = a.name,
                    mbid = a.id,
                    tags = a.tags.sortedByDescending { it.count }.take(5).map { it.name },
                    provider = name,
                    score = a.score,
                )
            }
        } catch (_: Exception) {
            emptyList()
        }

    override suspend fun getArtistInfo(artistName: String): ArtistInfo? =
        try {
            val a = resolveArtist(artistName) ?: return null
            ArtistInfo(
                name = a.name,
                mbid = a.id,
                tags = a.tags.sortedByDescending { it.count }.take(5).map { it.name },
                provider = name,
            )
        } catch (_: Exception) {
            null
        }

    /**
     * An album's track list. One request when a discography or search has shown
     * this album (desktop `fetchReleaseGroupDetails`, parachord#1199): the
     * release group's edition [MusicBrainzClient.albumReleaseOfGroup] picks
     * (#560), with its tracks, or the release itself.
     * Otherwise a search for the release ([RELEASE_SEARCH_HITS] hits, the top
     * hit's album picked among them by [orderReleaseSearchHits]), then its lookup;
     * a joint credit the search doesn't find is searched again by its names
     * ([jointCreditHits]).
     */
    override suspend fun getAlbumTracks(albumTitle: String, artistName: String): AlbumDetail? {
        return try {
            val hint = cacheMutex.withLock { albumHints[albumKey(artistName, albumTitle)] }
            val fromGroup = hint?.releaseGroupId?.let { id ->
                api.albumReleaseOfGroup(id)
            }
            val releaseType: String?
            // The release group, when the hint or the search hit says (#1043): a
            // save from the album page keeps it (SavedRowFields).
            var releaseGroupId: String? = hint?.releaseGroupId ?: hint?.groupOfRelease
            val releaseId = hint?.releaseId
            val detail = if (fromGroup != null) {
                releaseType = hint?.releaseType
                fromGroup
            } else if (releaseId != null) {
                releaseType = hint?.releaseType
                api.getRelease(releaseId)
            } else {
                // Search for the release, then open the top hit's album as the
                // release-group path would (#833): the top hit itself can be an
                // empty placeholder edition.
                val query = "release:\"$albumTitle\" AND artist:\"$artistName\""
                val hits = api.searchReleases(query, limit = RELEASE_SEARCH_HITS).releases
                    .ifEmpty { jointCreditHits(albumTitle, artistName) }
                val release = orderReleaseSearchHits(hits).firstOrNull() ?: return null
                releaseType = normalizeReleaseType(release.releaseGroup)
                releaseGroupId = release.releaseGroup?.id
                // Look up the release with recordings included
                api.getRelease(release.id)
            }
            val tracks = detail.media.flatMap { it.tracks }
            if (tracks.isEmpty()) return null

            val artwork = coverArtUrl(detail.id)

            AlbumDetail(
                title = detail.title,
                artist = detail.artistName,
                artworkUrl = artwork,
                year = detail.year,
                releaseType = releaseType,
                releaseGroupMbid = releaseGroupId,
                tracks = tracks.map { t ->
                    TrackSearchResult(
                        title = t.recording?.title ?: t.title,
                        artist = t.artistName.ifBlank { detail.artistName },
                        album = detail.title,
                        duration = t.length ?: t.recording?.length,
                        artworkUrl = artwork,
                        mbid = t.recording?.id ?: t.id,
                        provider = name,
                    )
                },
                provider = name,
            )
        } catch (e: Exception) {
            // Rethrow rather than answer null: MetadataService treats a provider
            // that threw as "didn't answer" and won't cache a tracklist built
            // without it (a null here would read as "no such album").
            throw e
        }
    }

    /**
     * The search again with each name of a joint credit on its own, when the
     * whole credit found nothing (#843): MusicBrainz joins a credit its own way
     * ("Jay‐Z & Kanye West"), and services (and our own rows) write "A, B", a
     * phrase it doesn't have. Asked second because an act's own name can carry
     * a separator ("Tyler, The Creator"). Only hits credited to the same act
     * are kept. Nothing is asked for a single name.
     */
    private suspend fun jointCreditHits(albumTitle: String, artistName: String): List<MbRelease> {
        val names = AlbumCatalog.creditedArtists(artistName)
        if (names.size < 2) return emptyList()
        val query = names.joinToString(" AND ", prefix = "release:\"${quoted(albumTitle)}\" AND ") { "artist:\"${quoted(it)}\"" }
        return api.searchReleases(query, limit = RELEASE_SEARCH_HITS).releases
            .filter { AlbumCatalog.creditMatches(artistName, it.artistName) }
    }

    /**
     * Get an artist's discography via MusicBrainz release-groups (not releases).
     *
     * Release-groups are deduplicated (one entry per album, not per pressing/country).
     * Steps: 1) search artist to get MBID, 2) browse release-groups by MBID.
     */
    // NOTE: deliberately does NOT swallow exceptions. A "not found" artist returns
    // an empty list (genuine empty), but a real API failure (network / 429 / 5xx)
    // PROPAGATES so MetadataService can distinguish "no discography" from "couldn't
    // load discography" and surface a friendly error instead of an empty state.
    override suspend fun getArtistAlbums(artistName: String, limit: Int): List<AlbumSearchResult> {
            val artistMbid = resolveArtistMbid(artistName) ?: return emptyList()
            val response = api.browseReleaseGroups(artistId = artistMbid, limit = limit)
            val artistLower = artistName.lowercase()
            val albums = response.releaseGroups
                // Filter out releases where the artist credit doesn't match
                // (e.g. "Various Artists" compilations the artist merely appears on)
                .filter { rg ->
                    val creditLower = rg.artistName.lowercase()
                    creditLower == artistLower ||
                        creditLower.contains(artistLower) ||
                        artistLower.contains(creditLower)
                }
                // Filter out DJ-mixes, remixes, etc.
                .filter { rg ->
                    val secondaryLower = rg.secondaryTypes.map { it.lowercase() }
                    "dj-mix" !in secondaryLower &&
                        "remix" !in secondaryLower &&
                        "mixtape/street" !in secondaryLower
                }
                .map { rg ->
                    AlbumSearchResult(
                        title = rg.title,
                        artist = rg.artistName.ifBlank { artistName },
                        artworkUrl = releaseGroupArtUrl(rg.id),
                        year = rg.year,
                        mbid = rg.id,
                        // A discography row is a release group: say so where a
                        // save reads it (SavedRowFields.albumGroupOf).
                        releaseGroupMbid = rg.id,
                        releaseType = normalizeReleaseGroupEntry(rg),
                        secondaryTypes = rg.secondaryTypes,
                        provider = name,
                    )
                }
            rememberAlbums(albums.map { albumKey(it.artist, it.title) to AlbumHint(it.mbid, null, it.releaseType) })
            return albums
    }

    /** Resolve an artist name to their MusicBrainz MBID (uses cached search). */
    private suspend fun resolveArtistMbid(artistName: String): String? =
        resolveArtist(artistName)?.id

    companion object {
        /** Hits an album search asks for, so the top hit's album can be picked among them (desktop asks 25). */
        const val RELEASE_SEARCH_HITS = 25
        /** How many albums [albumHints] remembers. */
        private const val ALBUM_HINT_LIMIT = 1000

        /** Text inside a quoted search phrase. */
        private fun quoted(text: String) = text.replace("\\", "\\\\").replace("\"", "\\\"")

        private fun albumKey(artist: String, title: String) = "${artist.lowercase().trim()}\u0000${title.lowercase().trim()}"

        /** Cover Art Archive front cover URL for a release. */
        fun coverArtUrl(mbid: String): String =
            "https://coverartarchive.org/release/$mbid/front-250"

        /** Cover Art Archive front cover URL for a release-group. */
        fun releaseGroupArtUrl(mbid: String): String =
            "https://coverartarchive.org/release-group/$mbid/front-250"

        /**
         * Normalize MusicBrainz release-group types to our canonical types:
         * "album", "single", "ep", "live", "compilation".
         */
        fun normalizeReleaseType(rg: MbReleaseGroup?): String? {
            if (rg == null) return null
            val secondary = rg.secondaryTypes.firstOrNull()?.lowercase()
            if (secondary == "live") return "live"
            if (secondary == "compilation") return "compilation"
            return when (rg.primaryType?.lowercase()) {
                "album" -> "album"
                "single" -> "single"
                "ep" -> "ep"
                else -> rg.primaryType?.lowercase()
            }
        }

        /** Normalize a release-group entry (from browse API) to canonical type. */
        fun normalizeReleaseGroupEntry(rg: MbReleaseGroupEntry): String? {
            val secondary = rg.secondaryTypes.firstOrNull()?.lowercase()
            if (secondary == "live") return "live"
            if (secondary == "compilation") return "compilation"
            return when (rg.primaryType?.lowercase()) {
                "album" -> "album"
                "single" -> "single"
                "ep" -> "ep"
                else -> rg.primaryType?.lowercase()
            }
        }
    }
}

/** A release group known by its id and type, for [MusicBrainzProvider.rememberReleaseGroups]. */
data class KnownReleaseGroup(
    val title: String,
    val artist: String,
    val releaseGroupId: String,
    /** MusicBrainz's lowercase type ("album", "ep", "single"); null when not known. */
    val releaseType: String?,
)
