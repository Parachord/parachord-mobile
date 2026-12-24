package com.parachord.shared.car

import com.parachord.shared.model.Track
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Car browse parents that show Collection Radio (hidden when the collection
 * has no tracks so the car never advertises a dead playable tile).
 */
val carRadioAvailabilityParents: List<String> = listOf(
    CarIds.HOME,
    CarIds.COLLECTION,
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
