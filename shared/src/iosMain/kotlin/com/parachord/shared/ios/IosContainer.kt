package com.parachord.shared.ios

import com.parachord.shared.car.failureMessage
import com.parachord.shared.deeplink.startsPlayback
import com.parachord.shared.playback.ListenAlongPollResult
import com.parachord.shared.playback.ResolverVolume

import com.parachord.shared.api.GeoLocation
import com.parachord.shared.api.GeoLocationClient
import com.parachord.shared.api.ListenBrainzClient
import com.parachord.shared.api.MusicBrainzClient
import com.parachord.shared.api.createHttpClient
import com.parachord.shared.config.AppConfig
import com.parachord.shared.config.parachordUserAgent
import com.parachord.shared.plugin.IosJsRuntime
import com.parachord.shared.plugin.PluginFileAccess
import com.parachord.shared.plugin.PluginManager
import com.parachord.shared.plugin.PluginSyncService
import com.parachord.shared.api.AchordionClient
import com.parachord.shared.api.AppleMusicClient
import com.parachord.shared.api.LastFmClient
import com.parachord.shared.api.LastFmStatus
import com.parachord.shared.metadata.AlbumDetail
import com.parachord.shared.metadata.AlbumCatalogLoader
import com.parachord.shared.metadata.AlbumSearchResult
import com.parachord.shared.metadata.ArtistInfo
import com.parachord.shared.metadata.AppleMusicArtistProvider
import com.parachord.shared.metadata.DiscogsProvider
import com.parachord.shared.metadata.LastFmProvider
import com.parachord.shared.metadata.WikipediaProvider
import com.parachord.shared.metadata.MetadataService
import com.parachord.shared.metadata.SearchPopularity
import com.parachord.shared.search.asSearchCatalog
import com.parachord.shared.metadata.ImageEnrichmentService
import com.parachord.shared.metadata.MbidEnrichmentService
import com.parachord.shared.model.Album
import com.parachord.shared.model.Artist
import com.parachord.shared.api.AppleMusicLibraryClient
import com.parachord.shared.deeplink.DeepLinkAction
import com.parachord.shared.deeplink.DeepLinkParser
import com.parachord.shared.deeplink.SimpleDeepLinkUri
import com.parachord.shared.db.dao.SyncSourceDao
import com.parachord.shared.db.dao.SyncPlaylistLinkDao
import com.parachord.shared.db.dao.SyncPlaylistSourceDao
import com.parachord.shared.repository.LibraryRepository
import com.parachord.shared.repository.trackArtwork
import com.parachord.shared.sync.AppleMusicSyncProvider
import com.parachord.shared.sync.KvTombstoneStore
import com.parachord.shared.sync.ListenBrainzSyncProvider
import com.parachord.shared.sync.MirrorOnlyState
import com.parachord.shared.sync.SpotifySyncProvider
import com.parachord.shared.sync.SyncEngine
import com.parachord.shared.sync.ProviderChannelPlaylist
import com.parachord.shared.sync.MigrationPlanSummary
import com.parachord.shared.sync.buildMigrationReport
import com.parachord.shared.sync.summarizeMigrationPlan
import com.parachord.shared.sync.TrackTombstoneService
import com.parachord.shared.model.Friend
import com.parachord.shared.model.Track
import com.parachord.shared.playback.scrobbler.LastFmScrobbler
import com.parachord.shared.playback.scrobbler.LibreFmScrobbler
import com.parachord.shared.playback.scrobbler.ListenBrainzScrobbler
import com.parachord.shared.platform.Log
import com.parachord.shared.platform.randomUUID
import kotlinx.coroutines.flow.first
import com.parachord.shared.loves.rowsFlow
import com.parachord.shared.playback.scrobbler.ScrobbleManager
import com.parachord.shared.playback.scrobbler.ScrobblePluginDispatch
import com.parachord.shared.playback.scrobbler.ScrobbleState
import com.parachord.shared.playback.scrobbler.Scrobbler
import kotlinx.coroutines.flow.MutableStateFlow
import com.parachord.shared.metadata.MusicBrainzProvider
import com.parachord.shared.metadata.SpotifyProvider
import com.parachord.shared.metadata.TrackSearchResult
import com.parachord.shared.model.ChartAlbum
import com.parachord.shared.model.ChartSong
import com.parachord.shared.model.Resource
import com.parachord.shared.model.keepDataOnError
import com.parachord.shared.model.settle
import com.parachord.shared.db.DriverFactory
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.db.dao.AlbumDao
import com.parachord.shared.db.dao.ArtistDao
import com.parachord.shared.db.dao.FriendDao
import com.parachord.shared.db.dao.PlaylistDao
import com.parachord.shared.db.dao.PlaylistTrackDao
import com.parachord.shared.db.dao.SearchHistoryDao
import com.parachord.shared.db.dao.TrackDao
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.model.SearchHistory
import com.parachord.shared.api.TicketmasterClient
import com.parachord.shared.api.SeatGeekClient
import com.parachord.shared.repository.ChartsRepository
import com.parachord.shared.repository.ConcertsRepository
import com.parachord.shared.repository.TopListsCache
import com.parachord.shared.repository.ConcertArtist
import com.parachord.shared.repository.ConcertEvent
import com.parachord.shared.repository.CriticalDarlingsRepository
import com.parachord.shared.repository.HistoryRepository
import com.parachord.shared.model.HistoryTrack
import com.parachord.shared.model.HistoryAlbum
import com.parachord.shared.model.HistoryArtist
import com.parachord.shared.model.RecentTrack
import com.parachord.shared.repository.CriticsPickAlbum
import com.parachord.shared.repository.FreshDrop
import com.parachord.shared.repository.FreshDropsRepository
import com.parachord.shared.repository.FriendsRepository
import com.parachord.shared.repository.RecommendationsRepository
import com.parachord.shared.recommendations.releaseDateLookup
import com.parachord.shared.ai.AiChatProvider
import com.parachord.shared.ai.AiChatService
import com.parachord.shared.ai.AiProviderConfig
import com.parachord.shared.ai.ChatCardEnricher
import com.parachord.shared.ai.ChatContextProvider
import com.parachord.shared.ai.ChatMessage
import com.parachord.shared.ai.ChatPlaybackSnapshot
import com.parachord.shared.ai.providers.ChatGptProvider
import com.parachord.shared.ai.providers.ClaudeProvider
import com.parachord.shared.ai.providers.GeminiProvider
import com.parachord.shared.ai.AiRecommendationService
import com.parachord.shared.ai.AiProviderEntry
import com.parachord.shared.ai.AiRecommendations
import com.parachord.shared.repository.AnnouncementsRepository
import com.parachord.shared.api.Announcement
import com.parachord.shared.db.dao.ChatMessageDao
import com.parachord.shared.resolver.ResolvedSource
import kotlin.concurrent.Volatile
import com.parachord.shared.resolver.ResolverCoordinator
import com.parachord.shared.resolver.ResolverScoring
import com.parachord.shared.repository.WeeklyPlaylistsRepository
import com.parachord.shared.api.SpotifyClient
import com.parachord.shared.api.bestImageUrl
import com.parachord.shared.settings.SettingsStore
import com.parachord.shared.store.IosSecureTokenStore
import com.parachord.shared.store.KvStoreFactory
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import com.parachord.shared.api.useResponseTypeGuard
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import com.parachord.shared.library.CollectionArtLookup
import com.parachord.shared.library.saveAlbumMessage
import com.parachord.shared.library.CollectionLibrary
import com.parachord.shared.library.CollectionSort
import com.parachord.shared.library.AlbumSort
import com.parachord.shared.library.ArtistSort
import kotlinx.datetime.todayIn
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import platform.Foundation.NSBundle

/**
 * Hand-rolled dependency container for the iOS app shell (phase 5.0).
 *
 * The full Koin graph (sharedModule + a platform module supplying
 * AuthTokenProvider / OAuthTokenRefresher / AppConfig) is deferred —
 * the first real SwiftUI screens (Settings) only need [SettingsStore],
 * which depends on nothing but the two iOS storage actuals that already
 * exist (KvStore via NSUserDefaults, SecureTokenStore via Keychain).
 *
 * Constructing it here rather than reaching for Koin keeps the Swift
 * side a single `IosContainer.shared` lookup and avoids dragging in the
 * auth-token plumbing before any screen needs it. When network-backed
 * repositories come online, this grows to host the Ktor client + DAOs
 * (or gets replaced by an `initKoin()` once the auth module lands).
 */
// ── Top-data disk-cache shapes (own history + friend profiles) ──────────
// One file per type; the map key is the timeframe filter for own history
// (e.g. "7day") or "friend:<user>:<service>:<period>" for friend profiles.

/**
 * Flat, Swift-friendly deep-link command (#228). [kind] selects the dispatch
 * branch on the Swift side; the rest are the payload for that kind (only the
 * relevant fields are populated). `kind = "unsupported"` means parsed-but-
 * deferred (protocol play / radio / import / external) or unrecognized.
 */
data class IosDeepLinkCommand(
    val kind: String,
    val artist: String? = null,
    val title: String? = null,
    val album: String? = null,
    val name: String? = null,
    val id: String? = null,
    val query: String? = null,
    val url: String? = null,
    val service: String? = null,
    val user: String? = null,
    val tab: String? = null,
    val period: String? = null,
    val prompt: String? = null,
    val action: String? = null,
    val level: Int = -1,
    val shuffleOn: Boolean = false,
)

/**
 * Flat result for the async complex deep-link resolution (#256) — protocol
 * play/radio. `kind`: "play" (queue [tracks] under [name]), "radioPool" (start a
 * spinoff station from [tracks], topping up from [refillUrl]), or "failed"
 * (show [message]).
 */
data class IosComplexLink(
    val kind: String,
    val name: String = "",
    val tracks: List<Track> = emptyList(),
    val refillUrl: String? = null,
    val message: String? = null,
    /**
     * Sources already known for the first track, best first: a shared link's
     * own source plus the other resolvers' (#502). The app seeds its resolver
     * cache with them before playing, so the link's source (for SoundCloud
     * without a sign-in, the only one) is kept.
     */
    val sources: List<ResolvedSource> = emptyList(),
)

/** What came of asking to share a playlist: a link, a message, or a prompt to answer first. */
data class IosPlaylistShare(
    val url: String? = null,
    val message: String? = null,
    val privateMbid: String? = null,
    val promptTitle: String = "",
    val promptMessage: String = "",
    val promptConfirm: String = "",
)

/** The loved-tracks backfill's progress for the Settings sheets (#125). Idle = empty service. */
/**
 * What a plug-in's `getStreamUrl` gave for one play ([IosContainer.pluginStream]):
 * [kind] is [PLAY] (with [url], the credential for this play only), [SETTINGS]
 * (an html5Stream plug-in's settings, START_FAILED with [message]), [REFUSED] (a
 * refused source: another source, else [message]), [START_FAILED], [SUPERSEDED]
 * or [GONE] (the server answered without audio and the plug-in had nothing new,
 * #980: the next source, silently, else [message]; [couldNotAsk] when the
 * plug-in failed to answer the re-ask, which stops on the track as START_FAILED).
 * [freshPluginTrackId] is set when a recovered source plays: the cache and the
 * saved rows were already updated (the saver set by
 * [IosContainer.setStaleSourceSaver]).
 */
data class IosPluginStream(
    val kind: String,
    val url: String?,
    val message: String?,
    val serviceName: String,
    val couldNotAsk: Boolean = false,
    val freshPluginTrackId: String? = null,
) {
    companion object {
        /** A dead source with nothing new (#980). */
        const val GONE = "gone"
        const val PLAY = "play"
        const val SETTINGS = "settings"
        const val REFUSED = "refused"
        /** Refused as not signed in: the sign-in prompt may ask (#775), else as [REFUSED]. */
        const val NOT_SIGNED_IN = "notSignedIn"
        const val START_FAILED = "startFailed"
        const val SUPERSEDED = "superseded"
    }
}

/** Swift's names for the shared `StaleFailure` ([IosContainer.staleStreamFailure], #980). */
object IosStaleFailure {
    /** The plug-in named a fresh source (already saved): play the track again. */
    const val REPLAY = "replay"
    /** Nothing new: the next ranked source, without a notice. */
    const val NEXT = "next"
    /** The plug-in couldn't answer: stop on the track with the start-failed message. */
    const val START_FAILED = "startFailed"
}

internal fun com.parachord.shared.playback.StaleFailure?.toIosName(): String? = when (this) {
    null -> null
    is com.parachord.shared.playback.StaleFailure.Replay -> IosStaleFailure.REPLAY
    com.parachord.shared.playback.StaleFailure.NextSource -> IosStaleFailure.NEXT
    com.parachord.shared.playback.StaleFailure.StartFailed -> IosStaleFailure.START_FAILED
}

/**
 * The key Swift's `IosTrackResolverCache` keeps a track's sources under
 * (`ResolveRequest.key`): artist, title and album, lowercased, joined by U+0001.
 * The stale-source saver is handed this key.
 */
fun iosResolverCacheKey(artist: String, title: String, album: String?): String =
    "${artist.lowercase()}\u0001${title.lowercase()}\u0001${album.orEmpty().lowercase()}"

/** What a plug-in stream's check before play ([PreflightResult]) tells Swift (#980). */
internal fun iosPreflightStream(
    result: com.parachord.shared.playback.PreflightResult,
    source: ResolvedSource,
    resolverId: String,
    serviceName: String,
): IosPluginStream = when (result) {
    is com.parachord.shared.playback.PreflightResult.Play -> IosPluginStream(
        IosPluginStream.PLAY, result.url, null, serviceName,
        freshPluginTrackId = result.source
            ?.takeIf { it != source }
            ?.let { com.parachord.shared.resolver.pluginTrackIdOf(it, resolverId) },
    )
    is com.parachord.shared.playback.PreflightResult.Gone -> IosPluginStream(
        IosPluginStream.GONE, null, com.parachord.shared.playback.staleStreamSourceMessage(serviceName), serviceName,
        couldNotAsk = result.couldNotAsk,
    )
    is com.parachord.shared.playback.PreflightResult.NoUrlForFresh -> IosPluginStream(
        IosPluginStream.SETTINGS, null, com.parachord.shared.playback.checkPluginSettingsMessage(resolverId), serviceName,
    )
}

/**
 * The shared [com.parachord.shared.playback.StaleStreamRecovery.onFailure],
 * flattened for Swift: [IosStaleFailure]'s names, or null to leave the failure
 * to the app's existing handling (offline, a kind that isn't stale, an unknown
 * [kind], a plug-in that isn't `html5Stream`, or an error here). Only
 * `html5Stream` plug-ins are recovered: a DRM plug-in's plain stream (Amazon's
 * fallback) is left alone, as on Android. Never throws but for cancellation.
 */
internal suspend fun iosStaleStreamFailure(
    recovery: com.parachord.shared.playback.StaleStreamRecovery,
    html5Stream: Boolean,
    kind: String,
    online: Boolean,
    trackKey: String,
    failed: ResolvedSource?,
    pluginId: String,
    trackId: String,
    artist: String,
    title: String,
    album: String?,
): String? {
    if (!html5Stream) return null
    val failureKind = com.parachord.shared.playback.StreamFailureKind.entries.firstOrNull { it.name == kind }
        ?: run {
            Log.w("PluginStream", "Unknown stream failure kind \"$kind\" for \"$title\"")
            return null
        }
    return try {
        recovery.onFailure(failureKind, online, trackKey, failed, pluginId, trackId, artist, title, album).toIosName()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("PluginStream", "Stale-source recovery for \"$title\" failed: ${e::class.simpleName}")
        null
    }
}

/**
 * [sources] with [fresh] in its plug-in's place (shared `withReplacedSource`),
 * ranked by [rank]; unranked when ranking fails. Never throws but for cancellation.
 */
internal suspend fun iosReplacedSources(
    sources: List<ResolvedSource>,
    fresh: ResolvedSource,
    rank: suspend (List<ResolvedSource>) -> List<ResolvedSource>,
): List<ResolvedSource> {
    val replaced = com.parachord.shared.resolver.withReplacedSource(sources, fresh)
    return try {
        rank(replaced)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("PluginStream", "Ranking ${fresh.resolver}'s recovered source failed: ${e::class.simpleName}")
        replaced
    }
}

/**
 * A plug-in's FairPlay session for one play ([IosContainer.openFairPlay]):
 * [kind] is [PLAY] (with [url], [certificateB64] and the cookies the playlist
 * and segments need: credentials for this play only), [IosPluginStream.REFUSED]
 * / [IosPluginStream.NOT_SIGNED_IN] (a refused source, with [message]),
 * [LICENSE_DENIED] or [START_FAILED] (the plain stream may play instead), or
 * [SUPERSEDED].
 */
data class IosFairPlayOpen(
    val kind: String,
    val sessionId: String?,
    val url: String?,
    val certificateB64: String?,
    val cookieNames: List<String>,
    val cookieValues: List<String>,
    val message: String?,
    val serviceName: String,
    val allowPlainStreamFallback: Boolean = false,
) {
    companion object {
        const val PLAY = "play"
        const val START_FAILED = "startFailed"
        const val LICENSE_DENIED = "licenseDenied"
        const val SUPERSEDED = "superseded"
        fun failed(
            kind: String,
            message: String?,
            serviceName: String,
            allowPlainStreamFallback: Boolean = false,
        ) = IosFairPlayOpen(kind, null, null, null, emptyList(), emptyList(), message, serviceName, allowPlainStreamFallback)
    }
}

/** One FairPlay licence ([IosContainer.relayFairPlayLicense]): the CKC, or a refusal's [kind] and [message]. */
data class IosFairPlayLicense(
    val ckcB64: String?,
    val kind: String?,
    val message: String?,
    val allowPlainStreamFallback: Boolean = false,
)

/** One field of a plug-in's field editor ([IosContainer.pluginConfigFields]). */
/**
 * One `settings.configurable` field of a plug-in's sheet (#398): its control
 * (`type`), its manifest choices (`options`, a `dynamic-select`'s
 * `fallbackOptions`) and whether a model id may be typed freely (`allowCustom`).
 */
data class IosPluginField(
    val key: String,
    val secret: Boolean,
    val label: String,
    val hint: String,
    val placeholder: String,
    /** `text`, `password`, `select`, `dynamic-select` or `number` (shared `PluginFields`). */
    val type: String = "text",
    /** A `select`'s choices, in manifest order. */
    val options: List<IosPluginOption> = emptyList(),
    /** A `dynamic-select`'s own choices, shown when the live list answers nothing. */
    val fallbackOptions: List<IosPluginOption> = emptyList(),
    /** A `dynamic-select` whose value may be typed: its models are suggestions, not a closed list. */
    val allowCustom: Boolean = false,
    /** A closed list — the value is one of [options] / [fallbackOptions] (shared `PluginFields.Control.CHOICE`). */
    val choice: Boolean = false,
    /** A number keyboard (shared `Control.NUMBER`). */
    val number: Boolean = false,
    /** This is the plug-in's `model` field (shared `PluginFields.modelField`): the one a list belongs to. */
    val model: Boolean = false,
)

/** One choice of a `select` / `dynamic-select` field. */
data class IosPluginOption(val value: String, val label: String)

/** A Test connection result: [ok] and the line to show. */
data class IosConnectionTest(val ok: Boolean, val message: String)

/** A love provider's Settings rows (#861, shared `loveRowsView`), flattened for Swift. */
data class IosLoveRows(
    val service: String,
    val importShown: Boolean,
    val importLabel: String,
    val importHint: String,
    val importButton: String,
    val importEnabled: Boolean,
    val importBusy: Boolean,
    val pushLabel: String,
    val pushHint: String,
    val pushChecked: Boolean,
    val pushEnabled: Boolean,
    val sendShown: Boolean,
    val sendLabel: String,
    val sendHint: String,
    val sendBusy: Boolean,
    val sendButton: String,
)

/** What tapping Import does first: [question] non-null asks it (title, message, button), else [notice] says why not. */
data class IosLoveImportStart(
    val start: Boolean,
    val questionTitle: String?,
    val questionMessage: String?,
    val questionButton: String?,
    val notice: String?,
)

/** Flat share-URL result for the iOS share sheet (#222). */
data class IosShareResult(
    val url: String,
    val subject: String,
    val isSmartLink: Boolean,
)

class IosContainer private constructor() {

    companion object {
        /** Single app-wide instance — Swift reads `IosContainer.companion.shared`. */
        val shared: IosContainer by lazy { IosContainer() }

        /** KvStore key for the persisted Spotify rate-limit cooldown (matches
         *  Android's `spotify_rate_limit_cooldown_ms`). */
        private const val SPOTIFY_COOLDOWN_KEY = "spotify_rate_limit_cooldown_ms"
        private const val SPOTIFY_STRIKES_KEY = "spotify_rate_limit_strikes"
        /** How long [weeklyCovers] waits for a weekly playlist's tracks to load. */
        private const val WEEKLY_COVERS_WAIT_MS = 15_000L

        /** [signedOutWithOtherSource]'s answers. */
        const val SIGNED_OUT_RETRY = "retry"
        const val SIGNED_OUT_MOVE_ON = "moveOn"
        const val SIGNED_OUT_REFUSED = "refused"
    }

    /** App-wide coroutine scope for fire-and-forget settings writes. */
    // CoroutineExceptionHandler is load-bearing on Kotlin/Native: a fire-and-forget
    // `appScope.launch { }` whose body throws an UNCAUGHT exception aborts the whole
    // process (the default handler calls terminate → SIGABRT). With SupervisorJob
    // but no handler, every unguarded launch was a latent crash. This logs and
    // swallows instead, so a stray network/parse failure in a background task can
    // never take the app down.
    val appScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main +
            CoroutineExceptionHandler { _, e ->
                Log.e("IosAppScope", "Uncaught exception in appScope coroutine: ${e.message}", e)
            },
    )

    /** Shared KvStore (NSUserDefaults) — used by SettingsStore AND the
     *  Spotify rate-limit cooldown persistence (so the cooldown survives a
     *  restart instead of re-probing an already-rate-limited Spotify). */
    val kvStore by lazy { KvStoreFactory.create() }

    /** The Keychain-backed secure store: [settingsStore]'s, and the plug-ins' own secrets ([pluginUserConfig]). */
    val secureTokenStore: com.parachord.shared.store.SecureTokenStore by lazy {
        IosSecureTokenStore(
            migrationDone = { kvStore.getBoolean("keychain_accessibility_v2") },
            markMigrationDone = {
                kotlinx.coroutines.runBlocking { kvStore.setBoolean("keychain_accessibility_v2", true) }
            },
        )
    }

    val settingsStore: SettingsStore by lazy {
        SettingsStore(
            secureStore = secureTokenStore,
            kv = kvStore,
        )
    }

    /** The stream cache for plug-in streams (#974); Swift's resource loader writes the bytes. */
    val streamCache: IosStreamCache by lazy { IosStreamCache.create(settingsStore, appScope) }

    val offlineDao: com.parachord.shared.db.dao.OfflineDao by lazy {
        com.parachord.shared.db.dao.OfflineDao(database)
    }

    private val _isUnmetered = MutableStateFlow(false)

    /**
     * Kept current by Swift's `IosNetworkStatus` (`NWPathMonitor` — satisfied,
     * non-expensive, non-constrained). Drives the shared Wi-Fi-only offline
     * download policy.
     */
    fun updateNetworkUnmetered(unmetered: Boolean) {
        _isUnmetered.value = unmetered
    }

    /**
     * Set from Swift at start-up (`AppBootstrap`): reads `IosTrackResolverCache`
     * on the main actor so offline downloads reuse already-resolved sources
     * instead of re-querying plugins.
     */
    @Volatile
    var offlineCachedSourcesLookup: ((artist: String, title: String, album: String?) -> List<ResolvedSource>)? = null

    /** Generic offline playlists (shared OfflinePlaylistManager over Application Support/OfflineAudio). */
    val offlineManager: IosOfflineManager by lazy {
        val audioIo = IosOfflineAudioIo(httpClient)
        val sourceProvider = com.parachord.shared.offline.SharedOfflineSourceProvider(
            pluginLibraries = pluginLibraries,
            cachedSources = { track ->
                val lookup = offlineCachedSourcesLookup ?: return@SharedOfflineSourceProvider emptyList()
                withContext(Dispatchers.Main) {
                    lookup(track.trackArtist, track.trackTitle, track.trackAlbum)
                }
            },
            resolveMissing = { track, missing ->
                pluginManager.ensureInitialized()
                sharedResolverCoordinator.resolveScoredReport(
                    query = "${track.trackArtist} ${track.trackTitle}",
                    targetTitle = track.trackTitle,
                    targetArtist = track.trackArtist,
                    album = track.trackAlbum,
                    onlyResolvers = missing,
                    targetIsrc = track.trackIsrc,
                    targetMbid = track.trackRecordingMbid,
                ).sources
            },
        )
        val manager = com.parachord.shared.offline.OfflinePlaylistManager(
            offlineDao = offlineDao,
            playlistTrackDao = playlistTrackDao,
            settingsStore = settingsStore,
            pluginManager = pluginManager,
            audioIo = audioIo,
            sourceProvider = sourceProvider,
            hostPaths = com.parachord.shared.plugin.HostPlayback.IOS,
            getNotPlaying = { pluginStatusStore.notPlayingNow().toSet() },
            scope = appScope,
            isUnmeteredNetwork = _isUnmetered,
        )
        IosOfflineManager(manager, audioIo, settingsStore, appScope)
    }

    val appConfig: AppConfig by lazy {
        // Built-in app keys come from Info.plist (same mechanism as Android's
        // BuildConfig). The Last.fm API key powers metadata — album art,
        // artist images/bios, top songs, charts — and is a built-in app key,
        // NOT a user BYO field (matches Android's BuildConfig.LASTFM_API_KEY).
        // The User-Agent matters regardless: MusicBrainz 403s the default UA.
        // .trim() guards against stray whitespace pasted into Info.plist values
        // (a trailing space in an API key silently breaks every request).
        fun plist(key: String): String =
            (NSBundle.mainBundle.objectForInfoDictionaryKey(key) as? String ?: "").trim()
        AppConfig(
            userAgent = parachordUserAgent(appVersionString(), "iOS"),
            parachordClient = "ios",
            appVersion = appVersionString(),
            // A debug framework (Xcode's Debug configuration) logs HTTP headers,
            // redacted; a Release build logs nothing. Only the shared client's
            // logging reads this flag.
            isDebug = iosDebugBinary(),
            spotifyClientId = "",   // BYO — Parachord ships no Spotify key; user adds theirs in Settings
            lastFmApiKey = plist("LastFmApiKey"),
            lastFmSharedSecret = plist("LastFmSharedSecret"),
            // Built-in Apple Music developer token (Bearer) for catalog artist
            // images. From Info.plist -> Secrets.xcconfig $(APPLE_MUSIC_DEVELOPER_TOKEN).
            // Blank = AppleMusicArtistProvider stays inert (no error).
            appleMusicDeveloperToken = plist("AppleMusicDeveloperToken"),
            // Achordion bearer token — pre-warms the track-links cache on scrobble
            // (#215) + share. From Info.plist -> Secrets.xcconfig
            // $(ACHORDION_BEARER_TOKEN). Blank = AchordionClient short-circuits inertly.
            achordionBearerToken = plist("AchordionBearerToken"),
        )
    }

    /**
     * Plain Ktor `HttpClient` for the Spotify token endpoint ONLY — Darwin
     * engine + JSON/form support, with NO auth/refresh plugins. The token
     * exchange ([spotifyAuth]) and the refresher ([spotifyTokenRefresher])
     * both run through this so they can't recurse the shared client's
     * 401-refresh plugin (which would itself call back into the refresher).
     * See CLAUDE.md "avoid an infinite refresh loop".
     */
    val authHttpClient: HttpClient by lazy {
        HttpClient(Darwin) {
            engine { useResponseTypeGuard() }
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true; isLenient = true })
            }
        }
    }

    /**
     * iOS equivalent of Android's `OAuthManager.spotifyReauthRequired` — flips
     * true when a refresh fails terminally (dead grant: revoked, or the
     * six-month expiry, #243), driving the Home reconnect banner. Cleared on a
     * successful (re)connect and on explicit disconnect.
     */
    private val _spotifyReauthRequired = MutableStateFlow(false)

    /** Spotify 401-refresh (plain client — no plugin recursion). */
    val spotifyTokenRefresher: SpotifyTokenRefresher by lazy {
        SpotifyTokenRefresher(settingsStore, authHttpClient) {
            _spotifyReauthRequired.value = true
        }
    }

    /** Request-time Spotify bearer lookup. Cached-read only; the reactive,
     *  single-flighted OAuthRefreshPlugin (wired with [spotifyTokenRefresher])
     *  owns all refresh — mirrors AndroidAuthTokenProvider. */
    val spotifyAuthProvider: SpotifyAuthTokenProvider by lazy {
        SpotifyAuthTokenProvider(settingsStore)
    }

    /**
     * Production shared Ktor `HttpClient` — the same one
     * `SharedModule` builds, with the User-Agent injection and shared
     * plugins. Auth is wired to [spotifyAuthProvider] /
     * [spotifyTokenRefresher]: Spotify requests get a bearer (refreshed on
     * 401 via the plain [authHttpClient]); every other realm returns null,
     * which is correct for the unauthenticated endpoints (MusicBrainz
     * search, the RSS/critics feeds, etc.).
     */
    val httpClient: HttpClient by lazy {
        createHttpClient(
            Json {
                ignoreUnknownKeys = true
                isLenient = true
                encodeDefaults = true
                coerceInputValues = true
            },
            appConfig,
            spotifyAuthProvider,
            spotifyTokenRefresher,
            lbTokenProvider = { settingsStore.getListenBrainzToken() },
        )
    }

    val musicBrainzClient: MusicBrainzClient by lazy { MusicBrainzClient(httpClient) }

    // ── SQLDelight database + DAOs (iOS DB layer) ──────────────────────
    // DriverFactory + ParachordDb.Schema already exist; a fresh iOS install
    // starts with the full v12-equivalent schema. Mirrors AndroidModule's
    // DriverFactory → ParachordDb → DAO wiring.
    val sqlDriver by lazy { DriverFactory().createDriver() }
    val database: ParachordDb by lazy { ParachordDb(sqlDriver) }
    // ── Backup & restore (Settings › Backup) ──────────────────────────
    // Everything the app stores, in one passphrase-encrypted file. The engine is
    // shared with Android; [IosBackup] is the Swift-facing side of it.
    private val backupTombstones: com.parachord.shared.sync.TombstoneStore by lazy {
        com.parachord.shared.sync.KvTombstoneStore(
            loadBlob = { IosFileCache.read("track_tombstones.json") },
            saveBlob = { IosFileCache.write("track_tombstones.json", it) },
        )
    }

    val backupService: com.parachord.shared.backup.BackupService by lazy {
        com.parachord.shared.backup.BackupService(
            driver = sqlDriver,
            kv = kvStore,
            secrets = secureTokenStore,
            plugins = com.parachord.shared.backup.backupPluginFiles(PluginFileAccess()),
            tombstones = backupTombstones,
            kindTombstones = kindTombstoneStores,
            appVersion = appVersionString(),
            platform = "ios",
            clearDerivedCaches = { IosBackupCaches.clear() },
        )
    }

    val backup: IosBackup by lazy { IosBackup(backupService) }

    /** Settings › Backup, for Swift: flat calls over [backup]. */
    fun backupAvailable(): Boolean = backup.isAvailable()

    fun backupSuggestedFileName(): String = backup.suggestedFileName()

    @Throws(Throwable::class)
    suspend fun backupExport(passphrase: String): IosBackupExport = backup.export(passphrase)

    @Throws(Throwable::class)
    suspend fun backupOpen(path: String, passphrase: String): IosBackupSummary =
        backup.open(path, passphrase)

    @Throws(Throwable::class)
    suspend fun backupRestore(): IosBackupResult = backup.restore()

    fun backupDiscardPending() = backup.discardPending()

    /** The progress line while a backup or restore runs. */
    val backupProgress: kotlinx.coroutines.flow.StateFlow<String> get() = backup.progress

    /** True once a restore has landed: the shell blocks itself and asks for a reopen. */
    val backupRestartPending: kotlinx.coroutines.flow.StateFlow<Boolean> get() = backup.restartPending

    fun isBackupRestartPending(): Boolean = backup.isRestartPending()

    val trackDao: TrackDao by lazy { TrackDao(database, sqlDriver) }
    val albumDao: AlbumDao by lazy { AlbumDao(database) }
    val artistDao: ArtistDao by lazy { ArtistDao(database) }
    val playlistDao: PlaylistDao by lazy { PlaylistDao(database) }
    val playlistTrackDao: PlaylistTrackDao by lazy { PlaylistTrackDao(database) }
    val friendDao: FriendDao by lazy { FriendDao(database) }

    // ── Collection sync (#194, Phase 1: Spotify + ListenBrainz) ──────────
    // The whole sync stack (SyncEngine + providers + LibraryRepository +
    // tombstones) is commonMain — iOS just wires it. Apple Music sync is a
    // follow-up (needs the Music User Token via SKCloudServiceController).
    val syncSourceDao: SyncSourceDao by lazy { SyncSourceDao(database) }
    val syncPlaylistLinkDao: SyncPlaylistLinkDao by lazy { SyncPlaylistLinkDao(database) }
    val syncPlaylistSourceDao: SyncPlaylistSourceDao by lazy { SyncPlaylistSourceDao(database) }
    // N-way multimaster sync (Phase 1) — baseline + per-provider token state,
    // isolated from the live canonical-source engine during migration/shadow.
    val syncPlaylistBaselineDao: com.parachord.shared.db.dao.SyncPlaylistBaselineDao by lazy {
        com.parachord.shared.db.dao.SyncPlaylistBaselineDao(database)
    }
    val syncPlaylistNwayDao: com.parachord.shared.db.dao.SyncPlaylistNwayDao by lazy {
        com.parachord.shared.db.dao.SyncPlaylistNwayDao(database)
    }
    val trackProviderIdCacheDao: com.parachord.shared.db.dao.TrackProviderIdCacheDao by lazy {
        com.parachord.shared.db.dao.TrackProviderIdCacheDao(database)
    }

    // Track-remove tombstones (#172 parity) — local-per-device JSON blob so a
    // user-removed track isn't re-imported on the next pull. App-start prune is
    // wired via [pruneTombstonesOnLaunch].
    val tombstoneService: TrackTombstoneService by lazy {
        TrackTombstoneService(
            KvTombstoneStore(
                loadBlob = { IosFileCache.read("track_tombstones.json") },
                saveBlob = { IosFileCache.write("track_tombstones.json", it) },
            ),
            kindTombstoneStores,
        )
    }

    /**
     * The album and artist removal markers (#1037), a JSON file each beside
     * the songs' (`album_tombstones.json`, `artist_tombstones.json`). Shared by
     * the sync and the backup; each read goes to the file.
     */
    private val kindTombstoneStores: Map<com.parachord.shared.sync.TombstoneKind, com.parachord.shared.sync.TombstoneStore> by lazy {
        listOf(com.parachord.shared.sync.TombstoneKind.ALBUMS, com.parachord.shared.sync.TombstoneKind.ARTISTS)
            .associateWith { kind ->
                val file = "${kind.name.lowercase().removeSuffix("s")}_tombstones.json"
                KvTombstoneStore(
                    loadBlob = { IosFileCache.read(file) },
                    saveBlob = { IosFileCache.write(file, it) },
                )
            }
    }

    val spotifySyncProvider: SpotifySyncProvider by lazy { SpotifySyncProvider(spotifyClient) }
    val listenBrainzSyncProvider: ListenBrainzSyncProvider by lazy {
        ListenBrainzSyncProvider(listenBrainzClient, settingsStore, mbidEnrichmentService)
    }

    // Apple Music sync (#257, Phase 2). The library API needs dev-token + MUT;
    // the MUT is acquired on the Swift side (SKCloudServiceController) and
    // persisted to SecureTokenStore. [appleMusicClient] (catalog/iTunes search,
    // no auth) hydrates appleMusicId before push. Provider stays inert until a
    // MUT is present (AppleMusicLibraryClient throws reauth-required, which the
    // engine treats as a per-provider skip).
    val appleMusicAuthProvider: IosAppleMusicAuthProvider by lazy {
        IosAppleMusicAuthProvider(settingsStore, appConfig.appleMusicDeveloperToken)
    }
    val appleMusicLibraryClient: AppleMusicLibraryClient by lazy {
        AppleMusicLibraryClient(httpClient, appleMusicAuthProvider)
    }
    val appleMusicSyncProvider: AppleMusicSyncProvider by lazy {
        AppleMusicSyncProvider(appleMusicLibraryClient, appleMusicClient)
    }

    val syncEngine: SyncEngine by lazy {
        SyncEngine(
            db = database, driver = sqlDriver,
            trackDao = trackDao, albumDao = albumDao, artistDao = artistDao,
            playlistDao = playlistDao, playlistTrackDao = playlistTrackDao,
            syncSourceDao = syncSourceDao, syncPlaylistLinkDao = syncPlaylistLinkDao,
            syncPlaylistSourceDao = syncPlaylistSourceDao,
            syncPlaylistBaselineDao = syncPlaylistBaselineDao,
            syncPlaylistNwayDao = syncPlaylistNwayDao,
            trackProviderIdCacheDao = trackProviderIdCacheDao,
            settingsStore = settingsStore,
            providers = listOf(spotifySyncProvider, listenBrainzSyncProvider, appleMusicSyncProvider),
            tombstones = tombstoneService,
        ).also { engine ->
            // A copy of a plug-in's link import names that plug-in (#884).
            engine.pluginNameOf = { id -> pluginManager.manifestName(id) }
        }
    }

    val libraryRepository: LibraryRepository by lazy {
        LibraryRepository(
            trackDao, albumDao, artistDao, playlistDao, playlistTrackDao,
            syncEngine, syncPlaylistLinkDao, syncPlaylistSourceDao,
            mbidEnrichTrack = { trackId, artist, title -> mbidEnrichmentService.enrichInBackground(trackId, artist, title) },
            mbidEnrichBatch = { tracks -> tracks.forEach { mbidEnrichmentService.enrichInBackground(it.id, it.artist, it.title) } },
            // Loves (#125 / #861), as on Android: a user's collection add sends a
            // love to each service whose push is on.
            pushLovedTrack = { track -> lovesService.pushLoved(track) },
            // A removal tombstones the love for the import (#861).
            lovedTrackRemoved = { track -> lovesService.onLoveRemoved(track) },
            lovedTrackAdded = { track -> lovesService.onLoveAdded(track) },
            tombstones = tombstoneService,
            kv = kvStore,
        )
    }

    /** The Collection with the local library merged in (#713), the one both apps draw. */
    val collectionRepository: com.parachord.shared.library.CollectionRepository by lazy {
        com.parachord.shared.library.CollectionRepository(
            tracks = trackDao.getAll(),
            albums = albumDao.getAll(),
            artists = artistDao.getAll(),
            kv = kvStore,
            libraryRepository = libraryRepository,
            libraryFeeds = pluginLibraries.feeds,
            scope = appScope,
        )
    }

    /**
     * A music server's library in the Collection (#872): never saved. Each
     * plug-in's rows are cached in `plugin_library_<id>.json` ([IosFileCache]),
     * written only after a read completes. Android's Koin binding, on iOS's
     * plug-in gate ([iosPluginIsOn]).
     */
    val pluginLibraries: com.parachord.shared.library.PluginLibraries by lazy {
        com.parachord.shared.library.PluginLibraries(
            libraryPlugins = { pluginManager.libraryPlugins() },
            pluginsChanged = pluginManager.plugins,
            libraryOff = settingsStore.getLibraryOffResolversFlow(),
            resolverOrder = settingsStore.getResolverOrderFlow(),
            isOn = { p -> iosPluginIsOn(p.id, false, com.parachord.shared.plugin.needsAccount(p)) },
            isConfigured = { id -> pluginManager.isPluginConfiguredOrNull(id) },
            signedIn = { id -> com.parachord.shared.plugin.statusSignedIn(pluginStatusStore.statuses.value[id]) },
            config = { id ->
                com.parachord.shared.library.pluginConfigObject(pluginManager.resolverConfigProvider?.invoke()?.get(id))
            },
            fetchPage = { id, since, cursor -> pluginManager.getLibraryPage(id, since, cursor) },
            cacheRead = { id -> IosFileCache.read("plugin_library_$id.json") },
            cacheWrite = { id, json -> IosFileCache.write("plugin_library_$id.json", json) },
            shownInputs = kotlinx.coroutines.flow.combine(
                settingsStore.getActiveResolversFlow(),
                settingsStore.getDisabledPluginsFlow(),
                settingsStore.getDisabledMetaProvidersFlow(),
                pluginStatusStore.statuses,
            ) { a, d, m, st -> listOf(a, d, m, st) },
            scope = CoroutineScope(
                SupervisorJob() + Dispatchers.Default +
                    CoroutineExceptionHandler { _, e ->
                        Log.e("PluginLibraries", "Library refresh failed: ${e.message}", e)
                    },
            ),
        )
    }

    /** Builds the merged Collection at launch (#713), so its first rebuild has
     *  usually finished before a tab or an album page reads it, and starts the
     *  plug-ins' libraries (#872): their cached rows, then a refresh. */
    fun startCollection() {
        collectionRepository
        pluginLibraries.start()
    }

    /** A track's library sources (#872): never stored with its resolved ones. */
    fun librarySources(artist: String, title: String): List<ResolvedSource> =
        pluginLibraries.sourcesFor(title, artist)

    /**
     * A track's resolved sources with its library sources added (shared
     * `withLibrarySources`): the list the play path and the badges read. Null
     * when both are empty.
     */
    fun withLibrarySources(artist: String, title: String, resolved: List<ResolvedSource>?): List<ResolvedSource>? =
        com.parachord.shared.library.withLibrarySources(resolved, pluginLibraries.sourcesFor(title, artist))

    /**
     * Calls [onChange] whenever the library sources change, on the main thread,
     * with whether any track has one: Swift's badges re-read them, and skip the
     * lookup altogether while there are none (no library set up).
     */
    fun watchLibrarySources(onChange: (Boolean) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(pluginLibraries.sourceIndex) { index ->
            onChange((index as? Map<*, *>)?.isNotEmpty() == true)
        }

    /** Per-playlist Sync menu backend — shared with Android (no drift). */
    private val playlistSyncChannelManager by lazy {
        com.parachord.shared.sync.PlaylistSyncChannelManager(
            settingsStore = settingsStore,
            libraryRepository = libraryRepository,
            playlistDao = playlistDao,
            syncEngine = syncEngine,
        )
    }

    // ── Sync-settings bridge for SwiftUI (mirrors Android PR #310/#311) ────────

    /** Apple Music reauth banner: true when an AM library call 401s (stale MUT). */
    fun watchAppleMusicReauthRequired(onEach: (Boolean) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(syncEngine.appleMusicReauthRequired) { onEach((it as? Boolean) ?: false) }

    fun clearAppleMusicReauth() = syncEngine.clearAppleMusicReauth()

    /** Per-provider "what's synced" summary axes (tracks/albums/artists/playlists). */
    @Throws(Throwable::class)
    suspend fun getSyncCollectionsForProvider(providerId: String): Set<String> =
        settingsStore.getSyncCollectionsForProvider(providerId)

    /**
     * The unified "Configure what syncs" picker rows for a provider: the local
     * channel-relevant playlists (native imports + push candidates + current
     * mirrors) PLUS — for pull providers (Spotify / Apple Music) — live-fetched
     * not-yet-imported native playlists, deduped against native rows + linked
     * mirror copies + same-name local rows so a playlist never appears twice.
     * The shared [com.parachord.shared.sync.SyncPickerRows], Android's too:
     * the provider's list is fetched at most once a minute, and a row the user
     * already checked stays checked. Call from a `Task`.
     */
    @Throws(Throwable::class)
    suspend fun getProviderPickerRows(providerId: String): List<ProviderChannelPlaylist> =
        syncPickerRows.rows(providerId)

    /** The picker's row rules, shared with Android (#591). */
    private val syncPickerRows by lazy {
        com.parachord.shared.sync.SyncPickerRows(
            channelManager = playlistSyncChannelManager,
            syncEngine = syncEngine,
            playlistDao = playlistDao,
            settings = settingsStore,
            provider = { id ->
                when (id) {
                    "spotify" -> spotifySyncProvider
                    "applemusic" -> appleMusicSyncProvider
                    else -> null
                }
            },
        )
    }

    // ── Legacy → N-way migration preview (#289 brick #5) ──────────────
    private var lastMigrationSummary: MigrationPlanSummary? = null

    /** Forced, no-write dry-run preview, shaped for Swift (call from `Task`). */
    @Throws(Throwable::class)
    suspend fun previewMigration(): IosMigrationSummary {
        val s = summarizeMigrationPlan(syncEngine.previewMigration())
        lastMigrationSummary = s
        return s.toIosSummary()
    }

    /** Accept: recompute; flip `sync_engine_mode='new'` only if the plan is
     *  unchanged since the user looked, else return the fresh plan
     *  (`flipped=false`) to re-show (recompute-on-accept). */
    @Throws(Throwable::class)
    suspend fun acceptMigration(): IosMigrationAcceptResult {
        val prev = lastMigrationSummary
        val fresh = summarizeMigrationPlan(syncEngine.previewMigration())
        lastMigrationSummary = fresh
        val drifted = prev == null || fresh.totalAdds != prev.totalAdds ||
            fresh.totalRemoves != prev.totalRemoves || fresh.changed.size != prev.changed.size ||
            fresh.protectedList.size != prev.protectedList.size
        if (!drifted) settingsStore.setSyncEngineMode("new")
        return IosMigrationAcceptResult(flipped = !drifted, summary = fresh.toIosSummary())
    }

    /** Current per-client sync-engine mode: `legacy` | `shadow` | `new`. Drives
     *  the Sync-tab "Sync engine" section (shows which engine is active). */
    @Throws(Throwable::class)
    suspend fun getSyncEngineMode(): String = settingsStore.getSyncEngineMode()

    /** Set the sync-engine mode directly. Used to revert `new` → `legacy`
     *  (the migration preview handles `legacy` → `new` via [acceptMigration]). */
    @Throws(Throwable::class)
    suspend fun setSyncEngineMode(mode: String) = settingsStore.setSyncEngineMode(mode)

    // ── AI Suggestions (Shuffleupagus) — home parity (#196) ──────────────
    private val aiRecommendationService: AiRecommendationService by lazy {
        AiRecommendationService(
            settingsStore = settingsStore,
            historyRepository = historyRepository,
            libraryRepository = libraryRepository,
            providers = mapOf(
                "chatgpt" to AiProviderEntry(chatGptProvider, "gpt-4o-mini"),
                "claude" to AiProviderEntry(claudeProvider, com.parachord.shared.ai.providers.ClaudeModels.DEFAULT),
                "gemini" to AiProviderEntry(geminiProvider, "gemini-2.0-flash"),
            ),
            metadataService = metadataService,
            cacheRead = { IosFileCache.read("ai_suggestions_cache.json") },
            cacheWrite = { IosFileCache.write("ai_suggestions_cache.json", it) },
        )
    }

    // CRITICAL (Kotlin/Native): these are Swift-bridged `suspend`s. An exception
    // that escapes one does NOT reach Swift's `try?` — Kotlin/Native aborts the
    // process at the ObjC bridge (terminateWithUnhandledException → SIGABRT). The
    // AI calls (live HTTP + JSON parse + disk read) throw routinely, so every body
    // is wrapped to return a safe default instead of throwing across the bridge.

    /** True when any AI provider (ChatGPT/Claude/Gemini) has a key configured. */
    @Throws(Throwable::class)
    suspend fun hasAiSuggestionsPlugin(): Boolean =
        try { aiRecommendationService.hasEnabledProvider() } catch (e: Exception) { false }

    /** Stale-while-revalidate: disk-cached AI suggestions (instant), or null. */
    @Throws(Throwable::class)
    suspend fun aiSuggestionsCached(): IosAiSuggestions? =
        try { aiRecommendationService.getCachedRecommendations()?.toIos() } catch (e: Exception) { null }

    /**
     * Fresh AI suggestions (a live provider call — 30–60s). On an error the
     * result has no suggestions, so the caller keeps the cached ones it's
     * showing, and the provider's message, which Home shows when nothing is
     * cached (Android's HomeViewModel). Never throws.
     */
    @Throws(Throwable::class)
    suspend fun loadAiSuggestions(): IosAiSuggestionsResult =
        try { IosAiSuggestionsResult(aiRecommendationService.loadRecommendations().toIos(), null) }
        catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w("IosContainer", "AI suggestions refresh failed: ${e.message}")
            // Android's Home shows the provider's message (HomeViewModel).
            IosAiSuggestionsResult(null, e.message ?: com.parachord.shared.ui.UiMessages.AI_SUGGESTIONS_UNKNOWN_ERROR)
        }

    /**
     * The saved suggestions with the artwork they were missing filled in
     * (desktop does this when it loads them), or null when there was nothing
     * to fill. Never throws.
     */
    @Throws(Throwable::class)
    suspend fun fillAiSuggestionArtwork(): IosAiSuggestions? =
        try { aiRecommendationService.fillMissingArtwork()?.toIos() }
        catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        }

    private fun AiRecommendations.toIos() = IosAiSuggestions(
        albums = albums.map { IosAiAlbumSuggestion(it.title, it.artist, it.reason, it.artworkUrl) },
        artists = artists.map { IosAiArtistSuggestion(it.name, it.reason, it.imageUrl) },
    )

    // ── In-app announcements — home parity (#196) ────────────────────────
    private val announcementsRepository: AnnouncementsRepository by lazy {
        AnnouncementsRepository(achordionClient, kvStore, appVersionString())
    }

    private fun appVersionString(): String =
        (NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String ?: "").trim()

    /** Fetch the announcement feed (cold start). Fire-and-forget; failures swallowed. */
    @Throws(Throwable::class)
    suspend fun refreshAnnouncements() { try { announcementsRepository.refreshNow() } catch (_: Exception) {} }

    /** Observe the top visible (surface/version-matched, not-dismissed) announcement. */
    fun watchTopAnnouncement(onEach: (IosAnnouncement?) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(announcementsRepository.visibleAnnouncements) { value ->
            val list = (value as? List<*>)?.filterIsInstance<Announcement>() ?: emptyList()
            onEach(list.firstOrNull()?.toIos())
        }

    /** Telemetry: "view" | "cta-click" | "dismiss". Fire-and-forget. */
    @Throws(Throwable::class)
    suspend fun trackAnnouncementEvent(id: String, event: String) {
        try { achordionClient.trackAnnouncementEvent(id, event) } catch (_: Exception) {}
    }

    /** Persistently dismiss an announcement (also fires the dismiss event). */
    @Throws(Throwable::class)
    suspend fun dismissAnnouncement(id: String) {
        try { announcementsRepository.dismiss(id) } catch (_: Exception) {}
    }

    private fun Announcement.toIos() = IosAnnouncement(
        id = id, title = title, body = body, severity = severity,
        ctaLabel = cta?.label, ctaUrl = cta?.url,
    )

    /** Prefilled GitHub-issue report for the last previewed plan. */
    fun migrationReport(): IosMigrationReport {
        val s = lastMigrationSummary
            ?: return IosMigrationReport("", "", "https://github.com/Parachord/parachord-mobile/issues/new")
        val version = (NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String ?: "").trim()
        val r = buildMigrationReport(s, version)
        return IosMigrationReport(r.title, r.body, r.githubUrl)
    }

    /** Run a full sync (gated internally on Settings → sync enabled). Returns
     *  the empty string on success, else the error message (so "Sync now" can
     *  surface WHY it failed instead of a generic toast). Safe to call from the
     *  foreground timer (which ignores the result). */
    @Throws(Throwable::class)
    suspend fun syncNow(): String = syncNowOutcome().error

    /** [syncNow] with the run's notices ("ListenBrainz rate-limited…"), for "Sync now". */
    @Throws(Throwable::class)
    suspend fun syncNowOutcome(): IosSyncOutcome {
        // CRITICAL (Kotlin/Native): this is a Swift-bridged `suspend` — an
        // exception that escapes it does NOT reach Swift's `try?`; Kotlin/Native
        // aborts the process at the ObjC bridge (Kotlin_ObjCExport_ExceptionAsNSError
        // → terminateWithUnhandledException → SIGABRT). syncAll() returns a result
        // rather than throwing, but a late Ktor SocketTimeoutException from a
        // cancelled child of its parallel id-hydration fan-out can still surface on
        // the NSURLSession thread and ride out through here. So swallow everything
        // (except cancellation) into the error string the caller already ignores.
        return try {
            ensureListenBrainzUsername()
            val r = syncEngine.syncAll()
            if (r.success) {
                Log.i("IosSync", "Sync OK")
                IosSyncOutcome("", r.notices)
            } else {
                Log.w("IosSync", "Sync failed: ${r.error}")
                IosSyncOutcome(r.error ?: "Sync failed", r.notices)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e   // never swallow cooperative cancellation
        } catch (e: Exception) {
            Log.w("IosSync", "Sync threw (swallowed at bridge): ${e.message}")
            IosSyncOutcome(e.message ?: "Sync error", emptyList())
        }
    }

    /** Sentinel returned by [syncNow] when a sync was already running (benign,
     *  not a failure) — the caller re-syncs when [watchSyncing] goes idle. */
    val syncInProgressMessage: String get() = SyncEngine.SYNC_IN_PROGRESS

    /** Observe whether ANY sync is currently running (manual, timer, etc.) so the
     *  UI can show a live "Syncing…" state regardless of who started it. */
    fun watchSyncing(onEach: (Boolean) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(syncEngine.syncing) { onEach((it as? Boolean) ?: false) }

    /** Observe the coarse current sync phase (tracks/albums/artists/playlists) or
     *  null when idle — lets the button show "Syncing… (playlists)" so we can see
     *  which phase a stuck sync is in. */
    fun watchSyncPhase(onEach: (String?) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(syncEngine.syncPhase) { onEach(it as? String) }

    /** Observe the STAGED sync-progress label — the Android status-header string
     *  ("Syncing Apple Music albums… (12/40)") — or null when idle. Built here in
     *  Kotlin so Swift just displays it; mirrors SettingsScreen.kt's label logic
     *  (message, falling back to a phase-name title, with "(current/total)" when
     *  total > 0). */
    fun watchSyncProgress(onEach: (String?) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(syncEngine.syncProgress) { value ->
            val p = value as? SyncEngine.SyncProgress
            onEach(p?.let { syncProgressLabel(it) })
        }

    private fun syncProgressLabel(p: SyncEngine.SyncProgress): String {
        val title = p.message.ifBlank {
            when (p.phase) {
                SyncEngine.SyncPhase.TRACKS -> "Syncing tracks"
                SyncEngine.SyncPhase.ALBUMS -> "Syncing albums"
                SyncEngine.SyncPhase.ARTISTS -> "Syncing artists"
                SyncEngine.SyncPhase.PLAYLISTS -> "Syncing playlists"
                else -> "Syncing…"
            }
        }
        return if (p.total > 0) "$title (${p.current}/${p.total})" else title
    }

    /**
     * LB sync needs BOTH the token and the username. The plugin config derives
     * the username from the token via `validateToken` on entry, but if that
     * didn't stick (token entered before that was wired, or a transient validate
     * failure) the username is blank and LB sync can't fetch the user's
     * playlists. Re-derive + persist it here so a sync self-heals. No-op when the
     * token is absent or the username is already known.
     */
    private suspend fun ensureListenBrainzUsername() {
        val token = settingsStore.getListenBrainzToken()
        if (token.isNullOrBlank()) return
        if (!settingsStore.getListenBrainzUsername().isNullOrBlank()) return
        val username = try { listenBrainzClient.validateToken(token) } catch (e: Exception) { null }
        if (!username.isNullOrBlank()) {
            settingsStore.setListenBrainzUsername(username)
            Log.i("IosSync", "Derived ListenBrainz username from token")
        } else {
            Log.w("IosSync", "Could not derive ListenBrainz username — token may be invalid")
        }
    }

    /** Sweep expired song, album and artist tombstones once per launch (Android parity). */
    @Throws(Throwable::class)
    suspend fun pruneTombstonesOnLaunch() {
        try { tombstoneService.pruneAll() } catch (_: Exception) {}
    }

    /** One-time repair of track lengths saved in seconds instead of ms (#349,
     *  Android parity). Idempotent; never throws to Swift. */
    @Throws(Throwable::class)
    suspend fun migrateDurationUnitsOnLaunch() {
        try { com.parachord.shared.db.DurationUnitMigration.runOnce(sqlDriver, kvStore) } catch (_: Exception) {}
    }

    /** One-time repair of Apple Music library ids saved where a catalog id
     *  belongs (#265, Android parity). Idempotent; never throws to Swift. */
    @Throws(Throwable::class)
    suspend fun repairAppleMusicLibraryIdsOnLaunch() {
        try { com.parachord.shared.db.AppleMusicLibraryIdRepair.runOnce(sqlDriver, kvStore) } catch (_: Exception) {}
        // One-time redate of collection items saved as 1970 (#508); same launch hook.
        try { com.parachord.shared.db.CollectionAddedAtRepair.runOnce(sqlDriver, kvStore) } catch (_: Exception) {}
    }

    /** Persist the Apple Music Music User Token (acquired Swift-side via
     *  SKCloudServiceController). Enables the Apple Music library API for sync. */
    @Throws(Throwable::class)
    suspend fun setAppleMusicUserToken(token: String) = settingsStore.setAppleMusicUserToken(token)
    @Throws(Throwable::class)
    suspend fun hasAppleMusicUserToken(): Boolean = !settingsStore.getAppleMusicUserToken().isNullOrBlank()

    /**
     * Disconnect Apple Music (desktop `disconnectAppleMusic`, Android
     * `SettingsViewModel.disconnectAppleMusic`): forget the Music User Token and,
     * like Android, take Apple Music out of the enabled sync providers so sync
     * stops calling the library API without one. Synced items and their links
     * stay, so reconnecting resumes where it left off. The reauth banner is
     * cleared too: a deliberate disconnect isn't a stale token to fix.
     * The resolver side (active list, cached sources) is the caller's.
     */
    @Throws(Throwable::class)
    suspend fun disconnectAppleMusic() {
        settingsStore.clearAppleMusicUserToken()
        syncEngine.clearAppleMusicReauth()
        val providers = settingsStore.getEnabledSyncProviders()
        if ("applemusic" in providers) {
            val current = providers - "applemusic"
            settingsStore.setEnabledSyncProviders(current)
            val s = settingsStore.getSyncSettings()
            settingsStore.saveSyncSettings(s.copy(enabled = current.isNotEmpty()))
        }
    }
    /** The ES256 dev token SKCloudServiceController.requestUserToken needs. */
    @Throws(Throwable::class)
    suspend fun appleMusicDeveloperToken(): String = appConfig.appleMusicDeveloperToken

    /** Remaining Spotify rate-limit cooldown in ms (0 = clear). PURELY LOCAL —
     *  reads the persisted cooldown timestamp and subtracts now; hits NO Spotify
     *  endpoint, so calling it can't extend the window. Surfaced in Library Sync
     *  so a 429/abuse cooldown is visible instead of a mystery "Failed". */
    fun spotifyCooldownRemainingMs(): Long = spotifyClient.rateLimitRemainingMs()

    private val spotifyPlayRequests by lazy {
        com.parachord.shared.api.SpotifyPlayRequests(lookupTrack = { spotifyClient.getTrack(it) })
    }

    /**
     * The Web API play request for one Spotify track: its album + an offset,
     * or bare `uris` when the album can't be looked up. Spotify's Android app
     * plays nothing for a bare `uris` play (see `SpotifyPlayRequests`); iOS
     * sends the same request so the two platforms play alike.
     */
    @Throws(Throwable::class)
    suspend fun spotifyPlayRequest(trackUri: String): com.parachord.shared.api.SpPlaybackRequest =
        spotifyPlayRequests.forTrack(trackUri)

    /** The same, starting [startMs] into the track (`position_ms`, a resumed track, #657). */
    @Throws(Throwable::class)
    suspend fun spotifyPlayRequest(trackUri: String, startMs: Long): com.parachord.shared.api.SpPlaybackRequest =
        spotifyPlayRequests.forTrack(trackUri, startMs)

    // ── Sync settings (Phase 1 toggles for the iOS Settings screen) ──────
    @Throws(Throwable::class)
    suspend fun isSyncEnabled(): Boolean = settingsStore.getSyncSettings().enabled

    /**
     * Effective per-provider sync state = master switch ON **and** provider in
     * the enabled set. The set defaults to `{spotify}` even when sync is off, so
     * membership alone would wrongly show Spotify "on" on a fresh install — gate
     * on the master flag too.
     */
    @Throws(Throwable::class)
    suspend fun isProviderSyncEnabled(providerId: String): Boolean =
        settingsStore.getSyncSettings().enabled && providerId in settingsStore.getEnabledSyncProviders()

    // ── Per-resolver volume offsets (desktop parity) ─────────────────
    // Scalar signatures on purpose: Kotlin's Map<String, Int> bridges to
    // [String: KotlinInt], which makes every Swift call site box and unbox.

    /** Stored dB offset for [resolverId] (0 when unset). */
    @Throws(Throwable::class)
    suspend fun resolverVolumeOffsetDb(resolverId: String): Int =
        settingsStore.getResolverVolumeOffsets()[resolverId] ?: 0

    @Throws(Throwable::class)
    suspend fun setResolverVolumeOffsetDb(resolverId: String, db: Int) {
        val clamped = db.coerceIn(ResolverVolume.MIN_OFFSET_DB, ResolverVolume.MAX_OFFSET_DB)
        settingsStore.setResolverVolumeOffsets(
            settingsStore.getResolverVolumeOffsets() + (resolverId to clamped),
        )
    }

    /**
     * The 0–100 volume [resolverId] should play at.
     *
     * Base is fixed at 100 because iOS has no in-app volume slider — the
     * offsets attenuate from full. See
     * docs/plans/2026-09-20-ios-volume-normalizer-design.md.
     */
    @Throws(Throwable::class)
    suspend fun resolverVolumePercent(resolverId: String): Int =
        ResolverVolume.effectiveVolumePercent(100, resolverVolumeOffsetDb(resolverId))

    /** Whether a slider should be offered at all: false for Apple Music
     *  (system volume), embedded pages, and Spotify (the phone's volume). */
    fun isResolverVolumeControllable(resolverId: String): Boolean =
        resolverVolumeControl(resolverId).controllable

    /** Short reason shown beside a disabled slider, or null when controllable. */
    fun resolverVolumeDisabledReason(resolverId: String): String? =
        resolverVolumeControl(resolverId).reason

    /** The line under Spotify's row ("Spotify on this phone plays at your phone's volume."), else null. */
    fun resolverVolumeDeviceTip(resolverId: String, pluginName: String): String? =
        resolverVolumeControl(resolverId)
            .takeIf { it.tipKind == ResolverVolume.TipKind.DEVICE }
            ?.tip(pluginName)

    /** Decided by the plug-in's declared capabilities (shared rule); embed
     *  pages can't take a volume on iOS (WebKit ignores a media element's
     *  `volume`), so `embedVolumeApplies` is false here, and Apple Music's
     *  native player has no volume (`webPlayerVolumeApplies` false). */
    private fun resolverVolumeControl(resolverId: String): ResolverVolume.VolumeControl =
        ResolverVolume.controllability(
            pluginManager.plugins.value.firstOrNull { it.id == resolverId }?.capabilities,
            embedVolumeApplies = false,
            playsAtPhoneVolume = ResolverVolume.playsAtPhoneVolume(resolverId),
        )

    @Throws(Throwable::class)
    suspend fun lastSyncAtMs(): Long = settingsStore.lastSyncAtFlow.first()

    // ── Per-provider sync selection (axes + playlist picker) ──────────────
    // Backs the iOS provider-config sheet. Axes and the playlist selection are
    // both per-provider in shared `SettingsStore`; these are thin flat wrappers
    // for Swift.

    /** The axes this provider syncs (subset of tracks/albums/artists/playlists). */
    @Throws(Throwable::class)
    suspend fun getSyncCollections(providerId: String): List<String> =
        settingsStore.getSyncCollectionsForProvider(providerId).toList()

    @Throws(Throwable::class)
    suspend fun setSyncCollections(providerId: String, axes: List<String>) {
        settingsStore.setSyncCollectionsForProvider(providerId, axes.toSet())
    }

    /** "ALL" | "NONE" | "SELECTED" — the provider's playlist-push mode. */
    @Throws(Throwable::class)
    suspend fun getPlaylistSelectionMode(providerId: String): String =
        settingsStore.getPlaylistSelection(providerId).mode.name

    /** Local playlist ids selected when mode == SELECTED. */
    @Throws(Throwable::class)
    suspend fun getPlaylistSelectionIds(providerId: String): List<String> =
        settingsStore.getPlaylistSelection(providerId).localPlaylistIds.toList()

    @Throws(Throwable::class)
    suspend fun setPlaylistSelection(providerId: String, mode: String, ids: List<String>) {
        val m = when (mode) {
            "NONE" -> com.parachord.shared.sync.PlaylistSyncMode.NONE
            "SELECTED" -> com.parachord.shared.sync.PlaylistSyncMode.SELECTED
            else -> com.parachord.shared.sync.PlaylistSyncMode.ALL
        }
        settingsStore.setPlaylistSelection(
            providerId,
            com.parachord.shared.sync.ProviderPlaylistSelection(m, ids.toSet()),
        )
    }

    /** How many synced items a provider has for an axis (tracks/albums/artists/
     *  playlists) — drives the keep/remove prompt when an axis is deselected. */
    @Throws(Throwable::class)
    suspend fun countSyncedItems(providerId: String, axis: String): Int =
        syncEngine.countItemsForProviderAxis(providerId, axis).toInt()

    /** Remove the items a provider contributed for [axis]. Items also synced from
     *  another provider survive (lose just this provider's source). */
    @Throws(Throwable::class)
    suspend fun removeSyncedItems(providerId: String, axis: String): Int =
        syncEngine.removeItemsForProviderAxis(providerId, axis).toInt()

    /** Persisted playlists-screen sort key (matches Android's PlaylistSort.name). */
    @Throws(Throwable::class)
    suspend fun getPlaylistsSort(): String? = settingsStore.getSortPlaylists()
    @Throws(Throwable::class)
    suspend fun setPlaylistsSort(sort: String) { settingsStore.setSortPlaylists(sort) }

    /** Persisted Collection per-tab sort keys (match Android's
     *  {Track,Album,Artist,Friend}Sort.name) — restored across launches (#250). */
    @Throws(Throwable::class)
    suspend fun getTracksSort(): String? = settingsStore.getSortTracks()
    @Throws(Throwable::class)
    suspend fun setTracksSort(sort: String) { settingsStore.setSortTracks(sort) }
    @Throws(Throwable::class)
    suspend fun getAlbumsSort(): String? = settingsStore.getSortAlbums()
    @Throws(Throwable::class)
    suspend fun setAlbumsSort(sort: String) { settingsStore.setSortAlbums(sort) }
    @Throws(Throwable::class)
    suspend fun getArtistsSort(): String? = settingsStore.getSortArtists()
    @Throws(Throwable::class)
    suspend fun setArtistsSort(sort: String) { settingsStore.setSortArtists(sort) }
    @Throws(Throwable::class)
    suspend fun getFriendsSort(): String? = settingsStore.getSortFriends()
    @Throws(Throwable::class)
    suspend fun setFriendsSort(sort: String) { settingsStore.setSortFriends(sort) }

    // ── XSPF import + hosted polling (#254) ───────────────────────────────────
    val hostedXspfService: com.parachord.shared.playlist.HostedXspfService by lazy {
        com.parachord.shared.playlist.HostedXspfService(
            httpClient = httpClient,
            libraryRepository = libraryRepository,
            playlistDao = playlistDao,
            playlistTrackDao = playlistTrackDao,
            imageEnrichmentService = imageEnrichmentService,
            // A document that's gone becomes a snapshot (#872): one rule, the updater's.
            markGone = { p -> playlistLinkUpdater.markGone(p, serviceName = null) },
        )
    }

    /** Import a local `.xspf` file's contents (Files-app picker → string). */
    @Throws(Exception::class)
    suspend fun importLocalXspf(content: String): com.parachord.shared.playlist.XspfImportResult =
        hostedXspfService.importLocalXspf(content)

    /** Import an XSPF playlist from an HTTPS URL → a hosted (polled) playlist. */
    @Throws(Exception::class)
    suspend fun importHostedXspf(url: String): com.parachord.shared.playlist.XspfImportResult =
        hostedXspfService.importHostedXspf(url)

    /** Re-fetch every hosted XSPF playlist; replace tracks on content change.
     *  Driven from a foreground timer + launch poll in the SwiftUI shell. */
    @Throws(Throwable::class)
    suspend fun pollHostedPlaylists() {
        hostedXspfService.pollAll()
        // Kept-updated service links an hour since their last check (#689).
        playlistLinkUpdater.refreshDueServiceLinks()
    }

    /**
     * What to ask before importing a playlist link (#689, shared
     * `playlistImportQuestion`), or null to import at once. [confirmsExternalLink]
     * for `parachord://import`, which is always confirmed.
     */
    @Throws(Throwable::class)
    suspend fun playlistImportQuestion(url: String, confirmsExternalLink: Boolean): IosImportQuestion? =
        try {
            playlistUrlImporter.importQuestion(url, confirmsExternalLink)?.let { q ->
                IosImportQuestion(
                    title = q.title,
                    blurb = q.description,
                    confirmLabel = q.confirmLabel,
                    cancelLabel = q.cancelLabel,
                    options = q.options.map {
                        IosImportOption(keepsUpdated = it.mode == com.parachord.shared.playlist.PlaylistUpdateMode.AUTO, label = it.label, hint = it.hint)
                    },
                )
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }

    /**
     * Import a playlist link with the person's answer: [keepUpdated] 1 kept
     * updated, 0 a snapshot, -1 not asked. Never throws: a failure comes back
     * as its message in words (shared `PlaylistUpdateCopy.importFailed`).
     */
    @Throws(Throwable::class)
    suspend fun importPlaylistLink(url: String, keepUpdated: Int): IosImportOutcome = try {
        val r = playlistUrlImporter.importFromUrl(url, autoUpdate = when (keepUpdated) { 1 -> true; 0 -> false; else -> null })
        IosImportOutcome(r.playlistId, r.playlistName, r.trackCount, failure = null)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("IosContainer", "importPlaylistLink failed: ${e.message}")
        IosImportOutcome(null, "", 0, failure = com.parachord.shared.playlist.PlaylistUpdateCopy.importFailed(e))
    }

    /** The playlist page's Auto-update control for a link import (#898, shared `playlistLinkPage`), else null. */
    @Throws(Throwable::class)
    suspend fun playlistLinkPage(playlistId: String): IosPlaylistLinkPage? =
        playlistDao.getById(playlistId)?.let { com.parachord.shared.playlist.playlistLinkPage(it) }?.let(::IosPlaylistLinkPage)

    /** Do an Auto-update menu item ([IosAutoUpdateItem.actionId]); returns what to tell the person. */
    @Throws(Throwable::class)
    suspend fun performPlaylistLinkAction(playlistId: String, actionId: String): String =
        playlistLinkUpdater.perform(playlistId, com.parachord.shared.playlist.PlaylistLinkAction.valueOf(actionId))

    /** Import a playlist from a link: the shared importer (Android's too), on the
     *  same resolver a play/playlist link uses — native Spotify / Apple Music,
     *  then whichever plugin claims the URL — with hosted XSPF as the fallback. */
    @Throws(Exception::class)
    suspend fun importPlaylistFromUrl(url: String): com.parachord.shared.playlist.XspfImportResult =
        playlistUrlImporter.importFromUrl(url)

    /**
     * [importPlaylistFromUrl] under a stable key ([PlaylistUrlImporter]'s `savedKey`):
     * a recommended service playlist passes `recommendedPlaylistKey(url)`, so saving
     * it again opens the first copy instead of making another.
     */
    @Throws(Exception::class)
    suspend fun importPlaylistFromUrl(url: String, savedKey: String): com.parachord.shared.playlist.XspfImportResult =
        playlistUrlImporter.importFromUrl(url, savedKey)

    /** Saves a recommended playlist kept updated (#865); the same saver as Android's, shared. */
    private val servicePlaylistSaver: com.parachord.shared.playlist.ServicePlaylistSaver by lazy {
        com.parachord.shared.playlist.ServicePlaylistSaver(
            findSaved = { u -> playlistUrlImporter.findImported(u, recommendedPlaylistKey(u)) },
            importKeptUpdated = { u, cover ->
                playlistUrlImporter.importFromUrl(u, savedKey = recommendedPlaylistKey(u), autoUpdate = true, coverArt = cover).playlistId
            },
        )
    }

    /**
     * Save a recommended service playlist, kept updated, without opening it (#865): the card
     * menu's Save to Playlists and the opened view's Save. Never throws; the result carries
     * what to say and the Open action's link (`parachord://playlist/<id>`).
     */
    @Throws(Throwable::class)
    suspend fun saveServicePlaylist(url: String, name: String, coverArt: String?): IosServicePlaylistSave {
        val r = servicePlaylistSaver.save(url, name, coverArt)
        return IosServicePlaylistSave(
            outcome = r.outcome.name,
            message = r.message,
            playlistId = r.playlistId,
            openLabel = r.openLabel,
            openLink = r.openLink,
        )
    }

    /** Whether a saved playlist has this id (a `parachord://playlist/<id>` link opens it; else a weekly playlist). */
    @Throws(Throwable::class)
    suspend fun hasSavedPlaylist(id: String): Boolean = playlistDao.getById(id) != null

    /** The key a recommended service playlist is saved under (shared `recommendedPlaylistKey`). */
    fun recommendedPlaylistKey(url: String): String =
        com.parachord.shared.recommendations.recommendedPlaylistKey(url)

    /** Playlist link → tracks: native Spotify / Apple Music, then whichever plugin claims the URL. */
    private val providerPlaylistResolver: com.parachord.shared.deeplink.ProviderPlaylistResolver by lazy {
        com.parachord.shared.deeplink.ProviderPlaylistResolver(
            spotifyClient, appleMusicClient, httpClient,
            appleMusicDeveloperToken = appConfig.appleMusicDeveloperToken,
            spotifyAccessToken = { settingsStore.getSpotifyAccessToken() },
            pluginLookupPlaylistJson = { url ->
                // Brings soundcloud.axe's token up to date before the lookup.
                pluginManager.ensureInitialized()
                // A gone playlist names its plug-in (#872), for a play link's message.
                com.parachord.shared.plugin.lookupPlaylistNamingGone(url, { pluginManager.playlistLookupPluginName(it) }) {
                    resolverRuntime.lookupPlaylist(it)
                }
            },
        )
    }

    private val playlistUrlImporter: com.parachord.shared.playlist.PlaylistUrlImporter by lazy {
        com.parachord.shared.playlist.PlaylistUrlImporter(
            providerPlaylists = providerPlaylistResolver,
            importHostedXspf = { u, autoUpdate -> hostedXspfService.importHostedXspf(u, autoUpdate) },
            createPlaylist = { playlist, tracks -> libraryRepository.createPlaylistWithTracks(playlist, tracks) },
            findPlaylist = { id -> playlistDao.getById(id) },
            playlistLookupPluginName = { u -> pluginManager.playlistLookupPluginName(u) },
            replaceTracks = { id, tracks, sig -> libraryRepository.replaceLinkImportTracks(id, tracks, sig) },
            findLinkImport = { u, key -> playlistDao.getLinkImport(u, key) },
            storeSourceUrl = { id, u -> playlistDao.setSourceUrlIfMissing(id, u) },
        )
    }

    /** Keeps link-imported playlists up to date (#689); the same class Android wires. */
    private val playlistLinkUpdater: com.parachord.shared.playlist.PlaylistLinkUpdater by lazy {
        com.parachord.shared.playlist.PlaylistLinkUpdater(
            findPlaylist = { id -> playlistDao.getById(id) },
            linkPlaylists = { playlistDao.getHosted() },
            saveAutoUpdate = { id, auto -> playlistDao.setAutoUpdate(id, auto) },
            refreshServiceLink = { p -> playlistUrlImporter.refreshServiceLink(p) },
            checkHostedXspf = { p -> hostedXspfService.check(p) },
            lastCheckedAt = { id -> settingsStore.getPlaylistLinkCheckedAt(id) },
            setLastCheckedAt = { id, at -> settingsStore.setPlaylistLinkCheckedAt(id, at) },
            // A source that's gone (#872): kept until a screen in front shows it
            // (a background task often finds it), then the coordinator's notice.
            notify = { message -> pendingNotices.post(message) },
        )
    }

    /** Messages raised while nothing may be on screen (#872, shared `PendingNotices`). */
    private val pendingNotices by lazy { com.parachord.shared.ui.PendingNotices(kvStore) }

    /** Notices for a screen that is up (no KvStore: nothing survives the process). */
    private val liveNotices by lazy { com.parachord.shared.ui.PendingNotices() }

    /**
     * Calls [onChange] on the main thread whenever messages are waiting, so
     * `RootView` can show them while the app is in front ([takePendingNotice]).
     */
    fun watchPendingNotices(onChange: (Boolean) -> Unit): Cancellable {
        // Both queues: the persisted one (work that outlived its screen, #872) and the
        // live one a context menu posts to.
        val watcher = FlowWatcher(appScope)
        val a = watcher.watch(pendingNotices.pending) { list ->
            onChange((list as? List<*>)?.isNotEmpty() == true || liveNotices.peek() != null)
        }
        val b = watcher.watch(liveNotices.pending) { list ->
            onChange((list as? List<*>)?.isNotEmpty() == true || pendingNotices.peek() != null)
        }
        return Cancellable {
            a.cancel()
            b.cancel()
        }
    }

    /** The oldest message waiting to be shown, removed; null when none. */
    fun takePendingNotice(): String? = pendingNotices.take() ?: liveNotices.take()

    /**
     * A one-off message for the phone's notice bar, from anywhere the UI can't reach
     * the coordinator (an artist or album with nothing to play, the same words Android
     * shows). Ephemeral, like Android's `showNotice`: it is not persisted, so a
     * backgrounded app doesn't show a stale "Nothing by X to play" at the next launch
     * — work that outlives the screen uses [pendingNotices] instead (#872).
     */
    fun postNotice(message: String) {
        liveNotices.post(message)
    }

    /** Add/follow a friend by username or "service:username" / profile URL (#198,
     *  FAB "Add Friend"). Returns null on success, else a user-facing error. */
    @Throws(Throwable::class)
    suspend fun addFriend(input: String): String? =
        when (val r = friendsRepository.addFriend(input)) {
            is com.parachord.shared.model.Resource.Success<*> -> null
            is com.parachord.shared.model.Resource.Error -> r.message
            else -> "Could not add friend"
        }

    /** Local playlists eligible to push to [providerId] (the picker's rows). */
    @Throws(Throwable::class)
    suspend fun getPushablePlaylists(providerId: String): List<IosSyncPlaylist> =
        playlistDao.getAllSync()
            .filter { it.name.isNotBlank() && com.parachord.shared.sync.isPlaylistPushCandidate(it, providerId) }
            .map { IosSyncPlaylist(id = it.id, name = it.name, trackCount = it.trackCount) }

    /**
     * Enable/disable one provider for sync. Mirrors the relevant slice of
     * Android's sync wizard: seeds default per-provider axes (Spotify gets all
     * four; ListenBrainz is playlists-only) and flips the global `enabled` flag
     * on iff any provider is on, satisfying both SyncEngine gates (global axes +
     * per-provider collections). When sync is currently OFF, the enabled-set is
     * rebuilt from scratch (ignoring the default `{spotify}`) so enabling one
     * provider never silently lights up another.
     */
    @Throws(Throwable::class)
    suspend fun setSyncProviderEnabled(providerId: String, enabled: Boolean) {
        val masterOn = settingsStore.getSyncSettings().enabled
        val current = if (masterOn) settingsStore.getEnabledSyncProviders().toMutableSet() else mutableSetOf()
        if (enabled) {
            current.add(providerId)
            val axes = if (providerId == "listenbrainz") setOf("playlists")
                       else setOf("tracks", "albums", "artists", "playlists")
            settingsStore.setSyncCollectionsForProvider(providerId, axes)
        } else {
            current.remove(providerId)
        }
        settingsStore.setEnabledSyncProviders(current)
        val s = settingsStore.getSyncSettings()
        settingsStore.saveSyncSettings(
            s.copy(
                enabled = current.isNotEmpty(),
                syncTracks = true, syncAlbums = true, syncArtists = true, syncPlaylists = true,
            ),
        )
    }

    /**
     * Disable a provider's sync. [removeItems] = true deletes items sourced ONLY
     * by this provider; items also synced from another provider survive (lose
     * just this provider's source). Then drops it from the enabled set + flips
     * the master flag off iff no providers remain. (Keep = removeItems false.)
     */
    @Throws(Throwable::class)
    suspend fun disableSyncProvider(providerId: String, removeItems: Boolean) {
        val remaining = syncEngine.disableProvider(providerId, removeItems)
        val s = settingsStore.getSyncSettings()
        settingsStore.saveSyncSettings(s.copy(enabled = remaining.isNotEmpty()))
    }

    // Shared FriendsRepository — full add/remove/pin/sync/activity surface.
    // Backs the Collection → Friends tab (#195). Mirrors AndroidModule's binding.
    val friendsRepository: FriendsRepository by lazy {
        FriendsRepository(
            friendDao = friendDao,
            lastFmClient = lastFmClient,
            listenBrainzClient = listenBrainzClient,
            metadataService = metadataService,
            settingsStore = settingsStore,
            lastFmApiKey = appConfig.lastFmApiKey,
        )
    }

    // ── Collection (#195) — DAO-backed facade ──────────────────────────
    // Mirrors the NON-SYNC slice of the shared LibraryRepository. Deliberately
    // does NOT construct LibraryRepository (its ctor requires SyncEngine — that's
    // the #194 epic). Decision recorded in docs/plans/2026-06-17-ios-collection-195.md.
    // Reads are reactive (FlowWatcher → Swift callback, cancel on disappear).

    // The three lists are the shared CollectionRepository's (#713): saved
    // music and local files merged, one row per song, one card per album,
    // local-only artists unfollowed. Android's Collection draws the same.
    fun watchCollectionTracks(onEach: (List<Track>) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(collectionRepository.songs) { onEach((it as? List<Track>) ?: emptyList()) }
    /** The Albums and Artists tabs' sorts and filter, which [watchCollectionAlbums]
     *  and [watchCollectionArtists] sort by (#713 review 2). */
    private val collectionAlbumSort = MutableStateFlow(AlbumSort.DEFAULT)
    private val collectionArtistSort = MutableStateFlow(ArtistSort.DEFAULT)
    private val collectionQuery = MutableStateFlow("")

    /** The Collection's sorts or filter changed: the tabs sort again, off the main thread. */
    fun setCollectionView(albumSort: AlbumSort, artistSort: ArtistSort, query: String) {
        collectionAlbumSort.value = albumSort
        collectionArtistSort.value = artistSort
        collectionQuery.value = query
    }

    /** The Albums tab sorted and filtered (shared `shownAlbumCards`): sorted once
     *  per change of the cards, sort or filter; a found cover doesn't sort again. */
    fun watchCollectionAlbums(onEach: (List<IosCollectionAlbum>) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(
            com.parachord.shared.library.shownAlbumCards(
                collectionRepository.albums, collectionAlbumSort, collectionQuery, collectionArtLookup.looked,
            ).map { shown -> shown.map { IosCollectionAlbum(it.card, it.art) } }
                .flowOn(kotlinx.coroutines.Dispatchers.Default),
        ) { onEach((it as? List<IosCollectionAlbum>) ?: emptyList()) }

    /** The Artists tab sorted and filtered (shared `shownArtistCards`). */
    fun watchCollectionArtists(onEach: (List<IosCollectionArtist>) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(
            com.parachord.shared.library.shownArtistCards(
                collectionRepository.artists, collectionArtistSort, collectionQuery, collectionArtLookup.looked,
            ).map { shown -> shown.map { IosCollectionArtist(it.card, it.art) } }
                .flowOn(kotlinx.coroutines.Dispatchers.Default),
        ) { onEach((it as? List<IosCollectionArtist>) ?: emptyList()) }

    /** The Albums and Artists tabs' counts (every card, before the filter). */
    fun watchCollectionCounts(onEach: (IosCollectionCounts) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(
            combine(collectionRepository.albums, collectionRepository.artists) { al, ar -> IosCollectionCounts(al.size, ar.size) }
                .distinctUntilChanged(),
        ) { (it as? IosCollectionCounts)?.let(onEach) }

    /** Covers and photos for the Collection's cards that came without one (shared with Android). */
    private val collectionArtLookup: CollectionArtLookup by lazy {
        CollectionArtLookup(
            albumArt = { title, artist -> imageEnrichmentService.enrichAlbumArt(title, artist) },
            artistImage = { name -> imageEnrichmentService.enrichArtistImage(name) },
            scope = appScope,
        )
    }

    /** An album card came on screen: look its cover up if it has none. */
    fun collectionAlbumShown(album: IosCollectionAlbum) = collectionArtLookup.albumShown(album.card)

    /** An artist card came on screen: look its photo up if it has none. */
    fun collectionArtistShown(artist: IosCollectionArtist) = collectionArtLookup.artistShown(artist.card)

    /**
     * "Remove from Collection" on an album card: every saved copy it stands for
     * is removed, and its local files' album is hidden; a local-only card is
     * only hidden (`CollectionRepository.removeAlbum`).
     */
    @Throws(Throwable::class)
    suspend fun removeCollectionAlbum(album: IosCollectionAlbum) { collectionRepository.removeAlbum(album.card) }

    /**
     * What an album card's Play and Queue play: its own tracks (merged copies
     * and files), else the saved album's stored tracks, under the album page's
     * context. Null when it has none.
     */
    @Throws(Throwable::class)
    suspend fun collectionAlbumQueue(album: IosCollectionAlbum): com.parachord.shared.playback.CatalogQueue? {
        val tracks = CollectionLibrary.albumCardTracks(album.card) { id -> libraryRepository.getAlbumTracks(id).first() }
        if (tracks.isEmpty()) return null
        return com.parachord.shared.playback.CatalogQueue(
            tracks,
            com.parachord.shared.playback.CatalogQueues.albumContext(album.title, album.artist),
        )
    }
    fun watchCollectionFriends(onEach: (List<Friend>) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(friendsRepository.getAllFriends()) { onEach((it as? List<Friend>) ?: emptyList()) }

    // Refresh each friend's cached now-playing (mirrors Android's friend activity
    // refresh on the Friends tab). User-triggered refreshes bypass the 30 s cooldown.
    fun refreshFriendsActivity() { appScope.launch { runCatching { friendsRepository.refreshAllActivity(force = true) } } }
    @Throws(Throwable::class)
    suspend fun removeFriend(friendId: String) { friendsRepository.removeFriend(friendId) }
    @Throws(Throwable::class)
    suspend fun pinFriend(friendId: String, pinned: Boolean) { friendsRepository.pinFriend(friendId, pinned) }

    // ── #235 Listen Along & Friends ────────────────────────────────────
    /** Import the user's ListenBrainz following + Last.fm friends into the local
     *  DB (mirrors Android's FriendsViewModel.init). Without this the Collection
     *  Friends tab / sidebar stay empty even when LB/Last.fm are connected — the
     *  reactive flows only ever show what's been imported. Fire-and-forget. */
    fun syncFriends() { appScope.launch { runCatching { friendsRepository.syncFriendsFromServices() } } }

    /** Pinned friends only — drives the sidebar FRIENDS section (mirrors Android's
     *  DrawerContent). Sorted on-air-first in the UI. */
    fun watchPinnedFriends(onEach: (List<Friend>) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(friendsRepository.getPinnedFriends()) { onEach((it as? List<Friend>) ?: emptyList()) }

    /** App-level On-Air trigger (mirrors Android MainViewModel's 2-min cycle):
     *  refresh every friend's now-playing, then auto-pin on-air / auto-unpin offline
     *  so currently-listening friends surface into the sidebar. Fire-and-forget. */
    fun refreshFriendsAndAutoPin() {
        appScope.launch {
            runCatching {
                friendsRepository.refreshAllActivity()
                friendsRepository.updateAutoPins()
            }
        }
    }

    @Throws(Throwable::class)
    suspend fun getFriend(friendId: String): Friend? = friendsRepository.getFriendById(friendId)

    /** The friend a `parachord://friend/{id}` link names: id, username or name (#470). */
    @Throws(Throwable::class)
    suspend fun findFriendForLink(key: String): Friend? = friendsRepository.findFriendForLink(key)

    // ── Deep links (#228) ───────────────────────────────────────────────
    /**
     * Whether a `parachord://` link starts a play (shared
     * [com.parachord.shared.deeplink.startsPlayback], #604). Swift marks the
     * run as soon as one arrives, so the saved-queue restore doesn't land on
     * top of it while it searches.
     */
    fun deepLinkStartsPlayback(
        scheme: String?,
        host: String?,
        path: List<String>,
        query: Map<String, String>,
    ): Boolean {
        if (scheme != "parachord") return false
        return DeepLinkParser.parse(SimpleDeepLinkUri(scheme, host, path, query)).startsPlayback()
    }

    /**
     * Parse a `parachord://` URL into a flat [IosDeepLinkCommand] for Swift to
     * dispatch. Swift extracts scheme/host/path/query via `URLComponents`
     * (reliable percent-decoding) and passes them here; the shared
     * [DeepLinkParser] produces a [DeepLinkAction], which we flatten to a
     * Swift-friendly DTO (the iOS guide's "flatten nested types" pattern).
     * Returns a command with `kind = "unsupported"` for parsed-but-deferred or
     * unrecognized links so the caller can ack honestly. Null only when the
     * scheme isn't ours.
     */
    fun parseDeepLink(
        scheme: String?,
        host: String?,
        path: List<String>,
        query: Map<String, String>,
    ): IosDeepLinkCommand? {
        if (scheme != "parachord") return null
        val action = DeepLinkParser.parse(SimpleDeepLinkUri(scheme, host, path, query))
        return when (action) {
            is DeepLinkAction.Play -> IosDeepLinkCommand("play", artist = action.artist, title = action.title)
            is DeepLinkAction.Control -> IosDeepLinkCommand("control", action = action.action)
            is DeepLinkAction.QueueAdd -> IosDeepLinkCommand("queueAdd", artist = action.artist, title = action.title, album = action.album)
            is DeepLinkAction.QueueClear -> IosDeepLinkCommand("queueClear")
            is DeepLinkAction.Shuffle -> IosDeepLinkCommand("shuffle", shuffleOn = action.enabled)
            is DeepLinkAction.Volume -> IosDeepLinkCommand("volume", level = action.level)
            is DeepLinkAction.ListenAlong -> IosDeepLinkCommand("listenAlong", service = action.service, user = action.user)
            is DeepLinkAction.NavigateHome -> IosDeepLinkCommand("navHome")
            is DeepLinkAction.NavigateArtist -> IosDeepLinkCommand("navArtist", name = action.name, tab = action.tab)
            is DeepLinkAction.NavigateAlbum -> IosDeepLinkCommand("navAlbum", artist = action.artist, title = action.title)
            is DeepLinkAction.NavigateLibrary -> IosDeepLinkCommand("navLibrary", tab = action.tab)
            is DeepLinkAction.NavigateHistory -> IosDeepLinkCommand("navHistory", tab = action.tab?.segment, period = action.period)
            is DeepLinkAction.NavigateFriend -> IosDeepLinkCommand("navFriend", id = action.id, tab = action.tab?.segment, period = action.period)
            is DeepLinkAction.NavigateRecommendations -> IosDeepLinkCommand("navRecommendations", tab = action.tab)
            is DeepLinkAction.NavigateCharts -> IosDeepLinkCommand("navCharts")
            is DeepLinkAction.NavigateCriticalDarlings -> IosDeepLinkCommand("navCritical")
            is DeepLinkAction.NavigatePlaylists -> IosDeepLinkCommand("navPlaylists")
            is DeepLinkAction.NavigatePlaylist -> IosDeepLinkCommand("navPlaylist", id = action.id)
            is DeepLinkAction.NavigateSettings -> IosDeepLinkCommand("navSettings", tab = action.tab)
            is DeepLinkAction.NavigateSearch -> IosDeepLinkCommand("navSearch", query = action.query)
            is DeepLinkAction.NavigateChat -> IosDeepLinkCommand("navChat", prompt = action.prompt)
            is DeepLinkAction.ImportPlaylist -> IosDeepLinkCommand("import", url = action.url)
            else -> IosDeepLinkCommand("unsupported") // protocol-play / radio / external — follow-up

        }
    }

    // ── Protocol play / radio deep-link resolution (#256) ─────────────────────
    private val protocolInputResolver: com.parachord.shared.deeplink.ProtocolInputResolver by lazy {
        com.parachord.shared.deeplink.DefaultProtocolInputResolver(
            musicBrainzClient, spotifyClient, appleMusicClient, metadataService, httpClient,
            appleMusicDeveloperToken = appConfig.appleMusicDeveloperToken,
            spotifyAccessToken = { settingsStore.getSpotifyAccessToken() },
            // Registry fallback for non-native providers (SoundCloud + future, #281).
            pluginLookupPlaylistJson = { url ->
                // Brings soundcloud.axe's token up to date before the lookup.
                pluginManager.ensureInitialized()
                // A gone playlist names its plug-in (#872), for a play link's message.
                com.parachord.shared.plugin.lookupPlaylistNamingGone(url, { pluginManager.playlistLookupPluginName(it) }) {
                    resolverRuntime.lookupPlaylist(it)
                }
            },
        )
    }

    /**
     * Resolve the COMPLEX `parachord://play/album|playlist|radio` links the sync
     * [parseDeepLink] flags as "unsupported" — these need async resolution (#256).
     * Returns a flat result Swift acts on (play a queue / start a radio pool), or
     * null when the link isn't one of these (Swift then falls back to the sync
     * command / ack).
     */
    @Throws(Throwable::class)
    suspend fun resolveComplexDeepLink(
        scheme: String?, host: String?, path: List<String>, query: Map<String, String>,
    ): IosComplexLink? {
        if (scheme != "parachord") return null
        val action = DeepLinkParser.parse(SimpleDeepLinkUri(scheme, host, path, query))
        val albumOpts = com.parachord.shared.deeplink.ProtocolResolveOptions(
            allowMbid = true, allowProviderId = true, allowUrl = false,
            allowTracks = false, allowArtistTitleAlbum = true,
        )
        val poolOpts = com.parachord.shared.deeplink.ProtocolResolveOptions(
            allowMbid = false, allowProviderId = false, allowUrl = true,
            allowTracks = true, allowArtistTitleAlbum = false,
        )
        // play/playlist additionally resolves provider playlist *pages* (#930);
        // radio keeps the plain tracklist-document behavior (poolOpts).
        val playlistOpts = poolOpts.copy(allowProviderPlaylist = true)
        return when (action) {
            is DeepLinkAction.PlayAlbum -> resolvePlay(action.input, albumOpts, "album")
            is DeepLinkAction.PlayPlaylist -> resolvePlay(action.input, playlistOpts, "playlist")
            is DeepLinkAction.PlayRadio -> resolveRadio(action, poolOpts)
            else -> null
        }
    }

    private suspend fun resolvePlay(
        input: com.parachord.shared.deeplink.ProtocolPlayInput,
        opts: com.parachord.shared.deeplink.ProtocolResolveOptions,
        cmd: String,
    ): IosComplexLink {
        val r = try {
            com.parachord.shared.deeplink.resolveProtocolPlayInput(input, opts, protocolInputResolver)
        } catch (e: Exception) {
            return IosComplexLink("failed", message = e.message ?: "Resolve failed")
        }
        if (r == null || r.tracks.isEmpty()) return IosComplexLink("failed", message = "Couldn't resolve $cmd from the link")
        return IosComplexLink("play", name = r.displayName, tracks = protocolTracksToTracks(r.tracks, r.albumArt))
    }

    private suspend fun resolveRadio(
        action: DeepLinkAction.PlayRadio,
        poolOpts: com.parachord.shared.deeplink.ProtocolResolveOptions,
    ): IosComplexLink {
        return when (val mode = action.mode) {
            is com.parachord.shared.deeplink.RadioMode.ArtistSeed -> {
                // Mode B: Last.fm similar-track pool (same as in-app spinoff). An
                // artist-only link seeds from the artist's top Last.fm track — desktop
                // parachord#1005, shared with Android (#397). It used to synthesize a
                // ListenBrainz lb-radio URL, which 401s without an LB token.
                // RootView only touches the queue on "radioPool", so every failure
                // here leaves the user's queue alone.
                val seed = com.parachord.shared.playback.resolveSpinoffSeed(mode.artist, mode.title, ::artistTopTrackTitle)
                    ?: return IosComplexLink("failed", message = com.parachord.shared.playback.noSpinoffSeedMessage(mode.artist))
                val pool = try {
                    spinoffPool(seed.artist, seed.title)
                } catch (e: com.parachord.shared.playback.SpinoffFetchFailedException) {
                    return IosComplexLink("failed", message = com.parachord.shared.playback.PlaybackMessages.SPINOFF_FETCH_FAILED)
                }
                val name = action.name
                    ?: if (!mode.title.isNullOrBlank()) "Radio: ${mode.artist} – ${mode.title}" else "Radio: ${mode.artist}"
                if (pool.isEmpty()) {
                    return IosComplexLink("failed", message = com.parachord.shared.playback.PlaybackMessages.noSimilarTracks(seed.title))
                }
                // Start on a track something can play (shared with Android): a pool
                // whose first tracks all resolve to nothing would skip silently to
                // its end, so the link is refused instead.
                val start = com.parachord.shared.playback.firstPlayableIndex(pool) { t ->
                    resolveSources(t.artist, t.title, t.album).isNotEmpty()
                }
                if (start == null) {
                    Log.d("IosContainer", "Radio: no playable track in the first pool tracks for '${seed.title}'")
                    return IosComplexLink("failed", message = com.parachord.shared.playback.PlaybackMessages.noPlayableSimilarTracks(seed.title))
                }
                Log.d("IosContainer", "Radio: seed '${seed.title}' by ${seed.artist}, starting at pool track $start ('${pool[start].title}') of ${pool.size}")
                IosComplexLink("radioPool", name = name, tracks = pool.drop(start))
            }
            is com.parachord.shared.deeplink.RadioMode.PoolBased -> {
                val input = action.input ?: return IosComplexLink("failed", message = "Radio missing input")
                resolveRadioPool(input, poolOpts, action.name ?: "Radio", action.refillUrl)
            }
        }
    }

    private suspend fun resolveRadioPool(
        input: com.parachord.shared.deeplink.ProtocolPlayInput,
        opts: com.parachord.shared.deeplink.ProtocolResolveOptions,
        name: String,
        refillUrl: String?,
    ): IosComplexLink {
        val r = try {
            com.parachord.shared.deeplink.resolveProtocolPlayInput(input, opts, protocolInputResolver)
        } catch (e: Exception) {
            return IosComplexLink("failed", message = e.message ?: "Radio fetch failed")
        }
        if (r == null || r.tracks.isEmpty()) return IosComplexLink("failed", message = "Radio: empty pool")
        val display = name.takeIf { it.isNotBlank() } ?: r.displayName.takeIf { it.isNotBlank() } ?: "Radio"
        return IosComplexLink("radioPool", name = display, tracks = protocolTracksToTracks(r.tracks, r.albumArt), refillUrl = refillUrl)
    }

    /**
     * Map an inbound Universal Link (#124) on a domain WE OWN to its `parachord://`
     * equivalent, which Swift then dispatches through the normal deep-link path.
     * Only `parachord.com` (+ the `go.parachord.com` short-link host, #138) can
     * reach us as universal links — we don't control spotify.com / apple.com AASA
     * — so this never needs to resolve external-service URLs.
     *
     * - `parachord.com/go?uri=<parachord://…>` → the unwrapped uri
     * - `parachord.com/<path>?<query>`         → `parachord://<path>?<query>`
     * - `go.parachord.com/<id>`                → lookup(id) → its wrapped parachord:// (#138)
     *
     * Returns null when the host isn't ours or the short link can't be resolved.
     */
    @Throws(Throwable::class)
    suspend fun resolveUniversalLink(host: String?, path: List<String>, query: Map<String, String>): String? {
        return when (host?.lowercase()) {
            "parachord.com", "www.parachord.com" -> {
                if (path.firstOrNull() == "go") {
                    query["uri"]?.takeIf { it.startsWith("parachord://") }
                } else if (path.isNotEmpty()) {
                    val q = if (query.isEmpty()) "" else "?" + query.entries.joinToString("&") { (k, v) -> "$k=${percentEncode(v)}" }
                    "parachord://${path.joinToString("/")}$q"
                } else null
            }
            "go.parachord.com", "parachord-links.pages.dev" -> {
                val id = path.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
                smartLinksClient.lookup(id)?.deeplinkOrNull
            }
            else -> null
        }
    }

    /**
     * Resolve an EXTERNAL Spotify/Apple Music URL shared INTO the app (the iOS
     * Share Extension, #17) into a playable/navigable result. Classifies via the
     * shared [ExternalUrlParser] and reuses the existing resolvers/clients —
     * playlists via [ProtocolInputResolver.resolveProviderPlaylist] (#280/#286),
     * albums via resolveBy{Spotify,AppleMusic}, single tracks via getTrack/lookup
     * (with the provider id as a hint), artists → a nav command.
     */
    @Throws(Throwable::class)
    suspend fun resolveExternalLink(rawUrl: String): IosComplexLink {
        val u = try { io.ktor.http.Url(rawUrl) } catch (e: Exception) {
            return IosComplexLink("failed", message = "Couldn't read that link")
        }
        return try {
            // Any provider PLAYLIST first — Spotify/Apple/Achordion (native) +
            // SoundCloud & future resolvers (registry, #281) — so a shared playlist
            // link works regardless of provider, no per-provider branch here.
            protocolInputResolver.resolveProviderPlaylist(rawUrl)?.let { return it.toExternalPlay() }

            // Else classify track/album/artist via the shared ExternalUrlParser.
            val host = u.host.lowercase()
            val segs = u.encodedPath.split("/").filter { it.isNotBlank() }
            val action: DeepLinkAction = when (host) {
                "open.spotify.com" -> com.parachord.shared.deeplink.ExternalUrlParser.parseSpotifyUrl(host, segs)
                "music.apple.com" -> com.parachord.shared.deeplink.ExternalUrlParser.parseAppleMusicUrl(segs, u.parameters["i"])
                else -> return resolvePluginTrackLink(rawUrl)
            }
            dispatchExternalAction(action, rawUrl)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            com.parachord.shared.platform.Log.w("ExternalLink", "dispatch failed: ${e.message}")
            IosComplexLink("failed", message = "Couldn't open that link")
        }
    }

    private suspend fun dispatchExternalAction(action: DeepLinkAction, rawUrl: String): IosComplexLink = when (action) {
        is DeepLinkAction.SpotifyPlaylist, is DeepLinkAction.AppleMusicPlaylist ->
            protocolInputResolver.resolveProviderPlaylist(rawUrl)?.toExternalPlay() ?: failedLink("playlist")
        is DeepLinkAction.SpotifyAlbum -> protocolInputResolver.resolveBySpotify(action.albumId)?.toExternalPlay() ?: failedLink("album")
        is DeepLinkAction.AppleMusicAlbum -> protocolInputResolver.resolveByAppleMusic(action.albumId)?.toExternalPlay() ?: failedLink("album")
        is DeepLinkAction.SpotifyTrack -> {
            val t = spotifyClient.getTrack(action.trackId)
            val title = t.name
            if (title.isNullOrBlank()) failedLink("track")
            else IosComplexLink(
                "play", name = "$title — ${t.artistName}",
                tracks = listOf(Track(id = "external-spotify-${action.trackId}", title = title, artist = t.artistName, album = t.album?.name, spotifyId = action.trackId)),
            )
        }
        is DeepLinkAction.AppleMusicSong -> {
            val r = appleMusicClient.lookup(action.songId, entity = "song").results.firstOrNull { !it.trackName.isNullOrBlank() }
            val title = r?.trackName
            if (title.isNullOrBlank()) failedLink("track")
            else IosComplexLink(
                "play", name = "$title — ${r.artistName.orEmpty()}",
                tracks = listOf(Track(id = "external-am-${action.songId}", title = title, artist = r.artistName.orEmpty(), album = r.collectionName, appleMusicId = action.songId)),
            )
        }
        is DeepLinkAction.SpotifyArtist -> {
            val n = spotifyClient.getArtist(action.artistId).name
            if (n.isNullOrBlank()) failedLink("artist") else IosComplexLink("navArtist", name = n)
        }
        is DeepLinkAction.NavigateArtist -> IosComplexLink("navArtist", name = action.name)
        else -> failedLink("link")
    }

    private fun com.parachord.shared.deeplink.ResolvedProtocolPlay.toExternalPlay(): IosComplexLink =
        IosComplexLink("play", name = displayName, tracks = protocolTracksToTracks(tracks, albumArt))

    private fun failedLink(kind: String) = IosComplexLink("failed", message = "Couldn't open that $kind link")

    /**
     * A track link no built-in parser knows, looked up by the plugin whose
     * `urlPatterns` claim it (#502, desktop parachord#1219; Android's
     * DeepLinkViewModel.playPluginLink). The link's own source is kept, the
     * other resolvers resolve the track, and the user's order ranks them.
     */
    private suspend fun resolvePluginTrackLink(rawUrl: String): IosComplexLink {
        val linked = com.parachord.shared.deeplink.PluginTrackLink.lookup(pluginManager, rawUrl)
            ?: return IosComplexLink("failed", message = "That link type isn't supported yet")
        val track = linked.track
        val others = try {
            resolveSources(track.artist, track.title, track.album, null, null, null, null)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            com.parachord.shared.platform.Log.w("ExternalLink", "resolving the linked track failed: ${e.message}")
            emptyList()
        }
        val merged = others.filter { it.resolver != linked.source?.resolver } + listOfNotNull(linked.source)
        val ranked = rankSources(merged).ifEmpty { merged }
        return IosComplexLink("play", name = "${track.title} — ${track.artist}", tracks = listOf(track), sources = ranked)
    }

    private fun protocolTracksToTracks(
        tracks: List<com.parachord.shared.deeplink.ProtocolTrack>, art: String?,
    ): List<Track> {
        val ts = com.parachord.shared.platform.currentTimeMillis()
        return tracks.mapIndexed { i, t ->
            Track(
                // spotifyId carried as a resolver HINT (Spotify editorial embed, #286)
                // so a Spotify source is verified without a title/artist search;
                // resolver left null so priority still decides + fallback works.
                id = "protocol-$ts-$i", title = t.title, artist = t.artist, album = t.album,
                albumArtist = t.albumArtist,
                artworkUrl = art, recordingMbid = t.mbid, isrc = t.isrc, spotifyId = t.spotifyId,
            )
        }
    }

    /** The artist's top Last.fm track title, or null — the artist-only radio seed (#397). */
    private suspend fun artistTopTrackTitle(artist: String): String? =
        lastFmClient.getArtistTopTracks(artist = artist, apiKey = appConfig.lastFmApiKey, limit = 1)
            .toptracks?.track?.firstOrNull()?.name

    private fun percentEncode(s: String): String = buildString {
        for (c in s) {
            if (c.isLetterOrDigit() || c == '-' || c == '_' || c == '.' || c == '~') append(c)
            else for (b in c.toString().encodeToByteArray()) {
                append('%').append(((b.toInt() and 0xFF) or 0x100).toString(16).substring(1).uppercase())
            }
        }
    }

    /** Build a metadata-only [Track] for a deep-link play/queue (resolved
     *  on-the-fly at play time, like DJ-chat tracks). */
    fun metadataTrack(artist: String, title: String, album: String?): Track = Track(
        id = "deeplink:${title.lowercase()}|${artist.lowercase()}",
        title = title, artist = artist, album = album, albumId = null,
        duration = 0, artworkUrl = null, sourceType = null, sourceUrl = null, addedAt = 0,
    )

    /** Refresh one saved friend's cached now-playing + re-read the row (the friend's profile). */
    @Throws(Throwable::class)
    suspend fun refreshFriendActivity(friend: Friend): Friend? {
        friendsRepository.refreshFriendActivity(friend)
        return friendsRepository.getFriendById(friend.id)
    }

    /** Now-playing for a friend NOT in the local DB (deeplink listen-along). Synthetic,
     *  non-persisted; null when they aren't currently listening. */
    @Throws(Throwable::class)
    suspend fun fetchTransientFriendNowPlaying(service: String, user: String): Friend? =
        friendsRepository.fetchTransientFriendNowPlaying(service, user)

    /** One Listen Along poll (#585): listening, not listening, or failed (couldn't find out). */
    @Throws(Throwable::class)
    suspend fun pollListenAlong(friend: Friend): ListenAlongPollResult =
        friendsRepository.pollListenAlong(friend)

    // ── Spinoff (#231) — seed-based radio pool, Android parity ──────────────
    // The shared builder (#534, desktop parachord#1281): Last.fm similar tracks,
    // topped up from similar artists' top tracks when there are fewer than 5, the
    // seed and duplicates left out → metadata-only Tracks that resolve on-the-fly
    // at play time (same lazy path as listen-along, so it stays visibility-scoped
    // and doesn't burst the resolver — see iOS CLAUDE.md). Empty when Last.fm has
    // nothing; throws SpinoffFetchFailedException when the similar-tracks request
    // itself failed, so the caller says "Failed to fetch similar tracks" instead.
    // @Throws so that exception reaches Swift instead of aborting the app (#322).
    private val spinoffLastFm by lazy {
        com.parachord.shared.playback.LastFmSpinoffSource(lastFmClient, appConfig.lastFmApiKey)
    }

    @Throws(Throwable::class)
    suspend fun spinoffPool(seedArtist: String, seedTitle: String): List<Track> {
        val built = com.parachord.shared.playback.buildSpinoffPool(spinoffLastFm, seedArtist, seedTitle)
        if (built.failed) throw com.parachord.shared.playback.SpinoffFetchFailedException()
        return built.tracks.map { makeSpinoffTrack(it.title, it.artist) }
    }

    // The Spinoff button's check (Android's checkSpinoffAvailability): any similar
    // track, or failing that any similar artist. A failed request answers false.
    // @Throws — awaited from Swift on every track change (incl. backgrounded
    // auto-advance); nothing should throw, but anything that does must reach the
    // Swift catch, not abort the app across the Kotlin/Native bridge (#322).
    @Throws(Throwable::class)
    suspend fun spinoffAvailable(seedArtist: String, seedTitle: String): Boolean =
        com.parachord.shared.playback.checkSpinoffAvailable(spinoffLastFm, seedArtist, seedTitle)

    private fun makeSpinoffTrack(title: String, artist: String): Track =
        com.parachord.shared.playback.spinoffTrack(title, artist)

    /** The queue persistence for [queueManager] (shared `QueuePersistenceStore`, #594). Swift can't pass the defaulted debounce. */
    fun makeQueuePersistence(queueManager: com.parachord.shared.playback.QueueManager): com.parachord.shared.playback.QueuePersistenceStore =
        com.parachord.shared.playback.QueuePersistenceStore(
            com.parachord.shared.playback.settingsQueueStorage(settingsStore), queueManager, appScope,
        )

    /**
     * A radio station's pool refiller (the shared `PoolRefiller`, Android's), its
     * fetcher reading a hosted tracklist URL. Swift can't call the defaulted
     * constructor or set a suspend-lambda property, so it asks for a wired one.
     */
    fun makeSpinoffRefiller(): com.parachord.shared.playback.PoolRefiller =
        com.parachord.shared.playback.PoolRefiller().apply {
            fetcher = { url -> protocolInputResolver.resolveByUrl(url)?.tracks ?: emptyList() }
        }

    /** One refill attempt for [refiller]; null when gated, empty or all duplicates.
     *  @Throws so a failure reaches Swift's catch instead of aborting the app. */
    @Throws(Throwable::class)
    suspend fun refillSpinoffPool(
        refiller: com.parachord.shared.playback.PoolRefiller,
        currentPool: List<Track>,
    ): List<Track>? = refiller.tryRefill(currentPool)

    // ── CarPlay browse tree — the same tree Android Auto shows ─────────────
    // `CarBrowse` (commonMain) owns the ids, rows, sort orders and caps; the
    // CarPlay screens (iosApp/Parachord/CarPlay/) only render it. Built exactly
    // as Android's Koin binding builds it (AndroidModule: CarBrowse(daoCarLibrarySource(...))).
    /** Parent ids whose rows changed after they were drawn (a friend's late list or cover). */
    val carChildrenChanges: com.parachord.shared.car.CarChildrenChanges by lazy {
        com.parachord.shared.car.CarChildrenChanges()
    }

    /** Settings → CarPlay: what a Home or Recommendations tile does (`play` / `open`, [com.parachord.shared.car.CarHomeTileTap]). */
    @Throws(Throwable::class)
    suspend fun carHomeTileTap(): String = settingsStore.getCarHomeTileTap().key

    /** Saves Settings → CarPlay's choice; CarPlay's Home and Recommendations tabs are read again. */
    @Throws(Throwable::class)
    suspend fun setCarHomeTileTap(key: String) {
        settingsStore.setCarHomeTileTap(com.parachord.shared.car.CarHomeTileTap.fromKey(key))
        com.parachord.shared.car.carTileTapParents.forEach { carChildrenChanges.notify(it) }
    }

    /** Settings → CarPlay: use Shuffleupagus to interpret natural-language voice requests. */
    @Throws(Throwable::class)
    suspend fun carVoiceAiIntent(): Boolean = settingsStore.getCarVoiceAiIntent()

    @Throws(Throwable::class)
    suspend fun setCarVoiceAiIntent(enabled: Boolean) {
        settingsStore.setCarVoiceAiIntent(enabled)
    }

    /** Settings → CarPlay's words and choices, from the shared [com.parachord.shared.car.CarSettingsCopy]. */
    fun carHomeTileChoices(): List<IosCarHomeTileChoice> = com.parachord.shared.car.CarHomeTileTap.entries.map {
        IosCarHomeTileChoice(
            key = it.key,
            label = com.parachord.shared.car.CarSettingsCopy.label(it),
            detail = com.parachord.shared.car.CarSettingsCopy.detail(it),
        )
    }

    /** CarPlay's side of [carChildrenChanges]: each parent id whose list should be read again. */
    fun watchCarChildrenChanges(onChange: (String) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(carChildrenChanges.changes) { id -> (id as? String)?.let(onChange) }

    @Volatile
    private var carWarmStarted = false

    /**
     * Warms Recommendations, Home mixes/feeds and friend activity on cold start
     * (without waiting for Home or Recommendations views to open), and keeps
     * CarPlay's browse tree in sync as results, cover art, or settings arrive.
     */
    fun warmCarContent() {
        if (carWarmStarted) return
        carWarmStarted = true
        appScope.launch {
            com.parachord.shared.car.carRecommendationRefreshSignals(
                page = recommendationsRepository.page,
                weeklyCoverUpdates = weeklyCoverLoader.updates,
            ).collect {
                com.parachord.shared.car.carRecommendationParents.forEach { carChildrenChanges.notify(it) }
            }
        }
        appScope.launch {
            com.parachord.shared.car.carHomeRefreshSignals(
                mixes = historyMixesRepository.mixes,
                freshDrops = homeSources.freshDrops,
                criticalDarlings = homeSources.criticalDarlings,
                friends = friendDao.getAllFriends(),
                tileArtUpdates = carBrowse.homeTileArtUpdates,
                recentContexts = recentContextsStore.entries,
                playlists = playlistDao.getAll(),
            ).collect {
                com.parachord.shared.car.carHomeParents.forEach { carChildrenChanges.notify(it) }
            }
        }
        appScope.launch {
            recommendationsRepository.configEpoch.drop(1).collect {
                try {
                    homeSources.refresh()
                    historyMixesRepository.load(force = false)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("IosContainer", "History mixes reload after config change failed: ${e.message}")
                }
            }
        }
        appScope.launch {
            com.parachord.shared.car.carRadioAvailableFlow(collectionRepository.songs, homeSources.collectionTracks)
                .drop(1)
                .collect {
                    com.parachord.shared.car.carRadioAvailabilityParents.forEach { carChildrenChanges.notify(it) }
                }
        }
        appScope.launch {
            com.parachord.shared.repository.warmRecommendationsAndHome(
                background = appScope,
                ensurePlugins = {
                    pluginManager.ensureInitialized()
                    seedConfiguredPluginResolvers()
                },
                loadMixes = { historyMixesRepository.load(it) },
                loadRecommendations = { recommendationsRepository.load(it) },
                loadHomeFeeds = { homeSources.loadFeeds(force = false) },
                refreshFriends = { friendsRepository.refreshAllActivity() },
            )
        }
    }

    val carBrowse: com.parachord.shared.car.CarBrowse by lazy {
        com.parachord.shared.car.CarBrowse(
            // A friend's late recent or top list, or a cover found after the page was
            // drawn: CarPlay rebuilds that list if it's on screen (CarBrowseTemplates).
            onChildrenChanged = carChildrenChanges::notify,
            // Settings → CarPlay: whether a Home or Recommendations tile plays or opens its page.
            homeTileTap = { settingsStore.getCarHomeTileTap() },
            source = com.parachord.shared.car.daoCarLibrarySource(trackDao, playlistDao, playlistTrackDao, libraryRepository, collectionRepository),
            // The artist page's Top 10: the phone's artist menu's own list.
            artistTopSongs = { name -> catalogQueues.artistTopSongs(name) },
            // Artist rows show the artist's photo, as the phone's artist cards do.
            artistImage = { name -> metadataService.getArtistImage(name) },
            artistAlbums = { name -> metadataService.getArtistAlbums(name) },
            // Home's On air now and Collection › Friends: the saved friends' cached now-playing.
            friends = { friendDao.getAllFriendsSync() },
            // A friend's page: their recent listens and top tracks (the phone's friend page sources).
            friendRecentTracks = { f -> com.parachord.shared.repository.firstRecentTracks(friendsRepository, f) },
            friendTopTracks = { f -> friendsRepository.listenerTopTracksWithPeriod(f.service, f.username) },
            // Covers for a friend's tracks, as the phone's friend page fills them.
            trackCover = { t -> com.parachord.shared.api.inBackgroundLane { metadataService.trackArtwork(t.artist, t.title) } },
            // The Home tab's rows: Jump back in, Made from your listening, Fresh Drops, Critical Darlings.
            home = com.parachord.shared.car.RepositoryCarHome(
                playlists = { playlistDao.getAllSync() },
                collectionTracks = { trackDao.getAll().first() },
                mixesSnapshot = { historyMixesRepository.mixes.value },
                loadMixes = { historyMixesRepository.load() },
                playing = { homePlayingContext.value },
                freshDrops = { homeSources.freshDrops.first() },
                criticalDarlings = { homeSources.criticalDarlings.first() },
                loadFeeds = { homeSources.loadFeeds(force = false) },
                recentContexts = { recentContextsStore.entries.value },
                refreshListened = { listenedAlbumsRefresher.refreshInBackground() },
                tileArtLookup = jumpTileArtLookup,
                queues = homeQueues,
            ),
            // For You, on the car: the same cached page and the same shared
            // `recommendationItemPlay` the phone's Recommendations page uses.
            recommendations = com.parachord.shared.car.RepositoryCarRecommendations(
                pageSnapshot = { recommendationsRepository.page.value },
                onCardShown = { item -> recommendationsRepository.cardShown(item) },
                onImageFor = { item -> recommendationsRepository.images.imageFor(item) },
                // Weekly cards come without a cover: their mosaic's first, as the phone draws.
                weeklyCovers = weeklyCoverLoader,
                load = { recommendationsRepository.load(force = false) },
                configEpoch = { recommendationsRepository.configEpoch.value },
                playQueue = { row, item, rowItems ->
                    com.parachord.shared.recommendations.recommendationItemPlay(
                        row = row,
                        item = item,
                        rowItems = rowItems,
                        albumQueue = { title, artist -> albumQueue(title, artist) },
                        artistTopSongs = { artist -> artistTopSongsQueue(artist) },
                        weeklyTracksLoader = { id -> weeklyPlaylistsRepository.loadPlaylistTracks(id) },
                        servicePlaylistResolver = { url -> providerPlaylistResolver.resolve(url) },
                    )
                },
            ),
        )
    }

    /** The rows under [parentId] (`CarIds.ROOT`, a folder, or a playlist). @Throws so a DB
     *  failure reaches the Swift catch instead of aborting across the bridge (#322). */
    @Throws(Throwable::class)
    suspend fun carChildren(parentId: String): List<com.parachord.shared.car.CarItem> =
        carBrowse.children(parentId)

    /** The on-air friend a For You tile listens along with, or null for any other id. */
    @Throws(Throwable::class)
    suspend fun carListenAlongFriend(id: String): com.parachord.shared.model.Friend? =
        carBrowse.listenAlongFriend(id)

    // ── Siri (#932) ────────────────────────────────────────────────────
    // "Play X on Parachord": Siri asks what the words mean, then plays it. The
    // same CarVoice as Android's voice play.

    private val activeAiProvider: com.parachord.shared.ai.ActiveAiProvider by lazy {
        com.parachord.shared.ai.ActiveAiProvider(
            nativeProviders = chatProviders,
            pluginManager = pluginManager,
            pluginUserConfig = pluginUserConfig,
            settingsStore = settingsStore,
        )
    }

    private val carVoiceIntentInterpreter: com.parachord.shared.car.CarVoiceIntentInterpreter by lazy {
        com.parachord.shared.car.CarVoiceIntentInterpreter(
            activeAiProvider = activeAiProvider,
            isEnabled = { settingsStore.getCarVoiceAiIntent() },
            timeoutMs = com.parachord.shared.car.SIRI_VOICE_AI_WAIT_MS,
        )
    }

    private val carVoice by lazy {
        com.parachord.shared.car.CarVoice(
            search = { query, limit ->
                resolverSearch.search(query, limit, sourceWaitMs = com.parachord.shared.car.SIRI_SOURCE_WAIT_MS)
            },
            artistTopSongs = { name -> catalogQueues.artistPlay(name) },
            album = { title, artist -> catalogQueues.album(title, artist) },
            songs = { collectionRepository.awaitSongs() },
            playlists = { playlistDao.getAllSync() },
            playlistPlay = { id -> carBrowse.playRequest(com.parachord.shared.car.CarIds.playlistPlay(id)) },
            searchWaitMs = com.parachord.shared.car.SIRI_SEARCH_WAIT_MS,
            answerWaitMs = com.parachord.shared.car.SIRI_FIND_WAIT_MS,
            searchAlbums = { query, limit ->
                metadataService.searchAlbumsForVoice(query, limit, com.parachord.shared.car.SIRI_SOURCE_WAIT_MS)
            },
            interpretIntent = carVoiceIntentInterpreter::interpret,
            localFiles = { trackDao.getLocalFiles() },
        )
    }

    /** What Siri's request means. [id] comes back to [siriPlayRequest]; both null when nothing was found. */
    data class IosSiriMatch(
        val id: String?,
        val match: com.parachord.shared.car.CarVoiceMatch?,
        /** The app couldn't answer (offline, slow), which isn't the same as a miss. */
        val notReady: Boolean,
        /** Shuffleupagus couldn't answer (error, timeout, or cooling down) and normal search missed. */
        val aiUnavailable: Boolean = false,
        /** Shared [CarMessages] wording to show in the car/phone when [aiUnavailable] is true. */
        val message: String? = null,
    )

    @Throws(Throwable::class)
    suspend fun siriMatch(
        name: String?,
        artist: String?,
        album: String?,
        kind: com.parachord.shared.car.SiriMediaKind,
        currentTrack: com.parachord.shared.model.Track?,
        genre: String? = null,
        mood: String? = null,
        sortOrder: com.parachord.shared.car.VoiceSortOrder = com.parachord.shared.car.VoiceSortOrder.NONE,
        reference: com.parachord.shared.car.VoiceReference = com.parachord.shared.car.VoiceReference.NONE,
        releaseYearStart: Int = 0,
        releaseYearEnd: Int = 0,
    ): IosSiriMatch {
        fun found(m: com.parachord.shared.car.CarVoiceMatch) =
            IosSiriMatch(com.parachord.shared.car.carVoiceMatchId(m), m, notReady = false)

        val request = com.parachord.shared.car.siriVoiceRequest(
            name = name,
            artist = artist,
            album = album,
            kind = kind,
            appName = "Parachord",
            genre = genre,
            mood = mood,
            sortOrder = sortOrder,
            reference = reference,
            releaseYearStart = releaseYearStart.takeIf { it > 0 },
            releaseYearEnd = releaseYearEnd.takeIf { it > 0 },
        )
        return when (com.parachord.shared.car.carVoicePlan(request, hasCurrentTrack = currentTrack != null)) {
            com.parachord.shared.car.CarVoicePlan.RESUME_CURRENT -> found(
                com.parachord.shared.car.CarVoiceMatch(
                    com.parachord.shared.car.CarVoiceKind.RESUME, currentTrack?.title.orEmpty(), currentTrack?.artist,
                ),
            )
            com.parachord.shared.car.CarVoicePlan.COLLECTION_RADIO -> found(
                com.parachord.shared.car.CarVoiceMatch(
                    com.parachord.shared.car.CarVoiceKind.COLLECTION_RADIO, com.parachord.shared.home.HomeCopy.COLLECTION_RADIO,
                ),
            )
            com.parachord.shared.car.CarVoicePlan.SEARCH -> when (val answer = carVoice.match(request, currentTrack)) {
                is com.parachord.shared.car.CarVoiceMatchAnswer.Found -> found(answer.match)
                com.parachord.shared.car.CarVoiceMatchAnswer.NotFound -> IosSiriMatch(null, null, notReady = false)
                com.parachord.shared.car.CarVoiceMatchAnswer.NotReady -> IosSiriMatch(null, null, notReady = true)
                com.parachord.shared.car.CarVoiceMatchAnswer.AiUnavailable -> IosSiriMatch(
                    id = null,
                    match = null,
                    notReady = false,
                    aiUnavailable = true,
                    message = answer.failureMessage(),
                )
            }
        }
    }

    fun siriMatchFor(id: String): com.parachord.shared.car.CarVoiceMatch? = com.parachord.shared.car.carVoiceMatchOrNull(id)

    /** What [id] plays, or null when it has nothing. */
    @Throws(Throwable::class)
    suspend fun siriPlayRequest(id: String, shuffle: Boolean): com.parachord.shared.car.CarPlayRequest? {
        val match = siriMatchFor(id) ?: return null
        val request = when (match.kind) {
            // Carrying on with a queue that has gone since plays the Collection, as with none.
            com.parachord.shared.car.CarVoiceKind.RESUME, com.parachord.shared.car.CarVoiceKind.COLLECTION_RADIO ->
                carBrowse.playRequest(com.parachord.shared.car.CarIds.COLLECTION_RADIO)
            else -> carVoice.play(match)
        }
        return request?.let { com.parachord.shared.car.siriShuffled(it, shuffle) }
    }

    /** What tapping [id] plays, or null when there's nothing (an id gone stale). */
    @Throws(Throwable::class)
    suspend fun carPlayRequest(id: String): com.parachord.shared.car.CarPlayRequest? =
        carBrowse.playRequest(id)

    /**
     * Why tapping [id] has nothing to play, or null when it plays or the id isn't a
     * play id (shared `CarBrowse.tap` → `CarTap.Say`). CarPlay presents it, so a tap
     * the car can't satisfy says why instead of going unanswered (#937).
     */
    @Throws(Throwable::class)
    suspend fun carPlayMessage(id: String): String? =
        carBrowse.recentlySaid(id) ?: (carBrowse.tap(id) as? com.parachord.shared.car.CarTap.Say)?.text

    /**
     * The queue context for a play started from the car list [parentId] titled
     * [title], so the phone's Now Playing names where it came from and a running
     * Listen Along sees that the person took over (any queue set with a context
     * other than Listen Along's ends it). Playlists keep their id so the phone can open them. Any other
     * list gets a neutral "carplay" context named [title], never another list's name.
     */
    fun carPlaybackContext(parentId: String, title: String): com.parachord.shared.playback.PlaybackContext {
        com.parachord.shared.car.CarIds.playlistIdOrNull(parentId)?.let { id ->
            return com.parachord.shared.playback.PlaybackContext(type = "playlist", name = title, id = id)
        }
        return when (parentId) {
            com.parachord.shared.car.CarIds.LOVED ->
                com.parachord.shared.playback.PlaybackContext(type = com.parachord.shared.home.COLLECTION_CONTEXT, name = "Loved Songs")
            // The root's own play is the Collection wait; album/artist/playlist
            // requests carry their context themselves (CarPlayRequest.context).
            com.parachord.shared.car.CarIds.ROOT ->
                com.parachord.shared.playback.PlaybackContext(
                    type = com.parachord.shared.home.COLLECTION_CONTEXT, name = com.parachord.shared.home.HomeCopy.COLLECTION_RADIO,
                )
            else -> com.parachord.shared.playback.PlaybackContext(type = "carplay", name = title)
        }
    }

    // ── Friend profile (#235 / #196) — a friend's History, flat for Swift ──
    // Friend top-data: same per-timeframe disk cache as own history, keyed by
    // friend + service + period so every (friend × filter) is cached. The
    // FriendProfileModel is recreated on every open (per-screen @State), so
    // without this each visit re-fetched from scratch. Friend Recently Played
    // stays live (getFriendRecentTracks below — not cached).
    @Throws(Throwable::class)
    suspend fun getFriendTopTracks(username: String, service: String, period: String): List<HistoryTrack> =
        topLists.tracks(TopListsCache.friendKey(username, service, period)) {
            friendsRepository.getFriendTopTracks(username, service, period)
        }.shownOrThrow(emptyList())
    @Throws(Throwable::class)
    suspend fun getFriendTopAlbums(username: String, service: String, period: String): List<HistoryAlbum> =
        topLists.albums(TopListsCache.friendKey(username, service, period)) {
            friendsRepository.getFriendTopAlbums(username, service, period)
        }.shownOrThrow(emptyList())
    @Throws(Throwable::class)
    suspend fun getFriendTopArtists(username: String, service: String, period: String): List<HistoryArtist> =
        topLists.artists(TopListsCache.friendKey(username, service, period)) {
            friendsRepository.getFriendTopArtists(username, service, period)
        }.shownOrThrow(emptyList())
    @Throws(Throwable::class)
    suspend fun getFriendRecentTracks(username: String, service: String): List<RecentTrack> =
        friendsRepository.getFriendRecentTracks(username, service).shownOrThrow(emptyList())

    /** A friend's recent tracks plus whether their Last.fm profile hides its listening (null: not reported). */
    @Throws(Throwable::class)
    suspend fun getFriendRecentWithHidden(username: String, service: String): IosFriendRecent {
        var hides: Boolean? = null
        val tracks = friendsRepository.getFriendRecentTracks(username, service) { hides = it }
            .shownOrThrow(emptyList())
        return IosFriendRecent(tracks, hides)
    }

    /** [friend] with its hidden-listening flag set (for someone with no saved row to record it on). */
    fun friendWithHidesListening(friend: Friend, hides: Boolean): Friend = friend.copy(hidesListening = hides)

    /** The profile's person: the saved friend, or an unsaved one (`transient`) for a Listener not followed. Never throws. */
    @Throws(Throwable::class)
    suspend fun profileFriend(friendId: String): Friend? = try {
        friendsRepository.profileFriend(friendId)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("IosContainer", "profileFriend failed: ${e.message}")
        null
    }

    /** Follows the profile's person: the saved friend on success, else the shared message to show. Never throws. */
    @Throws(Throwable::class)
    suspend fun followProfile(service: String, username: String): IosFollowProfileResult = try {
        when (val result = friendsRepository.follow(service, username)) {
            is Resource.Success -> IosFollowProfileResult(result.data, null)
            is Resource.Error -> IosFollowProfileResult(null, result.message)
            else -> IosFollowProfileResult(null, com.parachord.shared.ui.UiMessages.couldntReach(service))
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("IosContainer", "followProfile failed: ${e.message}")
        IosFollowProfileResult(null, com.parachord.shared.ui.UiMessages.couldntReach(service))
    }

    // Reactive in-collection checks — back the collection-toggle UI on detail/cards.
    fun watchTrackInCollection(track: Track, onEach: (Boolean) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(libraryRepository.isTrackInCollection(track)) { onEach((it as? Boolean) ?: false) }
    fun watchAlbumInCollection(title: String, artist: String, onEach: (Boolean) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(albumDao.existsByTitleAndArtist(title, artist)) { onEach((it as? Boolean) ?: false) }
    fun watchArtistInCollection(name: String, onEach: (Boolean) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(artistDao.existsByName(name)) { onEach((it as? Boolean) ?: false) }

    // Add to collection (user-intent) — routes through LibraryRepository so a
    // re-add clears the track's remove-tombstones (#194) and fires MBID
    // enrichment. Sync push happens on the next sync cycle.
    @Throws(Throwable::class)
    suspend fun addTrackToCollection(track: Track) { libraryRepository.addToCollection(track) }
    @Throws(Throwable::class)
    suspend fun addAlbumToCollection(album: Album) { libraryRepository.addAlbumToCollection(album) }
    @Throws(Throwable::class)
    suspend fun addArtistToCollection(artist: Artist) { libraryRepository.addArtistToCollection(artist) }

    /**
     * Persist a batch of scanned device-library tracks (#219). Upserts by the
     * stable id (`local-<persistentID>`) so a re-scan refreshes in place, then
     * fires MBID enrichment per track in the background (which also drives online
     * artwork enrichment for files with no embedded art — Android parity).
     */
    @Throws(Throwable::class)
    suspend fun addLocalTracks(tracks: List<Track>) {
        // Full replace of the SCANNED set: a re-scan reflects the CURRENT Music
        // library. Prune existing scanned rows (id prefix "local-") no longer in
        // the scan — a track deleted from the device, OR one now filtered out as
        // DRM-protected (.movpkg/.m4p). Imported files ("fileimport-" prefix) are
        // a SEPARATE, additive set and must survive a re-scan, so the prune is
        // scoped to scanned ids only. NOTE: must run even when `tracks` is empty
        // (a library of only DRM Apple Music downloads scans to zero), so there
        // is NO early return.
        val keepIds = tracks.map { it.id }.toSet()
        val stale = trackDao.getAll().first()
            .filter { it.resolver == "localfiles" && it.id.startsWith("local-") && it.id !in keepIds }
        for (t in stale) trackDao.delete(t)
        // Local library, not the collection (#705): a scanned file isn't a love.
        if (tracks.isNotEmpty()) libraryRepository.addScannedLocalTracks(tracks)
    }

    /**
     * Add user-imported local audio files (Files app → document picker). ADDITIVE
     * — unlike [addLocalTracks] (a full replace of the Music-library scan),
     * imported files persist until the user explicitly removes them, so this
     * never prunes. Imported rows carry the "fileimport-" id prefix so a Music
     * library re-scan leaves them untouched. Each track's sourceUrl is a `file://`
     * URL in the app sandbox, which AVPlayer plays natively (no DRM, no
     * ipod-library:// round-trip).
     */
    @Throws(Throwable::class)
    suspend fun addImportedFiles(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        libraryRepository.addScannedLocalTracks(tracks)
    }

    /**
     * In-app metadata edit for a track row (iOS local-files tag editor). Reads the
     * existing row, overwrites only title/artist/album (every other field —
     * sourceUrl, streaming IDs, MBIDs, artwork — is preserved via copy), and
     * persists. This is the metadata Parachord displays / resolves / scrobbles;
     * it does NOT rewrite the on-disk file's tags. Re-fires MBID enrichment for
     * the corrected title/artist. Primarily for `localfiles` tracks (whose import
     * metadata is often just a filename), but works for any row by id.
     */
    @Throws(Throwable::class)
    suspend fun updateTrackMetadata(id: String, title: String, artist: String, album: String?) {
        val existing = trackDao.getAll().first().firstOrNull { it.id == id } ?: return
        val t = title.trim().ifBlank { existing.title }
        val a = artist.trim().ifBlank { "Unknown Artist" }
        val al = album?.trim()?.ifBlank { null }
        trackDao.update(existing.copy(title = t, artist = a, album = al))
        mbidEnrichmentService.enrichInBackground(id, a, t)
    }

    /** Number of scanned local-library tracks currently in the DB (Settings display). */
    /**
     * The one-time rescan that fills the file tags on files scanned before they
     * were stored (#713): true when the Music-library scan should run now (shared
     * [com.parachord.shared.library.LocalTagsRescan] rule). [canRead] is whether
     * Music-library access is already granted; this never asks.
     */
    @Throws(Throwable::class)
    suspend fun shouldRescanLocalTags(canRead: Boolean): Boolean =
        com.parachord.shared.library.LocalTagsRescan.decide(
            kv = kvStore,
            scannedFileCount = { trackDao.getAll().first().count { it.resolver == "localfiles" && it.id.startsWith("local-") } },
            canRead = canRead,
        ) == com.parachord.shared.library.LocalTagsRescan.Action.SCAN

    @Throws(Throwable::class)
    suspend fun markLocalTagsRescanned() = com.parachord.shared.library.LocalTagsRescan.markDone(kvStore)

    @Throws(Throwable::class)
    suspend fun localTrackCount(): Int = trackDao.getAll().first().count { it.resolver == "localfiles" }

    // Remove from collection — sync-aware (#194): tombstones the item + attempts
    // remote removal on each linked provider BEFORE the local delete, so the next
    // pull doesn't re-import it. Tracks come from any screen (weekly playlist,
    // player, search) whose id isn't the library row's, so resolve the row first.
    @Throws(Throwable::class)
    suspend fun removeTrackFromCollection(track: Track) { libraryRepository.removeFromCollection(track) }
    /** A Collection row's own Remove: that row only, not the song's other copies (#1013). */
    @Throws(Throwable::class)
    suspend fun removeCollectionRow(track: Track) { libraryRepository.removeCollectionRow(track) }
    @Throws(Throwable::class)
    suspend fun removeArtistFromCollection(artist: Artist) { libraryRepository.deleteArtistWithSync(artist) }

    // Toggle album/artist collection from detail screens (#195 M4). ID + row
    // construction live in Kotlin so the `hashCode()`-based ID matches Android
    // exactly (Swift's String.hashValue differs). year/trackCount use 0 as the
    // "unknown" sentinel to keep the Swift→Kotlin bridge on primitive Int.
    /** Returns a message to show when nothing was saved because a copy is already there (#713), else null. */
    @Throws(Throwable::class)
    suspend fun toggleAlbumCollection(
        title: String, artist: String, artworkUrl: String?, year: Int, trackCount: Int,
        /** The album's MusicBrainz release group when the page knows it (#1043); kept only if valid. */
        releaseGroupMbid: String?,
    ): String? {
        // Remove takes every saved copy ("X - EP" with "X") and hides the files'
        // album, as the Collection's own Remove (#713), as Android's pages do.
        if (albumDao.getByTitleAndArtist(title, artist) != null) {
            collectionRepository.removeAlbumNamed(title, artist)
            return null
        }
        return libraryRepository.saveAlbumMessage(Album(
            id = "album-${title.hashCode()}-${artist.hashCode()}",
            title = title, artist = artist, artworkUrl = artworkUrl,
            year = year.takeIf { it > 0 }, trackCount = trackCount.takeIf { it > 0 },
            releaseGroupMbid = releaseGroupMbid,
        ))
    }

    @Throws(Throwable::class)
    suspend fun toggleArtistCollection(name: String, imageUrl: String?, mbid: String?) {
        val existing = artistDao.getByName(name).first()
        if (existing != null) { libraryRepository.deleteArtistWithSync(existing); return }
        libraryRepository.addArtistToCollection(Artist(id = "manual-${randomUUID()}", name = name, imageUrl = imageUrl, mbid = mbid))
    }

    // ── Charts (Pop of the Tops) ───────────────────────────────────────
    val appleMusicClient: AppleMusicClient by lazy { AppleMusicClient(httpClient) }
    /**
     * Achordion track-links submit client (#215). Used by [scrobbleManager] to
     * pre-warm the per-service link cache on scrobble. Bearer token from
     * [appConfig]; blank token = submit short-circuits inertly.
     */
    val achordionClient: AchordionClient by lazy {
        AchordionClient(
            httpClient = httpClient,
            bearerToken = appConfig.achordionBearerToken,
            clientId = appConfig.parachordClient,
        )
    }
    val lastFmStatus: LastFmStatus by lazy { LastFmStatus() }
    /** Services (not Last.fm) that turned down the sign-in (#718). */
    val scrobblerSignInNotices: com.parachord.shared.playback.scrobbler.ScrobblerSignInNotices by lazy {
        com.parachord.shared.playback.scrobbler.ScrobblerSignInNotices()
    }
    val lastFmClient: LastFmClient by lazy { LastFmClient(httpClient, lastFmStatus) }

    /**
     * Last.fm's and ListenBrainz's status (#718) for the settings sheets: each one's line
     * (null while it works) and whether Last.fm's session is invalid (Sign in again).
     */
    fun watchScrobblerStatus(onEach: (IosScrobblerStatus) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(
            combine(lastFmStatus.keyRefused, lastFmStatus.sessionInvalid, scrobblerSignInNotices.rejected) { key, session, rejected ->
                IosScrobblerStatus(
                    lastFmLine = com.parachord.shared.playback.scrobbler.ScrobblerStatus.lastFmLine(key, session),
                    lastFmOffersSignIn = com.parachord.shared.playback.scrobbler.ScrobblerStatus.offersLastFmSignIn(key, session),
                    listenBrainzLine = com.parachord.shared.playback.scrobbler.ScrobblerStatus.listenBrainzLine(rejected),
                )
            },
        ) { (it as? IosScrobblerStatus)?.let(onEach) }

    /** The status notices waiting to be shown (#718), shared with Android's rules. */
    val scrobblerStatusNotices: com.parachord.shared.playback.scrobbler.ScrobblerStatusNotices by lazy {
        com.parachord.shared.playback.scrobbler.ScrobblerStatusNotices(lastFmStatus, scrobblerSignInNotices, appScope)
    }

    /** The waiting status notices, first shown first (#718). */
    fun watchScrobblerStatusNotices(onEach: (List<com.parachord.shared.playback.scrobbler.ScrobblerStatusNotice>) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(scrobblerStatusNotices.notices) { value ->
            @Suppress("UNCHECKED_CAST")
            onEach((value as? List<com.parachord.shared.playback.scrobbler.ScrobblerStatusNotice>) ?: emptyList())
        }

    fun dismissScrobblerStatusNotice(notice: com.parachord.shared.playback.scrobbler.ScrobblerStatusNotice) {
        scrobblerStatusNotices.dismiss(notice)
    }
    val chartsRepository: ChartsRepository by lazy {
        ChartsRepository(
            appleMusicClient, lastFmClient, lastFmApiKey = appConfig.lastFmApiKey,
            cacheRead = { IosFileCache.read("charts_cache.json") },
            cacheWrite = { IosFileCache.write("charts_cache.json", it) },
        )
    }

    /** Pop of the Tops — Apple Music (iTunes RSS) top albums (default tab) +
     *  top songs. No auth/key. Mirrors Android's Albums/Songs tabs. */
    @Throws(Throwable::class)
    suspend fun loadPopOfTheTopsAlbums(countryCode: String): List<ChartAlbum> =
        chartsRepository.getAppleMusicAlbums(countryCode)

    @Throws(Throwable::class)
    suspend fun loadPopOfTheTops(countryCode: String): List<ChartSong> =
        chartsRepository.getAppleMusicSongs(countryCode)

    /** Top songs from [source] ("apple" or "lastfm", Android's Songs-tab picker).
     *  A blank [countryCode] is Last.fm's global chart. */
    @Throws(Throwable::class)
    suspend fun loadPopOfTheTopsSongs(countryCode: String, source: String): List<ChartSong> =
        if (source == "lastfm") chartsRepository.getLastfmCharts(countryCode)
        else chartsRepository.getAppleMusicSongs(countryCode)

    /** The chart countries (Android's picker list, shared). */
    fun chartCountries(): List<com.parachord.shared.model.ChartCountry> = com.parachord.shared.model.CHARTS_COUNTRIES

    // ── Metadata (Album + Artist detail) ───────────────────────────────
    // Cascading providers per docs/agents/resolvers-and-metadata.md: MusicBrainz (discography/tracklists)
    // → Last.fm (images/bio/similar) → Spotify (art/IDs).
    /** The artist's MusicBrainz id without asking MusicBrainz (#429): the
     *  mapper cache, then the library. Lets the Wikipedia bio survive an outage. */
    private suspend fun knownArtistMbid(artistName: String): String? =
        mbidEnrichmentService.getCachedArtistMbid(artistName) ?: trackDao.artistMbidForArtist(artistName)

    // Persisted album tracklists + artist discographies (desktop keeps both 30
    // days). One instance per file, shared by both MetadataServices below — the
    // key includes the provider set, so their answers don't mix.
    private val albumTracksCache by lazy {
        com.parachord.shared.cache.PersistentJsonCache(
            AlbumDetail.serializer(),
            read = { IosFileCache.read("album_tracks_cache.json") },
            write = { IosFileCache.write("album_tracks_cache.json", it) },
            ttlMs = 30L * 24 * 60 * 60 * 1000, maxEntries = 400, name = "album tracks",
        )
    }
    private val artistAlbumsCache by lazy {
        com.parachord.shared.cache.PersistentJsonCache(
            kotlinx.serialization.builtins.ListSerializer(AlbumSearchResult.serializer()),
            read = { IosFileCache.read("artist_albums_cache.json") },
            write = { IosFileCache.write("artist_albums_cache.json", it) },
            ttlMs = 30L * 24 * 60 * 60 * 1000, maxEntries = 200, name = "artist albums",
        )
    }

    /** The metadata providers, built by shared code with Android (#595). */
    private val metadataProviders by lazy {
        com.parachord.shared.metadata.MetadataProviders(
            musicBrainzClient = musicBrainzClient,
            httpClient = httpClient,
            lastFmClient = lastFmClient,
            lastFmApiKey = appConfig.lastFmApiKey,
            spotifyClient = spotifyClient,
            settingsStore = settingsStore,
            appleMusicDeveloperToken = appConfig.appleMusicDeveloperToken,
            knownArtistMbid = ::knownArtistMbid,
        )
    }

    val metadataService: MetadataService by lazy {
        MetadataService(
            // The cascade's providers, shared with Android (#595).
            providers = metadataProviders.all(),
            // Spotify and Apple Music only while their plug-ins are on (#701).
            getDisabledProviders = {
                com.parachord.shared.metadata.metadataProvidersOff(
                    disabledProviders = settingsStore.getDisabledPlugins(),
                    activeResolvers = settingsStore.getActiveResolvers(),
                    disabledPlugins = settingsStore.getDisabledPlugins(),
                )
            },
            // Cover Art Archive covers become iTunes art (shared, #595).
            enrichAlbumArtwork = { artistName, albums ->
                com.parachord.shared.metadata.upgradeCoverArtArchiveArtwork(appleMusicClient, artistName, albums)
            },
            // Persistent artist-image URL cache lives in the shared service now
            // (was the iOS-only artist-images.json); reuse it across sessions.
            artistImageCacheRead = { IosFileCache.read("artist_images_cache.json") },
            artistImageCacheWrite = { IosFileCache.write("artist_images_cache.json", it) },
            albumTracksCache = albumTracksCache,
            artistAlbumsCache = artistAlbumsCache,
            // #424: track lists and album search from the plugins' catalogs.
            albumCatalog = AlbumCatalogLoader(
                resolvers = { pluginManager.ensureInitialized(); pluginManager.albumSearchResolvers() },
                searchAlbums = { id, artist, title, text -> pluginManager.searchAlbums(id, artist, title, text) },
                lookupAlbumFrom = { id, url -> pluginManager.lookupAlbumFrom(id, url) },
                activeResolverIds = { settingsStore.getActiveResolvers() },
                resolverOrder = { settingsStore.getResolverOrder() },
            ),
            artistImageResolvers = ::artistImageResolverIds,
            pluginArtistImage = { id, name -> pluginManager.searchArtistImage(id, name) },
            deezer = deezerArtistSearch,
            // "Use metadata from X" off (#707): covers, photos and artist info skip it; search doesn't.
            getMetadataOff = { settingsStore.getMetadataOffResolvers() },
            // #488: ListenBrainz listen counts rank originals above covers in Search.
            searchPopularity = SearchPopularity(fetchListens = { kind, mbids -> listenBrainzClient.getPopularity(kind, mbids) }),
        )
    }

    @Throws(Throwable::class)
    suspend fun getAlbumDetail(albumTitle: String, artistName: String): AlbumDetail? =
        metadataService.getAlbumTracks(albumTitle, artistName)

    /** An album's track list for Play / Queue: the providers race the plugins'
     *  catalogs, first list wins ([MetadataService.loadAlbumTrackList], desktop #1202). */
    @Throws(Throwable::class)
    suspend fun albumTrackList(albumTitle: String, artistName: String): AlbumDetail? =
        metadataService.loadAlbumTrackList(albumTitle, artistName)

    private val catalogQueues by lazy {
        com.parachord.shared.playback.CatalogQueues(
            metadataService,
            collectionSongs = { collectionRepository.awaitSongs() },
        )
    }

    /** "Play / Queue album" from a menu (shared `CatalogQueues`, #588); null when there's no track list. */
    @Throws(Throwable::class)
    suspend fun albumQueue(title: String, artist: String): com.parachord.shared.playback.CatalogQueue? =
        catalogQueues.album(title, artist)

    /**
     * "Play / Queue this artist" from a menu (shared `CatalogQueues`, #588): their top
     * songs, else their tracks in the collection, else an album of theirs; null when
     * none of the three answers.
     */
    @Throws(Throwable::class)
    suspend fun artistTopSongsQueue(name: String): com.parachord.shared.playback.CatalogQueue? =
        catalogQueues.artistPlay(name)

    /** The album page's track list as it loads: each provider's answer, and a
     *  plugin catalog's list when the providers can't supply one (#424). */
    fun albumDetailFlow(albumTitle: String, artistName: String): Flow<AlbumDetail> =
        // With the album's files on the phone the page opens from them, and only a
        // provider answer for this same album replaces them (#713, as Android). The
        // files are looked up beside the providers, never ahead of them.
        com.parachord.shared.library.withLocalAlbumFallback(
            metadataService.getAlbumTracksWithCatalogFallback(albumTitle, artistName), albumTitle,
        ) { collectionRepository.albumPageFiles(albumTitle, artistName) }

    /** [mbid]: the artist's MusicBrainz id when the caller has one (#478). */
    @Throws(Throwable::class)
    suspend fun getArtistInfo(artistName: String, mbid: String? = null): ArtistInfo? =
        metadataService.getArtistInfo(artistName, mbid)

    /** Fast artist-IMAGE lookup (Apple-Music-first, short-circuit) for the iOS
     *  ArtistImageCache — header + related-artist images (#187). */
    @Throws(Throwable::class)
    suspend fun getArtistImage(artistName: String): String? =
        metadataService.getArtistImage(artistName)

    @Throws(Throwable::class)
    suspend fun getArtistTopTracks(artistName: String): List<TrackSearchResult> =
        metadataService.getArtistTopTracks(artistName, 10)

    @Throws(Throwable::class)
    suspend fun getArtistAlbums(artistName: String, mbid: String? = null): List<AlbumSearchResult> =
        metadataService.getArtistAlbums(artistName, 50, mbid)

    /**
     * The discography as each provider answers (#478, desktop parachord#1188),
     * so MusicBrainz's gated browse doesn't hold back Spotify's and Last.fm's
     * albums. [onAlbums] fires on the main thread with the list so far.
     * [onDone] fires once everything has answered, with `failed = true` when the
     * list is empty because a provider failed ([DiscographyUnavailableException]);
     * not after [Cancellable.cancel].
     */
    fun watchArtistAlbums(
        artistName: String,
        mbid: String?,
        onAlbums: (List<AlbumSearchResult>) -> Unit,
        onDone: (failed: Boolean) -> Unit,
    ): Cancellable {
        val job = appScope.launch {
            val failed = try {
                // An artist no service knows (or whose discography failed with
                // nothing shown) opens on their albums on the phone (#713).
                com.parachord.shared.library.withLocalDiscography(
                    metadataService.getArtistAlbumsProgressively(artistName, 50, mbid),
                ) { collectionRepository.artistPageAlbums(artistName, mbid) }.collect { onAlbums(it) }
                false
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("IosContainer", "discography for '$artistName' failed: ${e.message}")
                true
            }
            onDone(failed)
        }
        return Cancellable { job.cancel() }
    }

    /** Artist's upcoming tour dates (unfiltered) for the On Tour tab (#201). Collects
     *  the cached-first Resource flow to its terminal list. */
    @Throws(Throwable::class)
    suspend fun getArtistEvents(artistName: String): List<ConcertEvent> =
        concertsRepository.getArtistEvents(artistName).shownOrThrow(emptyList())

    /** Whether the artist has upcoming shows near the user's saved concert location
     *  (#201 Now Playing dot). null location → any upcoming show counts. */
    @Throws(Throwable::class)
    suspend fun checkOnTour(artistName: String): Boolean {
        val loc = settingsStore.getConcertLocation()
        return concertsRepository.checkOnTour(artistName, loc.latitude, loc.longitude, loc.radiusMiles)
    }

    // ── Recommendations ("For You") ────────────────────────────────────
    // The other curated repos (Critical Darlings, Fresh Drops) need the iOS DB
    // (ImageEnrichmentService's DAOs / TrackDao) and stay blocked until it
    // lands. Recommendations come from the plugins that declare the capability
    // (lastfm.axe, listenbrainz.axe; #606), plus MetadataService for artist photos.
    val recommendationsRepository: RecommendationsRepository by lazy {
        RecommendationsRepository(
            source = com.parachord.shared.repository.PluginRecommendationSource(pluginManager),
            settingsStore = settingsStore,
            aiRecommendations = com.parachord.shared.repository.AiShuffleupagusPicks(aiRecommendationService, settingsStore),
            releaseDates = com.parachord.shared.recommendations.ReleaseDates(
                load = { IosFileCache.read("release_dates_cache.json") },
                save = { IosFileCache.write("release_dates_cache.json", it) },
                lookup = { title, artist -> musicBrainzClient.releaseDateLookup(title, artist) },
                nowMs = { com.parachord.shared.platform.currentTimeMillis() },
            ),
            providerIsOn = { p -> iosPluginIsOn(p.id, p.isMetaService, p.needsAccount) },
            cacheRead = { IosFileCache.read("recommendations_cache.json") },
            cacheWrite = { IosFileCache.write("recommendations_cache.json", it) },
            similarUsers = { force -> similarUsersStore.usersFor(force) },
            friendExclusions = { similarUsersStore.exclusions() },
            cachedSimilarUsers = { similarUsersStore.cached() },
            canAskSimilarUsers = { similarUsersStore.canAsk() },
            images = com.parachord.shared.recommendations.RecommendationImages(
                artistImage = { name -> enrichMetadataService.getArtistImage(name) },
                albumArt = { title, artist -> imageEnrichmentService.lookupAlbumArt(title, artist) },
            ),
            runtimeConfigChanges = com.parachord.shared.repository.recommendationRuntimeConfigChanges(
                pluginManager, pluginUserConfig, pluginStatusStore,
            ),
        )
    }

    /**
     * Home's history mixes (history_mixes_cache.json), from the plugins with
     * `capabilities.historyMixes`. Every mix id goes to Recommendations, whose
     * Playlists row leaves them out.
     */
    val historyMixesRepository: com.parachord.shared.repository.HistoryMixesRepository by lazy {
        com.parachord.shared.repository.HistoryMixesRepository(
            source = com.parachord.shared.repository.PluginHistoryMixSource(pluginManager),
            settingsStore = settingsStore,
            // The same gate RecommendationsRepository gets.
            providerIsOn = { p -> iosPluginIsOn(p.id, p.isMetaService, p.needsAccount) },
            cacheRead = { IosFileCache.read("history_mixes_cache.json") },
            cacheWrite = { IosFileCache.write("history_mixes_cache.json", it) },
            // Desktop's getPlaylistCovers: coverless tracks get their album's cover, else the artist's photo.
            mosaicCovers = { mix ->
                com.parachord.shared.home.historyMixMosaicCovers(
                    mix,
                    albumArt = { album, artist -> imageEnrichmentService.lookupAlbumArt(album, artist) },
                    artistImage = { artist -> metadataService.getArtistImage(artist) },
                ) { url -> providerPlaylistResolver.resolve(url) }
            },
            onMixIds = { ids -> recommendationsRepository.excludePlaylistIds(ids) },
        )
    }

    /** Listeners' people, from the plugins with `similarUsers` and `friends` (similar_users_cache.json). */
    val similarUsersStore: com.parachord.shared.repository.SimilarUsersStore by lazy {
        com.parachord.shared.repository.SimilarUsersStore(
            source = com.parachord.shared.repository.PluginSimilarUsersSource(pluginManager),
            friends = {
                com.parachord.shared.repository.friendExclusionsOf(
                    friends = friendDao.getAllFriendsSync(),
                    deletedFriendKeys = settingsStore.getDeletedFriendKeys(),
                    selfAccounts = mapOf(
                        "lastfm" to settingsStore.getLastFmUsername(),
                        "listenbrainz" to settingsStore.getListenBrainzUsername(),
                    ),
                )
            },
            configFor = { id ->
                com.parachord.shared.repository.similarUsersConfig(id, pluginManager.resolverConfigProvider?.invoke())
            },
            providerIsOn = { p -> iosPluginIsOn(p.id, p.isMetaService, p.needsAccount) },
            recommendationsOff = { settingsStore.getRecommendationsOffResolvers() },
            load = { IosFileCache.read("similar_users_cache.json") },
            save = { IosFileCache.write("similar_users_cache.json", it) },
        )
    }

    /** `pluginIsOn` as iOS decides it: its active_resolvers already reflects connections. */
    private suspend fun iosPluginIsOn(id: String, isMetaService: Boolean, needsAccount: Boolean): Boolean =
        com.parachord.shared.plugin.pluginIsOn(
            id = id,
            isMetaService = isMetaService,
            needsAccount = needsAccount,
            connected = true,
            activeResolvers = settingsStore.getActiveResolvers(),
            disabledPlugins = settingsStore.getDisabledPlugins(),
            disabledMetaProviders = settingsStore.getDisabledMetaProviders(),
        )

    // ── Home (PR 6): the shared HomeSession, flattened for SwiftUI ──

    /** The playing queue's context, pushed by the coordinator's 1 s tick ([updateHomePlayback]). */
    private val homePlayingContext = MutableStateFlow<com.parachord.shared.playback.PlaybackContext?>(null)
    private val homeIsPlaying = MutableStateFlow(false)

    /**
     * What's playing, for Jump back in (the tile for it leaves) and getting
     * started's step 3. [isPlaying] is playing, not paused or still starting.
     */
    fun updateHomePlayback(context: com.parachord.shared.playback.PlaybackContext?, isPlaying: Boolean) {
        homePlayingContext.value = context
        homeIsPlaying.value = isPlaying
    }

    /**
     * Home's inputs, the same class Android's Koin binding builds. The Spotify,
     * SoundCloud and Apple Music checks read the SettingsStore keys iOS's sign-ins
     * write (`getSpotifyAccessTokenFlow`, `getSoundCloudTokenFlow`,
     * `getAppleMusicUserToken`), so no host-accounts override is needed.
     */
    val homeSources: com.parachord.shared.home.RepositoryHomeSources by lazy {
        com.parachord.shared.home.RepositoryHomeSources(
            library = libraryRepository,
            settings = settingsStore,
            pluginManager = pluginManager,
            pluginUserConfig = pluginUserConfig,
            announcementsRepository = announcementsRepository,
            historyMixesRepository = historyMixesRepository,
            recommendationsRepository = recommendationsRepository,
            aiRecommendationService = aiRecommendationService,
            freshDropsRepository = freshDropsRepository,
            criticalDarlingsRepository = criticalDarlingsRepository,
            chartsRepository = chartsRepository,
            concertsRepository = concertsRepository,
            concertArtistSeed = concertArtistSeed,
            concertArtistImages = concertArtistImages,
            playingContext = homePlayingContext,
            isPlaying = homeIsPlaying,
            pluginIsOn = ::iosPluginIsOn,
            pluginStatuses = pluginStatusStore.statuses,
            notPlaying = pluginStatusStore.notPlaying,
            limits = pluginStatusStore.limits,
            recentContexts = recentContextsStore.entries,
            refreshListened = { listenedAlbumsRefresher.refreshInBackground() },
            scope = appScope,
        )
    }

    /** A ListenBrainz weekly playlist's tracks by its id, for Home's unsaved weekly tile: its play and its art. */
    private suspend fun homeWeeklyTracks(id: String): List<com.parachord.shared.model.Track> =
        com.parachord.shared.recommendations.weeklyTracksById(id) { weeklyPlaylistsRepository.loadPlaylistTracks(it) }

    /** What each Home tap plays (shared with Android's view model). */
    private val homeQueues: com.parachord.shared.home.HomeQueues by lazy {
        com.parachord.shared.home.HomeQueues(
            lovedTracks = {
                // Home's own collection flow (Android's view model reads the same one).
                com.parachord.shared.repository.recentLoves(
                    homeSources.collectionTracks.first(), com.parachord.shared.home.HOME_RECENT_LOVES,
                )
            },
            playlistTracks = { id ->
                libraryRepository.getPlaylistTracks(id).first().map { libraryRepository.playlistTrackToTrackEntity(it) }
            },
            mixTracks = { url ->
                providerPlaylistResolver.resolve(url)
                    ?.let { com.parachord.shared.recommendations.servicePlaylistTracks(it) }
                    .orEmpty()
            },
            catalogQueues = catalogQueues,
            collectionRadio = { carBrowse.playRequest(com.parachord.shared.car.CarIds.COLLECTION_RADIO) },
            weeklyTracks = { id ->
                homeWeeklyTracks(id)
            },
            // Swift owns the QueueManager; it arrives with startRecentContexts. Off until then.
            shuffleOn = { homeQueueManager?.shuffleEnabled ?: false },
        )
    }

    /** The queue Swift passed to [startRecentContexts]; Home's resumed plays read its shuffle setting. */
    private var homeQueueManager: com.parachord.shared.playback.QueueManager? = null

    /** Shared Jump back in art lookup for both phone Home and CarPlay Home so lookups are deduplicated per session. */
    private val jumpTileArtLookup: com.parachord.shared.home.JumpTileArtLookup by lazy {
        com.parachord.shared.home.JumpTileArtLookup(
            scope = appScope,
            unsavedArt = { context ->
                com.parachord.shared.home.unsavedPlaylistArt(
                    context,
                    albumArt = { album, artist -> imageEnrichmentService.lookupAlbumArt(album, artist) },
                    artistImage = { artist -> metadataService.getArtistImage(artist) },
                    weeklyTracks = ::homeWeeklyTracks,
                    resolve = { providerPlaylistResolver.resolve(it) },
                )
            },
            lookup = { album, artist -> imageEnrichmentService.lookupAlbumArt(album, artist) },
        )
    }

    /**
     * Home's one session for the whole app, so coming back to Home keeps the
     * loads' throttles and the Ask example (see [IosHomeSession]).
     */
    val homeSession: IosHomeSession by lazy {
        IosHomeSession(
            sources = homeSources,
            settings = settingsStore,
            queues = homeQueues,
            parentScope = appScope,
            lookupAlbumArt = { album, artist -> imageEnrichmentService.lookupAlbumArt(album, artist) },
            unsavedPlaylistArt = { context ->
                com.parachord.shared.home.unsavedPlaylistArt(
                    context,
                    albumArt = { album, artist -> imageEnrichmentService.lookupAlbumArt(album, artist) },
                    artistImage = { artist -> metadataService.getArtistImage(artist) },
                    weeklyTracks = ::homeWeeklyTracks,
                    resolve = { providerPlaylistResolver.resolve(it) },
                )
            },
            albumCardShown = { recommendationsRepository.cardShown(it) },
            dismissAnnouncement = { announcementsRepository.dismiss(it) },
            ctaClicked = { announcementsRepository.trackCtaClick(it) },
            playlistArt = ::playlistArtworkUrl,
            today = ::todayLocal,
            tileArtLookup = jumpTileArtLookup,
        )
    }

    // ── The Recommendations page (PR 3): the shared page, flattened for SwiftUI ──

    /**
     * A new screen's session (the picked source, the open rows), as Android's
     * `RecommendationsViewModel` holds per screen: each Recommendations screen
     * makes one and keeps it while it's on the stack.
     */
    fun makeRecommendationsSession(): IosRecommendationsSession = IosRecommendationsSession(
        page = recommendationsRepository.page,
        scope = appScope,
        openRow = { recommendationsRepository.openRow(it) },
        today = ::todayLocal,
    )

    private fun todayLocal(): kotlinx.datetime.LocalDate =
        kotlinx.datetime.Clock.System.todayIn(kotlinx.datetime.TimeZone.currentSystemDefault())

    /** One-off messages from the repository ("Couldn't load more from …"). */
    fun recommendationsMessages(): Flow<String> = recommendationsRepository.messages

    /** Loads the page and, alongside it, Home's history mixes ([force] is Try again or pull to refresh). Never throws. */
    @Throws(Throwable::class)
    suspend fun loadRecommendations(force: Boolean) {
        try {
            // Home's history mixes load alongside: their ids leave the Playlists row.
            com.parachord.shared.repository.loadRecommendationsPage(
                force = force,
                background = appScope,
                mixes = { historyMixesRepository.load(it) },
                page = { recommendationsRepository.load(it) },
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("IosContainer", "loadRecommendations failed: ${e.message}")
        }
    }

    private fun recommendationRows(): List<com.parachord.shared.recommendations.RecommendationRow> =
        recommendationsRepository.page.value.sections.flatMap { it.rows }

    private fun recommendationItem(predicate: (com.parachord.shared.recommendations.RecommendationItem) -> Boolean) =
        recommendationRows().firstNotNullOfOrNull { row -> row.items.firstOrNull(predicate) }

    /** A card came on screen: the repository batches its release-date and image lookups (Android's `cardShown`). */
    fun recommendationsCardShown(itemId: String) {
        recommendationItem { it.id == itemId }?.let { recommendationsRepository.cardShown(it) }
    }

    /** A weekly playlist card's play: its tracks, "Playing [name]", or "Couldn't load [name]" ([name] is the card's title). */
    @Throws(Throwable::class)
    suspend fun recommendationsWeeklyQueue(weeklyId: String, name: String): IosRecQueueResult =
        weeklyQueueResult(recommendationItem { it.weekly?.id == weeklyId }, name) { id ->
            weeklyPlaylistsRepository.loadPlaylistTracks(id)
        }

    /** Home's tile mosaic for the mix at [url], or empty: the service playlist page opens showing it (shared `mixMosaicFor`). */
    fun servicePlaylistMixMosaic(url: String): List<String> =
        com.parachord.shared.recommendations.mixMosaicFor(historyMixesRepository.mixes.value.flat, url)

    /**
     * The page's 2x2 once [tracks] loaded, built as Home builds a mix's tile (shared
     * `servicePlaylistMosaic`); never fewer covers than [shown]. Never throws but to cancel.
     */
    @Throws(Throwable::class)
    suspend fun servicePlaylistMosaic(tracks: List<com.parachord.shared.model.Track>, shown: List<String>): List<String> =
        try {
            com.parachord.shared.recommendations.servicePlaylistMosaic(
                tracks, shown,
                albumArt = { album, artist -> imageEnrichmentService.lookupAlbumArt(album, artist) },
                artistImage = { artist -> metadataService.getArtistImage(artist) },
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            shown
        }

    /** A recommended service playlist's tracks through the registry's link lookup ([servicePlaylistQueue]); [name] is the card's or view's title. */
    @Throws(Throwable::class)
    suspend fun recommendationsServicePlaylist(url: String, name: String): IosRecQueueResult {
        // The card the page holds, else one built from the link (a view opened from a queue's context).
        val item = (recommendationItem { it.weekly == null && it.url == url }
            ?: com.parachord.shared.recommendations.RecommendationItem(
                type = com.parachord.shared.recommendations.RecommendationType.PLAYLIST,
                id = url, name = name, url = url,
            )).copy(name = name)
        // The lookup's own cover, for the view's header when the card had none (Android's `play.albumArt`).
        var cover: String? = null
        val queue = try {
            com.parachord.shared.recommendations.servicePlaylistQueue(item) { u ->
                providerPlaylistResolver.resolve(u)?.also { cover = it.albumArt?.takeIf { a -> a.isNotBlank() } }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        return IosRecQueueResult(
            queue,
            if (queue == null) com.parachord.shared.recommendations.RecommendationCopy.couldntLoad(name) else null,
            cover = if (queue == null) null else cover,
        )
    }

    /** A listener card's play: their top tracks, or the shared message when there are none or they failed. */
    @Throws(Throwable::class)
    suspend fun recommendationsListenerPlay(service: String, username: String): IosRecQueueResult =
        listenerQueueResult(service, username, username) { s, u -> friendsRepository.listenerTopTracks(s, u) }

    /** A saved friend's recent top 10 (the Friends tab's listener card play), named as the friend. */
    @Throws(Throwable::class)
    suspend fun friendTopTracksPlay(service: String, username: String, name: String): IosRecQueueResult =
        listenerQueueResult(service, username, name) { s, u -> friendsRepository.listenerTopTracks(s, u) }

    /** Follows a listener: null on success (the page reloads without them), else the message to show. */
    @Throws(Throwable::class)
    suspend fun followListener(service: String, username: String): String? = try {
        when (val result = friendsRepository.follow(service, username)) {
            is Resource.Error -> result.message
            else -> {
                appScope.launch { loadRecommendations(force = false) }
                null
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("IosContainer", "followListener failed: ${e.message}")
        com.parachord.shared.ui.UiMessages.couldntReach(service)
    }

    private val weeklyCoverLoader by lazy {
        com.parachord.shared.recommendations.WeeklyCovers(appScope) { id ->
            weeklyPlaylistsRepository.loadPlaylistTracks(id).map { it.albumArt }
        }
    }

    /** A weekly card's mosaic: its first 4 distinct covers ([WeeklyCovers]); empty when none or the load failed. */
    @Throws(Throwable::class)
    suspend fun weeklyCovers(weeklyId: String): List<String> = try {
        val flow = weeklyCoverLoader.covers(weeklyId)
        flow.value.ifEmpty {
            kotlinx.coroutines.withTimeoutOrNull(WEEKLY_COVERS_WAIT_MS) { flow.first { it.isNotEmpty() } } ?: emptyList()
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyList()
    }

    // ── Curated lists that need DB DAOs (now unblocked) ────────────────
    // composeMosaic is a no-op on iOS for now (single art instead of a 2x2
    // playlist mosaic). Disk/rotation caches are no-ops (fetch fresh).
    // Spotify-FREE metadata service for image enrichment. Album art's primary
    // source is MusicBrainz → Cover Art Archive, upgraded to iTunes via the
    // same enrichAlbumArtwork lambda as the full service. Spotify is only a
    // priority-20 last-resort art gap-filler, so dropping it from enrichment
    // loses almost no art while removing the per-album Spotify search burst
    // that re-trips the shared key's 3600s window on every cold Discover load.
    // User-initiated Album/Artist screens keep the full Spotify cascade.
    private val enrichMetadataService: MetadataService by lazy {
        MetadataService(
            // Spotify-free (avoids the shared-key burst on cold Discover loads),
            // but DOES include Wikipedia + Discogs so background artist-image
            // enrichment (ImageEnrichmentService) and recommendations get real
            // artist images without a connected Spotify. No auth on either.
            providers = metadataProviders.withoutSpotify(),
            // Spotify and Apple Music only while their plug-ins are on (#701).
            getDisabledProviders = {
                com.parachord.shared.metadata.metadataProvidersOff(
                    disabledProviders = settingsStore.getDisabledPlugins(),
                    activeResolvers = settingsStore.getActiveResolvers(),
                    disabledPlugins = settingsStore.getDisabledPlugins(),
                )
            },
            enrichAlbumArtwork = { artistName, albums ->
                com.parachord.shared.metadata.upgradeCoverArtArchiveArtwork(appleMusicClient, artistName, albums)
            },
            // Same tracklist cache: the Spotify-free enrichment pass (mosaics,
            // curated-list art) is the heaviest caller of getAlbumTracks.
            albumTracksCache = albumTracksCache,
            artistAlbumsCache = artistAlbumsCache,
            artistImageResolvers = ::artistImageResolverIds,
            pluginArtistImage = { id, name -> pluginManager.searchArtistImage(id, name) },
            deezer = deezerArtistSearch,
            getMetadataOff = { settingsStore.getMetadataOffResolvers() },
        )
    }

    // Artist-photo chain (desktop parachord#1141): the active resolvers with
    // capabilities.artistImage, then Deezer's public search.
    private val deezerArtistSearch by lazy { com.parachord.shared.metadata.DeezerArtistSearch(httpClient) }
    private suspend fun artistImageResolverIds(): List<String> = pluginManager.artistImageResolverIds(
        active = settingsStore.getActiveResolvers(),
        // "Use metadata from X" off skips its photos too (#707).
        disabled = settingsStore.getDisabledPlugins() + settingsStore.getMetadataOffResolvers(),
        order = settingsStore.getResolverOrder(),
    )

    private val mosaicComposer: com.parachord.shared.metadata.IosMosaicComposer by lazy {
        com.parachord.shared.metadata.IosMosaicComposer(httpClient)
    }

    val imageEnrichmentService: ImageEnrichmentService by lazy {
        ImageEnrichmentService(
            enrichMetadataService, artistDao, albumDao, trackDao, playlistDao, playlistTrackDao,
            httpClient,
            // 2×2 album-art mosaic for playlists (ListenBrainz weeklies, hosted
            // XSPF, etc.) — UIGraphics composite → file:// JPEG (Android parity).
            composeMosaic = { playlistId, urls -> mosaicComposer.compose(playlistId, urls) },
            // The data container can move across launches/updates; the launch
            // repair re-points stored mosaics at today's directory.
            mosaicDir = { mosaicComposer.mosaicDir() },
            fileExists = { path -> mosaicComposer.fileExists(path) },
        )
    }

    /**
     * The URL to load a stored playlist cover from. A `file://` mosaic whose
     * file is gone (the app's data container moved) maps to the same file in
     * today's mosaic directory; anything else comes back unchanged. For
     * readers that may run before the launch repair, such as a cover drawn
     * at startup or CarPlay.
     */
    /**
     * The mosaic of [playlistId]'s tracks kept beside a cover of its own, for
     * when that cover fails to load (#852), as a `file://` URL; null when
     * there's none (`ImageEnrichmentService.refreshFallbackMosaic`).
     */
    fun playlistMosaicFallbackUrl(playlistId: String): String? {
        val dir = mosaicComposer.mosaicDir() ?: return null
        val path = "$dir/${com.parachord.shared.metadata.PlaylistCovers.mosaicFileName(playlistId)}"
        return if (mosaicComposer.fileExists(path)) "file://$path" else null
    }

    fun playlistArtworkUrl(stored: String): String =
        com.parachord.shared.metadata.PlaylistMosaicPaths.resolveForRead(
            stored, mosaicComposer.mosaicDir(), mosaicComposer::fileExists,
        )

    /** Retries a cover or artist image that failed to load and patches every
     *  stored copy of the dead URL (library rows + curated list caches). */
    private val brokenArtRetry: com.parachord.shared.metadata.BrokenArtRetry by lazy {
        com.parachord.shared.metadata.BrokenArtRetry(
            refetchAlbumArt = { artist, album, dead -> imageEnrichmentService.lookupAlbumArt(album, artist, exclude = dead) },
            refetchArtistImage = { artist, dead -> metadataService.getArtistImage(artist, exclude = dead) },
            onReplaced = { dead, fresh ->
                albumDao.replaceArtworkUrl(dead, fresh)
                trackDao.replaceArtworkUrl(dead, fresh)
                playlistTrackDao.replaceTrackArtworkUrl(dead, fresh)
                artistDao.replaceImageUrl(dead, fresh)
                freshDropsRepository.replaceArt(dead, fresh)
                criticalDarlingsRepository.replaceArt(dead, fresh)
            },
        )
    }

    /** A cover failed to load: a working URL for it, or null. Once per album per
     *  session. Guarded: a bridged suspend must not throw across the ObjC bridge. */
    @Throws(Throwable::class)
    suspend fun reportBrokenAlbumArt(url: String, artist: String, album: String): String? =
        try { brokenArtRetry.reportAlbumArt(url, artist, album) } catch (e: Exception) { null }

    /** An artist image failed to load: a working URL for it, or null. */
    @Throws(Throwable::class)
    suspend fun reportBrokenArtistImage(url: String, artist: String): String? =
        try { brokenArtRetry.reportArtistImage(url, artist) } catch (e: Exception) { null }

    /** Bring every playlist's cover up to date with its tracks, then keep it
     *  so: each later track write re-checks that playlist (Android's
     *  ParachordApplication startup hook). Call fire-and-forget on launch.
     *  Guarded: bridged suspend must not throw across the ObjC bridge. */
    @Throws(Throwable::class)
    suspend fun regeneratePlaylistMosaics() {
        try {
            imageEnrichmentService.watchTrackChanges()
            imageEnrichmentService.regenerateAllPlaylistMosaics()
        } catch (_: Exception) {}
    }

    /** Enrich ONE playlist's mosaic art (Android's enrichPlaylistArtIfNeeded) —
     *  e.g. just after saving a ListenBrainz weekly. Returns the file:// URL or
     *  null. Guarded for the bridge. */
    @Throws(Throwable::class)
    suspend fun enrichPlaylistArt(playlistId: String): String? =
        try { imageEnrichmentService.enrichPlaylistArt(playlistId) } catch (e: Exception) { null }

    val criticalDarlingsRepository: CriticalDarlingsRepository by lazy {
        CriticalDarlingsRepository(
            httpClient, musicBrainzClient, imageEnrichmentService,
            cacheRead = { IosFileCache.read("critical_darlings_cache.json") },
            cacheWrite = { IosFileCache.write("critical_darlings_cache.json", it) },
        )
    }

    @Throws(Throwable::class)
    suspend fun loadCriticalDarlings(): List<CriticsPickAlbum> {
        var out = emptyList<CriticsPickAlbum>()
        criticalDarlingsRepository.getCriticsPicks(false).collect { res ->
            if (res is Resource.Success) out = res.data
        }
        return out
    }

    /**
     * Reactive Critical Darlings — the repository already emits its disk-cached
     * value FIRST, then the fresh one (stale-while-revalidate), and persists via
     * its own cacheRead/cacheWrite. Swift watches this `Flow` (FlowWatcher) so the
     * cached list shows instantly on cold start and fresh data fades in — no
     * iOS-side duplicate cache needed (architecture realignment, plan 2026-06-12).
     */
    fun criticsPicksFlow(): Flow<Any> = criticsPicksFlow(forceRefresh = false)

    /** [forceRefresh]: the screen's refresh button (Android's), past the repository's TTL. */
    fun criticsPicksFlow(forceRefresh: Boolean): Flow<Any> =
        criticalDarlingsRepository.getCriticsPicks(forceRefresh).forDisplay()

    fun filterAndSortCriticsPicks(albums: List<CriticsPickAlbum>, query: String, sortMode: String): List<CriticsPickAlbum> =
        com.parachord.shared.repository.filterAndSortCriticsPicks(albums, query, sortMode)

    // Same stale-while-revalidate flows for the other curated lists — the repos own
    // their caches; Swift watches these so no iOS-side duplicate cache is needed
    // (architecture realignment, plan 2026-06-12).
    fun freshDropsFlow(): Flow<Any> =
        freshDropsRepository.getFreshDrops(false).forDisplay()

    /**
     * What a screen watching a repository flow shows, for Swift: each list as
     * it lands, and a [Resource.Error] (its `message` is the repository's text,
     * the same Android shows) when the load failed with nothing to show. A
     * failed refresh behind a list emits nothing ([keepDataOnError], shared
     * with Android). These flows used to keep only successes, so a failed
     * load left iOS screens loading forever.
     */
    private fun <T : Any> Flow<Resource<T>>.forDisplay(): Flow<Any> = flow {
        var shown: Resource<T> = Resource.Loading
        collect { next ->
            if (next is Resource.Loading) return@collect
            val now = keepDataOnError(shown, next)
            if (now === shown) return@collect   // a failed refresh kept the list
            shown = now
            when (now) {
                is Resource.Success -> emit(now.data)
                is Resource.Error -> emit(now)
                Resource.Loading -> {}
            }
        }
    }

    /**
     * Concerts is two-step (recommended artists → personalized events). We build
     * the artist seed, then stream the ConcertsRepository's own cached-first +
     * fresh emissions (it persists to concerts_cache.json). Swift watches this;
     * no iOS-side duplicate cache (fixes the two-caches-fighting bug).
     */
    fun concertsFlow(locationChanged: Boolean): Flow<Any> = flow {
        // A new location or radius invalidates the cache: it holds the OLD
        // area's events, which used to show for up to 30 min.
        if (locationChanged) concertsRepository.clearLocalEvents()
        // Cache-first paint: emit the last-known events immediately (no artist-seed
        // build, no network). Previously the slow loadRecommendedArtists() rebuild
        // ran first on EVERY subscribe, blocking the cache and making the Concerts
        // page slow every visit. If the cache is still fresh, we're done — skip the
        // rebuild + revalidation entirely.
        val cached = concertsRepository.loadCachedEvents()
        val fresh = cached != null && !concertsRepository.isCacheStale
        // A fresh cache is the answer even when it's empty — emit it, or the
        // screen never leaves its loading skeleton. A stale empty cache stays
        // quiet so "no concerts" doesn't flash before the refetch lands.
        val paintedCache = cached != null && (cached.isNotEmpty() || fresh)
        if (paintedCache) emit(cached!!)
        if (fresh) return@flow

        val artists = try { concertArtistSeed.gather() } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; emptyList() }
        // Nothing to search with: end the load (an empty answer) unless the cache
        // already painted something.
        if (artists.isEmpty()) { if (!paintedCache) emit(emptyList<ConcertEvent>()); return@flow }
        val loc = settingsStore.getConcertLocation()
        emitAll(
            concertsRepository.getPersonalizedEvents(
                artists, lat = loc.latitude, lon = loc.longitude, radiusMiles = loc.radiusMiles,
            ).forDisplay(),
        )
    }

    // ── Concerts ────────────────────────────────────────────────────────
    private val ticketmasterClient by lazy { TicketmasterClient(httpClient) }
    private val seatGeekClient by lazy { SeatGeekClient(httpClient) }
    val concertsRepository: ConcertsRepository by lazy {
        ConcertsRepository(
            ticketmasterClient, seatGeekClient, settingsStore,
            cacheRead = { IosFileCache.read("concerts_cache.json") },
            cacheWrite = { IosFileCache.write("concerts_cache.json", it) },
            ticketmasterApiKeyFallback = "",
            seatGeekClientIdFallback = "",
        )
    }

    /**
     * Concert cards' artist photos (the shared [com.parachord.shared.home.ConcertArtistImages],
     * one instance for the app, as on Android): the artist-photo chain, five at a
     * time, each artist once a session. Swift watches [concertArtistImagesFlow]
     * (a `[String: String]` keyed by `concertArtistKey`) and draws a card's photo
     * with [concertPhotoUrl].
     */
    val concertArtistImages: com.parachord.shared.home.ConcertArtistImages by lazy {
        com.parachord.shared.home.ConcertArtistImages { name -> metadataService.getArtistImage(name) }
    }

    fun concertArtistImagesFlow(): Flow<Any?> = concertArtistImages.images

    /**
     * Looks up the photos of [events]' artists (the Concerts page: every loaded
     * show, as desktop's page does). Runs in Kotlin's scope and returns a handle:
     * cancelling a Swift `Task` doesn't cancel a Kotlin coroutine, so Swift
     * cancels this when the list changes.
     */
    fun loadConcertArtistImages(events: List<ConcertEvent>): Cancellable {
        val names = com.parachord.shared.home.concertPhotoArtists(events)
        val job = appScope.launch {
            try {
                concertArtistImages.load(names)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("IosContainer", "Concert artist photos failed: ${e.message}")
            }
        }
        return Cancellable { job.cancel() }
    }

    /** A concert card's photo: the artist's ([images]), else the event's image, else null. */
    fun concertPhotoUrl(event: ConcertEvent, images: Map<String, String>): String? =
        com.parachord.shared.home.concertPhotoUrl(event, images)

    /** A concert card's artist name (the shared fallback to the event's name). */
    fun concertArtistName(event: ConcertEvent): String = com.parachord.shared.home.concertArtist(event)

    /** The artist a concert card opens on its On Tour tab, or null when the event names none (no tap). */
    fun concertTourArtist(event: ConcertEvent): String? = com.parachord.shared.home.concertTourArtist(event)

    /** Upcoming shows from the user's TOP ARTISTS across every time window.
     *  Bounded internally (Semaphore(5) in getPersonalizedEvents) so the cap is
     *  safe. */
    @Throws(Throwable::class)
    suspend fun loadConcerts(): List<ConcertEvent> {
        val artists = try { concertArtistSeed.gather() } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; emptyList() }
        if (artists.isEmpty()) return emptyList()
        val loc = settingsStore.getConcertLocation()
        var out = emptyList<ConcertEvent>()
        concertsRepository.getPersonalizedEvents(
            artists, lat = loc.latitude, lon = loc.longitude, radiusMiles = loc.radiusMiles,
        ).collect { res ->
            if (res is Resource.Success) out = res.data
        }
        return out
    }

    /** The concert artist seed (#589): collection, library and 6-month history, shared with Android. */
    private val concertArtistSeed by lazy {
        com.parachord.shared.repository.ConcertArtistSeedSource(
            artistDao = artistDao,
            trackDao = trackDao,
            albumDao = albumDao,
            settingsStore = settingsStore,
            lastFmClient = lastFmClient,
            listenBrainzClient = listenBrainzClient,
            lastFmApiKey = appConfig.lastFmApiKey,
        )
    }

    // ── Geo location (geoIP detect + Nominatim typeahead/reverse) ───────
    // Shared client used by the concert-location picker (#199). Reuses the
    // shared httpClient (global User-Agent satisfies Nominatim's UA policy).
    // GPS detection is platform-specific (CoreLocation) and lives in Swift;
    // these wrappers cover the geoIP fallback + typeahead + reverse-geocode.
    val geoLocationClient: GeoLocationClient by lazy { GeoLocationClient(httpClient) }

    /** GeoIP detect (ipapi.co → ip-api.com → ipwho.is), reverse-geocoded to a
     *  city name. Coarse on cellular — the Swift caller treats this as a
     *  confirmable suggestion, NOT a direct commit (unlike GPS). */
    @Throws(Throwable::class)
    suspend fun detectLocationByIp(): GeoLocation? = geoLocationClient.detectLocationByIp()

    /** Nominatim forward-geocode typeahead for the city search field. */
    @Throws(Throwable::class)
    suspend fun searchLocations(query: String): List<GeoLocation> =
        geoLocationClient.searchLocations(query)

    /** Reverse-geocode GPS coords → a "City, State" display name. */
    @Throws(Throwable::class)
    suspend fun reverseGeocode(lat: Double, lng: Double): String? =
        geoLocationClient.reverseGeocode(lat, lng)

    // ── History (Last.fm top charts + Last.fm/ListenBrainz recent) ──────
    val historyRepository: HistoryRepository by lazy {
        HistoryRepository(lastFmClient, listenBrainzClient, settingsStore, metadataService, appConfig.lastFmApiKey)
    }
    // Top lists (own history + friend profiles): the shared 24 h disk cache
    // (#595, Android uses it too). Recently Played isn't cached.
    private val topLists by lazy {
        TopListsCache(read = { IosFileCache.read(it) }, write = { file, json -> IosFileCache.write(file, json) })
    }

    @Throws(Throwable::class)
    suspend fun loadTopTracks(period: String): List<HistoryTrack> =
        topLists.tracks(TopListsCache.ownKey(period)) { historyRepository.getTopTracks(period, 50) }
            .shownOrThrow(emptyList())
    @Throws(Throwable::class)
    suspend fun loadTopAlbums(period: String): List<HistoryAlbum> =
        topLists.albums(TopListsCache.ownKey(period)) { historyRepository.getTopAlbums(period, 50) }
            .shownOrThrow(emptyList())
    @Throws(Throwable::class)
    suspend fun loadTopArtists(period: String): List<HistoryArtist> =
        topLists.artists(TopListsCache.ownKey(period)) { historyRepository.getTopArtists(period, 50) }
            .shownOrThrow(emptyList())
    @Throws(Throwable::class)
    suspend fun loadRecentTracks(): List<RecentTrack> =
        historyRepository.getRecentTracks().shownOrThrow(emptyList())

    /**
     * The list a repository flow settles on, or [IosLoadException] with the
     * repository's message when it failed with nothing to show (the same
     * rule as Android, [settle]). Swift shows that message with a retry.
     */
    private suspend fun <T> Flow<Resource<T>>.shownOrThrow(empty: T): T = when (val r = settle()) {
        is Resource.Success -> r.data
        is Resource.Error -> throw IosLoadException(r.message)
        Resource.Loading -> empty
    }

    val freshDropsRepository: FreshDropsRepository by lazy {
        FreshDropsRepository(
            musicBrainzClient, lastFmClient, listenBrainzClient, settingsStore, trackDao,
            cacheRead = { IosFileCache.read("fresh_drops_cache.json") },
            cacheWrite = { IosFileCache.write("fresh_drops_cache.json", it) },
            rotationRead = { IosFileCache.read("fresh_drops_rotation.json") },
            rotationWrite = { IosFileCache.write("fresh_drops_rotation.json", it) },
            // The same MBID cache Android uses: it was `{ null }` plus an
            // uncached mapper call, so every artist was looked up again.
            mbidLookupCached = { artistName -> mbidEnrichmentService.getCachedArtistMbid(artistName) },
            mbidLookupViaMapper = { artist, title -> mbidEnrichmentService.getArtistMbid(artist, title) },
            imageEnrichmentService = imageEnrichmentService,
            noteReleaseGroups = { groups -> metadataService.rememberReleaseGroups(groups) },
            lastFmApiKey = appConfig.lastFmApiKey,
            artistIdCache = com.parachord.shared.cache.PersistentJsonCache(
                kotlinx.serialization.serializer<String>(),
                read = { IosFileCache.read("fresh_drops_artist_ids.json") },
                write = { IosFileCache.write("fresh_drops_artist_ids.json", it) },
                ttlMs = 30L * 24 * 60 * 60 * 1000, maxEntries = 500, name = "fresh drops artist ids",
            ),
        )
    }

    @Throws(Throwable::class)
    suspend fun loadFreshDrops(): List<FreshDrop> {
        var out = emptyList<FreshDrop>()
        freshDropsRepository.getFreshDrops(false).collect { res ->
            if (res is Resource.Success) out = res.data
        }
        return out
    }

    /** Shared Spotify Web API client, authed via [spotifyAuthProvider]. The
     *  rate-limit cooldown is persisted to [kvStore] (matching Android) so a
     *  429 abuse window (Spotify's `Retry-After` can be 1h+) is honored across
     *  restarts — without this, every relaunch re-probes Spotify and gets a
     *  FRESH window, restarting the punishment clock (docs/agents/resolvers-and-metadata.md SpotifyClient). */
    val spotifyClient: SpotifyClient by lazy {
        SpotifyClient(
            httpClient,
            spotifyAuthProvider,
            loadCooldownEpochMs = { kvStore.getLong(SPOTIFY_COOLDOWN_KEY, 0L) },
            saveCooldownEpochMs = { kvStore.setLong(SPOTIFY_COOLDOWN_KEY, it) },
            loadStrikes = { kvStore.getLong(SPOTIFY_STRIKES_KEY, 0L).toInt() },
            saveStrikes = { kvStore.setLong(SPOTIFY_STRIKES_KEY, it.toLong()) },
        )
    }

    /** Spotify authorization-code → token exchange (plain client). */
    val spotifyAuth: IosSpotifyAuth by lazy {
        IosSpotifyAuth(authHttpClient, settingsStore)
    }

    // ── BYO Spotify Client ID (Parachord ships none — user supplies their own) ──
    @Throws(Throwable::class)
    suspend fun getSpotifyClientId(): String = settingsStore.getSpotifyClientId() ?: ""
    @Throws(Throwable::class)
    suspend fun setSpotifyClientId(clientId: String) = settingsStore.setSpotifyClientId(clientId)
    @Throws(Throwable::class)
    suspend fun clearSpotifyClientId() = settingsStore.clearSpotifyClientId()

    // ── Swift-callable Spotify auth surface ────────────────────────────

    /**
     * Complete the Spotify OAuth flow: exchange the authorization code (from
     * `IosOAuthManager.authorize`) for tokens and persist them. Throws on
     * non-2xx / missing client ID.
     */
    @Throws(Throwable::class)
    suspend fun connectSpotify(code: String, codeVerifier: String) {
        spotifyAuth.exchangeCode(code, codeVerifier, "parachord://auth/callback/spotify")
        _spotifyReauthRequired.value = false // a fresh grant clears the reauth banner
    }

    /** Clear stored Spotify tokens (disconnect). */
    @Throws(Throwable::class)
    suspend fun disconnectSpotify() {
        settingsStore.clearSpotifyTokens()
        _spotifyReauthRequired.value = false // user-initiated; not a reauth-needed state
    }

    /** Emits true when a Spotify access token is present, false otherwise. */
    fun getSpotifyConnectedFlow(): Flow<Boolean> =
        settingsStore.getSpotifyAccessTokenFlow().map { it != null }

    /**
     * Emits true when a Spotify token refresh failed terminally (dead grant) —
     * drives the Home reconnect banner. Distinct from [getSpotifyConnectedFlow]:
     * a user who never connected is "not connected" but does NOT need re-auth.
     */
    fun getSpotifyReauthRequiredFlow(): Flow<Boolean> = _spotifyReauthRequired

    /**
     * The pre-expiry warning for Home (#352), or null when there's none to show:
     * in the last 7 days of the Spotify grant's 6-month life, not dismissed in
     * the last day, Spotify connected, and the grant not already dead (the
     * reauth banner covers that). Same rules as Android's Home
     * ([com.parachord.shared.api.auth.SpotifyGrantExpiry]).
     */
    @Throws(Throwable::class)
    suspend fun spotifyExpiryWarning(): String? {
        if (_spotifyReauthRequired.value) return null
        if (settingsStore.getSpotifyRefreshToken().isNullOrBlank()) return null
        val now = com.parachord.shared.platform.currentTimeMillis()
        val authorizedAt = settingsStore.getSpotifyAuthorizedAt()
        val dismissedAt = settingsStore.getSpotifyExpiryWarningDismissedAt()
        if (!com.parachord.shared.api.auth.SpotifyGrantExpiry.shouldWarn(authorizedAt, dismissedAt, now)) return null
        return com.parachord.shared.api.auth.SpotifyGrantExpiry.message(
            com.parachord.shared.api.auth.SpotifyGrantExpiry.daysLeft(authorizedAt, now),
        )
    }

    /** Hide the pre-expiry warning for a day. */
    @Throws(Throwable::class)
    suspend fun dismissSpotifyExpiryWarning() {
        settingsStore.setSpotifyExpiryWarningDismissedAt(com.parachord.shared.platform.currentTimeMillis())
    }

    // ── Libre.fm (auth.getMobileSession via the shared LibreFmClient) ───
    val libreFmClient: com.parachord.shared.api.LibreFmClient by lazy {
        com.parachord.shared.api.LibreFmClient(httpClient)
    }
    /** Connect with username + password; persists the session key on success. */
    @Throws(Throwable::class)
    suspend fun connectLibreFm(username: String, password: String): Boolean {
        val key = libreFmClient.authenticate(username, password) ?: return false
        settingsStore.setLibreFmSession(key)
        scrobbleManager.retryQueued("librefm")
        return true
    }
    @Throws(Throwable::class)
    suspend fun disconnectLibreFm() { settingsStore.clearLibreFmSession() }
    fun getLibreFmConnectedFlow(): Flow<Boolean> =
        settingsStore.getLibreFmSessionKeyFlow().map { it != null }

    // ── Last.fm (web-auth token → auth.getSession session key, for scrobbling) ──
    /**
     * Exchange the Last.fm web-auth `token` for a session key + username
     * (#193). The session key is what scrobbling/now-playing/love require —
     * the read-only username alone can't authenticate writes.
     */
    @Throws(Throwable::class)
    suspend fun connectLastFm(token: String): Boolean {
        val result = lastFmClient.getSession(token, appConfig.lastFmApiKey, appConfig.lastFmSharedSecret)
            ?: return false
        settingsStore.setLastFmSession(result.key)
        result.name?.let { settingsStore.setLastFmUsername(it) }
        // A new sign-in clears the session state and sends what was queued
        // for Last.fm meanwhile (#718).
        lastFmClient.status.signedIn()
        scrobbleManager.retryQueued("lastfm")
        return true
    }
    @Throws(Throwable::class)
    suspend fun disconnectLastFm() { settingsStore.clearLastFmSession() }
    fun getLastFmConnectedFlow(): Flow<Boolean> =
        settingsStore.getLastFmSessionKeyFlow().map { it != null }

    // ── Loved tracks (#861): Import, Push and Send through the love providers, as on Android ──
    /** One instance: its runs' progress is what the Settings sheets show. */
    val lovesService: com.parachord.shared.loves.LovesService by lazy {
        com.parachord.shared.loves.LovesService(
            builtIn = listOf(
                com.parachord.shared.loves.LastFmLoveProvider(settingsStore, lastFmClient, appConfig),
                com.parachord.shared.loves.ListenBrainzLoveProvider(
                    settingsStore, listenBrainzClient, mbidEnrichmentService, musicBrainzClient,
                ),
            ),
            // A plug-in's own loves (#861 step 2). The resolver cache lives in Swift, so
            // a server's library is the source iOS knows here; else the plug-in's search.
            pluginProviders = com.parachord.shared.loves.pluginLoveProviders(
                pluginManager,
                com.parachord.shared.loves.pluginLoveCalls(pluginManager, pluginUserConfig) { track ->
                    librarySources(track.artist, track.title)
                },
            ),
            settingsStore = settingsStore,
            tombstones = tombstoneService,
            lovedTracks = { com.parachord.shared.repository.lovedTracks(trackDao.getAll().first()) },
            insertImported = { rows -> libraryRepository.addImportedLoves(rows) },
            lookupRecordingTitle = { mbid -> musicBrainzClient.lookupRecordingTitle(mbid) },
            notify = { message -> pendingNotices.post(message) },
        ).also { it.start() }
    }

    /** Each love provider's Settings rows, as they change. */
    fun watchLoveRows(onEach: (List<IosLoveRows>) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(
            lovesService.rowsFlow(
                settingsStore,
                trackDao.getAll().map { com.parachord.shared.repository.lovedTracks(it) },
                combine(com.parachord.shared.loves.loveAccountChanges(settingsStore), pluginManager.plugins) { a, p -> a to p },
            ),
        ) { value ->
            @Suppress("UNCHECKED_CAST")
            val map = value as? Map<String, com.parachord.shared.loves.LoveRowsView> ?: emptyMap()
            onEach(map.map { (id, r) ->
                IosLoveRows(
                    id, r.importShown, r.importLabel, r.importHint, r.importButton, r.importEnabled, r.importBusy,
                    r.pushLabel, r.pushHint, r.pushChecked, r.pushEnabled,
                    r.sendShown, r.sendLabel, r.sendHint, r.sendBusy, com.parachord.shared.loves.LoveCopy.SEND_BUTTON,
                )
            })
        }

    /**
     * Loves in sync (#861 step 3): every love provider's push switch, as the Sync
     * picker and a sync sheet show it (shared `loveSyncRow`). Read when they open.
     */
    @Throws(Throwable::class)
    suspend fun loveSyncRows(): List<com.parachord.shared.loves.LoveSyncRow> {
        val enabled = settingsStore.getLovePushEnabled()
        return lovesService.providers.map { p -> com.parachord.shared.loves.loveSyncRow(p, p.rowState(), enabled[p.id] == true) }
    }

    /** The Sync picker's loves-only rows (shared `loveSyncMenuRows`). */
    @Throws(Throwable::class)
    suspend fun loveSyncMenuRows(): List<com.parachord.shared.loves.LoveSyncRow> =
        com.parachord.shared.loves.loveSyncMenuRows(loveSyncRows())

    /** The "Loved tracks" switch of [providerId]'s sync sheet, null when it has none. */
    @Throws(Throwable::class)
    suspend fun loveSyncSheetRow(providerId: String): com.parachord.shared.loves.LoveSyncRow? =
        com.parachord.shared.loves.loveSyncSheetRow(loveSyncRows(), providerId)

    @Throws(Throwable::class)
    suspend fun setLovePushEnabled(service: String, enabled: Boolean) =
        settingsStore.setLovePushEnabled(service, enabled)

    /** "Send N loved tracks to X". Runs on the loves service, so leaving the sheet doesn't stop it. */
    fun sendLoves(service: String) = lovesService.startSend(service)

    /**
     * Tap on Import (Android `SettingsViewModel.importLoves`): starts at once, or returns
     * the question to ask first, or the reason it can't start.
     */
    @Throws(Throwable::class)
    suspend fun importLoves(service: String): IosLoveImportStart =
        when (val start = lovesService.prepareImport(service)) {
            is com.parachord.shared.loves.LoveImportStart.Confirm ->
                IosLoveImportStart(false, start.title, start.message, start.button, null)
            is com.parachord.shared.loves.LoveImportStart.Blocked -> IosLoveImportStart(false, null, null, null, start.message)
            com.parachord.shared.loves.LoveImportStart.Ready -> {
                lovesService.startImport(service)
                IosLoveImportStart(true, null, null, null, null)
            }
            com.parachord.shared.loves.LoveImportStart.NotAvailable -> IosLoveImportStart(false, null, null, null, null)
        }

    /** The answer to [importLoves]'s question. */
    fun answerLoveImport(service: String, confirmed: Boolean) {
        if (confirmed) lovesService.startImport(service, crossConfirmed = true) else lovesService.cancelImport(service)
    }

    // ── SoundCloud (OAuth 2.1 + PKCE; the user's own app, else Parachord's) ──
    /** Token exchange + refresh, shared with Android (plain client: no auth plugins). */
    val soundCloudAuth: com.parachord.shared.api.auth.SoundCloudAuth by lazy {
        com.parachord.shared.api.auth.SoundCloudAuth(authHttpClient, settingsStore)
    }

    /**
     * Listens on 127.0.0.1:8888 while a SoundCloud sign-in is open: every
     * sign-in uses desktop's redirect URI (`SoundCloudLoopback`). Its scope has a handler: an uncaught exception in
     * a Kotlin/Native coroutine aborts the app.
     */
    private val soundCloudLoopback = com.parachord.shared.api.auth.SoundCloudLoopbackServer()
    private val soundCloudLoopbackScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> Log.e("SoundCloudLoopback", "Listener failed: ${e.message}") },
    )

    /** The Client ID a sign-in uses: the saved one, else Parachord's built-in app. */
    @Throws(Throwable::class)
    suspend fun soundCloudClientId(): String = soundCloudAuth.credentialsInUse()?.clientId ?: ""

    /** The redirect URI every SoundCloud sign-in uses: desktop's loopback address. */
    val soundCloudRedirectUri: String = com.parachord.shared.api.auth.SoundCloudLoopback.REDIRECT_URI

    /**
     * Start listening for the sign-in with OAuth [state]. Null when listening,
     * else the message to show (port 8888 is taken); then don't open the
     * browser. Never throws: Swift awaits it.
     */
    @Throws(Throwable::class)
    suspend fun startSoundCloudLoopback(state: String): String? = try {
        soundCloudLoopback.start(soundCloudLoopbackScope, state)
        null
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        e.message ?: "Couldn't start SoundCloud sign-in."
    }

    /** Stop listening (sign-in finished or cancelled). */
    fun stopSoundCloudLoopback() = soundCloudLoopback.stop()

    /**
     * Finish SoundCloud sign-in: exchange the authorization code (from
     * `IosOAuthManager.authorize`) for tokens and store them, naming the
     * [redirectUri] the authorize step sent. Throws with a readable message
     * when SoundCloud refuses.
     */
    @Throws(Throwable::class)
    suspend fun connectSoundCloud(code: String, codeVerifier: String, redirectUri: String) {
        soundCloudAuth.exchangeCode(code, codeVerifier, redirectUri)
    }

    /** Sign out of SoundCloud; the Client ID + Secret stay. */
    @Throws(Throwable::class)
    suspend fun disconnectSoundCloud() { soundCloudAuth.disconnect() }

    /** Emits true while a SoundCloud access token is stored. */
    fun getSoundCloudConnectedFlow(): Flow<Boolean> =
        settingsStore.getSoundCloudTokenFlow().map { !it.isNullOrBlank() }

    val listenBrainzClient: ListenBrainzClient by lazy {
        ListenBrainzClient(
            httpClient,
            ListenBrainzClient.formatSubmissionClientVersion(appConfig.appVersion, appConfig.parachordClient),
        )
    }

    // ── Scrobbling (#193 — shared stack, identical to Android) ─────────
    val mbidEnrichmentService: MbidEnrichmentService by lazy {
        MbidEnrichmentService(
            listenBrainzClient = listenBrainzClient,
            trackDao = trackDao,
            cacheRead = { IosFileCache.read("mbid_mapper_cache.json") },
            cacheWrite = { IosFileCache.write("mbid_mapper_cache.json", it) },
            // Service-agnostic ISRC → MBID fallback when the LB mapper is down.
            musicBrainzClient = musicBrainzClient,
        )
    }

    private val scrobblers: Set<Scrobbler> by lazy {
        setOf(
            LastFmScrobbler(settingsStore, lastFmClient, appConfig),
            ListenBrainzScrobbler(settingsStore, listenBrainzClient, mbidEnrichmentService),
            LibreFmScrobbler(settingsStore, lastFmClient),
        )
    }

    /**
     * Live playback snapshot the scrobble threshold reads. Swift's playback
     * coordinator MUST push updates via [updateScrobbleState] on play / pause /
     * track-change / position tick — otherwise no scrobbles fire (#193 Step 3
     * Swift hookup).
     */
    private val scrobbleState = MutableStateFlow(
        ScrobbleState(currentTrack = null, isPlaying = false, position = 0L, duration = 0L),
    )

    /**
     * Snapshot of the just-played track's resolved sources, pushed from Swift at
     * play start via [updateScrobbleSources]. The iOS resolver cache
     * (`IosTrackResolverCache`) is `@MainActor`, but the native Achordion submit
     * runs off the main actor (Dispatchers.Default), so it can't read the cache
     * directly — Swift hands the sources over on the main actor instead. Keyed by
     * track id so a stale snapshot from a previous track can't mis-attribute.
     * Feeds the submit ALL high-confidence per-service links (#276). `@Volatile`:
     * written on main, read on Default.
     */
    @Volatile
    private var scrobbleSourcesSnapshot: Pair<String, List<ResolvedSource>>? = null

    /** Swift pushes the played track's resolved sources here at play start (#276). */
    fun updateScrobbleSources(trackId: String, sources: List<ResolvedSource>) {
        scrobbleSourcesSnapshot = trackId to sources
    }

    val scrobbleManager: ScrobbleManager by lazy {
        ScrobbleManager(
            settingsStore = settingsStore,
            playbackStateFlow = scrobbleState,
            scrobblers = scrobblers,
            trackDao = trackDao,
            mbidEnrichment = mbidEnrichmentService,
            resolvedSourcesFor = { track ->
                scrobbleSourcesSnapshot?.takeIf { it.first == track.id }?.second ?: emptyList()
            },
            // .axe playback-telemetry dispatch (achordion) into the JSC
            // `window.scrobbleManager` registry — parity with Android's WebView
            // path. Fire-and-forget; evaluateJs initializes the runtime if cold.
            dispatchToPlugins = { event, track ->
                appScope.launch {
                    try {
                        // The played track's sources (#872: a server's library source
                        // at confidence 1.0), so the plug-in reads the played one as itself.
                        val sources = scrobbleSourcesSnapshot?.takeIf { it.first == track.id }?.second.orEmpty()
                        pluginManager.evaluateJs(ScrobblePluginDispatch.dispatchScript(event, track, sources))
                    } catch (e: Exception) {
                        Log.w("IosScrobbleDispatch", "dispatch($event) failed: ${e.message}")
                    }
                }
            },
            // Native Achordion track-links submit on scrobble (#215) — reliable
            // link-cache pre-warm independent of the achordion .axe JS plugin.
            achordionClient = achordionClient,
            signInNotices = scrobblerSignInNotices,
            // Listens a scrobbler didn't take, sent later (#718).
            failedQueue = com.parachord.shared.playback.scrobbler.FailedScrobbleQueue(
                load = { kvStore.getStringOrNull(com.parachord.shared.playback.scrobbler.FailedScrobbleQueue.KV_KEY) },
                save = { kvStore.setString(com.parachord.shared.playback.scrobbler.FailedScrobbleQueue.KV_KEY, it) },
            ),
        )
    }

    /** Begin observing playback state for scrobbling. Call once at app start. */
    fun startScrobbling() { scrobbleManager.startObserving() }

    /** What Home's Jump back in offers to resume (#977); shared with Android. */
    val recentContextsStore: com.parachord.shared.home.RecentContextsStore by lazy {
        com.parachord.shared.home.RecentContextsStore(kvStore)
    }

    /** Albums in progress on other devices and apps, from listening history (#1034); shared with Android. */
    val listenedAlbumsRefresher: com.parachord.shared.home.ListenedAlbumsRefresher by lazy {
        com.parachord.shared.home.ListenedAlbumsRefresher(
            history = {
                com.parachord.shared.home.listenHistory(settingsStore, listenBrainzClient, lastFmClient, appConfig.lastFmApiKey)
            },
            trackList = { title, artist -> metadataService.loadAlbumTrackList(title, artist)?.tracks },
            store = recentContextsStore,
            scope = appScope,
        )
    }

    /**
     * Record started, unfinished playlists, albums and mixes (#977). Swift owns the
     * [QueueManager], so it passes it in; call once at app start, beside [startScrobbling].
     */
    fun startRecentContexts(queueManager: com.parachord.shared.playback.QueueManager) {
        homeQueueManager = queueManager
        recentContextsTracker?.start() ?: run {
            val tracker = com.parachord.shared.home.RecentContextsTracker(
                playbackState = scrobbleState,
                queueManager = queueManager,
                listened = scrobbleManager.listened,
                store = recentContextsStore,
                scope = appScope,
            )
            recentContextsTracker = tracker
            tracker.start()
        }
    }

    private var recentContextsTracker: com.parachord.shared.home.RecentContextsTracker? = null

    /**
     * Push the current playback snapshot from Swift (positions in ms). Drives
     * the now-playing + scrobble-threshold logic in the shared [ScrobbleManager].
     */
    fun updateScrobbleState(currentTrack: Track?, isPlaying: Boolean, positionMs: Long, durationMs: Long) {
        scrobbleState.value = ScrobbleState(currentTrack, isPlaying, positionMs, durationMs)
    }

    // ── .axe plugin host (the cross-platform resolver system) ──────────

    /**
     * The JSC-backed runtime that hosts the same `.axe` plugins as
     * desktop + Android. Swift MUST set [IosJsRuntime.nativeBridgeInstaller]
     * (via `JsPolyfills.installNativeBridge`) before [pluginManager] is
     * initialized — the bootstrap polyfills reference `NativeBridge`.
     */
    val pluginJsRuntime: IosJsRuntime by lazy { IosJsRuntime() }

    // ── webSession host bridge (desktop parachord#1356) ─────────────────

    /**
     * Set from Swift at start-up (`AppBootstrap`, before the plugin host
     * starts): the hidden `WKWebView` and sign-in screen behind the shared
     * web-session engine. Unset, every webSession call answers the bridge's
     * own refusal.
     */
    var webSessionView: com.parachord.shared.websession.IosWebSessionView? = null

    /**
     * The `webSession` host bridge: one shared [com.parachord.shared.websession.WebSessionHost]
     * per session (Amazon Music's, desktop's `amazon-web-session.js` config)
     * over [webSessionView], as Android's Koin graph builds it.
     */
    val webSessionBridge: com.parachord.shared.websession.WebSessionBridge by lazy {
        val config = com.parachord.shared.websession.WebSessionConfigs.AMAZON_MUSIC
        val view = webSessionView
        if (view == null) {
            Log.w("WebSession", "no web view installed; webSession calls will be refused")
            com.parachord.shared.websession.WebSessionBridge(emptyMap())
        } else {
            val host = com.parachord.shared.websession.WebSessionHost(
                config = config,
                platform = com.parachord.shared.websession.IosWebSessionPlatform(config, view),
                httpClient = com.parachord.shared.websession.createWebSessionHttpClient(),
                scope = appScope,
            )
            com.parachord.shared.websession.WebSessionBridge(mapOf(config.id to host))
        }
    }

    private val webSessionJs: com.parachord.shared.websession.WebSessionJsCalls by lazy {
        com.parachord.shared.websession.WebSessionJsCalls(
            bridge = webSessionBridge,
            scope = appScope,
            evaluate = { script -> withContext(Dispatchers.Main) { pluginJsRuntime.evaluate(script) } },
        )
    }

    /**
     * A plugin saving its own settings (`this.host.saveConfig`, desktop
     * parachord#1728): store the merge, write it into the running plugin, keep
     * `active_resolvers` in step with its configured answer (as a field-editor
     * save does, #670) and read its library again in full (#872).
     */
    val pluginConfigSaver: com.parachord.shared.plugin.PluginConfigSaver by lazy {
        com.parachord.shared.plugin.PluginConfigSaver(
            userConfig = pluginUserConfig,
            pluginManager = { pluginManager },
            afterSave = { id ->
                pluginManager.isPluginConfiguredOrNull(id)?.let { applyPluginConfiguredToActive(id, it) }
                pluginLibraries.configChanged(id)
            },
        )
    }

    private val pluginConfigJs: com.parachord.shared.plugin.PluginConfigJsCalls by lazy {
        com.parachord.shared.plugin.PluginConfigJsCalls(
            scope = appScope,
            evaluate = { script -> withContext(Dispatchers.Main) { pluginJsRuntime.evaluate(script) } },
            save = { id, patchJson -> pluginConfigSaver.save(id, patchJson) },
        )
    }

    /** `NativeBridge.saveConfig` (the supplier's `saveConfig`); false for a malformed callback id. Nothing in the patch is logged. */
    fun pluginSaveConfig(callbackId: String, pluginId: String, patchJson: String): Boolean =
        pluginConfigJs.call(callbackId, pluginId, patchJson)

    /** `NativeBridge.webSessionCall` (the bootstrap's `__wsCall`); false for a malformed callback id. */
    fun webSessionCall(callbackId: String, method: String, argsJson: String): Boolean =
        webSessionJs.call(callbackId, method, argsJson)

    /** `NativeBridge.webSessionDecide`: the plugin's verdict for a sign-in tick. */
    fun webSessionDecide(callbackId: String, verdict: Boolean) = webSessionJs.decide(callbackId, verdict)

    /** The cookie-domain rule the web view's navigation policy and message handler check (shared). */
    fun webSessionUrlUnderCookieDomains(url: String?): Boolean =
        com.parachord.shared.websession.WebSessionRules.urlUnderCookieDomains(
            url, com.parachord.shared.websession.WebSessionConfigs.AMAZON_MUSIC.cookieDomains,
        )

    /**
     * Shared [PluginManager] — common to all platforms. Reads bundled
     * `.axe` files via [PluginFileAccess] (NSBundle on iOS) and drives
     * them through [pluginJsRuntime].
     */
    val pluginManager: PluginManager by lazy {
        PluginManager(
            PluginFileAccess(), pluginJsRuntime, appVersion = appVersionString(), platform = "ios",
            // Each needs its JS object in BOOTSTRAP_JS (window.__parachordBridge_<name>).
            // No `widevine`: iOS has no Widevine, and amazonmusic.axe only
            // declares it optional. `musicKit` is applemusic.axe's optional
            // bridge: its sign-in and favourites (its loves).
            hostBridges = setOf("webSession", "musicKit"),
        ).apply {
            // soundcloud.axe searches, resolves and looks up URLs only with the
            // sign-in token in its config (desktop's getResolverConfig).
            // lastfm.axe and listenbrainz.axe read the username for
            // getRecommendations (#606).
            resolverConfigProvider = {
                com.parachord.shared.plugin.mergeResolverConfigs(
                    mapOf("soundcloud" to soundCloudAuth.pluginConfigJson()),
                    com.parachord.shared.plugin.metaServicePluginConfigs(settingsStore, appConfig.lastFmApiKey),
                    // A plug-in's own configurable fields (Subsonic's server URL /
                    // username / password; #670), last, field by field. Cached in
                    // memory until a save, so a plugin call doesn't read the
                    // Keychain each time.
                    pluginUserConfig.pluginConfigs(),
                )
            }
        }
    }

    // ── Plug-ins played through getStreamUrl + their own settings (#670) ──

    /**
     * A plug-in's `settings.configurable` fields (Subsonic): text in [kvStore],
     * passwords in the Keychain ([secureTokenStore]), shared with Android.
     */
    val pluginUserConfig: com.parachord.shared.plugin.PluginUserConfig by lazy {
        com.parachord.shared.plugin.PluginUserConfig(
            plugins = { pluginManager.plugins.value },
            kv = kvStore,
            secureStore = secureTokenStore,
            onConfigSaved = { id -> pluginManager.refreshConfiguredCache(id) },
        )
    }

    /**
     * Whether [resolverId]'s plug-in plays here through `getStreamUrl` and
     * AVPlayer (shared `playsThroughStreamUrl` for `HostPlayback.IOS`): an
     * html5Stream plug-in (Subsonic), or a Widevine plug-in that also has a
     * plain stream (Amazon Music's purchases, desktop parachord#1613). By
     * capability and method, never by id.
     */
    fun playsThroughStreamUrl(resolverId: String): Boolean =
        pluginManager.streamUrlPlugin(resolverId, iosPlaybackPaths) != null

    // ── A plug-in's FairPlay HLS (desktop #1627, #794) ──────────────────

    /**
     * Whether this device runs FairPlay. Set from Swift at start-up
     * (`AppBootstrap`): false in the simulator, whose `AVContentKeySession`
     * throws for `.fairPlayStreaming`. Without it the DRM pair isn't a path
     * here and a plug-in's plain stream plays first, as before #794.
     */
    @kotlin.concurrent.Volatile
    var fairPlayAvailable: Boolean = true

    /** The plugin-supplied paths this device runs ([com.parachord.shared.plugin.HostPlayback.IOS], less FairPlay without it). */
    val iosPlaybackPaths: Set<String>
        get() = if (fairPlayAvailable) com.parachord.shared.plugin.HostPlayback.IOS
        else com.parachord.shared.plugin.HostPlayback.IOS - com.parachord.shared.plugin.HostPlayback.FAIRPLAY

    /**
     * Whether [resolverId]'s plug-in plays here as FairPlay HLS (shared
     * `playsThroughFairPlay` for `HostPlayback.IOS`): its DRM pair. By
     * capability and method, never by id.
     */
    fun playsThroughFairPlay(resolverId: String): Boolean =
        pluginManager.fairPlayPlugin(resolverId)?.let {
            com.parachord.shared.plugin.playsThroughFairPlay(it, iosPlaybackPaths)
        } == true

    /** [resolverId]'s plug-in also has a plain stream, for when FairPlay didn't start. */
    fun hasDrmPlainStream(resolverId: String): Boolean = pluginManager.drmPlainStreamPlugin(resolverId) != null

    /**
     * Opens a FairPlay session for [source]: the plug-in's `getPlaybackManifest`
     * asked for `hls-fairplay`, within desktop's 10 s budget, asked once more
     * at once when that budget ran out (`manifestRetryAllowed`, as Android).
     * The URL and cookies are credentials for this play only: never logged.
     */
    @Throws(Throwable::class)
    suspend fun openFairPlay(
        source: ResolvedSource,
        trackId: String,
        title: String,
        artist: String,
        album: String?,
        durationMs: Long,
    ): IosFairPlayOpen {
        val resolverId = source.resolver
        val plugin = pluginManager.fairPlayPlugin(resolverId)
            ?: return IosFairPlayOpen.failed(IosFairPlayOpen.START_FAILED, com.parachord.shared.playback.PLAY_START_FAILED_MESSAGE, resolverId)
        val pluginTrackId = source.pluginTrackId
            ?: com.parachord.shared.resolver.parsePluginTrackUrl(source.url)?.takeIf { it.first == resolverId }?.second
        val trackJson = com.parachord.shared.playback.pluginStreamTrackJson(
            trackId, title, artist, album, durationMs.takeIf { it > 0 }, resolverId, pluginTrackId, source,
        ).toString()
        val budget = com.parachord.shared.playback.drm.PluginDrmContract.MANIFEST_BUDGET_MS
        val ask: suspend () -> com.parachord.shared.playback.drm.PluginFairPlayOpenReply = {
            com.parachord.shared.playback.drm.PluginDrmReplies.openFairPlay(
                pluginManager.openDrmSession(resolverId, trackJson, budget, com.parachord.shared.plugin.DRM_ACCEPT_FAIRPLAY),
            )
        }
        var reply = ask()
        var retries = 0
        while (reply is com.parachord.shared.playback.drm.PluginFairPlayOpenReply.Failed &&
            com.parachord.shared.playback.drm.manifestRetryAllowed(reply.error, retries)
        ) {
            retries++
            Log.w("PluginDrm", "FairPlay manifest for '$title' ($resolverId) ran out of its budget; asking again")
            reply = ask()
        }
        return when (reply) {
            is com.parachord.shared.playback.drm.PluginFairPlayOpenReply.Opened -> {
                val other = reply.stream.otherHeaderNames()
                Log.d(
                    "PluginDrm",
                    "FairPlay session ${reply.sessionId} opened for '$title' ($resolverId)" +
                        (if (other.isEmpty()) "" else "; headers it can't send: ${other.joinToString()}"),
                )
                IosFairPlayOpen(
                    kind = IosFairPlayOpen.PLAY,
                    sessionId = reply.sessionId,
                    url = reply.stream.url,
                    certificateB64 = reply.stream.certificateB64,
                    cookieNames = reply.stream.cookies().map { it.first },
                    cookieValues = reply.stream.cookies().map { it.second },
                    message = null,
                    serviceName = plugin.name,
                )
            }
            is com.parachord.shared.playback.drm.PluginFairPlayOpenReply.Failed -> {
                val e = reply.error
                Log.w(
                    "PluginDrm",
                    "FairPlay manifest refused by $resolverId for '$title': reason=${e.reason} planKey=${e.planKey} " +
                        "groupRefused=${e.groupRefused} budgetExpired=${e.budgetExpired} " +
                        "message=${com.parachord.shared.api.SecretRedaction.redactSecrets(e.message.orEmpty()).take(200)}",
                )
                fairPlayFailure(e, resolverId, plugin.name)
            }
        }
    }

    /** How a FairPlay failure plays out (shared `pluginDrmOutcome`), and the words for a refusal. */
    private fun fairPlayFailure(e: com.parachord.shared.playback.drm.PluginDrmError, resolverId: String, name: String): IosFairPlayOpen {
        val outcome = com.parachord.shared.playback.drm.pluginDrmOutcome(e)
        val kind = when (outcome) {
            com.parachord.shared.playback.drm.PluginDrmOutcome.SUPERSEDED -> IosFairPlayOpen.SUPERSEDED
            com.parachord.shared.playback.drm.PluginDrmOutcome.NOT_SIGNED_IN -> IosPluginStream.NOT_SIGNED_IN
            com.parachord.shared.playback.drm.PluginDrmOutcome.PLAN_REFUSED -> IosPluginStream.REFUSED
            com.parachord.shared.playback.drm.PluginDrmOutcome.LICENSE_DENIED -> IosFairPlayOpen.LICENSE_DENIED
            else -> IosFairPlayOpen.START_FAILED
        }
        if (outcome == com.parachord.shared.playback.drm.PluginDrmOutcome.PLAN_REFUSED ||
            outcome == com.parachord.shared.playback.drm.PluginDrmOutcome.NOT_SIGNED_IN
        ) {
            // A plan limit lands in "not playing" (as Android's noteRefusal).
            refreshPluginStatus(resolverId)
        }
        val message = com.parachord.shared.playback.drm.PluginDrmMessages.refused(
            outcome, name,
            planMessage = if (outcome == com.parachord.shared.playback.drm.PluginDrmOutcome.PLAN_REFUSED) e.message else null,
        )
        val allowPlainStreamFallback = com.parachord.shared.playback.drmPlainStreamFallbackAllowed(
            outcome = outcome,
            started = false,
            hasStreamUrl = hasDrmPlainStream(resolverId),
            budgetExpired = e.budgetExpired,
        )
        return IosFairPlayOpen.failed(kind, message, name, allowPlainStreamFallback = allowPlainStreamFallback)
    }

    /**
     * One FairPlay licence through the plug-in's `relayLicense` (the SPC in,
     * the CKC out, both base64). A refusal answers its kind and words; never
     * logs the SPC or the CKC.
     */
    @Throws(Throwable::class)
    suspend fun relayFairPlayLicense(sessionId: String, spcB64: String, resolverId: String): IosFairPlayLicense {
        val raw = pluginManager.relayDrmLicense(sessionId, spcB64, com.parachord.shared.playback.drm.PluginDrmContract.LICENSE_BUDGET_MS)
        val reply = if (raw == null) {
            com.parachord.shared.playback.drm.PluginDrmLicenseReply.Failed(
                com.parachord.shared.playback.drm.PluginDrmError.timedOut("relayLicense"),
            )
        } else {
            com.parachord.shared.playback.drm.PluginDrmReplies.license(raw)
        }
        return when (reply) {
            is com.parachord.shared.playback.drm.PluginDrmLicenseReply.Licensed -> {
                Log.d("PluginDrm", "FairPlay licence for $sessionId came back")
                IosFairPlayLicense(reply.licenseB64, null, null)
            }
            is com.parachord.shared.playback.drm.PluginDrmLicenseReply.Failed -> {
                val e = reply.error
                Log.w(
                    "PluginDrm",
                    "FairPlay licence refused for $sessionId: reason=${e.reason} licenseDenied=${e.licenseDenied} " +
                        "denialReason=${e.denialReason} groupRefused=${e.groupRefused} budgetExpired=${e.budgetExpired}",
                )
                val name = pluginManager.plugins.value.firstOrNull { it.id == resolverId }?.name
                    ?: com.parachord.shared.playback.resolverDisplayName(resolverId)
                val f = fairPlayFailure(e, resolverId, name)
                IosFairPlayLicense(null, f.kind, f.message, f.allowPlainStreamFallback)
            }
        }
    }

    /** Drops a FairPlay session's plug-in context. */
    @Throws(Throwable::class)
    suspend fun closeFairPlay(sessionId: String) = pluginManager.closeDrmSession(sessionId)

    /**
     * Asks [source]'s plug-in for this play's stream (`getStreamUrl`) and says
     * what to do (shared `pluginStreamOutcome`). The URL is a credential for
     * this play only: it goes to AVPlayer and nowhere else, and is logged
     * redacted. Never throws to Swift.
     */
    @Throws(Throwable::class)
    suspend fun pluginStream(
        source: ResolvedSource,
        trackId: String,
        title: String,
        artist: String,
        album: String?,
        durationMs: Long,
    ): IosPluginStream {
        val resolverId = source.resolver
        // An html5Stream plug-in, or a DRM plug-in's plain stream (its fallback when FairPlay didn't start).
        val plugin = pluginManager.streamUrlPlugin(resolverId, iosPlaybackPaths)
            ?: pluginManager.drmPlainStreamPlugin(resolverId)
            ?: return IosPluginStream(IosPluginStream.START_FAILED, null, com.parachord.shared.playback.PLAY_START_FAILED_MESSAGE, resolverId)
        val html5 = plugin.capabilities[com.parachord.shared.plugin.HostPlayback.HTML5_STREAM] == true
        val (reply, outcome) = requestPluginStream(
            source, resolverId, plugin.name, html5, trackId, title, artist, album, durationMs,
        )
        return when (outcome) {
            is com.parachord.shared.playback.PluginStreamOutcome.Play -> {
                if (!html5) {
                    Log.d("PluginStream", "Playing '$title' from $resolverId: ${com.parachord.shared.playback.PluginStreamUrl.redact(outcome.url)}")
                    return IosPluginStream(IosPluginStream.PLAY, outcome.url, null, plugin.name)
                }
                // A dead id (a server rescan, #980): one HEAD before AVPlayer gets
                // the URL; a gone answer re-asks the plug-in once for this track.
                // [source] is the failed source, so a recovery rewrites the saved
                // rows, the cache and the queue (staleStreamRecovery's saver).
                val preflight = staleStreamRecovery.checkBeforePlay(
                    url = outcome.url,
                    trackKey = iosResolverCacheKey(artist, title, album),
                    failed = source,
                    pluginId = resolverId,
                    trackId = trackId,
                    artist = artist,
                    title = title,
                    album = album,
                ) { fresh ->
                    val freshOutcome = requestPluginStream(
                        fresh, resolverId, plugin.name, html5, trackId, title, artist, album, durationMs,
                    ).second
                    (freshOutcome as? com.parachord.shared.playback.PluginStreamOutcome.Play)?.url ?: run {
                        Log.w("PluginStream", "'$title': $resolverId's fresh source gave no stream (${freshOutcome::class.simpleName})")
                        null
                    }
                }
                val result = iosPreflightStream(preflight, source, resolverId, plugin.name)
                when (result.kind) {
                    IosPluginStream.PLAY -> Log.d(
                        "PluginStream",
                        "Playing '$title' from $resolverId${if (result.freshPluginTrackId != null) " (recovered)" else ""}: " +
                            com.parachord.shared.playback.PluginStreamUrl.redact(result.url.orEmpty()),
                    )
                    IosPluginStream.GONE -> Log.w("PluginStream", "'$title': $resolverId's server has no audio for it (gone)")
                    else -> Log.w("PluginStream", "'$title': $resolverId's fresh source has no stream (settings)")
                }
                result
            }
            is com.parachord.shared.playback.PluginStreamOutcome.Settings -> {
                Log.w("PluginStream", "'$title': $resolverId has no stream (settings)")
                IosPluginStream(IosPluginStream.SETTINGS, null, outcome.message, plugin.name)
            }
            is com.parachord.shared.playback.PluginStreamOutcome.Refused -> {
                Log.w("PluginStream", "'$title': $resolverId refused it (${outcome.outcome})")
                if (outcome.outcome != com.parachord.shared.playback.drm.PluginDrmOutcome.LICENSE_DENIED) {
                    // A plan or sign-in refusal: read the status again (a plan limit lands in "not playing").
                    refreshPluginStatus(resolverId)
                }
                val kind = if (outcome.outcome == com.parachord.shared.playback.drm.PluginDrmOutcome.NOT_SIGNED_IN) {
                    IosPluginStream.NOT_SIGNED_IN
                } else {
                    IosPluginStream.REFUSED
                }
                IosPluginStream(kind, null, outcome.message, plugin.name)
            }
            is com.parachord.shared.playback.PluginStreamOutcome.StartFailed -> {
                // The plugin's reason and its message, redacted (a URL in it loses its credentials).
                val why = (reply as? com.parachord.shared.playback.PluginStreamReply.Failed)?.error
                    ?.let { "${it.reason}: ${com.parachord.shared.api.SecretRedaction.redactSecrets(it.message.orEmpty()).take(160)}" }
                    ?: "an unplayable URL"
                Log.w("PluginStream", "'$title': $resolverId's stream couldn't start ($why)")
                IosPluginStream(IosPluginStream.START_FAILED, null, outcome.message, plugin.name)
            }
            com.parachord.shared.playback.PluginStreamOutcome.Superseded ->
                IosPluginStream(IosPluginStream.SUPERSEDED, null, null, plugin.name)
        }
    }

    /** One `getStreamUrl` for [source]: the plug-in's reply and the shared outcome. Never throws but for cancellation. */
    private suspend fun requestPluginStream(
        source: ResolvedSource,
        resolverId: String,
        serviceName: String,
        html5: Boolean,
        trackId: String,
        title: String,
        artist: String,
        album: String?,
        durationMs: Long,
    ): Pair<com.parachord.shared.playback.PluginStreamReply, com.parachord.shared.playback.PluginStreamOutcome> {
        val pluginTrackId = com.parachord.shared.resolver.pluginTrackIdOf(source, resolverId)
        val trackJson = com.parachord.shared.playback.pluginStreamTrackJson(
            trackId, title, artist, album, durationMs.takeIf { it > 0 }, resolverId, pluginTrackId, source,
        )
        val reply = try {
            com.parachord.shared.playback.PluginStreamReplies.parse(
                pluginManager.requestStreamUrl(resolverId, trackJson.toString()),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            com.parachord.shared.playback.PluginStreamReply.Failed(
                com.parachord.shared.playback.drm.PluginDrmError(message = e.message?.take(120)),
            )
        }
        return reply to com.parachord.shared.playback.pluginStreamOutcome(reply, resolverId, serviceName, html5)
    }

    /** Swift's halves of saving a recovered source (#980): its resolver cache and its current track. */
    private var staleSourceCacheSaver: ((trackKey: String, fresh: ResolvedSource) -> Unit)? = null
    private var staleSourceTrackHealer: ((heal: (com.parachord.shared.model.Track) -> com.parachord.shared.model.Track) -> Unit)? = null

    /**
     * Registers Swift's halves of saving a recovered plug-in source (#980),
     * both called on the main thread: [cache] replaces the source in
     * `IosTrackResolverCache` (keyed by [iosResolverCacheKey]; rank with
     * [replacedSources]), [currentTrack] applies the given heal to the
     * coordinator's current track. The saved rows and the shared queue are
     * updated in Kotlin (the shared `RecoveredSourceSaver`, Android's too).
     */
    fun setStaleSourceSaver(
        cache: (trackKey: String, fresh: ResolvedSource) -> Unit,
        currentTrack: (heal: (com.parachord.shared.model.Track) -> com.parachord.shared.model.Track) -> Unit,
    ) {
        staleSourceCacheSaver = cache
        staleSourceTrackHealer = currentTrack
    }

    private val savedPluginSources by lazy {
        com.parachord.shared.playback.SavedPluginSources(trackDao, playlistTrackDao)
    }

    /** The shared stale-source recovery (#980), as Android's: probe, one re-ask per track, save. */
    private val staleStreamRecovery: com.parachord.shared.playback.StaleStreamRecovery by lazy {
        com.parachord.shared.playback.StaleStreamRecovery(
            probe = com.parachord.shared.playback.StreamUrlProbe(httpClient),
            attempts = com.parachord.shared.playback.StaleSourceAttempts(),
            // As resolveSingleResolver: one plug-in, live, no cache.
            resolveSingle = { pluginId, artist, title, album ->
                resolverCoordinator.resolveSingle(pluginId, artist, title, album)
            },
            saveRecovered = com.parachord.shared.playback.RecoveredSourceSaver(
                // Swift's cache is main-actor state.
                replaceCached = { track, fresh -> withContext(Dispatchers.Main) { staleSourceCacheSaver?.invoke(track.key, fresh) } },
                replaceRows = savedPluginSources::replace,
                // Swift owns the shared QueueManager and hands it over with startRecentContexts.
                queueManager = { homeQueueManager },
                healCurrentTrack = { heal -> staleSourceTrackHealer?.invoke(heal) },
            )::save,
        )
    }

    /**
     * What an AVPlayer failure of a plug-in stream does next (#980): the shared
     * `StaleStreamRecovery.onFailure`, flattened. [kind] is a `StreamFailureKind`
     * name; [failed] the source that played. Returns [IosStaleFailure]'s
     * `"replay"` (a fresh source was saved: play the track again), `"next"` (the
     * next ranked source, no notice), `"startFailed"`, or null to leave the
     * failure to the existing handling. Never throws but for cancellation.
     */
    @Throws(Throwable::class)
    suspend fun staleStreamFailure(
        kind: String,
        online: Boolean,
        failed: ResolvedSource?,
        pluginId: String,
        trackId: String,
        artist: String,
        title: String,
        album: String?,
    ): String? = iosStaleStreamFailure(
        staleStreamRecovery, pluginManager.html5StreamPlugin(pluginId) != null, kind, online,
        iosResolverCacheKey(artist, title, album), failed, pluginId, trackId, artist, title, album,
    )

    /** A track started playing: its stale-source attempts are free again (#980). */
    fun staleStreamPlaying(trackId: String) {
        appScope.launch { staleStreamRecovery.attempts.clearTrack(trackId) }
    }

    /** [sources] with [fresh] in its plug-in's place, re-ranked (#980); Swift's cache replace uses it. */
    @Throws(Throwable::class)
    suspend fun replacedSources(sources: List<ResolvedSource>, fresh: ResolvedSource): List<ResolvedSource> =
        iosReplacedSources(sources, fresh) { resolverScoring.rankFound(it, null) }

    /** The settings message for [resolverId] (a 401/403 from its stream: a wrong password). */
    fun pluginSettingsMessage(resolverId: String): String =
        com.parachord.shared.playback.checkPluginSettingsMessage(resolverId)

    /**
     * The stale-source message for [resolverId]'s server (#980): shown when its
     * source failed as gone after a player error and nothing else played.
     */
    fun staleSourceMessage(resolverId: String): String =
        com.parachord.shared.playback.staleStreamSourceMessage(pluginName(resolverId))

    /** The user-facing stop message for a pre-play terminal source failure on [resolverId]. */
    fun terminalSourceMessage(resolverId: String?, online: Boolean, failureKind: String): String {
        val kind = runCatching { com.parachord.shared.playback.StreamFailureKind.valueOf(failureKind) }
            .getOrDefault(com.parachord.shared.playback.StreamFailureKind.OTHER)
        return com.parachord.shared.playback.terminalSourceFailureMessage(
            online = online,
            isHtml5Stream = resolverId != null && isHtml5StreamResolver(resolverId),
            kind = kind,
            serviceName = resolverId?.let(::pluginName).orEmpty(),
        )
    }

    /** Whether [resolverId]'s plug-in declares `html5Stream` (its stream's 401/403 is a settings problem). */
    fun isHtml5StreamResolver(resolverId: String): Boolean = pluginManager.html5StreamPlugin(resolverId) != null

    /** The plug-in's sheet uses the generic field editor (Subsonic; not a plug-in the app sets up itself). */
    fun pluginUsesFieldEditor(id: String): Boolean =
        pluginUserConfig.fields(id).isNotEmpty()

    /**
     * Whether the plug-in's sheet shows its own on switch (#398, shared
     * `PluginFields.usesAiSwitch`): a chat/generate meta-service that edits its
     * fields in the sheet.
     */
    fun pluginUsesAiSwitch(id: String): Boolean =
        pluginManager.plugins.value.firstOrNull { it.id == id }
            ?.let { com.parachord.shared.plugin.PluginFields.usesAiSwitch(it) } == true

    /** Whether the plug-in needs its fields set before it can answer (`settings.requiresAuth`). */
    fun pluginRequiresSetup(id: String): Boolean =
        pluginUsesFieldEditor(id) && pluginManager.plugins.value.firstOrNull { it.id == id }?.requiresAuth == true

    /** The field editor's fields, in manifest order, with the control each gets (#398). */
    fun pluginConfigFields(id: String): List<IosPluginField> {
        val fields = pluginUserConfig.fields(id)
        val modelKey = com.parachord.shared.plugin.PluginFields.modelField(fields)?.key
        return fields.map {
            IosPluginField(
                key = it.key,
                secret = it.type == "password",
                label = it.label,
                hint = it.description ?: "",
                placeholder = it.placeholder ?: "",
                type = it.type,
                options = it.options.map { o -> IosPluginOption(o.value, o.label) },
                fallbackOptions = it.fallbackOptions.map { o -> IosPluginOption(o.value, o.label) },
                allowCustom = it.allowCustom,
                choice = com.parachord.shared.plugin.PluginFields.control(it) ==
                    com.parachord.shared.plugin.PluginFields.Control.CHOICE,
                number = com.parachord.shared.plugin.PluginFields.control(it) ==
                    com.parachord.shared.plugin.PluginFields.Control.NUMBER,
                model = it.key == modelKey,
            )
        }
    }

    /**
     * The values the editor shows (passwords from the Keychain), keyed by
     * field: a saved value, else the manifest's `default`, else a `select`'s
     * first choice (shared `PluginFields.effectiveValue`).
     */
    @Throws(Throwable::class)
    suspend fun pluginConfigValues(id: String): Map<String, String> =
        pluginUserConfig.fields(id).associate { it.key to pluginUserConfig.editorValue(id, it) }

    /**
     * The plug-in's own switches (`settings.switches`, #992) as its sheet draws
     * them: the manifest's label and hint, and whether each is on (saved value,
     * else the default). Empty for a plug-in that declares none.
     */
    @Throws(Throwable::class)
    suspend fun pluginSwitchRows(id: String): List<com.parachord.shared.plugin.PluginSwitchRowState> =
        pluginUserConfig.switchRows(id)

    /** Turn one of the plug-in's own switches on or off (a JSON boolean in its config); answers the rows after. */
    @Throws(Throwable::class)
    suspend fun setPluginOwnSwitch(id: String, key: String, on: Boolean): List<com.parachord.shared.plugin.PluginSwitchRowState> {
        pluginUserConfig.setSwitch(id, key, on)
        return pluginUserConfig.switchRows(id)
    }

    /**
     * A plug-in's model choices (#398, shared `modelChoices`): a `dynamic-select`
     * asks its `listModels` with [values] — the sheet's own, so a base URL typed
     * but not saved still finds the list — else the stored config; a static
     * `select` shows its manifest options. A read that fails leaves the manifest
     * choices in place.
     */
    @Throws(Throwable::class)
    suspend fun pluginModelOptions(id: String, values: Map<String, String>): List<IosPluginOption> {
        val config = if (values.isEmpty()) {
            pluginUserConfig.configJson(id)
        } else {
            com.parachord.shared.plugin.PluginFields.configJsonOf(values)
        }
        return pluginManager.modelChoices(id, config).map { IosPluginOption(it.value, it.label) }
    }

    /**
     * Whether saving these field values should refetch the model list (shared
     * `PluginFields.saveRefetchesModelList`, #398): a changed endpoint, dialect
     * or key, and only for a plug-in that has a model field.
     */
    fun pluginSavesRefetchModels(id: String, before: Map<String, String>, saved: Map<String, String>): Boolean =
        com.parachord.shared.plugin.PluginFields.saveRefetchesModelList(pluginUserConfig.fields(id), before, saved)

    /**
     * A chat/generate meta-service's own on switch (#398): desktop's
     * `config.enabled`, so a saved base URL or key doesn't offer the service to
     * the DJ chat on its own.
     */
    @Throws(Throwable::class)
    suspend fun pluginAiSwitch(id: String): com.parachord.shared.plugin.PluginSwitchState {
        val info = pluginManager.plugins.value.firstOrNull { it.id == id }
            ?: return com.parachord.shared.plugin.PluginSwitchState(shown = false, checked = false, disabled = true, hint = "")
        return com.parachord.shared.plugin.PluginFields.aiServiceSwitchState(info, pluginUserConfig.configJson(id))
    }

    /** Switches a chat/generate meta-service on or off (its `config.enabled`). */
    @Throws(Throwable::class)
    suspend fun setPluginAiEnabled(id: String, enabled: Boolean) {
        pluginUserConfig.setEnabled(id, enabled)
    }

    /**
     * The plug-in's own `isConfigured` answer: true / false, or null when it
     * gave none (the plug-in host isn't ready). Never cached when null.
     */
    @Throws(Throwable::class)
    suspend fun pluginConfigured(id: String): Boolean? = pluginManager.isPluginConfiguredOrNull(id)

    /**
     * Saves the field editor's values and keeps `active_resolvers` in step
     * (#670): a save that leaves the plug-in configured turns it on, one that
     * clears it turns it off (the coordinator only asks an active resolver).
     * The plug-in's configured answer afterwards, null when unknown.
     */
    @Throws(Throwable::class)
    suspend fun savePluginConfig(id: String, values: Map<String, String>): Boolean? {
        pluginUserConfig.save(id, values)
        val configured = pluginManager.isPluginConfiguredOrNull(id)
        if (configured != null) applyPluginConfiguredToActive(id, configured)
        // Another server (#872): its library is read again in full.
        pluginLibraries.configChanged(id)
        // Its love rows follow whether it's set up (#861).
        lovesService.refreshRows()
        return configured
    }

    /**
     * A server's playlists for its sheet (#872, shared `loadPluginPlaylists`):
     * each with its "12 tracks" hint and whether it's already imported. A read
     * that failed is `failed` (Try again), never an empty list.
     */
    @Throws(Throwable::class)
    suspend fun pluginPlaylists(id: String): IosPluginPlaylists =
        when (val state = com.parachord.shared.playlist.loadPluginPlaylists(
            id,
            getPlaylists = { pluginManager.getPlaylists(it) },
            isImported = { playlistUrlImporter.isImported(it) },
        )) {
            is com.parachord.shared.playlist.PluginPlaylistsState.Ready -> IosPluginPlaylists(
                failed = false,
                rows = state.items.map {
                    IosPluginPlaylistRow(
                        title = it.playlist.title,
                        hint = it.hint,
                        url = it.playlist.url,
                        imported = it.imported,
                    )
                },
            )
            else -> IosPluginPlaylists(failed = true, rows = emptyList())
        }

    /**
     * After an import (#872): the rows shown with each Imported mark read again
     * (shared `withImportedMarks`), without asking the server, so a list on
     * screen is never replaced by a failed read. A failed state comes back as it is.
     */
    @Throws(Throwable::class)
    suspend fun pluginPlaylistsWithMarks(shown: IosPluginPlaylists): IosPluginPlaylists {
        if (shown.failed) return shown
        val state = com.parachord.shared.playlist.PluginPlaylistsState.Ready(
            shown.rows.map {
                com.parachord.shared.playlist.PluginPlaylistRow(
                    playlist = com.parachord.shared.playlist.PluginPlaylist(id = it.url, title = it.title, url = it.url),
                    hint = it.hint,
                    imported = it.imported,
                )
            },
        )
        val marked = com.parachord.shared.playlist.withImportedMarks(state) { playlistUrlImporter.isImported(it) }
            as? com.parachord.shared.playlist.PluginPlaylistsState.Ready ?: return shown
        return IosPluginPlaylists(
            failed = false,
            rows = marked.items.map { IosPluginPlaylistRow(it.playlist.title, it.hint, it.playlist.url, it.imported) },
        )
    }

    /**
     * At launch: a plug-in with the field editor that is configured and was
     * never put in `active_resolvers` is added once (an install that set
     * Subsonic up before this change); one whose config is gone is taken out.
     * A plug-in the person turned off later stays off.
     */
    @Throws(Throwable::class)
    suspend fun seedConfiguredPluginResolvers() {
        pluginManager.ensureInitialized()
        for (plugin in pluginManager.plugins.value) {
            if (!pluginRequiresSetup(plugin.id)) continue
            val configured = pluginManager.isPluginConfiguredOrNull(plugin.id) ?: continue
            val seededKey = "plugin_active_seeded_${plugin.id}"
            if (!configured) {
                applyPluginConfiguredToActive(plugin.id, false)
            } else if (!kvStore.getBoolean(seededKey)) {
                applyPluginConfiguredToActive(plugin.id, true)
            }
            if (configured) kvStore.setBoolean(seededKey, true)
        }
    }

    private suspend fun applyPluginConfiguredToActive(id: String, configured: Boolean) {
        val active = settingsStore.getActiveResolvers()
        val next = com.parachord.shared.plugin.activeResolversAfterConfig(active, id, configured) ?: return
        settingsStore.setActiveResolvers(next)
        val order = settingsStore.getResolverOrder()
        if (configured) {
            if (order.isNotEmpty() && id !in order) settingsStore.setResolverOrder(resolverScoring.insertInCanonicalOrder(order, id))
        } else if (id in order) {
            settingsStore.setResolverOrder(order - id)
        }
        Log.d("PluginConfig", "$id ${if (configured) "configured: on" else "not configured: off"} (active_resolvers)")
    }

    /**
     * Test connection: the plug-in's own search, which throws with the
     * server's status when the credentials are wrong. The line to show.
     */
    @Throws(Throwable::class)
    suspend fun testPluginConnection(id: String): IosConnectionTest = try {
        val raw = pluginManager.searchForConnectionTest(id)
        val count = raw?.let {
            runCatching { (Json.parseToJsonElement(it) as? kotlinx.serialization.json.JsonArray)?.size }.getOrNull()
        } ?: 0
        IosConnectionTest(true, com.parachord.shared.plugin.connectionTestOkMessage(count))
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        IosConnectionTest(false, e.message ?: "Connection failed")
    }

    /**
     * Initialize the plugin host (idempotent) and return the loaded
     * plugin IDs. The Swift caller attaches the NativeBridge installer
     * before calling this.
     */
    @Throws(Throwable::class)
    suspend fun loadPluginsAndList(): List<String> {
        pluginManager.ensureInitialized()
        // The status-capable plugins' plan limits decide what plays (#707).
        refreshPluginStatus(null)
        return pluginManager.plugins.value.map { it.id }
    }

    /** Full plugin metadata for the Settings UI (id/name/version/type/icon/color/capabilities). */
    @Throws(Throwable::class)
    suspend fun loadPlugins(): List<PluginManager.PluginInfo> {
        pluginManager.ensureInitialized()
        return pluginManager.plugins.value
    }
    /** Includes platform-filtered plugins (e.g. youtube) — for the "N plugins loaded" count. */
    @Throws(Throwable::class)
    suspend fun loadAllPlugins(): List<PluginManager.PluginInfo> {
        pluginManager.ensureInitialized()
        return pluginManager.allLoadedPlugins.value
    }

    /**
     * Resolver ids that resolve tracks but can't stream audio (stream:false,
     * e.g. Bandcamp) — playback opens these in the browser. Mirrors Android's
     * PlaybackRouter check (`capabilities["stream"] == false && resolve == true`).
     */
    private val bandcampEmbedResolver by lazy { com.parachord.shared.playback.BandcampEmbedResolver(httpClient) }

    /** The embed URL for a Bandcamp source (#513); null when there's none to be had. Never throws to Swift. */
    @Throws(Throwable::class)
    suspend fun bandcampEmbedUrl(trackId: String?, pageUrl: String?): String? = try {
        bandcampEmbedResolver.embedUrl(trackId, pageUrl)
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        null
    }

    @Throws(Throwable::class)
    suspend fun nonStreamingResolverIds(): Set<String> {
        pluginManager.ensureInitialized()
        return pluginManager.plugins.value
            .filter { it.capabilities["stream"] == false && it.capabilities["resolve"] == true }
            .map { it.id }.toSet()
    }

    // ── Plugin marketplace (GitHub parachord-plugins → hot-reload) ──────
    val pluginSyncService: PluginSyncService by lazy {
        PluginSyncService(
            httpClient, pluginManager, PluginFileAccess(),
            getLastSyncTimestamp = { settingsStore.getLastPluginSyncTimestamp() },
            setLastSyncTimestamp = { settingsStore.setLastPluginSyncTimestamp(it) },
            appVersion = appVersionString(),
            platform = "ios",
        )
    }
    @Throws(Throwable::class)
    suspend fun syncPluginsNow(): PluginSyncService.SyncResult = pluginSyncService.sync()

    /** 24h-debounced marketplace sync for app start (Android parity:
     *  MainViewModel.syncIfNeeded). Downloads new/updated `.axe` (e.g. the
     *  achordion playback-telemetry plugin) + hot-reloads them so they register.
     *  Returns null when the debounce window hasn't elapsed. */
    @Throws(Throwable::class)
    suspend fun syncPluginsIfNeeded(): PluginSyncService.SyncResult? = pluginSyncService.syncIfNeeded()

    // ── Resolver pipeline (.axe-only, the iOS ResolverManager-equivalent) ──

    /**
     * Shared priority + confidence scoring, wired to the user's resolver
     * order + active set from [settingsStore]. Same instance Android builds
     * in its Koin graph.
     */
    val resolverScoring: ResolverScoring by lazy {
        ResolverScoring(
            getResolverOrder = { settingsStore.getResolverOrder() },
            getActiveResolvers = { settingsStore.getActiveResolvers() },
            // A plan that can't play, or "Play from X" off (#707).
            getNotPlaying = { pluginStatusStore.notPlayingNow() },
        )
    }

    /**
     * The status-capable plugins' replies and the one "not playing" list
     * (#707), shared with Android. iOS runs the `getStreamUrl` paths but no
     * Widevine ([com.parachord.shared.plugin.HostPlayback.IOS]), so a plugin
     * that plays only through Widevine (an Amazon build with no
     * `getStreamUrl`) is in the list too.
     */
    val pluginStatusStore: com.parachord.shared.plugin.PluginStatusStore by lazy {
        com.parachord.shared.plugin.PluginStatusStore.create(
            pluginManager, settingsStore, appScope,
            clearResolver = { id, sourcesToo -> resolverSourcesClearer?.invoke(id, sourcesToo) },
            hostPlaybackPaths = com.parachord.shared.plugin.HostPlayback.IOS,
        )
    }

    /**
     * Set from Swift at start-up (`AppBootstrap`): `IosTrackResolverCache.clearResolver`.
     * A plan change (shared `limitTransition`, #1494) calls it to drop a
     * resolver's misses, or with `sourcesToo` every saved source of it.
     */
    var resolverSourcesClearer: ((String, Boolean) -> Unit)? = null

    /**
     * Parachord is the app in front on the phone. Swift keeps it current
     * (`AppBootstrap`, from the scene's activation), so the sign-in prompt
     * asks only when someone can answer.
     */
    @kotlin.concurrent.Volatile
    var phoneAppInFront: Boolean = false

    /** Desktop's "sign in to X?" prompt after a not-signed-in refusal (#775, parachord#1523). */
    val pluginSignInPrompt: com.parachord.shared.plugin.PluginSignInPrompt by lazy {
        com.parachord.shared.plugin.PluginSignInPrompt.create(
            pluginManager, pluginStatusStore, screenShowing = { phoneAppInFront },
        )
    }

    /** Whether a not-signed-in refusal from [resolverId] would be asked about now. */
    @Throws(Throwable::class)
    suspend fun wouldAskSignIn(resolverId: String, personAsked: Boolean): Boolean =
        pluginSignInPrompt.wouldAsk(resolverId, personAsked)

    /** Asks to sign in to [resolverId]; true = play the track again. [onMessage] gets the sign-in's words. */
    @Throws(Throwable::class)
    suspend fun promptPluginSignIn(resolverId: String, personAsked: Boolean, onMessage: (String) -> Unit): Boolean {
        val name = pluginManager.plugins.value.firstOrNull { it.id == resolverId }?.name
            ?: com.parachord.shared.playback.resolverDisplayName(resolverId)
        val outcome = pluginSignInPrompt.afterRefusal(resolverId, name, personAsked)
        outcome.message?.let(onMessage)
        return outcome.result == com.parachord.shared.plugin.SignInPromptResult.RETRY
    }

    private fun pluginName(resolverId: String): String =
        pluginManager.plugins.value.firstOrNull { it.id == resolverId }?.name
            ?: com.parachord.shared.playback.resolverDisplayName(resolverId)

    /**
     * [resolverId] refused a play as not signed in and the track has another
     * source (desktop #1624): nothing is asked. [SIGNED_OUT_RETRY] when the
     * plug-in's hiccup rule says try it once more quietly ([retried] false
     * only), [SIGNED_OUT_MOVE_ON] when it's now out of playback (move to the
     * next source, with [signedOutFallbackNotice]), [SIGNED_OUT_REFUSED] when
     * the plug-in can't sign in (an ordinary refused source).
     */
    @Throws(Throwable::class)
    suspend fun signedOutWithOtherSource(resolverId: String, personAsked: Boolean, retried: Boolean): String {
        if (!pluginSignInPrompt.canSignIn(resolverId)) return SIGNED_OUT_REFUSED
        val outcome = pluginSignInPrompt.afterRefusal(
            resolverId, pluginName(resolverId), personAsked, ask = false, forcePrompt = retried,
        )
        return if (outcome.result == com.parachord.shared.plugin.SignInPromptResult.RETRY && !retried) SIGNED_OUT_RETRY
        else SIGNED_OUT_MOVE_ON
    }

    /** "You’re signed out of X. Playing via Y.", the first time this session for [resolverId]; else null. */
    fun signedOutFallbackNotice(resolverId: String, playedResolver: String): String? =
        if (pluginSignInPrompt.firstFallbackNotice(resolverId)) {
            com.parachord.shared.plugin.SignInPromptCopy.signedOutPlayingVia(
                pluginName(resolverId), com.parachord.shared.playback.resolverDisplayName(playedResolver),
            )
        } else {
            null
        }

    /** The notice's Sign in ([signedOutFallbackNotice]): asks, then signs in. [onMessage] gets the sign-in's words. */
    fun signInFromNotice(resolverId: String, onMessage: (String) -> Unit) {
        appScope.launch {
            try {
                pluginSignInPrompt.signInChosen(resolverId, pluginName(resolverId)).message?.let(onMessage)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w("IosContainer", "Sign in from the notice failed: ${e.message?.take(120)}")
            }
        }
    }

    /**
     * The signed-out plug-in a track with no playable source could play from
     * (desktop #1624), when it would be asked about now; null otherwise.
     */
    @Throws(Throwable::class)
    suspend fun signedOutTrackResolver(sources: List<com.parachord.shared.resolver.ResolvedSource>): String? {
        val id = com.parachord.shared.plugin.signedOutSourceResolver(sources, pluginStatusStore.signedOutNow())
            ?: return null
        return id.takeIf { pluginSignInPrompt.wouldAsk(it, personAsked = true) }
    }

    /** "Sign in to X in Settings to play this track." */
    fun notSignedInMessage(resolverId: String): String =
        com.parachord.shared.playback.drm.PluginDrmMessages.refused(
            com.parachord.shared.playback.drm.PluginDrmOutcome.NOT_SIGNED_IN, pluginName(resolverId), planMessage = null,
        )

    /**
     * Asks to sign in to [resolverId] for a track only it has (no hiccup
     * retry); true once it signed in and is back in playback (3 s at most).
     */
    @Throws(Throwable::class)
    suspend fun promptSignInForSignedOutTrack(resolverId: String, onMessage: (String) -> Unit): Boolean {
        val outcome = pluginSignInPrompt.afterRefusal(resolverId, pluginName(resolverId), personAsked = true, forcePrompt = true)
        outcome.message?.let(onMessage)
        if (outcome.result != com.parachord.shared.plugin.SignInPromptResult.RETRY) return false
        return pluginStatusStore.awaitBackInPlayback(resolverId)
    }

    /** The question up now (or null), for `RootView`'s alert. */
    fun watchSignInPrompt(onEach: (com.parachord.shared.plugin.SignInPromptRequest?) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(pluginSignInPrompt.pending) { onEach(it as? com.parachord.shared.plugin.SignInPromptRequest) }

    fun answerSignInPrompt(requestId: Long, signIn: Boolean) = pluginSignInPrompt.answer(requestId, signIn)

    /** Reads every status-capable plugin (app start, Settings) or one ([id], its sheet). */
    fun refreshPluginStatus(id: String?) {
        appScope.launch {
            if (id == null) pluginStatusStore.refreshAll() else pluginStatusStore.refresh(id)
        }
    }

    /** The account row's line for [id] (`pluginStatusRow`): `label · message`. */
    fun pluginStatusLine(id: String): String =
        com.parachord.shared.plugin.pluginStatusRow(pluginStatusStore.statuses.value[id]).line

    /** The plugin's reply says it's signed in. */
    fun pluginSignedIn(id: String): Boolean = pluginStatusStore.statuses.value[id]?.signedIn == true

    /** Sign in / Sign out through the plugin; the message to show. */
    @Throws(Exception::class)
    suspend fun pluginSession(id: String, name: String, signIn: Boolean): String =
        (if (signIn) pluginStatusStore.signIn(id, name) else pluginStatusStore.signOut(id, name)).message

    /**
     * Turns one plug-in switch (#707): `playback`, `metadata` or
     * `recommendations` ("Play from X", "Use metadata from X", "Use
     * recommendations from X").
     */
    @Throws(Exception::class)
    suspend fun setPluginSwitch(kind: String, id: String, on: Boolean) {
        val key = when (kind) {
            "playback" -> com.parachord.shared.settings.SettingsStore.PLAYBACK_OFF_RESOLVERS
            "metadata" -> com.parachord.shared.settings.SettingsStore.METADATA_OFF_RESOLVERS
            "recommendations" -> com.parachord.shared.settings.SettingsStore.RECOMMENDATIONS_OFF_RESOLVERS
            "library" -> com.parachord.shared.settings.SettingsStore.LIBRARY_OFF_RESOLVERS
            "offline" -> com.parachord.shared.settings.SettingsStore.OFFLINE_OFF_RESOLVERS
            else -> return
        }
        settingsStore.setPluginSwitchOn(key, id, on)
    }

    /** The plug-in switch lists, for the Settings sheet. */
    @Throws(Exception::class)
    suspend fun pluginSwitchLists(): IosPluginSwitchLists = IosPluginSwitchLists(
        playbackOff = settingsStore.getPlaybackOffResolvers().toList(),
        metadataOff = settingsStore.getMetadataOffResolvers().toList(),
        recommendationsOff = settingsStore.getRecommendationsOffResolvers().toList(),
        libraryOff = settingsStore.getLibraryOffResolvers().toList(),
        offlineOff = settingsStore.getOfflineOffResolvers().toList(),
    )

    /**
     * What a plugin's sheet shows (#707): "Enable X" and its hint, the three
     * nested switches (shared `PluginSwitch` rules) and the account row's
     * buttons. [active] is whether it's on ("Enable X"). A plugin that hasn't
     * loaded stands in as a music plug-in ([isResolver]) or a meta-service.
     * [hostSignedIn] / [hostSignedOut] are the host's own sign-ins the app has
     * checked (Spotify, SoundCloud, Apple Music; one still being checked is in
     * neither), for [pluginAccounts].
     */
    fun pluginSheet(
        id: String,
        name: String,
        isResolver: Boolean,
        active: Boolean,
        lists: IosPluginSwitchLists,
        hostSignedIn: List<String>,
        hostSignedOut: List<String>,
    ): IosPluginSheet {
        val info = pluginManager.plugins.value.firstOrNull { it.id == id } ?: PluginManager.PluginInfo(
            id = id, name = name, version = "",
            type = if (isResolver) "" else "meta-service",
            capabilities = if (isResolver) mapOf("resolve" to true) else emptyMap(),
        )
        val limit = pluginStatusStore.limits.value[id]
        // Signed out (#782, desktop parachord#1615), Enable and the switches
        // under it read off and locked; no verdict changes nothing.
        val signedIn = pluginAccounts(hostSignedIn, hostSignedOut)[id]
        val enable = com.parachord.shared.plugin.enableSwitchState(info, active, signedIn)
        // The nested switches show while Enable reads on.
        val shownActive = if (isResolver) enable.checked else active
        // iOS has no plugin DRM engine and its Apple Music follows iOS's own
        // setting, so no line here follows Playback Quality: the settings
        // passed don't change the answer.
        val quality = com.parachord.shared.playback.drm.PlaybackQualityLine.forPlugin(
            info,
            com.parachord.shared.playback.drm.PlaybackPlatform.IOS,
            com.parachord.shared.playback.drm.PlaybackQualitySettings(),
            com.parachord.shared.playback.drm.DeviceAudioCapabilities.NONE,
        )
        return IosPluginSheet(
            enableLabel = com.parachord.shared.plugin.enableSwitchLabel(name),
            enableHint = com.parachord.shared.plugin.enableSwitchHint(info),
            enable = enable,
            accountFirst = com.parachord.shared.plugin.accountFirst(info),
            playbackLabel = com.parachord.shared.plugin.playbackSwitchLabel(name),
            playback = com.parachord.shared.plugin.playbackSwitchState(
                info, shownActive, id in lists.playbackOff, limit,
                hostCannotPlay = com.parachord.shared.plugin.hostCannotPlay(info, com.parachord.shared.plugin.HostPlayback.IOS),
                signedIn = signedIn,
            ),
            metadataLabel = com.parachord.shared.plugin.metadataSwitchLabel(name),
            metadata = com.parachord.shared.plugin.metadataSwitchState(info, shownActive, id in lists.metadataOff, signedIn),
            recommendationsLabel = com.parachord.shared.plugin.recommendationsSwitchLabel(name),
            recommendations = com.parachord.shared.plugin.recommendationsSwitchState(info, shownActive, id in lists.recommendationsOff, signedIn),
            libraryLabel = com.parachord.shared.plugin.librarySwitchLabel,
            library = com.parachord.shared.plugin.librarySwitchState(info, shownActive, id in lists.libraryOff, signedIn),
            offlineLabel = com.parachord.shared.plugin.offlineSwitchLabel,
            offline = com.parachord.shared.plugin.offlineSwitchState(
                info,
                active = shownActive,
                offlineOff = id in lists.offlineOff,
                playbackOff = id in lists.playbackOff,
                limit = limit,
                hostCannotPlay = com.parachord.shared.plugin.hostCannotPlay(info, com.parachord.shared.plugin.HostPlayback.IOS),
                signedIn = signedIn,
            ),
            hasStatus = info.capabilities["status"] == true,
            canSignIn = info.hasSignIn,
            canSignOut = info.hasSignOut,
            playlistsWhenConfigured = com.parachord.shared.playlist.showsPluginPlaylists(
                declaresPlaylists = info.capabilities["playlists"] == true,
                enabled = shownActive,
                configured = true,
            ),
            qualityTitle = when (quality) {
                is com.parachord.shared.playback.drm.PlaybackQualityLine.Follows -> quality.summary
                is com.parachord.shared.playback.drm.PlaybackQualityLine.ExternalControl -> quality.title
                null -> null
            },
            qualityDetail = (quality as? com.parachord.shared.playback.drm.PlaybackQualityLine.ExternalControl)?.detail,
        )
    }

    /**
     * What the app knows about each plug-in's sign-in (shared `signedInMap`):
     * the host's checked sign-ins with each status plug-in's reply over them.
     */
    fun pluginAccounts(hostSignedIn: List<String>, hostSignedOut: List<String>): Map<String, Boolean> =
        com.parachord.shared.plugin.signedInMap(
            hostSignedOut.associateWith { false } + hostSignedIn.associateWith { true },
            pluginStatusStore.statuses.value,
        )

    /** The plug-ins that are on (in [activeIds]) but signed out ([pluginAccounts] false). */
    fun signedOutPlugins(activeIds: List<String>, hostSignedIn: List<String>, hostSignedOut: List<String>): List<String> {
        val accounts = pluginAccounts(hostSignedIn, hostSignedOut)
        return activeIds.filter { com.parachord.shared.plugin.pluginSignedOut(it, true, accounts) }
    }

    /**
     * The priority list's two parts (shared `pluginTileOrder`): [onInOrder] split
     * into the numbered ones that play and the unnumbered ones (not playing, or
     * in [signedOut]).
     */
    fun pluginTileOrder(onInOrder: List<String>, notPlaying: List<String>, signedOut: List<String>): com.parachord.shared.plugin.PluginTileOrder =
        com.parachord.shared.plugin.pluginTileOrder(onInOrder, notPlaying, signedOut.associateWith { false })

    /** A resolver tile's status line (`tileStatus`): the plan's label, or "Search and links only"; null for none. */
    fun pluginTileStatus(id: String, playbackOff: List<String>): String? =
        com.parachord.shared.plugin.tileStatus(
            pluginStatusStore.limits.value, id, playbackOff, pluginStatusStore.hostUnplayable.value,
        ).statusLabel


    /**
     * Platform-specific resolver execution (#210, D2): native Apple Music
     * (catalog HTTP) + `.axe` via the JSC unique-key polling workaround. The
     * shared [com.parachord.shared.resolver.ResolverCoordinator] owns the
     * fan-out / gating / re-score / ranking on top of this.
     */
    val resolverRuntime: IosResolverRuntime by lazy {
        IosResolverRuntime(
            jsRuntime = pluginJsRuntime,
            settingsStore = settingsStore,
            trackDao = trackDao,
            appleMusicResolver = com.parachord.shared.resolver.AppleMusicCatalogResolver(appleMusicCatalog, settingsStore),
            refreshSoundCloudAfterRejection = { soundCloudAuth.refreshAfterRejection(it) },
            // A stream built at play time (no URL in the result): getStreamUrl or FairPlay.
            playsThroughStreamUrl = { playsThroughStreamUrl(it) || playsThroughFairPlay(it) },
            // A plugin that couldn't be asked throws, so it's retried (#873).
            requireLoaded = { pluginManager.requireLoaded(it) },
            confirmSources = { id, tracks -> pluginManager.confirmSources(id, tracks) },
            resolvePollAttempts = { pluginManager.resolvePollAttempts(it) },
        )
    }

    /**
     * One Apple Music catalog limiter app-wide (Apple throttles per token),
     * behind the one [appleMusicCatalog] that the native resolve above and the
     * plugin host's catalog reads both use, as on Android.
     */
    private val appleMusicCatalogLimiter: com.parachord.shared.api.MusicKitCatalogLimiter by lazy {
        com.parachord.shared.api.MusicKitCatalogLimiter()
    }

    private val appleMusicCatalog: com.parachord.shared.api.AppleMusicCatalog by lazy {
        com.parachord.shared.api.AppleMusicCatalog(
            httpClient = httpClient,
            developerToken = appConfig.appleMusicDeveloperToken,
            limiter = appleMusicCatalogLimiter,
        )
    }

    /**
     * Spotify resolve lambda — the EXACT old iOS Spotify branch from
     * `resolveSources`: gate on a present access token, then
     * `spotifyClient.searchTrack("$artist $title")`. A sign-in that needs
     * renewing is "not connected" (null); any other failure (a rate-limit
     * cooldown, a network error) is thrown, so the coordinator records Spotify
     * as unable to answer rather than as having no match (#566).
     * Wired once here; reused by the shared coordinator AND
     * [IosResolverCoordinator.resolveSingle].
     */
    private val resolveSpotify: suspend (String, com.parachord.shared.resolver.MatchTarget) -> ResolvedSource? = { query, target ->
        if (settingsStore.getSpotifyAccessToken() == null) {
            null
        } else {
            try {
                spotifyClient.searchTrack(query, target)
            } catch (e: com.parachord.shared.api.auth.ReauthRequiredException) {
                null
            }
        }
    }

    /**
     * Shared resolver fan-out (#210): native Spotify branch + native Apple
     * Music ([resolverRuntime]) + `.axe` resolvers, gated + re-scored + ranked.
     * Same shape Android builds in its Koin graph.
     */
    val sharedResolverCoordinator: ResolverCoordinator by lazy {
        ResolverCoordinator(
            runtime = resolverRuntime,
            scoring = resolverScoring,
            getActive = { settingsStore.getActiveResolvers() },
            getDisabled = { settingsStore.getDisabledPlugins() },
            // While the JS runtime isn't up, the plugins it would load, so each
            // is asked, throws, and is retried (#873).
            getPlugins = { pluginManager.resolutionPlugins() },
            // Single source of truth — same lambda reused by resolveSingle, so the
            // Spotify gate can't drift between the two paths.
            resolveSpotify = resolveSpotify,
        )
    }

    /**
     * The streaming-service search Shuffleupagus's tools use (desktop's
     * `searchResolvers`): native Spotify, the Apple Music catalog, local files
     * and every searching `.axe`, in the person's resolver order.
     */
    val resolverSearch: com.parachord.shared.resolver.ResolverSearch by lazy {
        com.parachord.shared.resolver.streamingResolverSearch(
            settingsStore = settingsStore,
            pluginManager = pluginManager,
            spotifyClient = spotifyClient,
            appleMusic = com.parachord.shared.resolver.AppleMusicCatalogResolver(appleMusicCatalog, settingsStore),
            localFiles = { trackDao.getLocalFiles() },
        )
    }

    val resolverCoordinator: IosResolverCoordinator by lazy {
        IosResolverCoordinator(
            coordinator = sharedResolverCoordinator,
            pluginManager = pluginManager,
        )
    }

    /**
     * Resolve a track through the `.axe` pipeline and return the ranked,
     * floor-filtered sources (best first). The Swift `PlaybackRouter` walks
     * this list for the first engine-available source.
     */
    // @Throws so a background network / JSC error is delivered to the Swift
    // caller's catch instead of aborting the app across the Kotlin/Native bridge
    // (see SpotifyClient — same #322 crash class; this runs in the same
    // backgrounded auto-advance path when the next track isn't cached).
    @Throws(Throwable::class)
    suspend fun resolveSources(
        artist: String,
        title: String,
        album: String?,
        spotifyId: String? = null,
        appleMusicId: String? = null,
        // Recording identity for the identity tier of scoreConfidence (#402).
        // Kotlin defaults don't bridge to Swift: every Swift call passes these.
        targetIsrc: String? = null,
        targetMbid: String? = null,
    ): List<ResolvedSource> =
        resolverCoordinator.resolveSources(
            artist, title, album, spotifyId,
            // A catalog id becomes an Apple Music source at confidence 1.0 without
            // any search, so the native resolver's Music User Token gate (#327)
            // never sees it. Apply the same gate here: unconnected, Apple Music
            // must not be offered (or ranked first and prompt for authorization
            // at play time) just because a track carries its id.
            appleMusicId?.takeIf { !settingsStore.getAppleMusicUserToken().isNullOrBlank() },
            targetIsrc, targetMbid,
        )

    // ── Cross-resolver enrichment, the slow trickle (shared with Android) ──
    /** Local-file tracks gain their streaming ids and feed Achordion's link cache.
     *  Android runs it from WorkManager; iOS from a BGProcessingTask (`BackgroundSync`). */
    val crossResolverEnrichmentService: com.parachord.shared.enrichment.CrossResolverEnrichmentService by lazy {
        com.parachord.shared.enrichment.CrossResolverEnrichmentService(
            trackDao = trackDao,
            mbidEnrichmentService = mbidEnrichmentService,
            achordionClient = achordionClient,
            resolveTrack = { title, artist, album ->
                com.parachord.shared.enrichment.CrossResolverEnrichmentService.ResolvedSources.fromSources(
                    resolveSources(artist, title, album),
                )
            },
        )
    }

    /** One slow-trickle run: up to 20 tracks, 3 s apart. Returns how many it visited. */
    @Throws(Throwable::class)
    suspend fun runCrossResolverEnrichment(): Int = crossResolverEnrichmentService.runOnce().visited

    /**
     * [resolveSources] for `IosTrackResolverCache`: the ranked sources plus which
     * resolvers were asked and which couldn't answer (#566), so a resolve that
     * failed isn't kept as if those services had no match.
     */
    @Throws(Throwable::class)
    suspend fun resolveSourcesReport(
        artist: String,
        title: String,
        album: String?,
        spotifyId: String?,
        appleMusicId: String?,
        targetIsrc: String?,
        targetMbid: String?,
    ): com.parachord.shared.resolver.ResolveReport = resolveSourcesReportExcluding(
        artist, title, album, spotifyId, appleMusicId, targetIsrc, targetMbid, emptySet(),
    )

    /**
     * Like [resolveSourcesReport], skipping resolvers in [excludeResolvers]
     * (used during pre-play source fallback so already-failed resolvers are not
     * re-asked and other active resolvers can answer).
     */
    @Throws(Throwable::class)
    suspend fun resolveSourcesReportExcluding(
        artist: String,
        title: String,
        album: String?,
        spotifyId: String?,
        appleMusicId: String?,
        targetIsrc: String?,
        targetMbid: String?,
        excludeResolvers: Set<String>,
    ): com.parachord.shared.resolver.ResolveReport =
        resolverCoordinator.resolveSourcesReport(
            artist, title, album, spotifyId,
            appleMusicId?.takeIf { !settingsStore.getAppleMusicUserToken().isNullOrBlank() },
            targetIsrc, targetMbid, excludeResolvers,
        )

    /**
     * What a track with nothing resolved plays right away (#587, Android's
     * `routeByStoredIds`): the sources its stored Spotify / Apple Music IDs
     * stand for, ranked with the live active gate, when the shared
     * [com.parachord.shared.resolver.SourceReselection.shouldRerouteToStoredId]
     * says to route by them, and only when no resolver the user ranks above
     * them could play ([com.parachord.shared.resolver.SourceReselection.storedIdPlaysAtOnce]).
     * Empty means resolve first; the full resolve still carries the stored IDs
     * as hints, so they remain the fallback.
     */
    @Throws(Throwable::class)
    suspend fun storedIdRoute(track: Track): List<com.parachord.shared.resolver.ResolvedSource> {
        val candidates = com.parachord.shared.resolver.SourceReselection.storedIdSources(
            track,
            spotifyConnected = !settingsStore.getSpotifyAccessToken().isNullOrBlank(),
            appleMusicConnected = !settingsStore.getAppleMusicUserToken().isNullOrBlank(),
        )
        if (candidates.isEmpty()) return emptyList()
        val ranked = resolverScoring.selectRanked(candidates, null)
        val best = ranked.firstOrNull() ?: return emptyList()
        // A resolver the user ranks above it could play: resolve first, so the
        // track plays from the user's order, not from the playlist's service.
        if (!resolverScoring.storedIdPlaysAtOnce(best.resolver)) return emptyList()
        val reroute = com.parachord.shared.resolver.SourceReselection.shouldRerouteToStoredId(
            track.resolver, best.resolver, settingsStore.getResolverOrder(),
        )
        return if (reroute) ranked else emptyList()
    }

    /**
     * Enable [resolverId] after the user connected it somewhere other than
     * Settings → Plug-ins (Apple Music from the Sync tab), as desktop's connect
     * does: add it to `active_resolvers` and insert it into the priority order at
     * its canonical place. An empty stored list hasn't been seeded yet; Settings
     * seeds it with every usable resolver, so this one included.
     */
    @Throws(Throwable::class)
    suspend fun enableResolverAfterConnect(resolverId: String) {
        val active = settingsStore.getActiveResolvers()
        if (active.isNotEmpty() && resolverId !in active) {
            settingsStore.setActiveResolvers(active + resolverId)
        }
        val order = settingsStore.getResolverOrder()
        if (order.isNotEmpty() && resolverId !in order) {
            settingsStore.setResolverOrder(resolverScoring.insertInCanonicalOrder(order, resolverId))
        }
    }

    /**
     * Return [track] enriched with the streaming IDs + active resolver taken from
     * the best-ranked [sources]. The now-playing/scrobble Track MUST carry these:
     * achordion's played-source confidence, the native Achordion submit (#215),
     * and LB source-enrichment all read `spotifyId`/`appleMusicId`/`soundcloudId`
     * off the Track. Without this, an Apple-Music-streamed track still reaches the
     * scrobble path with all IDs null → achordion sees confidence 0.00 and the
     * native submit sees zero links.
     *
     * Additive — never overwrites an ID the track already has. The `id` is
     * preserved (copy), so it doesn't re-trigger now-playing detection. Mirrors
     * Android, whose `PlaybackController` scrobbles the resolved `routedTrack`.
     */
    fun trackWithResolvedSources(track: Track, sources: List<ResolvedSource>, playedResolver: String? = null): Track {
        if (sources.isEmpty()) return track
        fun pick(get: (ResolvedSource) -> String?): String? =
            sources.firstNotNullOfOrNull { get(it)?.takeIf { s -> s.isNotBlank() } }
        return track.copy(
            // The PLAYED resolver is the scrobble origin — it's authoritative over
            // both the row's persisted resolver and the top-ranked source. A
            // higher-ranked Spotify match that fell through to Apple Music must NOT
            // tag the scrobble as Spotify; the Spotify id still rides along as the
            // cross-match anchor below (spotifyId via pick) (#260 / #276).
            resolver = playedResolver ?: track.resolver ?: sources.first().resolver,
            spotifyId = track.spotifyId ?: pick { it.spotifyId },
            spotifyUri = track.spotifyUri ?: pick { it.spotifyUri },
            appleMusicId = track.appleMusicId ?: pick { it.appleMusicId },
            soundcloudId = track.soundcloudId ?: pick { it.soundcloudId },
            // Walk + validate ISRC with desktop-parity precedence (#217): carried
            // top-level first, then sources (skipping noMatch), canonical-or-null.
            isrc = com.parachord.shared.resolver.pickTrackIsrc(track.isrc, sources, track.duration),
        )
    }

    /**
     * Fire-and-forget recording-MBID enrichment at playback start, mirroring
     * Android's `PlaybackController.enrichInBackground` (#215). Warms the mapper
     * cache (and persists to the DB for library-backed tracks) so the MBID is
     * present by scrobble time — the scrobble path's on-demand `getRecordingMbid`
     * then hits the cache instead of depending on a live mapper call 30s in.
     * Without it iOS had no enrichment hook, so every track relied on the live
     * mapper at scrobble (and submitted nothing while the mapper was down).
     * The service dedups + persists; no-ops on blank artist/title.
     */
    fun enrichTrackMbidInBackground(track: Track) {
        mbidEnrichmentService.enrichInBackground(track.id, track.artist, track.title)
    }

    /**
     * Resolve a recording MBID for the achordion LOVE path (#215), mirroring
     * Android's `NativeBridge.resolveMbidForLove`. The achordion plugin's
     * `resolveMbid(track)` fallback calls `window.resolveMbidForLove(track)`
     * when the loved track's row carries no MBID; the Swift `NativeBridge`
     * polyfill forwards the achordion track JSON here and resumes the JS promise
     * with the result.
     *
     * Parses the track JSON; returns an already-present, well-formed MBID
     * verbatim (short-circuit, no mapper call), else resolves (artist, title)
     * through the shared mapper. Returns null when the track lacks artist/title
     * or the mapper can't map it (correctly leaving it un-submitted). The
     * parsing/logic lives here (shared, mirrors Android) so the Swift bridge
     * stays a thin callback shim.
     */
    @Throws(Throwable::class)
    suspend fun resolveMbidForLove(trackJson: String): String? {
        return try {
            val obj = Json.parseToJsonElement(trackJson).jsonObject
            val existing = obj["mbid"]?.jsonPrimitive?.contentOrNull
            if (existing != null && MBID_REGEX.matches(existing)) {
                existing
            } else {
                val title = obj["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val artist = obj["artist"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                if (title != null && artist != null) {
                    mbidEnrichmentService.getRecordingMbid(artist, title)
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            Log.w("IosContainer", "resolveMbidForLove failed: ${e.message}")
            null
        }
    }

    /**
     * A read from Apple Music's catalog API with the app's developer token, for
     * the plugin host's Apple Music hooks (`appleMusicSearchWithMusicKit`,
     * `appleMusicLookupSong` / `Album` / `Playlist` in `IosJsRuntime`'s
     * bootstrap). The Swift `NativeBridge.appleMusicCatalogGet` forwards the
     * path here and resumes the JS promise with the body, or null so the hook
     * falls back to iTunes. Android parity: `NativeBridge.appleMusicCatalogGet`.
     * `/v1/catalog/` paths only; the token never reaches JavaScript.
     */
    @Throws(Throwable::class)
    suspend fun appleMusicCatalogGet(path: String): String? = try {
        appleMusicCatalog.get(path)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("IosContainer", "appleMusicCatalogGet failed: ${e.message}")
        null
    }

    /**
     * The Apple Music plugin's personal recommendations, for the host hook
     * `appleMusicPersonalRecommendations` (`IosJsRuntime`'s bootstrap). The Swift
     * `NativeBridge.appleMusicPersonalRecommendations` forwards the limit here and
     * resumes the JS promise with the returned envelope (`{"ok":…}`,
     * `{"notReady":"<code>"}` or `{"failed":<status>}`). The Music User Token is
     * read here and never reaches JavaScript. Android parity:
     * `NativeBridge.appleMusicPersonalRecommendations`.
     */
    @Throws(Throwable::class)
    suspend fun appleMusicPersonalRecommendations(limit: Int): String = try {
        appleMusicCatalog.personalRecommendations(limit, settingsStore.getAppleMusicUserToken()).toJsEnvelope()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("IosContainer", "appleMusicPersonalRecommendations failed: ${e.message}")
        """{"failed":0}"""
    }

    /**
     * The `musicKit` host bridge (`IosJsRuntime`'s `musickit-bridge` block):
     * the Swift `NativeBridge.appleMusicMusicKit` forwards each call here and
     * hands the returned JSON to `window.__amMusicKitCallbacks[callbackId]`.
     * The Music User Token is read here and never reaches JavaScript. Android
     * parity: `NativeBridge.appleMusicMusicKit`.
     */
    @Throws(Throwable::class)
    suspend fun appleMusicMusicKit(method: String, arg: String): String =
        com.parachord.shared.plugin.MusicKitBridgeCalls.answer(method, arg, appleMusicCatalog, settingsStore.getAppleMusicUserToken())

    /** Whether [callbackId] is one the `musicKit` bridge made. */
    fun isMusicKitCallbackId(callbackId: String): Boolean =
        com.parachord.shared.plugin.MusicKitBridgeCalls.isCallbackId(callbackId)

    private val MBID_REGEX =
        Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    /** Additive single-resolver resolution for [IosTrackResolverCache] when a
     *  resolver is enabled after a track was already cached (#1). Null is a
     *  no-match; a throw is a resolver that couldn't answer (#566), delivered
     *  to Swift's `catch` by @Throws instead of aborting the app. */
    @Throws(Throwable::class)
    suspend fun resolveSingleResolver(resolverId: String, artist: String, title: String, album: String?): ResolvedSource? =
        resolverCoordinator.resolveSingle(resolverId, artist, title, album)

    /**
     * Re-rank merged sources (best first) after an additive merge (#1). Buy-only
     * ones stay, last (#727), since the cache stores this: a play drops them
     * ([playableSources]).
     */
    @Throws(Throwable::class)
    suspend fun rankSources(sources: List<ResolvedSource>): List<ResolvedSource> =
        resolverScoring.rankFound(sources, null)

    /** [sources] a play may route: without the buy-only ones (#727). */
    fun playableSources(sources: List<ResolvedSource>): List<ResolvedSource> =
        sources.filterNot { it.purchaseOnly }

    /**
     * Serialize / deserialize the persistent resolver-ID cache (Swift
     * `IosTrackResolverCache`). iOS has no DB yet, so without this every app
     * session re-searches every tracklist via Spotify/iTunes catalog search —
     * the volume that keeps re-arming Spotify's shared-key abuse window. The
     * Swift cache persists this blob to disk and reloads it on launch so a
     * track resolved once never re-searches. Mirrors Android's resolver-ID
     * backfill intent. Failed (empty) resolves never reach disk — see
     * [com.parachord.shared.resolver.ResolverCacheCodec].
     */
    fun encodeResolverCache(map: Map<String, List<ResolvedSource>>): String =
        com.parachord.shared.resolver.ResolverCacheCodec.encode(map)

    fun decodeResolverCache(blob: String): Map<String, List<ResolvedSource>> =
        com.parachord.shared.resolver.ResolverCacheCodec.decode(blob)

    // (Removed: the Swift-managed curated-list view caches — Critical Darlings /
    // Concerts / Fresh Drops now watch the repository value-flows directly via
    // FlowWatcher, so the repos' own disk caches surface cached-first with no
    // parallel iOS cache. Architecture realignment, plan 2026-06-12.)

    /** A ListenBrainz playlist's tracks by MBID (the weekly playlists' tracks and covers). */
    val weeklyPlaylistsRepository: WeeklyPlaylistsRepository by lazy {
        WeeklyPlaylistsRepository(listenBrainzClient = listenBrainzClient)
    }

    /** The shared header of [playlistId] from the recommendation sections, or null. Never throws. */
    private fun currentWeeklyHeader(playlistId: String): com.parachord.shared.recommendations.WeeklyHeader? = try {
        com.parachord.shared.recommendations.weeklyPlaylistHeader(
            recommendationsRepository.page.value.weeklySections, playlistId,
        )
    } catch (e: Exception) {
        Log.w("IosContainer", "weeklyPlaylistHeader($playlistId) failed: ${e.message}")
        null
    }


    /**
     * The weekly playlist [playlistId]'s header from the recommendation
     * sections (shared [weeklyPlaylistHeader], desktop's `weeklyHomeEntries`),
     * or null when the page doesn't carry it. Never throws.
     */
    fun weeklyPlaylistHeader(playlistId: String): IosWeeklyHeader? = currentWeeklyHeader(playlistId)?.toIos()

    /**
     * Calls [onHeader] once, when the recommendation sections first carry
     * [playlistId] (at once if they already do). Desktop waits for the weekly
     * data the same way; a view opened before the page loaded fills in then.
     */
    fun watchWeeklyPlaylistHeader(playlistId: String, onHeader: (IosWeeklyHeader) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(
            recommendationsRepository.page
                .mapNotNull { com.parachord.shared.recommendations.weeklyPlaylistHeader(it.weeklySections, playlistId) }
                .take(1)
                .map { it.toIos() },
        ) { (it as? IosWeeklyHeader)?.let(onHeader) }

    /**
     * The name Save gives this week's copy (shared [weeklySavedName]: label
     * and date, so weeks never share a name sync could merge by). Never throws.
     */
    fun weeklySavedName(playlistId: String, contextType: String?): String =
        com.parachord.shared.recommendations.weeklySavedName(currentWeeklyHeader(playlistId), contextType)

    /**
     * Load the tracks of a single weekly playlist (by MBID), flattened
     * to Swift-friendly DTOs. These are metadata-only LB tracks (no
     * resolver / streaming IDs yet) — browse-only until the iOS resolver
     * pipeline is wired. Powers the Playlist Detail screen (phase 5.4).
     */
    @Throws(Throwable::class)
    suspend fun loadWeeklyPlaylistTracks(playlistId: String): List<IosPlaylistTrack> {
        return weeklyPlaylistsRepository.loadPlaylistTracks(playlistId).map {
            IosPlaylistTrack(
                id = it.id,
                title = it.title,
                artist = it.artist,
                album = it.album,
                albumArt = it.albumArt,
                durationMs = it.durationMs,
            )
        }
    }

    /**
     * Save an ephemeral ListenBrainz weekly playlist to the library (#236),
     * mirroring Android's WeeklyPlaylistViewModel.saveToLibrary +
     * LibraryRepository.createPlaylistWithTracks. The container can't use
     * LibraryRepository (its ctor needs SyncEngine, not wired on iOS), so this
     * writes the playlist + track rows directly via the DAOs. Saved id is
     * "listenbrainz-<playlistId>" (Android parity). Returns the saved id.
     */
    @Throws(Throwable::class)
    suspend fun saveWeeklyPlaylist(
        playlistId: String,
        title: String,
        description: String?,
        artworkUrl: String?,
        tracks: List<Track>,
    ): String {
        val id = "listenbrainz-$playlistId"
        val now = com.parachord.shared.platform.currentTimeMillis()
        playlistDao.insert(
            com.parachord.shared.model.Playlist(
                id = id,
                name = title,
                description = description,
                artworkUrl = artworkUrl,
                trackCount = tracks.size,
                createdAt = now,
                updatedAt = now,
                lastModified = now,
                ownerName = "ListenBrainz",
            ),
        )
        playlistTrackDao.insertAll(
            tracks.mapIndexed { index, t ->
                com.parachord.shared.model.PlaylistTrack(
                    playlistId = id,
                    position = index,
                    trackTitle = t.title,
                    trackArtist = t.artist,
                    trackAlbum = t.album,
                    trackDuration = t.duration,
                    trackArtworkUrl = t.artworkUrl,
                    trackSourceUrl = t.sourceUrl,
                    trackResolver = t.resolver,
                    trackSpotifyUri = t.spotifyUri,
                    trackSoundcloudId = t.soundcloudId,
                    trackSpotifyId = t.spotifyId,
                    trackAppleMusicId = t.appleMusicId,
                    trackRecordingMbid = t.recordingMbid,
                )
            },
        )
        return id
    }

    /** Reactive "is this weekly playlist already saved?" for the Save button (#236). */
    fun watchWeeklyPlaylistSaved(playlistId: String, onEach: (Boolean) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(playlistDao.getByIdFlow("listenbrainz-$playlistId")) { onEach(it != null) }

    // ── Saved-playlist library (iOS playlist views — list / detail / edit) ────
    // Reads via the existing playlist DAOs (the container owns them); writes
    // (rename / delete / remove-track / reorder) renumber positions + bump
    // lastModified+locallyModified so a future sync picks the change up.

    fun watchSavedPlaylists(onEach: (List<Playlist>) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(playlistDao.getAll()) { onEach((it as? List<Playlist>) ?: emptyList()) }

    fun watchPlaylist(id: String, onEach: (Playlist?) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(playlistDao.getByIdFlow(id)) { onEach(it as? Playlist) }

    fun watchPlaylistTracks(id: String, onEach: (List<PlaylistTrack>) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(playlistTrackDao.getByPlaylistId(id)) { onEach((it as? List<PlaylistTrack>) ?: emptyList()) }

    @Throws(Throwable::class)
    suspend fun renamePlaylist(id: String, name: String) {
        val p = playlistDao.getById(id) ?: return
        playlistDao.update(p.copy(name = name, lastModified = com.parachord.shared.platform.currentTimeMillis(), locallyModified = true))
    }

    /** The providers a playlist mirrors to (source + push links), for the
     *  per-mirror delete dialog. */
    @Throws(Throwable::class)
    suspend fun getPlaylistMirrorProviders(id: String): List<String> =
        libraryRepository.getPlaylistMirrors(id).keys.toList()

    private val playlistShareCheck by lazy {
        com.parachord.shared.share.PlaylistShareCheck(listenBrainzClient) { settingsStore.getListenBrainzToken() }
    }

    /**
     * What a share of this playlist should do, after asking ListenBrainz (#527,
     * desktop parachord#1265). A deleted playlist gets a message, a private one the
     * prompt, and neither hands out a link until that's settled. The link is
     * `achordion.xyz/playlist/<lbMbid>`, keyed on the playlist's ListenBrainz mirror
     * or id. Override-aware: a Sync-menu-disabled LB channel won't share.
     */
    @Throws(Throwable::class)
    suspend fun preparePlaylistShare(localId: String, name: String): IosPlaylistShare {
        val lbMbid = libraryRepository.getPlaylistMirrors(localId)["listenbrainz"]
            ?: localId.takeIf { it.startsWith("listenbrainz-") }?.removePrefix("listenbrainz-")
            ?: return IosPlaylistShare(message = "Sync “$name” to ListenBrainz first to share it via Achordion.")
        return when (val target = playlistShareCheck.target(lbMbid)) {
            com.parachord.shared.share.PlaylistShareTarget.Gone ->
                IosPlaylistShare(message = com.parachord.shared.share.PlaylistShareCheck.GONE_MESSAGE)
            is com.parachord.shared.share.PlaylistShareTarget.Private -> IosPlaylistShare(
                privateMbid = target.mbid,
                promptTitle = com.parachord.shared.share.PlaylistShareCheck.PRIVATE_TITLE,
                promptMessage = com.parachord.shared.share.PlaylistShareCheck.privateMessage(name),
                promptConfirm = com.parachord.shared.share.PlaylistShareCheck.PRIVATE_CONFIRM,
            )
            is com.parachord.shared.share.PlaylistShareTarget.Ok ->
                IosPlaylistShare(url = achordionClient.playlistShareUrl(target.mbid))
        }
    }

    /** The person confirmed the prompt. Never throws: this crosses into Swift. */
    @Throws(Throwable::class)
    suspend fun makePlaylistPublicAndShare(mbid: String): IosPlaylistShare {
        val error = playlistShareCheck.makePublic(mbid)
        if (error != null) {
            return IosPlaylistShare(message = com.parachord.shared.share.PlaylistShareCheck.makePublicFailed(error))
        }
        return IosPlaylistShare(url = achordionClient.playlistShareUrl(mbid))
    }

    // ── Outbound sharing via the shared ShareLinkResolver (#222) ──────────────
    val smartLinksClient: com.parachord.shared.api.SmartLinksClient by lazy {
        com.parachord.shared.api.SmartLinksClient(httpClient)
    }
    private val shareLinkResolver: com.parachord.shared.share.ShareLinkResolver by lazy {
        com.parachord.shared.share.ShareLinkResolver(
            achordionClient, playlistDao, syncPlaylistLinkDao,
        )
    }

    /** Achordion/smart-link share URL for a track/album/artist/playlist (#222) —
     *  the same path Android shares through, exposed flat for the iOS share sheet. */
    /** [sources]: the track's resolved sources (Swift's IosTrackResolverCache), so the
     *  Achordion submit carries every service's link with its real page address. */
    @Throws(Throwable::class)
    suspend fun shareTrack(track: Track, sources: List<ResolvedSource>): IosShareResult =
        shareLinkResolver.shareTrack(track, sources).toIos()
    @Throws(Throwable::class)
    suspend fun shareAlbum(title: String, artist: String, releaseGroupMbid: String?): IosShareResult =
        shareLinkResolver.shareAlbum(title, artist, releaseGroupMbid).toIos()
    @Throws(Throwable::class)
    suspend fun shareArtist(name: String, artistMbid: String?): IosShareResult =
        shareLinkResolver.shareArtist(name, artistMbid).toIos()
    @Throws(Throwable::class)
    suspend fun sharePlaylistLink(playlistId: String): IosShareResult? =
        shareLinkResolver.sharePlaylist(playlistId)?.toIos()

    private fun com.parachord.shared.share.ShareLinkResolver.ShareResult.toIos(): IosShareResult =
        IosShareResult(url = url, subject = subject, isSmartLink = isSmartLink)

    /** A playlist page's source line and the services it pushes to (shared `PlaylistOrigin`). */
    @Throws(Throwable::class)
    suspend fun getPlaylistOrigin(id: String): IosPlaylistOrigin {
        val pull = libraryRepository.getPlaylistPullProvider(id)
        val push = com.parachord.shared.playlist.PlaylistOrigin.pushMirrors(libraryRepository.getPlaylistMirrors(id), pull)
        return IosPlaylistOrigin(
            sourceLine = com.parachord.shared.playlist.PlaylistOrigin.pageLine(id, playlistDao.getById(id)?.sourceUrl, pull),
            pushMirrors = push.map { (provider, externalId) -> IosPlaylistMirrorLink(provider, externalId) },
        )
    }

    // ── Per-playlist Sync menu ────────────────────────────────────────────────
    //
    // The channel logic lives in the shared PlaylistSyncChannelManager (no drift
    // with Android). These three methods are thin delegates that map the shared
    // PlaylistSyncChannel → IosSyncChannel and KEEP their exact signatures so the
    // Swift PlaylistSyncChannelsSheet is unaffected.

    /** The sync channels for one playlist — each provider with connected /
     *  enabled / available state, for the playlist Sync menu. */
    @Throws(Throwable::class)
    suspend fun getPlaylistSyncChannels(localId: String): List<IosSyncChannel> =
        playlistSyncChannelManager.getChannels(localId).map { ch ->
            IosSyncChannel(
                providerId = ch.providerId,
                displayName = ch.displayName,
                connected = ch.connected,
                enabled = ch.enabled,
                available = ch.available,
            )
        }

    /** Toggle one channel for one playlist. Writes the per-playlist override
     *  (authoritative). Disabling also detaches the existing linkage so the
     *  state updates immediately and the next sync's override gate keeps it off.
     *  Enabling sets the override; the next sync mirrors it (push) if it's a
     *  valid target. */
    @Throws(Throwable::class)
    suspend fun setPlaylistChannel(localId: String, providerId: String, enabled: Boolean) {
        playlistSyncChannelManager.setChannel(localId, providerId, enabled)
        // Parity with Android: enabling a mirror kicks off a sync NOW (off the
        // main thread) so the new mirror materializes immediately instead of
        // waiting for the scheduled cycle. The override is written first, so the
        // sync honors it; no-op if a sync is already running (syncMutex tryLock).
        if (enabled) {
            appScope.launch(Dispatchers.Default) { runCatching { syncEngine.syncAll() } }
        }
    }

    /** Effective + forced one-way-mirror state for a playlist (dynamic /
     *  algorithmic playlists). Drives the "Mirror only" toggle in the Sync sheet:
     *  `effective` = checked, `forced` = locked ON (a followed/hosted playlist). */
    @Throws(Throwable::class)
    suspend fun getPlaylistMirrorOnlyState(localId: String): MirrorOnlyState =
        playlistSyncChannelManager.getMirrorOnlyState(localId)

    /** Flag (or clear) this playlist as a one-way mirror, then kick a sync so the
     *  new reconcile mode takes effect immediately (parity with Android). */
    @Throws(Throwable::class)
    suspend fun setPlaylistMirrorOnly(localId: String, mirrorOnly: Boolean) {
        playlistSyncChannelManager.setMirrorOnly(localId, mirrorOnly)
        appScope.launch(Dispatchers.Default) { runCatching { syncEngine.syncAll() } }
    }

    /** The playlist page's sync line (#898, shared `PlaylistSyncLine`), or nil when there's nothing to show. */
    @Throws(Throwable::class)
    suspend fun playlistSyncLine(localId: String): IosSyncLine? =
        playlistSyncChannelManager.syncLine(localId)?.let(::IosSyncLine)

    /** Keep local only, or resume syncing (#898); returns the line to show (desktop's toast). */
    @Throws(Throwable::class)
    suspend fun setPlaylistLocalOnly(localId: String, localOnly: Boolean): String {
        playlistSyncChannelManager.setLocalOnly(localId, localOnly)
        return com.parachord.shared.playlist.PlaylistSyncLine.localOnlyMessage(localOnly)
    }

    /** The sync line's "Sync to X": turn the channel on (the next sync makes the copy) and say so. */
    @Throws(Throwable::class)
    suspend fun startPlaylistSync(localId: String, providerId: String): String {
        setPlaylistChannel(localId, providerId, enabled = true)
        return com.parachord.shared.playlist.PlaylistSyncLine.startMessage(
            com.parachord.shared.playback.resolverDisplayName(providerId),
        )
    }

    /**
     * Turn a channel OFF for a playlist, with the "delete from this service too"
     * choice. [deleteRemote] = true also removes the playlist on that provider's
     * remote (best-effort); false just stops syncing (keeps the remote). Returns
     * the provider display name when the remote delete was UNSUPPORTED (Apple
     * Music) so the UI can say "remove it manually", else null.
     */
    @Throws(Throwable::class)
    suspend fun disablePlaylistChannel(
        localId: String,
        providerId: String,
        deleteRemote: Boolean,
    ): String? = playlistSyncChannelManager.disableChannel(localId, providerId, deleteRemote)

    /** Delete a playlist locally + remote-delete from [fromProviders] (provider
     *  ids). Returns the display names of providers that DON'T support API
     *  deletion (e.g. Apple Music) so the UI can tell the user to remove it
     *  manually. */
    @Throws(Throwable::class)
    suspend fun deletePlaylistFromMirrors(id: String, fromProviders: List<String>): List<String> {
        offlineManager.setPlaylistOffline(id, false)
        val pl = playlistDao.getById(id) ?: run {
            playlistTrackDao.deleteByPlaylistId(id)
            return emptyList()
        }
        val attempts = libraryRepository.deletePlaylistWithSync(pl, fromProviders.toSet())
        playlistTrackDao.deleteByPlaylistId(id)
        return attempts
            .filter { it.result is com.parachord.shared.sync.DeleteResult.Unsupported }
            .map { it.providerDisplayName }
    }

    @Throws(Throwable::class)
    suspend fun removePlaylistTrackAt(id: String, index: Int) {
        val tracks = playlistTrackDao.getByPlaylistIdSync(id).toMutableList()
        if (index < 0 || index >= tracks.size) return
        tracks.removeAt(index)
        persistReorderedTracks(id, tracks)
    }

    /** How many later copies of a song [tracks] holds, when the playlist page offers
     *  the duplicates banner (shared `PlaylistDuplicates`); else 0. */
    fun playlistDuplicateCount(playlist: Playlist?, tracks: List<PlaylistTrack>): Int {
        val n = com.parachord.shared.playlist.PlaylistDuplicates.count(tracks)
        return if (com.parachord.shared.playlist.PlaylistDuplicates.offersRemoval(playlist, n)) n else 0
    }

    /** Remove the playlist's later copies of each song (`LibraryRepository.removePlaylistDuplicates`). */
    @Throws(Throwable::class)
    suspend fun removePlaylistDuplicates(id: String): Int = libraryRepository.removePlaylistDuplicates(id)

    @Throws(Throwable::class)
    suspend fun movePlaylistTrack(id: String, from: Int, to: Int) {
        val tracks = playlistTrackDao.getByPlaylistIdSync(id).toMutableList()
        if (from < 0 || from >= tracks.size || to < 0 || to >= tracks.size || from == to) return
        val moved = tracks.removeAt(from)
        tracks.add(to, moved)
        persistReorderedTracks(id, tracks)
    }

    /** Create a new empty local playlist (#242); returns the new id. */
    @Throws(Throwable::class)
    suspend fun createPlaylist(name: String): String {
        val id = "local-${com.parachord.shared.platform.randomUUID()}"
        val now = com.parachord.shared.platform.currentTimeMillis()
        playlistDao.insert(
            Playlist(id = id, name = name, trackCount = 0, createdAt = now, updatedAt = now, lastModified = now, locallyModified = true),
        )
        return id
    }

    /** One-shot saved-playlist list for the "Add to Playlist" picker (#240). */
    @Throws(Throwable::class)
    suspend fun getSavedPlaylistsOnce(): List<Playlist> = playlistDao.getAllSync()

    /** One-shot playlist tracks (for "Play Playlist" from the context menu). */
    @Throws(Throwable::class)
    suspend fun getPlaylistTracksOnce(id: String): List<PlaylistTrack> =
        playlistTrackDao.getByPlaylistIdSync(id)

    /** Append a track to a playlist at the end (#240). Bumps trackCount + flags. */
    @Throws(Throwable::class)
    suspend fun addTrackToPlaylist(playlistId: String, track: Track) {
        val pos = playlistTrackDao.getByPlaylistIdSync(playlistId).size
        playlistTrackDao.insertAll(
            listOf(
                PlaylistTrack(
                    playlistId = playlistId,
                    position = pos,
                    trackTitle = track.title,
                    trackArtist = track.artist,
                    trackAlbum = track.album,
                    trackDuration = track.duration,
                    trackArtworkUrl = track.artworkUrl,
                    trackSourceUrl = track.sourceUrl,
                    trackResolver = track.resolver,
                    trackSpotifyUri = track.spotifyUri,
                    trackSoundcloudId = track.soundcloudId,
                    trackSpotifyId = track.spotifyId,
                    trackAppleMusicId = track.appleMusicId,
                    trackRecordingMbid = track.recordingMbid,
                ),
            ),
        )
        playlistDao.getById(playlistId)?.let {
            playlistDao.update(it.copy(trackCount = pos + 1, lastModified = com.parachord.shared.platform.currentTimeMillis(), locallyModified = true))
        }
    }

    /** Renumber positions + atomically replace the rows, then bump the playlist. */
    private suspend fun persistReorderedTracks(id: String, tracks: List<PlaylistTrack>) {
        playlistTrackDao.replaceAll(id, tracks.mapIndexed { i, t -> t.copy(position = i) })
        playlistDao.getById(id)?.let {
            playlistDao.update(it.copy(trackCount = tracks.size, lastModified = com.parachord.shared.platform.currentTimeMillis(), locallyModified = true))
        }
    }

    /**
     * Search MusicBrainz for artists + releases, returning flat
     * Swift-friendly DTOs (the upstream MB response types have nested
     * artist-credit / release-group structures that bridge awkwardly).
     * No auth needed. Powers the iOS Search screen (phase 5.1).
     */
    @Throws(Throwable::class)
    suspend fun search(query: String, limit: Int): IosSearchResults {
        if (query.isBlank()) return IosSearchResults(emptyList(), emptyList())
        val artists = try {
            musicBrainzClient.searchArtists(query, limit).artists.map {
                IosSearchArtist(
                    id = it.id,
                    name = it.name,
                    disambiguation = it.disambiguation,
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
        val releases = try {
            musicBrainzClient.searchReleases(query, limit).releases.map {
                IosSearchRelease(
                    id = it.id,
                    title = it.title,
                    artist = it.artistName,
                    year = it.year?.toString(),
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
        return IosSearchResults(artists = artists, releases = releases)
    }

    // ── Full search (#233, Android parity) ───────────────────────────────────
    // Android's SearchViewModel surfaces: local DB tracks ("Library"), remote
    // artists / tracks / albums (MetadataService cascade), and search history.
    // TrackSearchResult / AlbumSearchResult are already Swift-consumed elsewhere
    // (DetailScreens), so they're returned directly; ArtistInfo is flattened.

    val searchHistoryDao: SearchHistoryDao by lazy { SearchHistoryDao(database) }

    // ── DJ Chat / Shuffleupagus (#223 / #202) ───────────────────────────────
    // Wires the SHARED chat orchestration into the iOS container. Nothing here is
    // new logic — AiChatService, the 3 providers, ChatContextProvider, ChatCard
    // Enricher all live in commonMain; this just constructs them + bridges playback
    // to the Swift coordinator (IosChatPlaybackBridge). Per-provider history +
    // tool loop are handled by the shared service.
    private val chatJson = Json { ignoreUnknownKeys = true; isLenient = true }
    val chatMessageDao: ChatMessageDao by lazy { ChatMessageDao(database, sqlDriver) }
    val chatPlaybackBridge: IosChatPlaybackBridge by lazy { IosChatPlaybackBridge() }
    private val chatGptProvider: ChatGptProvider by lazy { ChatGptProvider(httpClient, chatJson) }
    private val claudeProvider: ClaudeProvider by lazy { ClaudeProvider(httpClient, chatJson) }
    private val geminiProvider: GeminiProvider by lazy { GeminiProvider(httpClient, chatJson) }
    private val chatProviders: List<AiChatProvider> by lazy { listOf(chatGptProvider, claudeProvider, geminiProvider) }

    /**
     * The provider a chat sends through: one of the native three, or any `.axe`
     * AI plug-in (shared [com.parachord.shared.ai.AiPluginProviders]) — customllm,
     * ollama — called through the plug-in host with the plug-in's own settings
     * (#398).
     */
    private suspend fun chatProviderFor(providerId: String): AiChatProvider? {
        chatProviders.firstOrNull { it.id == providerId }?.let { return it }
        val plugin = com.parachord.shared.ai.AiPluginProviders
            .candidates(pluginManager.plugins.value)
            .firstOrNull { it.id == providerId }
            ?: return null
        return com.parachord.shared.ai.providers.AxeAiProvider(
            id = plugin.id,
            name = plugin.name,
            pluginManager = pluginManager,
            configJson = { cfg -> pluginUserConfig.aiConfig(plugin.id, cfg.apiKey, cfg.model, cfg.endpoint) },
        )
    }
    private val djToolExecutor: IosDjToolExecutor by lazy { IosDjToolExecutor(resolverSearch::search, settingsStore, chatPlaybackBridge, localFiles = { trackDao.getLocalFiles() }) }
    private val chatContextProvider: ChatContextProvider by lazy {
        ChatContextProvider(
            getPlaybackSnapshot = { chatPlaybackBridge.current },
            settingsStore = settingsStore,
            historyRepository = historyRepository,
            // libraryRepository null on iOS (no collection repo yet, #194).
        )
    }
    private val aiChatService: AiChatService by lazy {
        AiChatService(djToolExecutor, chatContextProvider, chatMessageDao, chatJson)
    }
    val chatCardEnricher: ChatCardEnricher by lazy { ChatCardEnricher(metadataService, imageEnrichmentService, com.parachord.shared.metadata.CatalogTrackArtwork(httpClient)) }

    // Flat Swift-facing API (mirrors Android's ChatViewModel calls).
    @Throws(Throwable::class)
    suspend fun chatSend(providerId: String, userMessage: String, onProgress: (String) -> Unit): String {
        val provider = chatProviderFor(providerId) ?: return com.parachord.shared.ai.AiProviderErrors.UNAVAILABLE
        // No explicit model picked → use the plugin's `default` (marketplace-driven),
        // not the provider's hardcoded fallback (desktop parity).
        val model = settingsStore.getAiProviderModel(providerId)
            .ifBlank { pluginManager.modelDefault(providerId) }
        val config = AiProviderConfig(
            apiKey = settingsStore.getAiProviderApiKey(providerId) ?: "",
            model = model,
        )
        return aiChatService.sendMessage(provider, config, userMessage, onProgress)
    }
    /** The plugin's default model id — the Settings picker seeds its selection with this. */
    @Throws(Throwable::class)
    suspend fun chatModelDefault(providerId: String): String = pluginManager.modelDefault(providerId)
    @Throws(Throwable::class)
    suspend fun chatMessages(providerId: String): List<IosChatMessage> =
        aiChatService.getDisplayMessages(providerId).map { IosChatMessage(it.role.name.lowercase(), it.content) }
    @Throws(Throwable::class)
    suspend fun chatClear(providerId: String) = aiChatService.clearHistory(providerId)

    /**
     * Home's Ask Shuffleupagus: queues [prompt] (capped as a `parachord://chat`
     * prompt) as an in-app prompt, which the chat sends once it's open with a
     * provider, without the link's confirmation. Returns false for a blank
     * prompt (nothing queued). Swift reaches it through RootView's
     * `pcAskShuffleupagus`, which also opens the chat. Only this direct call
     * sets the in-app origin; a `parachord://chat` link still pre-fills the
     * input for the user to send (desktop's `askShuffleupagus`).
     */
    fun askShuffleupagus(prompt: String): Boolean {
        val text = com.parachord.shared.deeplink.ChatPrompt.cap(prompt)
        if (text.isBlank()) return false
        aiChatService.setPendingChatPrompt(text, fromApp = true)
        return true
    }

    /** The queued in-app prompt (Home's Ask), still queued; null when there is none. */
    fun pendingInAppChatPrompt(): String? =
        if (aiChatService.pendingChatPromptFromApp) aiChatService.pendingChatPrompt.value else null

    /** Takes the queued in-app prompt to send it; null when there is none. */
    fun consumeInAppChatPrompt(): String? = aiChatService.consumeInAppChatPrompt()

    /**
     * Takes the queued in-app prompt (Home's Ask) when the chat can send it now:
     * [chatOpen], a provider that can send ([providerId], null when none can),
     * no reply in flight (shared `takeSendableChatPrompt`, Android's rule).
     * A link's prompt is left queued; the chat pre-fills that one instead.
     */
    fun takeSendableInAppChatPrompt(chatOpen: Boolean, providerId: String?, loading: Boolean): String? =
        aiChatService.takeSendableChatPrompt(chatOpen, providerId, loading, inAppOnly = true)

    /**
     * A tap on a `{{playlist|…}}` chat card (shared `ChatPlaylistCards`, desktop's
     * playlist card): `open` with the saved playlist's id, `offerSave` with the
     * question to ask, or `unavailable` with the message to show.
     */
    @Throws(Throwable::class)
    suspend fun chatPlaylistCardTap(name: String, id: String, trackCount: String, messageContent: String): IosChatPlaylistTap {
        // Caught here: a Kotlin exception through a Swift-bridged suspend aborts the app, even under try?.
        val card = com.parachord.shared.ai.ChatCardRef.Playlist(name, id, trackCount)
        val playlists = try {
            playlistDao.getAllSync()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("IosContainer", "Chat playlist card lookup failed: ${e.message}")
            return IosChatPlaylistTap("unavailable", null, com.parachord.shared.ai.ChatPlaylistCards.OPEN_FAILED_MESSAGE)
        }
        return when (val tap = com.parachord.shared.ai.ChatPlaylistCards.tap(card, messageContent, playlists)) {
            is com.parachord.shared.ai.ChatPlaylistTap.Open -> IosChatPlaylistTap("open", tap.playlistId, null)
            is com.parachord.shared.ai.ChatPlaylistTap.OfferSave ->
                IosChatPlaylistTap("offerSave", null, com.parachord.shared.ai.ChatPlaylistCards.saveOfferMessage(tap.name, tap.trackCount))
            is com.parachord.shared.ai.ChatPlaylistTap.Unavailable -> IosChatPlaylistTap("unavailable", null, tap.message)
        }
    }

    /**
     * Saves a playlist card the model never saved, from the tracks its message
     * lists; returns the new id, or null when the save failed (caught here, as
     * a Kotlin exception through a Swift-bridged suspend aborts the app).
     */
    @Throws(Throwable::class)
    suspend fun saveChatPlaylistCard(name: String, id: String, trackCount: String, messageContent: String): String? = try {
        val card = com.parachord.shared.ai.ChatCardRef.Playlist(name, id, trackCount)
        val (playlist, tracks) = com.parachord.shared.ai.ChatPlaylistCards.draft(card, messageContent)
        libraryRepository.createPlaylistWithTracks(playlist, tracks)
        playlist.id
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("IosContainer", "Saving a chat playlist failed: ${e.message}")
        null
    }

    /** The chat screen opened or closed; closing drops a prompt that never went out. */
    fun chatVisibilityChanged(wasOpen: Boolean, chatOpen: Boolean) =
        aiChatService.onChatVisibilityChanged(wasOpen, chatOpen)
    @Throws(Throwable::class)
    suspend fun chatSelectedProvider(): String? = settingsStore.getSelectedChatProvider()
    @Throws(Throwable::class)
    suspend fun chatSetSelectedProvider(id: String) = settingsStore.setSelectedChatProvider(id)
    /**
     * Every AI provider the chat offers: the native three, then each `.axe` AI
     * plug-in (shared `AiPluginProviders.candidates`), each with whether it can
     * answer — a plug-in that edits its own settings follows its sheet's
     * "Enable X" switch, so filling in an endpoint doesn't offer it by itself
     * (#398).
     */
    @Throws(Throwable::class)
    suspend fun aiChatProviders(): List<com.parachord.shared.ai.AiProviderInfo> =
        com.parachord.shared.ai.AiPluginProviders.providers(pluginManager, pluginUserConfig) {
            settingsStore.getAiProviderApiKey(it)
        }

    @Throws(Throwable::class)
    suspend fun chatProviderConfigured(providerId: String): Boolean =
        aiChatProviders().firstOrNull { it.id == providerId }?.isConfigured
            ?: !settingsStore.getAiProviderApiKey(providerId).isNullOrBlank()
    /** Model list for the provider, from the marketplace `.axe` plugin's model
     *  setting (curated `options` for static `select`, live `listModels` for
     *  `dynamic-select`) — desktop parity, nothing reimplemented natively. */
    @Throws(Throwable::class)
    suspend fun chatModelOptions(providerId: String, apiKey: String): List<IosPluginOption> =
        try {
            // The plug-in's own settings where it has any (a base URL, a dialect),
            // else the key the app holds for it — one path for every AI plug-in.
            pluginManager.modelChoices(providerId, pluginUserConfig.aiConfig(providerId, apiKey))
                .map { IosPluginOption(it.value, it.label) }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }

    @Throws(Throwable::class)
    suspend fun chatListModels(providerId: String, apiKey: String): List<String> =
        chatModelOptions(providerId, apiKey).map { it.value }

    fun aiModelOptions(providerId: String, fetched: List<IosPluginOption>): List<IosPluginOption> =
        com.parachord.shared.plugin.PluginFields.aiModelOptions(
            providerId = providerId,
            fetched = fetched.map { com.parachord.shared.plugin.PluginManager.PluginConfigOption(it.value, it.label) },
        ).map { IosPluginOption(it.value, it.label) }

    fun effectiveAiModel(savedModel: String, pluginDefault: String, options: List<IosPluginOption>): String =
        com.parachord.shared.plugin.PluginFields.effectiveAiModel(
            savedModel = savedModel,
            pluginDefault = pluginDefault,
            options = options.map { com.parachord.shared.plugin.PluginManager.PluginConfigOption(it.value, it.label) },
        )

    fun hasDynamicModel(pluginId: String): Boolean =
        com.parachord.shared.plugin.PluginFields.hasDynamicModel(pluginManager.plugins.value, pluginId)
    @Throws(Throwable::class)
    suspend fun chatTrackArtwork(title: String, artist: String, album: String): String? =
        chatCardEnricher.getTrackArtwork(title, artist, album)
    @Throws(Throwable::class)
    suspend fun chatAlbumArtwork(title: String, artist: String): String? =
        chatCardEnricher.getAlbumArtwork(title, artist)
    @Throws(Throwable::class)
    suspend fun chatArtistImage(name: String): String? = chatCardEnricher.getArtistImage(name)

    // Card taps in the chat play directly (DJ context): track → play it; album →
    // play the album; artist → play their top tracks. All route through the same
    // bridge, resolving on-the-fly. (Navigating to album/artist detail pages from
    // the chat cover is a follow-up.)
    @Throws(Throwable::class)
    suspend fun chatPlayTrack(title: String, artist: String, album: String?) {
        chatPlaybackBridge.onClearQueue()
        chatPlaybackBridge.onPlayTrack(chatTrack(title, artist, album))
    }
    @Throws(Throwable::class)
    suspend fun chatPlayAlbum(title: String, artist: String) {
        val tracks = catalogQueues.album(title, artist)?.tracks ?: return
        chatPlaybackBridge.onClearQueue()
        chatPlaybackBridge.onPlayTrack(tracks.first())
        tracks.drop(1).forEach { chatPlaybackBridge.onAddToQueue(it) }
    }
    @Throws(Throwable::class)
    suspend fun chatPlayArtist(name: String) {
        val tops = catalogQueues.artistPlay(name)?.tracks ?: return
        chatPlaybackBridge.onClearQueue()
        chatPlaybackBridge.onPlayTrack(tops.first())
        tops.drop(1).forEach { chatPlaybackBridge.onAddToQueue(it) }
    }
    private fun chatTrack(title: String, artist: String, album: String?): Track = Track(
        id = "chat:${title.lowercase()}|${artist.lowercase()}", title = title, artist = artist, album = album,
        albumId = null, duration = 0, artworkUrl = null, sourceType = null, sourceUrl = null, addedAt = 0,
        resolver = null, spotifyUri = null, soundcloudId = null, spotifyId = null, appleMusicId = null,
        isrc = null, recordingMbid = null, artistMbid = null, releaseMbid = null, crossResolverEnrichedAt = null,
    )

    /** Swift binds the playback coordinator hooks once at app start. */
    fun bindChatPlayback(
        onPlayTrack: (Track) -> Unit,
        onAddToQueue: (Track) -> Unit,
        onClearQueue: () -> Unit,
        onPause: () -> Unit,
        onResume: () -> Unit,
        onSkipNext: () -> Unit,
        onSkipPrevious: () -> Unit,
        onSetShuffle: (Boolean) -> Unit,
    ) {
        chatPlaybackBridge.onPlayTrack = onPlayTrack
        chatPlaybackBridge.onAddToQueue = onAddToQueue
        chatPlaybackBridge.onClearQueue = onClearQueue
        chatPlaybackBridge.onPause = onPause
        chatPlaybackBridge.onResume = onResume
        chatPlaybackBridge.onSkipNext = onSkipNext
        chatPlaybackBridge.onSkipPrevious = onSkipPrevious
        chatPlaybackBridge.onSetShuffle = onSetShuffle
    }

    /** Swift pushes the latest playback state so the system-prompt context + the
     *  shuffle/control tools read fresh state without a cross-thread @MainActor read. */
    fun updateChatPlaybackSnapshot(currentTrack: Track?, isPlaying: Boolean, upNext: List<Track>, shuffleEnabled: Boolean) {
        chatPlaybackBridge.current = ChatPlaybackSnapshot(currentTrack, isPlaying, upNext, shuffleEnabled)
    }

    /** Whether MusicBrainz is throttling us (#375): Search says so instead of "No results". */
    fun watchMusicBrainzRateLimited(onEach: (Boolean) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(musicBrainzClient.rateLimited) { onEach((it as? Boolean) ?: false) }

    /** Search covers for rows without one; one instance, so checked URLs are remembered across queries. */
    private val searchArtwork: com.parachord.shared.metadata.SearchArtwork by lazy {
        com.parachord.shared.metadata.SearchArtwork(servesImage = { url -> imageEnrichmentService.verifyArtUrl(url) })
    }

    /**
     * Desktop's idle background pre-resolution ([com.parachord.shared.resolver.BackgroundResolveSweep]):
     * the collection's tracks, then the playlists', with no source yet. Swift's
     * `BackgroundResolveSweeper` drives it while the app is active.
     */
    fun makeBackgroundResolveSweep(): com.parachord.shared.resolver.BackgroundResolveSweep =
        com.parachord.shared.resolver.BackgroundResolveSweep(
            collection = { com.parachord.shared.resolver.BackgroundResolveSweep.collectionItems(trackDao.getAll().first()) },
            playlists = {
                com.parachord.shared.resolver.BackgroundResolveSweep.playlistItems(
                    playlistDao.getAllSync().flatMap { playlistTrackDao.getByPlaylistIdSync(it.id) },
                )
            },
            startedAtMs = com.parachord.shared.platform.currentTimeMillis(),
        )

    /**
     * The Search screen's session, with Android's rules (#590): from two
     * characters, 300 ms after the last keystroke, a new keystroke cancelling
     * the running search (so its MusicBrainz requests leave the 1 req/s queue,
     * #475); local tracks + albums, the three remote categories as their
     * providers answer, and covers for rows without one. Hand it the field's
     * text with `query(text:)`, watch it with [watchSearch], `close()` it when
     * the screen goes. The rows on screen resolve in Swift (visibility-scoped).
     */
    fun makeSearchSession(): com.parachord.shared.search.SearchSession =
        com.parachord.shared.search.SearchSession(
            scope = appScope,
            catalog = metadataService.asSearchCatalog(),
            artwork = searchArtwork,
            // The merged Collection (#713): a song saved and on file is one row.
            localTracks = { q -> collectionRepository.searchSongs(q) },
            localAlbums = { q -> collectionRepository.searchAlbums(q) },
        )

    /** [makeSearchSession]'s state, flattened for Swift, on the main thread. */
    fun watchSearch(session: com.parachord.shared.search.SearchSession, onEach: (IosSearchState) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(session.state) { value ->
            val s = value as? com.parachord.shared.search.SearchState ?: return@watch
            onEach(
                IosSearchState(
                    query = s.query,
                    localTracks = s.localTracks,
                    localAlbums = s.localAlbums,
                    artists = s.artists.map { IosArtistResult(it.name, it.imageUrl, it.mbid) },
                    remoteTracks = s.remoteTracks,
                    remoteAlbums = s.remoteAlbums,
                    art = s.art,
                    isSearching = s.isSearching,
                    hasSearched = s.hasSearched,
                ),
            )
        }

    // Search history (shared SearchHistoryDao; mirrors Android's save-on-select +
    // dedup-by-query + trim-to-limit).
    fun watchSearchHistory(onEach: (List<SearchHistory>) -> Unit): Cancellable =
        FlowWatcher(appScope).watch(searchHistoryDao.getRecent()) { onEach((it as? List<SearchHistory>) ?: emptyList()) }

    @Throws(Throwable::class)
    suspend fun saveSearchHistory(
        query: String,
        resultType: String,
        resultName: String,
        resultArtist: String?,
        artworkUrl: String?,
    ) {
        val q = query.trim()
        if (q.isBlank()) return
        searchHistoryDao.deleteByQuery(q)
        searchHistoryDao.insert(
            SearchHistory(
                query = q,
                resultType = resultType,
                resultName = resultName,
                resultArtist = resultArtist,
                artworkUrl = artworkUrl,
                timestamp = com.parachord.shared.platform.currentTimeMillis(),
            ),
        )
        searchHistoryDao.trimToLimit()
    }

    @Throws(Throwable::class)
    suspend fun deleteSearchHistory(id: Long) { searchHistoryDao.deleteById(id) }
    @Throws(Throwable::class)
    suspend fun clearSearchHistory() { searchHistoryDao.clearAll() }
}

/** Flat Swift-friendly search result bundle. */
/** A local playlist row the per-provider sync picker can select. */
data class IosSyncPlaylist(
    val id: String,
    val name: String,
    val trackCount: Int,
)

/** A single remote a playlist mirrors to: provider + its external id (used to
 *  build the "open on <service>" link on the detail page). */
data class IosPlaylistMirrorLink(
    val providerId: String,
    val externalId: String,
)

/** A playlist page's "Source: X" line (null when it was made in Parachord) and the services it pushes to. */
data class IosPlaylistOrigin(
    val sourceLine: String?,
    val pushMirrors: List<IosPlaylistMirrorLink>,
)

/** A sync channel row in a playlist's Sync menu. [connected] = the provider is
 *  enabled for sync (else dim + "connect in Settings"); [enabled] = this
 *  playlist currently syncs with it; [available] = the playlist CAN sync with it
 *  (it's the source, or a valid push target) — a non-available channel can't be
 *  toggled on. */
/**
 * The playlist page's sync line (#898) for Swift: the shared
 * [com.parachord.shared.playlist.SyncLineModel] with its words and menus
 * already worked out, so Swift only draws it.
 */
class IosSyncLine(private val model: com.parachord.shared.playlist.SyncLineModel) {
    private val nameOf: (String) -> String = { com.parachord.shared.playback.resolverDisplayName(it) }
    val twoWay: Boolean get() = model.twoWay
    val paused: Boolean get() = model.paused
    val summary: String get() = com.parachord.shared.playlist.PlaylistSyncLine.summary(model, nameOf)
    /** The source, or null for a playlist made here (Parachord's icon first). */
    val source: IosSyncLineParty? get() = model.source?.let(::party)
    val mirrors: List<IosSyncLineParty> get() = model.mirrors.map(::party)
    val hereLabel: String get() = com.parachord.shared.playlist.PlaylistSyncLine.HERE_LABEL
    val rowMenuLabel: String get() = com.parachord.shared.playlist.PlaylistSyncLine.ROW_MENU_LABEL
    fun rowMenu(): IosSyncLineMenu = menu(com.parachord.shared.playlist.PlaylistSyncLine.rowMenu(model, nameOf))

    private fun party(p: com.parachord.shared.playlist.SyncLineParty) = IosSyncLineParty(
        providerId = p.id,
        name = nameOf(p.id),
        hasProblem = p.problem != null,
        label = com.parachord.shared.playlist.PlaylistSyncLine.partyDescription(p, nameOf),
        menu = menu(com.parachord.shared.playlist.PlaylistSyncLine.partyMenu(p, nameOf)),
    )

    private fun menu(m: com.parachord.shared.playlist.SyncLineMenu) = IosSyncLineMenu(
        heading = m.heading,
        items = m.items.mapIndexed { i, it ->
            IosSyncLineItem(
                key = "$i:${it.action.name}:${it.providerId ?: ""}",
                label = it.label,
                actionId = it.action.name,
                providerId = it.providerId,
                enabled = it.enabled,
                separatorBefore = it.separatorBefore,
                url = it.url,
            )
        },
    )
}

data class IosSyncLineParty(
    val providerId: String,
    val name: String,
    val hasProblem: Boolean,
    /** The icon's accessibility label (desktop's tooltip). */
    val label: String,
    val menu: IosSyncLineMenu,
)

data class IosSyncLineMenu(val heading: String, val items: List<IosSyncLineItem>)

/** [actionId] is a `SyncLineAction` name: OPEN_PLUGIN, STOP, START, TOGGLE_LOCAL_ONLY, OPEN_PAGE, NONE. */
data class IosSyncLineItem(
    val key: String,
    val label: String,
    val actionId: String,
    val providerId: String?,
    val enabled: Boolean,
    val separatorBefore: Boolean,
    val url: String?,
)

data class IosSyncChannel(
    val providerId: String,
    val displayName: String,
    val connected: Boolean,
    val enabled: Boolean,
    val available: Boolean,
)

data class IosSearchResults(
    val artists: List<IosSearchArtist>,
    val releases: List<IosSearchRelease>,
)

data class IosSearchArtist(
    val id: String,
    val name: String,
    val disambiguation: String?,
)

data class IosSearchRelease(
    val id: String,
    val title: String,
    val artist: String,
    val year: String?,
)

// ── Migration preview (#289 brick #5) — flat Swift-facing render model ──
data class IosMigrationTrack(val artist: String, val title: String)
data class IosMigrationProviderDiff(
    val providerId: String,
    val adds: List<IosMigrationTrack>,
    val removes: List<IosMigrationTrack>,
)
data class IosMigrationPlaylist(val displayName: String, val providers: List<IosMigrationProviderDiff>)
data class IosMigrationProtected(val displayName: String, val reason: String)
data class IosMigrationSummary(
    val changed: List<IosMigrationPlaylist>,
    val protectedList: List<IosMigrationProtected>,
    val noopCount: Int,
    val totalAdds: Int,
    val totalRemoves: Int,
    val hasRemoves: Boolean,
    val hasChanges: Boolean,
    val errorCount: Int,
    val cycles: Int,
)
data class IosMigrationReport(val title: String, val body: String, val githubUrl: String)

// ── Home parity (#196): AI Suggestions + Announcements DTOs (flat for Swift) ──
data class IosAiAlbumSuggestion(val title: String, val artist: String, val reason: String, val artworkUrl: String?)
data class IosAiArtistSuggestion(val name: String, val reason: String, val imageUrl: String?)
data class IosAiSuggestions(val albums: List<IosAiAlbumSuggestion>, val artists: List<IosAiArtistSuggestion>)

/** A fresh AI suggestions load: the suggestions, or why it failed ([error], shown when nothing is cached). */
data class IosAiSuggestionsResult(val suggestions: IosAiSuggestions?, val error: String?)

/**
 * A load that failed with nothing to show. Its message is the repository's
 * (the same text Android shows); Swift reads it with `pcLoadErrorMessage`.
 */
class IosLoadException(message: String) : Exception(message)

data class IosFriendRecent(val tracks: List<RecentTrack>, val hidesListening: Boolean?)

data class IosFollowProfileResult(val saved: Friend?, val message: String?)

/** A "Sync now": [error] is empty on success; [notices] are what Android lists after a sync (`FullSyncResult.notices`). */
data class IosSyncOutcome(val error: String, val notices: List<String>)
data class IosAnnouncement(
    val id: String,
    val title: String,
    val body: String?,
    val severity: String?,
    val ctaLabel: String?,
    val ctaUrl: String?,
)
/** [flipped]=true → switched to `new`; else the plan drifted on recompute and
 *  [summary] is the fresh one to re-show. */
data class IosMigrationAcceptResult(val flipped: Boolean, val summary: IosMigrationSummary)

private fun MigrationPlanSummary.toIosSummary(): IosMigrationSummary = IosMigrationSummary(
    changed = changed.map { pl ->
        IosMigrationPlaylist(
            pl.displayName,
            pl.providers.map { p ->
                IosMigrationProviderDiff(
                    p.providerId,
                    p.adds.map { IosMigrationTrack(it.artist, it.title) },
                    p.removes.map { IosMigrationTrack(it.artist, it.title) },
                )
            },
        )
    },
    protectedList = protectedList.map { IosMigrationProtected(it.displayName, it.reason) },
    noopCount = noopCount,
    totalAdds = totalAdds,
    totalRemoves = totalRemoves,
    hasRemoves = hasRemoves,
    hasChanges = hasChanges,
    errorCount = errorCount,
    cycles = cycles,
)

/** The Search screen's state for Swift ([com.parachord.shared.search.SearchState], artists flattened). */
data class IosSearchState(
    val query: String,
    val localTracks: List<Track>,
    val localAlbums: List<Album>,
    val artists: List<IosArtistResult>,
    val remoteTracks: List<TrackSearchResult>,
    val remoteAlbums: List<AlbumSearchResult>,
    /** Covers found for rows without one, keyed by `SearchSession.trackArtKey` / `albumArtKey` / `artistArtKey`. */
    val art: Map<String, String>,
    val isSearching: Boolean,
    val hasSearched: Boolean,
)

/** Flat artist result for the #233 search screen (MetadataService cascade →
 *  name + image + MBID; the nested ArtistInfo bio/tags/similar aren't needed). */
data class IosArtistResult(
    val name: String,
    val imageUrl: String?,
    val mbid: String?,
)

/**
 * Flat Swift-friendly playlist track. Metadata-only (no resolver /
 * streaming IDs) — these come from ListenBrainz playlists and need the
 * resolver pipeline before they're playable.
 */
data class IosPlaylistTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String?,
    val albumArt: String?,
    val durationMs: Long?,
)

/** The shared weekly header as Swift's [IosWeeklyHeader]. */
internal fun com.parachord.shared.recommendations.WeeklyHeader.toIos(): IosWeeklyHeader {
    val kind = com.parachord.shared.recommendations.weeklyKindLabel(contextType)
    return IosWeeklyHeader(
        id = id,
        title = title,
        weekLabel = weekLabel,
        kind = kind,
        contextType = contextType,
        headline = com.parachord.shared.recommendations.weeklyHeadline(kind, dateLabel),
        blurb = blurb,
    )
}

/**
 * A weekly playlist's header for Swift. The blurb is `blurb`, not
 * `description`: a Kotlin `description` reads back as ObjC's
 * `NSObject.description` in Swift.
 */
data class IosWeeklyHeader(
    val id: String,
    val title: String,
    val weekLabel: String,
    /** "Weekly Jam" | "Weekly Exploration". */
    val kind: String,
    /**
     * `weekly-jam` | `weekly-exploration`: what the playlist plays under when the route
     * didn't say (a link opens it by id alone), so Jump back in can offer it (#977).
     */
    val contextType: String,
    /** "Weekly Jam · Jun 15, 2026", or the kind alone with no date. */
    val headline: String,
    val blurb: String,
)

/**
 * Bridges a Kotlin [Flow] to a Swift callback. Swift can't `collect` a
 * suspend Flow directly, so this launches the collection on a coroutine
 * scope and forwards each emission to `onEach`. Returns a [Cancellable]
 * the Swift side stores and calls in `onDisappear` / deinit to stop the
 * collection.
 *
 * The flow's element type erases to `Any?` across the ObjC bridge
 * (generics aren't preserved), so the Swift `onEach` closure receives
 * `Any?` and casts to the concrete type. Flow is covariant, so any
 * `Flow<T>` is assignable to the `Flow<Any?>` parameter.
 */
class FlowWatcher(private val scope: CoroutineScope) {

    fun watch(flow: Flow<Any?>, onEach: (Any?) -> Unit): Cancellable {
        val job = scope.launch {
            flow.collect { value -> onEach(value) }
        }
        return Cancellable { job.cancel() }
    }

    /**
     * [watch], plus [onDone] once the flow ends — completed or failed, but not
     * cancelled. The curated repos' flows end after one pass (cache, then
     * fresh), so this tells Swift when a load has finished and a later visit
     * may start another one (`RevalidatingWatch`).
     */
    fun watchUntilDone(flow: Flow<Any?>, onEach: (Any?) -> Unit, onDone: () -> Unit): Cancellable {
        val job = scope.launch {
            try {
                flow.collect { value -> onEach(value) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("FlowWatcher", "watched flow failed: ${e.message}")
            }
            onDone()
        }
        return Cancellable { job.cancel() }
    }
}

/** Opaque cancellation handle for a [FlowWatcher.watch] subscription. */
class Cancellable(private val onCancel: () -> Unit) {
    fun cancel() = onCancel()
}

/** What a playlist chat card's tap does, flattened for Swift: `kind` is open, offerSave or unavailable. */
data class IosChatPlaylistTap(val kind: String, val playlistId: String?, val message: String?)

/** Whether this is a debug build of the Shared framework (Xcode's Debug configuration builds one). */
@OptIn(kotlin.experimental.ExperimentalNativeApi::class)
internal fun iosDebugBinary(): Boolean = kotlin.native.Platform.isDebugBinary

/** The three plug-in switch lists (#707): an id is listed while its switch is off. */
data class IosPluginSwitchLists(
    val playbackOff: List<String>,
    val metadataOff: List<String>,
    val recommendationsOff: List<String>,
    /** "Show my library in the Collection" off (`library_off_resolvers`, #872). */
    val libraryOff: List<String> = emptyList(),
    /** "Allow offline downloads" off (`offline_off_resolvers`). */
    val offlineOff: List<String> = emptyList(),
)

/** A plugin sheet's switches and account buttons ([IosContainer.pluginSheet], #707). */
data class IosPluginSheet(
    val enableLabel: String,
    val enableHint: String,
    /** "Enable X" for a music plug-in (shared `enableSwitchState`): signed out, off and locked. */
    val enable: com.parachord.shared.plugin.PluginSwitchState,
    /** The account and keys come before Enable (shared `accountFirst`). */
    val accountFirst: Boolean,
    val playbackLabel: String,
    val playback: com.parachord.shared.plugin.PluginSwitchState,
    val metadataLabel: String,
    val metadata: com.parachord.shared.plugin.PluginSwitchState,
    val recommendationsLabel: String,
    val recommendations: com.parachord.shared.plugin.PluginSwitchState,
    /** "Show my library in the Collection" (#872): shown for a plug-in with `capabilities.library`. */
    val libraryLabel: String,
    val library: com.parachord.shared.plugin.PluginSwitchState,
    /** "Allow offline downloads": shown for a music plug-in with `capabilities.offline`. */
    val offlineLabel: String,
    val offline: com.parachord.shared.plugin.PluginSwitchState,
    val hasStatus: Boolean,
    val canSignIn: Boolean,
    val canSignOut: Boolean,
    /**
     * The Playlists section shows (#872, shared `showsPluginPlaylists`) once
     * the plug-in is also configured: it declares `capabilities.playlists` and
     * reads on.
     */
    val playlistsWhenConfigured: Boolean = false,
    /** The sheet's "Playback quality" line (shared `PlaybackQualityLine`): who sets it; null for none. */
    val qualityTitle: String? = null,
    val qualityDetail: String? = null,
)

/** A server's playlists for its sheet ([IosContainer.pluginPlaylists], #872). */
data class IosPluginPlaylists(val failed: Boolean, val rows: List<IosPluginPlaylistRow>)

/** One playlist: its title, its "12 tracks" hint (null when unknown), its link, whether it's imported. */
data class IosPluginPlaylistRow(val title: String, val hint: String?, val url: String, val imported: Boolean)

/** The import question for Swift (#689, shared `PlaylistImportQuestion`); no options means a plain confirmation. */
data class IosImportQuestion(
    val title: String,
    /** Not `description`: Swift would read NSObject's. */
    val blurb: String,
    val confirmLabel: String,
    val cancelLabel: String,
    val options: List<IosImportOption>,
)

data class IosImportOption(val keepsUpdated: Boolean, val label: String, val hint: String)

/** A link import's outcome: the playlist, or [failure] in words. */
data class IosImportOutcome(val playlistId: String?, val playlistName: String, val trackCount: Int, val failure: String?)

/**
 * The playlist page's Auto-update control (#898), the shared [com.parachord.shared.playlist.PlaylistLinkPage]
 * for Swift: the line under the header, the button's label and description, and its menu.
 */
class IosPlaylistLinkPage(private val page: com.parachord.shared.playlist.PlaylistLinkPage) {
    val line: String get() = page.line
    val keptUpdated: Boolean get() = page.on
    val hint: String get() = page.description
    val menuHeading: String get() = page.menuHeading
    fun buttonLabel(busy: Boolean): String = page.buttonLabel(busy)
    fun menu(busy: Boolean): List<IosAutoUpdateItem> = page.menu(busy).map {
        IosAutoUpdateItem(
            label = it.label,
            actionId = it.action.name,
            isSwitch = it.switchOn != null,
            switchOn = it.switchOn == true,
            enabled = it.enabled,
        )
    }
}

/** One Auto-update menu item: the "Keep updated from its link" switch, or Refresh now. */
data class IosAutoUpdateItem(
    val label: String,
    val actionId: String,
    val isSwitch: Boolean,
    val switchOn: Boolean,
    val enabled: Boolean,
)

/** A recommended playlist's save (#865, shared `ServicePlaylistSave`): `outcome` is SAVED, ALREADY, BUSY, FAILED or NO_LINK. */
data class IosServicePlaylistSave(
    val outcome: String,
    val message: String?,
    val playlistId: String?,
    val openLabel: String?,
    val openLink: String?,
)

/** Last.fm's and ListenBrainz's settings lines (#718): null while each works. */
data class IosScrobblerStatus(
    val lastFmLine: String?,
    /** Session invalid and the key works: offer Sign in again, hide "Last.fm connected". */
    val lastFmOffersSignIn: Boolean,
    val listenBrainzLine: String?,
)

/** One choice of Settings → CarPlay's tile setting (shared `CarSettingsCopy`). */
data class IosCarHomeTileChoice(val key: String, val label: String, val detail: String)
