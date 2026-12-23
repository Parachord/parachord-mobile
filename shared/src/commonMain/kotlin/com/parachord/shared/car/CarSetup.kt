package com.parachord.shared.car

import com.parachord.shared.home.HomeSources
import com.parachord.shared.home.PlaybackLimit
import com.parachord.shared.home.serviceConnected
import com.parachord.shared.home.stepOnePlugins
import com.parachord.shared.model.Track
import com.parachord.shared.plugin.PluginManager.PluginInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Car browse parents that switch between the setup/sign-in error screen and
 * the normal browse tree when [needsCarSetup] flips.
 */
val carSetupParents: List<String> = listOf(
    CarIds.ROOT,
    CarIds.HOME,
    CarIds.RECOMMENDATIONS,
    CarIds.COLLECTION,
    CarIds.PLAYLISTS,
    CarIds.ARTISTS,
    CarIds.ALBUMS,
    CarIds.TRACKS,
    CarIds.FRIENDS,
)

/**
 * Car browse parents that show Collection Radio (hidden when the collection
 * has no tracks so the car never advertises a dead playable tile).
 */
val carRadioAvailabilityParents: List<String> = listOf(
    CarIds.HOME,
    CarIds.COLLECTION,
)

/**
 * Whether the car has nothing configured to play from: no tracks or playlists
 * in the library, no added local music folder, and no connected account-backed
 * music service. Returns false while [pluginsLoaded] is false so a cold launch
 * before plugin manifests load never flashes a false sign-in prompt.
 *
 * Free embed plugins (Bandcamp, SoundCloud) intentionally do not suppress this
 * check — matching Getting Started's `connectDone` rule in `HomeSession` — so
 * an unconfigured car install directs the user to Settings instead of serving
 * an empty browse tree with failing taps.
 */
fun needsCarSetup(
    pluginsLoaded: Boolean,
    plugins: List<PluginInfo>,
    accounts: Map<String, Boolean>,
    playbackResolvers: List<String>,
    playbackLimits: Map<String, PlaybackLimit> = emptyMap(),
    folderAdded: Boolean,
    hasCollection: Boolean,
    hasPlaylists: Boolean,
): Boolean {
    if (!pluginsLoaded) return false
    if (hasCollection || hasPlaylists || folderAdded) return false
    return !serviceConnected(
        services = stepOnePlugins(plugins).services,
        accounts = accounts,
        playbackResolvers = playbackResolvers,
        playbackLimits = playbackLimits,
    )
}

/** Reactive [needsCarSetup] signal over the shared [HomeSources]. */
fun carNeedsSetupFlow(sources: HomeSources): Flow<Boolean> = combine(
    combine(
        sources.plugins,
        sources.accounts,
        sources.playbackResolvers,
        sources.playbackLimits,
    ) { plugins, accounts, resolvers, limits ->
        CarPluginInputs(plugins, accounts, resolvers, limits)
    },
    combine(
        sources.folderAdded,
        sources.hasCollection,
        sources.playlists.map { it.isNotEmpty() }.distinctUntilChanged(),
    ) { folderAdded, hasCollection, hasPlaylists ->
        Triple(folderAdded, hasCollection, hasPlaylists)
    },
) { pluginInputs, (folderAdded, hasCollection, hasPlaylists) ->
    needsCarSetup(
        pluginsLoaded = pluginInputs.plugins.isNotEmpty(),
        plugins = pluginInputs.plugins,
        accounts = pluginInputs.accounts,
        playbackResolvers = pluginInputs.resolvers,
        playbackLimits = pluginInputs.limits,
        folderAdded = folderAdded,
        hasCollection = hasCollection,
        hasPlaylists = hasPlaylists,
    )
}.distinctUntilChanged()

private data class CarPluginInputs(
    val plugins: List<PluginInfo>,
    val accounts: Map<String, Boolean>,
    val resolvers: List<String>,
    val limits: Map<String, PlaybackLimit>,
)

/**
 * Whether a browse tap that resolved to no queue (`CarTap.Say` or `null`)
 * should stop and clear ExoPlayer's synchronous silence placeholder.
 * Only clears when this tap is still the latest request and nothing real is
 * currently loaded or starting.
 */
fun carFailedTapShouldClearPlaceholder(
    hasCurrentTrack: Boolean,
    isStartingPlay: Boolean,
    isCurrentGeneration: Boolean,
): Boolean = isCurrentGeneration && !hasCurrentTrack && !isStartingPlay

/**
 * Whether the car should publish the setup/sign-in error on the player state
 * (only when unconfigured, nothing is actively loaded, and no explicit
 * playback error is already shown).
 */
fun carShouldShowSetupError(
    needsSetup: Boolean,
    hasCurrentTrack: Boolean,
    hasPlaybackError: Boolean,
): Boolean = needsSetup && !hasCurrentTrack && !hasPlaybackError

/**
 * Whether `onGetChildren` should fail with `ERROR_SESSION_AUTHENTICATION_EXPIRED`
 * and the Settings resolution action. Skips recent-media lookups and never
 * clobbers active playback controls (e.g. Bandcamp/SoundCloud or phone playback).
 */
fun carShouldReturnSetupBrowseError(
    needsSetup: Boolean,
    hasCurrentTrack: Boolean,
    isRecent: Boolean,
): Boolean = needsSetup && !hasCurrentTrack && !isRecent

/**
 * Whether Collection Radio has at least one track from either the merged
 * collection (including server libraries like Subsonic/Plex) or saved DB rows.
 */
fun carRadioAvailableFlow(
    mergedSongs: Flow<List<Track>>,
    dbTracks: Flow<List<Track>>,
): Flow<Boolean> = combine(
    mergedSongs.map { it.isNotEmpty() }.distinctUntilChanged(),
    dbTracks.map { it.isNotEmpty() }.distinctUntilChanged(),
) { merged, db -> merged || db }.distinctUntilChanged()

/**
 * Whether a published car error should use the authentication/setup error code
 * and attach the Settings resolution action.
 */
fun carErrorUsesSetupResolution(
    needsSetup: Boolean,
    hasCurrentTrack: Boolean,
    message: String?,
): Boolean = needsSetup && !hasCurrentTrack && !message.isNullOrBlank()

/** Empty-list message shared by car surfaces that draw empty rows (CarPlay). */
fun carBrowseEmptyMessage(
    needsSetup: Boolean,
    defaultMessage: String = "Nothing here yet",
): String = if (needsSetup) CarMessages.SETUP_REQUIRED else defaultMessage
