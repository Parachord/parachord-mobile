package com.parachord.shared.metadata

import com.parachord.shared.platform.Log
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Cascading metadata service that aggregates results from multiple providers.
 *
 * Mirrors the desktop app's cascading provider pattern:
 * 1. MusicBrainz (free, always available, MBIDs)
 * 2. Last.fm (images, bios, similar artists)
 * 3. Spotify (album art, preview URLs — only when signed in and its plug-in is on, #701)
 *
 * For search: results from all available providers are merged, deduplicated,
 * and sorted by provider priority.
 *
 * For artist lookup: providers cascade — each fills in missing fields from
 * the previous provider's result.
 *
 * @param providers All metadata providers, sorted by priority.
 * @param getDisabledProviders Returns the set of provider names the user has disabled.
 * @param enrichAlbumArtwork Optional callback to enrich Cover Art Archive URLs with iTunes artwork.
 */
/**
 * Thrown by [MetadataService.getArtistAlbums] when the discography came back
 * empty BECAUSE a provider failed (e.g. MusicBrainz 503/429/network), as opposed
 * to the artist genuinely having no releases. Lets the UI show a friendly
 * "couldn't load — try again" message instead of a bare empty state.
 */
class DiscographyUnavailableException(
    message: String = "Couldn't load discography",
) : Exception(message)

class MetadataService constructor(
    private val providers: List<MetadataProvider>,
    private val getDisabledProviders: suspend () -> Set<String>,
    private val enrichAlbumArtwork: (suspend (artistName: String, albums: List<AlbumSearchResult>) -> List<AlbumSearchResult>)? = null,
    // Optional persistent artist-name → image-URL cache (shared so the URL lookup
    // is memoized across sessions on every platform — previously an iOS-only
    // artist-images.json). Read/write the whole JSON-map blob; null = no caching
    // (Android keeps its ImageEnrichmentService/DB path).
    private val artistImageCacheRead: (suspend () -> String?)? = null,
    private val artistImageCacheWrite: (suspend (String) -> Unit)? = null,
    /**
     * Persisted album tracklists (desktop `cache_release_details`: 30 days, 400
     * entries) and artist discographies (desktop `cache_artist_data`: 30 days).
     * Without them every launch refetched both from MusicBrainz at 1 req/s.
     * Null = no caching. Only complete answers are stored — see [getAlbumTracks]
     * and [getArtistAlbums].
     */
    private val albumTracksCache: com.parachord.shared.cache.PersistentJsonCache<AlbumDetail>? = null,
    private val artistAlbumsCache: com.parachord.shared.cache.PersistentJsonCache<List<AlbumSearchResult>>? = null,
    /**
     * The plugins' album catalogs (#424): track lists when the providers can't
     * supply one, and extra album search results when MusicBrainz finds few.
     * Null = no catalog fallback.
     */
    private val albumCatalog: AlbumCatalogLoader? = null,
    /** Artist info found this session, shared by every caller (#429). */
    private val artistInfoCache: ArtistInfoCache = ArtistInfoCache(),
    /**
     * The artist-photo chain's plugin step (desktop parachord#1141): the ids of
     * the active resolvers declaring `capabilities.artistImage`, in priority
     * order, and a call to one's `searchArtistImage`. Null = no plugin step.
     */
    private val artistImageResolvers: (suspend () -> List<String>)? = null,
    private val pluginArtistImage: (suspend (resolverId: String, artistName: String) -> String?)? = null,
    /** Deezer's public artist search (no account), the chain's step after the plugins. */
    private val deezer: DeezerArtistSearch? = null,
    /** "No source has a photo of this artist", remembered [ArtistImageChain.MISS_TTL_MS]. */
    private val artistImageMisses: ArtistImageChain.MissCache = ArtistImageChain.MissCache(),
    /**
     * ListenBrainz popularity for MusicBrainz's track and album search rows
     * (#488, desktop parachord#1204), so originals rank above covers. Null =
     * rank without it.
     */
    private val searchPopularity: SearchPopularity? = null,
    /**
     * The music plug-ins whose "Use metadata from X" is off
     * (`metadata_off_resolvers`, #707, desktop parachord#1505): skipped for
     * album covers, artist photos, artist info and track lists. Search still
     * asks them, as on desktop.
     */
    private val getMetadataOff: suspend () -> Set<String> = { emptySet() },
) {

    private val artistImageMutex = Mutex()
    private var artistImageMap: MutableMap<String, String>? = null
    private val artistImageJson = Json { ignoreUnknownKeys = true }

    private companion object {
        const val TAG = "MetadataService"

        const val MUSICBRAINZ = "musicbrainz"

        /** Desktop: MusicBrainz finding fewer than this many albums adds catalog results. */
        const val CATALOG_SEARCH_BELOW = 3

        /** Max time any single provider may take inside the getArtistInfo merge
         *  before it's dropped (null) — keeps a slow/hung provider from stalling
         *  the whole awaitAll. Fast providers return in <1s; this only cuts hangs. */
        const val PROVIDER_TIMEOUT_MS = 8_000L
    }

    /** Search tracks across all available providers in parallel, merge and deduplicate. */
    suspend fun searchTracks(query: String, limit: Int = 20): List<TrackSearchResult> =
        searchTracksProgressively(query, limit).last()

    /**
     * [searchTracks], emitting the merged list each time a provider answers (#475,
     * desktop parachord#1186). Spotify and Last.fm answer in a few hundred ms;
     * MusicBrainz waits its turn in the 1 req/s gate, so its rows join seconds
     * later. Empty partial lists aren't emitted. The last emission always comes,
     * once every provider has answered, and is what [searchTracks] returns.
     */
    fun searchTracksProgressively(query: String, limit: Int = 20): Flow<List<TrackSearchResult>> =
        providerAnswers(
            { it.searchTracks(query, limit) },
            { t, score -> t.copy(score = t.score ?: score) },
            withPopularity = { rows -> searchPopularity?.tracks(rows) ?: rows },
        ).mapNotNull { answers ->
            deduplicateTracks(answers.results).take(limit).takeIf { it.isNotEmpty() || answers.complete }
        }

    /**
     * Search albums across all available providers in parallel, merge and
     * deduplicate. When MusicBrainz finds fewer than three albums (or fails), the
     * plugins' album catalogs are searched too (desktop parachord#1129), so a
     * MusicBrainz outage doesn't empty the results.
     */
    suspend fun searchAlbums(query: String, limit: Int = 10): List<AlbumSearchResult> =
        searchAlbumsProgressively(query, limit).last()

    /**
     * [searchAlbums], emitting as each provider answers (see
     * [searchTracksProgressively]). The catalog search, when MusicBrainz found
     * fewer than three albums, runs after every provider has answered and adds
     * the last emission.
     */
    fun searchAlbumsProgressively(query: String, limit: Int = 10): Flow<List<AlbumSearchResult>> = flow {
        providerAnswers(
            { it.searchAlbums(query, limit) },
            albumWithScore,
            withPopularity = { rows -> searchPopularity?.albums(rows) ?: rows },
        ).collect { answers ->
            val merged = deduplicateAlbums(answers.results).take(limit)
            if (!answers.complete) {
                if (merged.isNotEmpty()) emit(merged)
                return@collect
            }
            val mbFound = answers.byProvider.firstOrNull { it.first == MUSICBRAINZ }?.second?.size ?: 0
            if (albumCatalog == null || mbFound >= CATALOG_SEARCH_BELOW) {
                emit(merged)
                return@collect
            }
            if (merged.isNotEmpty()) emit(merged)
            val catalogResults = try { albumCatalog.search(query) } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                emptyList()
            }.rankScored(answers.byProvider.count { it.first != MUSICBRAINZ }, albumWithScore)
            emit(deduplicateAlbums(answers.results + catalogResults).take(limit))
        }
    }

    /**
     * Voice-fast album search: runs every available metadata album provider AND
     * the plugins' [albumCatalog] concurrently, each capped at [sourceWaitMs],
     * without gating behind MusicBrainz finding fewer than [CATALOG_SEARCH_BELOW]
     * albums. Deduplicates and ranks with [SearchRanking.rankAlbums], and
     * [albumCatalog] remembers its hits for the subsequent track-list load.
     */
    suspend fun searchAlbumsForVoice(
        query: String,
        limit: Int = 10,
        sourceWaitMs: Long = PROVIDER_TIMEOUT_MS,
    ): List<AlbumSearchResult> = coroutineScope {
        val active = availableProviders(forSearch = true)
        val nonMb = active.filter { it.name != MUSICBRAINZ }
        val providerJobs = active.map { provider ->
            async {
                val found = try {
                    withTimeoutOrNull(sourceWaitMs) { provider.searchAlbums(query, limit) } ?: emptyList()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
                if (provider.name == MUSICBRAINZ) found
                else found.rankScored(nonMb.indexOf(provider), albumWithScore)
            }
        }
        val catalogJob = albumCatalog?.let { catalog ->
            async {
                val found = try {
                    withTimeoutOrNull(sourceWaitMs) {
                        catalog.search(query, limitPerResolver = limit, timeoutMs = sourceWaitMs)
                    } ?: emptyList()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
                found.rankScored(nonMb.size, albumWithScore)
            }
        }
        val all = providerJobs.awaitAll().flatten() + catalogJob?.await().orEmpty()
        SearchRanking.rankAlbums(query, deduplicateAlbums(all)).take(limit)
    }

    private val albumWithScore: (AlbumSearchResult, Int) -> AlbumSearchResult =
        { a, score -> a.copy(score = a.score ?: score) }

    /** What the providers have answered so far, in provider order. */
    private class ProviderAnswers<T>(
        val byProvider: List<Pair<String, List<T>>>,
        val complete: Boolean,
    ) {
        val results: List<T> get() = byProvider.flatMap { it.second }
    }

    /** Gives each row without a score its [SearchRanking.rankScore] at [position]. */
    private fun <T> List<T>.rankScored(position: Int, withScore: (T, Int) -> T): List<T> =
        mapIndexed { rank, row -> withScore(row, SearchRanking.rankScore(rank, position)) }

    /**
     * Runs [search] on every available provider at once and emits after each
     * answer. A failed provider counts as an empty answer. Answers are kept in
     * provider order, not arrival order, so the final merge matches what one
     * `awaitAll` over the providers produced. Rows other than MusicBrainz's get
     * a rank score through [withScore] ([SearchRanking.rankScore]).
     * MusicBrainz's rows get [withPopularity] before they're emitted
     * ([SearchPopularity], capped at 800 ms; desktop waits for it too).
     */
    private fun <T> providerAnswers(
        search: suspend (MetadataProvider) -> List<T>,
        withScore: (T, Int) -> T,
        withPopularity: suspend (List<T>) -> List<T> = { it },
        /** Which providers to ask; the rest don't count. */
        asked: (MetadataProvider) -> Boolean = { true },
    ): Flow<ProviderAnswers<T>> = channelFlow {
        val active = availableProviders(forSearch = true).filter(asked)
        val others = active.filter { it.name != MUSICBRAINZ }
        if (active.isEmpty()) {
            send(ProviderAnswers(emptyList(), complete = true))
            return@channelFlow
        }
        val lock = Mutex()
        val answered = MutableList<List<T>?>(active.size) { null }
        active.forEachIndexed { i, provider ->
            launch {
                val found = try { search(provider) } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    emptyList()
                }
                // MusicBrainz scores its own results; the others score by rank.
                val result = if (provider.name == MUSICBRAINZ) withPopularity(found)
                else found.rankScored(others.indexOf(provider), withScore)
                lock.withLock {
                    answered[i] = result
                    val byProvider = active.indices.mapNotNull { j -> answered[j]?.let { active[j].name to it } }
                    send(ProviderAnswers(byProvider, complete = byProvider.size == active.size))
                }
            }
        }
    }

    /**
     * The album page's track list (#424): [getAlbumTracksProgressively], plus the
     * plugins' album catalogs.
     *
     * - A cached track list is the whole answer; the catalogs aren't asked.
     * - Otherwise the catalogs are asked at once, alongside the providers
     *   (#486, desktop parachord#1199). A catalog usually answers in well under
     *   a second, while MusicBrainz is 1 req/s and backs up behind everything
     *   else loading. The catalog's list shows if it lands first.
     * - The providers' lists always win. Any provider answer with tracks is
     *   shown, and replaces a catalog list already on screen, so MusicBrainz
     *   stays canonical for track identity and recording ids.
     * - Once a catalog list is showing, an empty provider answer doesn't blank it.
     *
     * A catalog list is never written to the tracklist cache — it carries
     * [AlbumDetail.catalogSource] for the "Track list from …" label instead.
     */
    fun getAlbumTracksWithCatalogFallback(albumTitle: String, artistName: String): Flow<AlbumDetail> = channelFlow {
        val knownType = knownReleaseType(albumTitle, artistName)
        fun typed(d: AlbumDetail): AlbumDetail = if (knownType != null) d.copy(releaseType = knownType) else d
        cachedAlbumTracks(albumTitle, artistName)?.let {
            send(typed(it))
            return@channelFlow
        }
        val catalog = albumCatalog
        val lock = Mutex()
        var providerHasTracks = false
        var catalogShown = false

        val catalogRace = launch {
            if (catalog == null) return@launch
            val found = try { catalog.load(artistName, albumTitle) } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                null
            } ?: return@launch
            val detail = AlbumCatalog.toAlbumDetail(found.album, found.resolverName, albumTitle, artistName)
            if (detail.tracks.isEmpty()) return@launch
            lock.withLock {
                if (!providerHasTracks) {
                    catalogShown = true
                    send(typed(detail))
                }
            }
        }
        getAlbumTracksProgressively(albumTitle, artistName).collect { detail ->
            lock.withLock {
                if (detail.tracks.isNotEmpty()) {
                    providerHasTracks = true
                    send(detail)
                } else if (!catalogShown) {
                    send(detail)
                }
            }
        }
        // A provider's list is showing: the catalog's can no longer be. Otherwise
        // the catalog is the only list left to wait for.
        if (lock.withLock { providerHasTracks }) catalogRace.cancel()
    }

    /**
     * An album's track list for an action that needs it now: Play, Queue, a
     * deep link, DJ chat (desktop `loadAlbumTrackList`, parachord#1202). The
     * providers ([getAlbumTracks]) race the plugins' album catalogs, and the
     * first list with tracks wins; the other side is cancelled.
     *
     * - A cached track list is the whole answer, with no race.
     * - There's no page to settle afterwards, so the track list doesn't have to
     *   be MusicBrainz's; each track is resolved on the user's services either
     *   way. A catalog list carries [AlbumDetail.catalogSource] and isn't cached.
     * - Null when neither side has a list.
     *
     * The album page keeps [getAlbumTracksWithCatalogFallback], where the
     * providers' list replaces a catalog list once it arrives.
     */
    suspend fun loadAlbumTrackList(albumTitle: String, artistName: String): AlbumDetail? {
        cachedAlbumTracks(albumTitle, artistName)?.let { return it }
        val catalog = albumCatalog ?: return getAlbumTracks(albumTitle, artistName)
        return coroutineScope {
            val answers = Channel<AlbumDetail?>(capacity = 2)
            val racers = listOf(
                launch {
                    answers.send(
                        try { getAlbumTracks(albumTitle, artistName) } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            null
                        },
                    )
                },
                launch {
                    val found = try { catalog.load(artistName, albumTitle) } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        null
                    }
                    answers.send(found?.let { AlbumCatalog.toAlbumDetail(it.album, it.resolverName, albumTitle, artistName) })
                },
            )
            var winner: AlbumDetail? = null
            for (i in racers.indices) {
                val answer = answers.receive()
                if (answer != null && answer.tracks.isNotEmpty()) {
                    winner = answer
                    break
                }
            }
            racers.forEach { it.cancel() }
            winner
        }
    }

    /** Search's artist search: MusicBrainz's, deduplicated (see [searchArtistsProgressively]). */
    suspend fun searchArtists(query: String, limit: Int = 10): List<ArtistInfo> =
        searchArtistsProgressively(query, limit).last()

    /**
     * [searchArtists], emitting as it answers. Only MusicBrainz is asked, as on
     * desktop (`performSearch`): the services have no artist search there, and
     * Last.fm's listed pages scrobblers made from bad tags ("Mazzy Star -
     * Topic", "Pörtishead"). Search adds the artists the services' track and
     * album rows name ([SearchArtistList]).
     */
    fun searchArtistsProgressively(query: String, limit: Int = 10): Flow<List<ArtistInfo>> =
        providerAnswers(
            { it.searchArtists(query, limit) },
            { a, score -> a.copy(score = a.score ?: score) },
            asked = { it.name == MUSICBRAINZ },
        ).mapNotNull { answers ->
            deduplicateArtists(answers.results).take(limit).takeIf { it.isNotEmpty() || answers.complete }
        }

    /**
     * Get detailed artist info using cascading fallback.
     * Tries each provider in priority order, merging fields so that
     * later providers fill in gaps left by earlier ones.
     */
    suspend fun getArtistInfo(artistName: String, mbid: String? = null): ArtistInfo? {
        if (!hasArtistPage(artistName, mbid)) return null
        val known = useArtistMbid(artistName, mbid)
        // Keyed by the id too when there is one, so a namesake's cached bio isn't served.
        val key = if (known != null) "$artistName\u0000$known" else artistName
        return artistInfoCache.load(key) { fetchArtistInfo(artistName) }
    }

    /**
     * Tells the providers [artistName]'s MusicBrainz id, when the caller has one
     * ([MetadataProvider.useArtistMbid], #478). Returns the id if it's valid.
     */
    private suspend fun useArtistMbid(artistName: String, mbid: String?): String? {
        val known = mbid?.trim()?.lowercase()?.takeIf { com.parachord.shared.deeplink.isValidMbid(it) } ?: return null
        availableProviders().forEach { it.useArtistMbid(artistName, known) }
        return known
    }

    private suspend fun fetchArtistInfo(artistName: String): ArtistInfo? = coroutineScope {
        // Per-provider timeout so one SLOW provider can't stall the awaitAll
        // merge. The shared HttpClient has a 60s request budget (AI endpoints
        // need it), but a metadata provider that hangs — e.g. Wikipedia's
        // 4-call MB→Wikidata→Wikipedia chain under MusicBrainz-gate contention,
        // or a rate-limited Discogs — must NOT block the artist image from the
        // fast providers (MusicBrainz/Spotify/Apple Music) for that long. A
        // timed-out provider just contributes null.
        val results = availableProviders()
            .map { provider -> async {
                try {
                    withTimeoutOrNull(PROVIDER_TIMEOUT_MS) { provider.getArtistInfo(artistName) }
                } catch (_: Exception) { null }
            } }
            .awaitAll()
            .filterNotNull()

        if (results.isEmpty()) return@coroutineScope null

        // Cascade: start with the highest-priority result, fill gaps from others
        var merged = results.reduce { acc, info -> acc.mergeWith(info) }

        // Bio source preference: Wikipedia > Discogs > Last.fm.
        val bioPreference = listOf("wikipedia", "discogs", "lastfm")
        val bestBio = bioPreference.firstNotNullOfOrNull { preferredSource ->
            results.firstOrNull { it.bioSource == preferredSource && !it.bio.isNullOrBlank() }
        }
        if (bestBio != null && merged.bioSource != bestBio.bioSource) {
            merged = merged.copy(
                bio = bestBio.bio,
                bioSource = bestBio.bioSource,
                bioUrl = bestBio.bioUrl,
            )
        }

        // Image source preference — SEPARATE from the bio order. Apple Music
        // FIRST: it reliably has a real image for every artist via a single call
        // on a separate dev token that doesn't draw on the shared Spotify
        // client_id (desktop/iOS/Android), so it never feeds the abuse window
        // (RateLimitGate / #177). Then Spotify, then the encyclopedia sources.
        // Without this override the priority merge prefers Wikipedia/MusicBrainz
        // — wrong for images (encyclopedia thumbnails / Last.fm's grey-star
        // placeholder beat real streaming art).
        val imagePreference = listOf("applemusic", "spotify", "wikipedia", "discogs", "lastfm", "musicbrainz")
        val bestImage = imagePreference.firstNotNullOfOrNull { src ->
            results.firstOrNull { it.provider == src && !it.imageUrl.isNullOrBlank() }?.imageUrl
        }
        if (bestImage != null && bestImage != merged.imageUrl) {
            merged = merged.copy(imageUrl = bestImage)
        }

        merged
    }

    /**
     * Fast artist-IMAGE lookup, separate from the full [getArtistInfo] cascade:
     * the photo for every artist card outside the artist page (Home's
     * suggestions, recommendations, related and top artists, friends, chat
     * cards). Desktop's #1141 chain, first usable photo wins:
     *
     * 1. **Apple Music** — FIRST on mobile (desktop asks Spotify first): its
     *    catalog has a real image for virtually every artist, it's a single
     *    call, and it uses a separate dev token that does NOT draw on the
     *    Spotify client_id shared across desktop/iOS/Android, so bulk image
     *    enrichment never bursts Spotify (the abuse window RateLimitGate / #177
     *    guards against).
     * 2. **Spotify**, when connected.
     * 3. **The active resolvers declaring `capabilities.artistImage`**, in
     *    priority order, through the resolver registry (`searchArtistImage`),
     *    so a new service's plugin adds photos with no feature code.
     * 4. **Deezer's public artist search** (no account).
     * 5. **Wikipedia** (via Wikidata), **Discogs**, then Last.fm and
     *    MusicBrainz as before.
     *
     * Each step is bounded at [ArtistImageChain.STEP_TIMEOUT_MS]; a URL with
     * credentials or a known placeholder is refused ([ArtistImageChain.isUsableUrl]).
     * A miss is remembered for 6 hours, but only when every step answered: a
     * step that threw or timed out may have had the photo. Found photos go to
     * the persistent cache.
     */
    suspend fun getArtistImage(artistName: String, exclude: String? = null): String? =
        // Artist photos are decoration: background lane, behind taps (#480).
        com.parachord.shared.api.inBackgroundLane { lookupArtistImage(artistName, exclude) }

    private suspend fun lookupArtistImage(artistName: String, exclude: String?): String? {
        val key = artistName.lowercase().trim()
        if (!hasArtistPage(artistName)) return null
        // Persistent cache hit (shared, both platforms) — skip the network cascade.
        // [exclude] is an image URL that stopped loading ([BrokenArtRetry]): drop
        // it from the cache and look again, skipping it.
        artistImageMutex.withLock {
            if (artistImageMap == null) {
                artistImageMap = artistImageCacheRead?.invoke()?.let {
                    runCatching { artistImageJson.decodeFromString<Map<String, String>>(it).toMutableMap() }.getOrNull()
                } ?: mutableMapOf()
            }
            val cached = artistImageMap!![key]
            if (cached != null && cached == exclude) {
                artistImageMap!!.remove(key)
                artistImageCacheWrite?.invoke(artistImageJson.encodeToString(artistImageMap!!.toMap()))
            } else if (cached != null) {
                return cached
            }
        }
        if (exclude == null && artistImageMisses.has(artistName)) return null

        var complete = true
        for ((source, step) in artistImageSteps(artistName)) {
            val img = try {
                val answer = withTimeoutOrNull(ArtistImageChain.STEP_TIMEOUT_MS) { Answered(step()) }
                if (answer == null) complete = false
                answer?.url
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                complete = false
                Log.d(TAG, "Artist image for '$artistName': $source failed: ${e.message}")
                null
            }
            if (img != null && img != exclude && ArtistImageChain.isUsableUrl(img)) {
                if (source != "applemusic") Log.d(TAG, "Artist image for '$artistName' from $source")
                artistImageMutex.withLock {
                    artistImageMap!![key] = img
                    artistImageCacheWrite?.invoke(artistImageJson.encodeToString(artistImageMap!!.toMap()))
                }
                return img
            }
        }
        if (complete) artistImageMisses.add(artistName)
        return null
    }

    private class Answered(val url: String?)

    /** The chain's steps for [artistName], in order: `(source, lookup)`. */
    private suspend fun artistImageSteps(artistName: String): List<Pair<String, suspend () -> String?>> {
        val available = availableProviders().associateBy { it.name }
        fun provider(name: String): Pair<String, suspend () -> String?>? =
            available[name]?.let { p -> name to suspend { p.getArtistInfo(artistName)?.imageUrl } }
        return buildList {
            provider("applemusic")?.let(::add)
            provider("spotify")?.let(::add)
            val plugins = pluginArtistImage?.let { search ->
                try { artistImageResolvers?.invoke().orEmpty() } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    emptyList()
                }.map { id -> id to suspend { search(id, artistName) } }
            }.orEmpty()
            addAll(plugins)
            deezer?.let { d -> add("deezer" to suspend { d.artistImage(artistName) }) }
            listOf("wikipedia", "discogs", "lastfm", "musicbrainz").forEach { name -> provider(name)?.let(::add) }
        }
    }

    /** Get an artist's top tracks from all available providers, merged and deduplicated. */
    suspend fun getArtistTopTracks(artistName: String, limit: Int = 10): List<TrackSearchResult> = coroutineScope {
        if (!hasArtistPage(artistName)) return@coroutineScope emptyList()
        val results = availableProviders()
            .map { provider -> async {
                try { provider.getArtistTopTracks(artistName, limit) } catch (_: Exception) { emptyList() }
            } }
            .awaitAll()
            .flatten()

        deduplicateTracks(results).take(limit)
    }

    /** Get an artist's discography from all available providers. */
    suspend fun getArtistAlbums(artistName: String, limit: Int = 50, mbid: String? = null): List<AlbumSearchResult> =
        getArtistAlbumsProgressively(artistName, limit, mbid).last()

    /**
     * [getArtistAlbums], emitting the merged discography so far each time a
     * provider answers (#478, desktop parachord#1188). Spotify and Last.fm
     * answer quickly; MusicBrainz's browse waits its turn in the 1 req/s gate.
     *
     * - Empty partial lists aren't emitted. The deduped list always comes once
     *   every provider has answered, before the artwork enrichment runs; the
     *   enriched list follows if the enrichment changed anything. The last
     *   emission is what [getArtistAlbums] returns.
     * - When every provider has answered, the list is empty and a provider
     *   failed, the flow throws [DiscographyUnavailableException].
     * - Only a complete answer is cached, as before. A cached one is emitted
     *   alone, with no provider calls.
     * - [mbid], when the caller knows it, skips MusicBrainz's artist name
     *   search ([useArtistMbid]) and keys the cache, so a namesake's
     *   discography isn't served.
     */
    fun getArtistAlbumsProgressively(
        artistName: String,
        limit: Int = 50,
        mbid: String? = null,
    ): Flow<List<AlbumSearchResult>> = flow {
        if (!hasArtistPage(artistName, mbid)) {
            emit(emptyList())
            return@flow
        }
        val known = useArtistMbid(artistName, mbid)
        val active = availableProviders()
        val cacheKey = if (known == null) cacheKey(active, artistName, limit.toString())
        else cacheKey(active, artistName, limit.toString(), known)
        artistAlbumsCache?.get(cacheKey)?.let {
            emit(it)
            return@flow
        }
        val perProvider = MutableList<Result<List<AlbumSearchResult>>?>(active.size) { null }
        channelFlow {
            val lock = Mutex()
            active.forEachIndexed { i, provider ->
                launch {
                    val result = try {
                        Result.success(provider.getArtistAlbums(artistName, limit))
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e   // never swallow cancellation (CLAUDE.md)
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                    lock.withLock {
                        perProvider[i] = result
                        send(perProvider.toList())
                    }
                }
            }
        }.collect { answered ->
            val deduped = deduplicateAlbums(answered.mapNotNull { it?.getOrNull() }.flatten()).take(limit)
            if (answered.any { it == null }) {
                if (deduped.isNotEmpty()) emit(deduped)
                return@collect
            }
            // Distinguish "this artist genuinely has no discography" (empty, no
            // failures) from "we couldn't reach the discography providers" (empty,
            // but a provider threw — typically a MusicBrainz 503/429/network error).
            // The UI shows a friendly retry message for the latter instead of a bare
            // "No discography" empty state.
            val failed = answered.any { it!!.isFailure }
            if (deduped.isEmpty() && failed) throw DiscographyUnavailableException()
            emit(deduped)
            // Enrich albums that only have Cover Art Archive URLs (which may 404).
            // The list is already showing, so this no longer holds it back.
            val enriched = enrichAlbumArtwork?.invoke(artistName, deduped) ?: deduped
            if (enriched != deduped) emit(enriched)
            // Cache only a complete answer: every provider responded and found
            // something. A partial discography (one provider failed) or an empty
            // one would otherwise be served as the whole thing for 30 days.
            if (enriched.isNotEmpty() && !failed) artistAlbumsCache?.put(cacheKey, enriched)
        }
    }

    /** [cacheKey] for a track list. The marker leaves behind lists saved while Spotify's unchecked first hit could be another album. */
    private fun albumTracksKey(active: List<MetadataProvider>, artistName: String, albumTitle: String): String =
        cacheKey(active, artistName, albumTitle, "checked")

    /** Cache key: the request plus which providers answered it, so enabling a
     *  provider (e.g. connecting Spotify) isn't hidden behind an older answer. */
    private fun cacheKey(active: List<MetadataProvider>, vararg parts: String): String =
        (parts.map { it.lowercase().trim() } + active.map { it.name }.sorted().joinToString(",")).joinToString("|")

    /**
     * Get album tracklist from all providers and merge.
     *
     * Picks the result with the most tracks as the base, then enriches
     * each track with metadata from other providers (spotifyId, artworkUrl, etc.)
     */
    /** Release groups a screen already knows, so their album pages open them ([MusicBrainzProvider.rememberReleaseGroups]). */
    suspend fun rememberReleaseGroups(groups: List<KnownReleaseGroup>) {
        if (groups.isEmpty()) return
        providers.filterIsInstance<MusicBrainzProvider>().forEach { it.rememberReleaseGroups(groups) }
    }

    suspend fun getAlbumTracks(albumTitle: String, artistName: String): AlbumDetail? = coroutineScope {
        val active = availableProviders()
        val cacheKey = albumTracksKey(active, artistName, albumTitle)
        // MusicBrainz's type for an album it knows wins: Spotify's album_type
        // calls every EP a "single", and filled the badge whenever MusicBrainz
        // had no type or didn't answer.
        val knownType = knownReleaseType(albumTitle, artistName)
        fun typed(d: AlbumDetail): AlbumDetail = if (knownType != null) d.copy(releaseType = knownType) else d
        albumTracksCache?.get(cacheKey)?.let { return@coroutineScope typed(it) }
        var anyFailed = false
        val results = active
            .map { provider -> async {
                try {
                    provider.getAlbumTracks(albumTitle, artistName)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    anyFailed = true
                    null
                }
            } }
            .awaitAll()
            .filterNotNull()

        if (results.isEmpty()) return@coroutineScope null
        mergeAlbumResults(results)?.let(::typed).also { merged ->
            // Cache only a complete answer (every provider answered, with tracks).
            if (!anyFailed && merged != null && merged.tracks.isNotEmpty()) {
                albumTracksCache?.put(cacheKey, merged)
            }
        }
    }

    private fun mergeAlbumResults(results: List<AlbumDetail>): AlbumDetail? {

        // Use the result with the most tracks as base
        val base = results.maxByOrNull { it.tracks.size } ?: return null
        val others = results.filter { it !== base }

        if (others.isEmpty()) return base

        // Build a lookup of tracks from other providers by normalized title
        val otherTracksByTitle = others
            .flatMap { it.tracks }
            .groupBy { it.title.lowercase().trim() }

        // Enrich base tracks with data from other providers
        val enrichedTracks = base.tracks.map { track ->
            val matches = otherTracksByTitle[track.title.lowercase().trim()] ?: emptyList()
            matches.fold(track) { acc, other -> acc.mergeWith(other) }
        }

        val mergedArtwork = base.artworkUrl ?: others.firstNotNullOfOrNull { it.artworkUrl }

        // Propagate album artwork to tracks that don't have their own
        val tracksWithArt = if (mergedArtwork != null) {
            enrichedTracks.map { t -> t.copy(artworkUrl = t.artworkUrl ?: mergedArtwork) }
        } else enrichedTracks

        return base.copy(
            tracks = tracksWithArt,
            artworkUrl = mergedArtwork,
            year = base.year ?: others.firstNotNullOfOrNull { it.year },
            releaseGroupMbid = base.releaseGroupMbid ?: others.firstNotNullOfOrNull { it.releaseGroupMbid },
            releaseType = musicBrainzReleaseType(results) ?: base.releaseType ?: others.firstNotNullOfOrNull { it.releaseType },
            provider = results.joinToString("+") { it.provider },
        )
    }

    /**
     * Progressive version of [getAlbumTracks] — emits an updated [AlbumDetail] as each
     * provider completes, so the UI can show the tracklist from the fastest provider
     * immediately and enrich it as slower providers respond.
     *
     * Once every provider has answered, a complete list is cached as
     * [getAlbumTracks] caches it, so the next open of the album is served from
     * the cache (and doesn't ask the catalogs, #486).
     */
    fun getAlbumTracksProgressively(albumTitle: String, artistName: String): Flow<AlbumDetail> = channelFlow {
        val mutex = Mutex()
        var merged: AlbumDetail? = null
        var anyFailed = false
        val active = availableProviders()
        val cacheKey = albumTracksKey(active, artistName, albumTitle)
        val knownType = knownReleaseType(albumTitle, artistName)
        fun typed(d: AlbumDetail): AlbumDetail = if (knownType != null) d.copy(releaseType = knownType) else d
        // A cached tracklist is the whole answer: show it, no provider calls.
        albumTracksCache?.get(cacheKey)?.let {
            send(typed(it))
            return@channelFlow
        }
        coroutineScope {
            for (provider in active) {
                launch {
                    try {
                        val result = provider.getAlbumTracks(albumTitle, artistName) ?: return@launch
                        mutex.withLock {
                            merged = merged?.let { mergeAlbumDetails(it, result) } ?: result
                            send(typed(merged!!))
                        }
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        mutex.withLock { anyFailed = true }
                    }
                }
            }
        }
        // Cache only a complete answer (every provider answered, with tracks).
        val complete = mutex.withLock { merged?.takeIf { !anyFailed && it.tracks.isNotEmpty() } }
        complete?.let { albumTracksCache?.put(cacheKey, it) }
    }

    private suspend fun cachedAlbumTracks(albumTitle: String, artistName: String): AlbumDetail? {
        val cache = albumTracksCache ?: return null
        return cache.get(albumTracksKey(availableProviders(), artistName, albumTitle))
    }

    /**
     * Merge two [AlbumDetail] results: keep the richer tracklist as base,
     * fill missing metadata from the other.
     */
    private fun mergeAlbumDetails(existing: AlbumDetail, incoming: AlbumDetail): AlbumDetail {
        val (base, other) = if (existing.tracks.size >= incoming.tracks.size) {
            existing to incoming
        } else {
            incoming to existing
        }

        val otherTracksByTitle = other.tracks.associateBy { it.title.lowercase().trim() }
        val enrichedTracks = base.tracks.map { track ->
            val match = otherTracksByTitle[track.title.lowercase().trim()]
            if (match != null) track.mergeWith(match) else track
        }

        val mergedArtwork = base.artworkUrl ?: other.artworkUrl
        val tracksWithArt = if (mergedArtwork != null) {
            enrichedTracks.map { t -> t.copy(artworkUrl = t.artworkUrl ?: mergedArtwork) }
        } else enrichedTracks

        return base.copy(
            tracks = tracksWithArt,
            artworkUrl = mergedArtwork,
            year = base.year ?: other.year,
            releaseGroupMbid = base.releaseGroupMbid ?: other.releaseGroupMbid,
            releaseType = musicBrainzReleaseType(listOf(existing, incoming)) ?: base.releaseType ?: other.releaseType,
            provider = listOf(existing.provider, incoming.provider)
                .filter { it.isNotBlank() }
                .joinToString("+"),
        )
    }

    /**
     * The type MusicBrainz gave, from whichever result it's in. It beats a
     * base with more tracks: Spotify's album_type calls every EP a "single".
     */
    private fun musicBrainzReleaseType(results: List<AlbumDetail>): String? =
        results.firstOrNull { MUSICBRAINZ in it.provider.split("+") && it.releaseType != null }?.releaseType

    /** The type a discography, search or Fresh Drops gave this album ([MusicBrainzProvider.knownReleaseType]). */
    private suspend fun knownReleaseType(albumTitle: String, artistName: String): String? =
        providers.filterIsInstance<MusicBrainzProvider>().firstOrNull()?.knownReleaseType(albumTitle, artistName)

    /** The providers to ask: not disabled, and (except for [forSearch]) not a plug-in whose metadata is off. */
    private suspend fun availableProviders(forSearch: Boolean = false): List<MetadataProvider> {
        val disabled = getDisabledProviders()
        val metadataOff = if (forSearch) emptySet() else getMetadataOff()
        return providers.filter { it.isAvailable() && it.name !in disabled && it.name !in metadataOff }
    }

    /** Deduplicate tracks by normalized title+artist, preferring results with more metadata. */
    private fun deduplicateTracks(tracks: List<TrackSearchResult>): List<TrackSearchResult> =
        tracks.groupBy { "${it.title.lowercase()}|${it.artist.lowercase()}" }
            .values
            .map { group -> group.reduce { acc, t -> acc.mergeWith(t) } }

    /** Deduplicate albums by normalized title+artist. */
    private fun deduplicateAlbums(albums: List<AlbumSearchResult>): List<AlbumSearchResult> {
        val byTitleArtist = albums.groupBy { "${it.title.lowercase()}|${it.artist.lowercase()}" }
        return byTitleArtist.values.flatMap { group ->
            val typed = group.filter { it.releaseType != null }
            val untyped = group.filter { it.releaseType == null }
            if (typed.isEmpty()) {
                listOf(group.reduce { acc, a -> acc.mergeWith(a) })
            } else {
                val merged = if (untyped.isEmpty()) typed
                else listOf(typed.first().let { base -> untyped.fold(base) { acc, a -> acc.mergeWith(a) } }) +
                    typed.drop(1)
                merged.groupBy { it.releaseType?.lowercase() }
                    .values
                    .map { sub -> sub.reduce { acc, a -> acc.mergeWith(a) } }
            }
        }
    }

    /** Deduplicate artists by normalized name. */
    private fun deduplicateArtists(artists: List<ArtistInfo>): List<ArtistInfo> =
        artists.groupBy { it.name.lowercase() }
            .values
            .map { group -> group.reduce { acc, a -> acc.mergeWith(a) } }
}

/** Merge two ArtistInfo, preferring non-null/non-empty fields from the receiver. */
fun ArtistInfo.mergeWith(other: ArtistInfo) = ArtistInfo(
    name = name,
    mbid = mbid ?: other.mbid,
    imageUrl = imageUrl ?: other.imageUrl,
    bio = bio ?: other.bio,
    bioSource = if (bio != null) bioSource else other.bioSource,
    bioUrl = if (bio != null) bioUrl else other.bioUrl,
    tags = tags.ifEmpty { other.tags },
    similarArtists = if (similarArtists.isNotEmpty()) similarArtists else other.similarArtists,
    provider = "$provider+${other.provider}",
    score = mergedSearchScore(score, provider, other.score, other.provider),
)

fun TrackSearchResult.mergeWith(other: TrackSearchResult) = TrackSearchResult(
    title = title,
    artist = artist,
    album = album ?: other.album,
    duration = duration ?: other.duration,
    artworkUrl = artworkUrl ?: other.artworkUrl,
    previewUrl = previewUrl ?: other.previewUrl,
    spotifyId = spotifyId ?: other.spotifyId,
    mbid = mbid ?: other.mbid,
    provider = "$provider+${other.provider}",
    score = mergedSearchScore(score, provider, other.score, other.provider),
    artistMbid = artistMbid ?: other.artistMbid,
    popularity = popularity ?: other.popularity,
    artworkCandidates = mergedArtworkCandidates(artworkUrl ?: other.artworkUrl, artworkCandidates, other.artworkUrl, other.artworkCandidates),
)

fun AlbumSearchResult.mergeWith(other: AlbumSearchResult) = AlbumSearchResult(
    title = title,
    artist = artist,
    artworkUrl = artworkUrl ?: other.artworkUrl,
    year = year ?: other.year,
    trackCount = trackCount ?: other.trackCount,
    mbid = mbid ?: other.mbid,
    spotifyId = spotifyId ?: other.spotifyId,
    releaseType = releaseType ?: other.releaseType,
    secondaryTypes = secondaryTypes.ifEmpty { other.secondaryTypes },
    provider = "$provider+${other.provider}",
    score = mergedSearchScore(score, provider, other.score, other.provider),
    releaseGroupMbid = releaseGroupMbid ?: other.releaseGroupMbid,
    popularity = popularity ?: other.popularity,
    artworkCandidates = mergedArtworkCandidates(artworkUrl ?: other.artworkUrl, artworkCandidates, other.artworkUrl, other.artworkCandidates),
)

/**
 * A merged row's [TrackSearchResult.artworkCandidates]: its own, then the other
 * row's cover and candidates, minus the cover it shows. A Spotify cover that
 * lost the merge to MusicBrainz's unchecked Cover Art Archive URL stays as a
 * fallback (desktop `_serviceArt`, search-catalog.js).
 */
internal fun mergedArtworkCandidates(
    shown: String?,
    own: List<String>,
    otherArtwork: String?,
    otherCandidates: List<String>,
): List<String> = (own + listOfNotNull(otherArtwork) + otherCandidates).distinct().filter { it != shown }

/**
 * A merged search row's relevance (desktop `mergeTrackResults`, #475): the
 * better of the two, plus [SearchRanking.AGREEMENT_BONUS] when [otherProvider]
 * adds a provider the row didn't have. Providers agreeing is the best sign a
 * row is the track the user means, not a cover titled after it. A second
 * recording from the same provider gets no bonus. Null when neither has a score.
 */
internal fun mergedSearchScore(score: Int?, provider: String, otherScore: Int?, otherProvider: String): Int? {
    if (score == null && otherScore == null) return null
    val known = provider.split('+')
    val addsProvider = otherProvider.split('+').any { it.isNotEmpty() && it !in known }
    if (addsProvider) return maxOf(score ?: 50, otherScore ?: 50) + SearchRanking.AGREEMENT_BONUS
    return maxOf(score ?: otherScore!!, otherScore ?: score!!)
}
