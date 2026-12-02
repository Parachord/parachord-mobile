package com.parachord.android.playback

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.parachord.android.data.db.entity.TrackEntity

/**
 * The Car App Library's immersive-audio extra (`androidx.car.app.mediaextensions.
 * MetadataExtras.KEY_IMMERSIVE_AUDIO`, a long set to
 * `METADATA_VALUE_ATTRIBUTE_PRESENT`, 1). We don't ship that library, so the
 * key is spelled here. It tells the car this track is immersive audio, so it
 * should leave out sound effects that would interfere ("Indicate audio format",
 * Android for Cars).
 */
const val KEY_IMMERSIVE_AUDIO = "androidx.car.app.mediaextensions.KEY_IMMERSIVE_AUDIO"
private const val METADATA_VALUE_ATTRIBUTE_PRESENT = 1L

/**
 * The Car App Library's linked-media extra (`MetadataExtras.KEY_SUBTITLE_LINK_MEDIA_ID`):
 * a browse id that Android Auto and Android Automotive open when the driver taps
 * Now Playing's subtitle, the artist line. Spelled here, like [KEY_IMMERSIVE_AUDIO],
 * since we don't ship that library.
 */
const val KEY_SUBTITLE_LINK_MEDIA_ID = "androidx.car.app.mediaextensions.KEY_SUBTITLE_LINK_MEDIA_ID"

internal fun immersiveAudioExtras(): android.os.Bundle =
    android.os.Bundle().apply { putLong(KEY_IMMERSIVE_AUDIO, METADATA_VALUE_ATTRIBUTE_PRESENT) }

/**
 * The standard media-browse content-style hints (`MediaDescriptionCompat`'s
 * `EXTRA_BROWSABLE_HINT` and values). AAOS's Media Center draws a folder's
 * children from these: a value of 2 is a grid of covers, 4 a grid of round
 * icons. We spell them here because we depend on Media3, which carries them as
 * plain `MediaMetadata` extras; the car reads them off the legacy description.
 */
private const val KEY_CONTENT_STYLE_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
private const val KEY_CONTENT_STYLE_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
private const val CONTENT_STYLE_GRID_ITEM_HINT_VALUE = 2
private const val CONTENT_STYLE_CATEGORY_GRID_ITEM_HINT_VALUE = 4

/**
 * The browse hints for [layout], empty for a list.
 *
 * Both hints are set on purpose: a car picks the browsable one for a folder of
 * folders (Albums) and the playable one for a folder of cards that play (For You),
 * so setting only the browsable hint leaves For You as a list.
 */
internal fun carLayoutHints(layout: com.parachord.shared.car.CarItemLayout): Map<String, Int> {
    val hint = when (layout) {
        com.parachord.shared.car.CarItemLayout.LIST -> return emptyMap()
        com.parachord.shared.car.CarItemLayout.GRID -> CONTENT_STYLE_GRID_ITEM_HINT_VALUE
        com.parachord.shared.car.CarItemLayout.ICON_GRID -> CONTENT_STYLE_CATEGORY_GRID_ITEM_HINT_VALUE
    }
    return mapOf(
        KEY_CONTENT_STYLE_BROWSABLE_HINT to hint,
        KEY_CONTENT_STYLE_PLAYABLE_HINT to hint,
    )
}

/**
 * Per-item hints: the section an item sits under (`CONTENT_STYLE_GROUP_TITLE_HINT`,
 * Media Center and Android Auto draw a header for each run of one title) and how
 * this one item is drawn (`CONTENT_STYLE_SINGLE_ITEM_HINT`), so an artist page can
 * list its tracks and show its albums as covers.
 */
private const val KEY_CONTENT_STYLE_GROUP_TITLE_HINT = "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT"
private const val KEY_CONTENT_STYLE_SINGLE_ITEM_HINT = "android.media.browse.CONTENT_STYLE_SINGLE_ITEM_HINT"
private const val CONTENT_STYLE_LIST_ITEM_HINT_VALUE = 1

internal fun carItemHints(
    group: String?,
    itemLayout: com.parachord.shared.car.CarItemLayout?,
): Map<String, Any> = buildMap {
    group?.takeIf { it.isNotBlank() }?.let { put(KEY_CONTENT_STYLE_GROUP_TITLE_HINT, it) }
    itemLayout?.let {
        put(
            KEY_CONTENT_STYLE_SINGLE_ITEM_HINT,
            when (it) {
                com.parachord.shared.car.CarItemLayout.LIST -> CONTENT_STYLE_LIST_ITEM_HINT_VALUE
                com.parachord.shared.car.CarItemLayout.GRID -> CONTENT_STYLE_GRID_ITEM_HINT_VALUE
                com.parachord.shared.car.CarItemLayout.ICON_GRID -> CONTENT_STYLE_CATEGORY_GRID_ITEM_HINT_VALUE
            },
        )
    }
}

/** [carLayoutHints] as the extras a `MediaItem` carries to the car. */
internal fun carLayoutExtras(
    layout: com.parachord.shared.car.CarItemLayout,
    group: String? = null,
    itemLayout: com.parachord.shared.car.CarItemLayout? = null,
): android.os.Bundle =
    android.os.Bundle().apply {
        carLayoutHints(layout).forEach { (key, value) -> putInt(key, value) }
        carItemHints(group, itemLayout).forEach { (key, value) ->
            when (value) {
                is Int -> putInt(key, value)
                is String -> putString(key, value)
            }
        }
    }

/**
 * Build a `MediaItem` from a [TrackEntity]. [immersive] marks the playing
 * track as immersive audio for the car (a Dolby Atmos mix, [KEY_IMMERSIVE_AUDIO]).
 *
 * Includes Android Auto browse-tree flags
 * (`MediaMetadata.MEDIA_TYPE_MUSIC` + `isPlayable=true` + `isBrowsable=false`)
 * required for Auto to render the synthetic-queue rows as tappable tracks.
 * The same `MediaItem` shape is used for ExoPlayer-side playback — the
 * flags are pure metadata and don't affect ExoPlayer's playback pipeline.
 *
 * - `mediaId` is the bare [TrackEntity.id] — matches the existing scheme
 *   that `PlaybackController.playFromQueue()` lookups expect.
 * - `artworkUri` is set only when [TrackEntity.artworkUrl] is non-blank, mapped
 *   through [artworkUriMapper] (in production, [MediaArtworkProvider.uriFor]
 *   produces a local `content://` URI for AAOS / Android Auto renderers).
 */
fun TrackEntity.toAutoMediaItem(
    immersive: Boolean = false,
    /** The browse id the artist line opens ([com.parachord.shared.car.carArtistLink]); the playing item only. */
    artistLink: String? = null,
    /**
     * Now Playing's subtitle when it says more than the artist ("22-20s ·
     * Playing from Spotify", [com.parachord.shared.car.carNowPlayingSubtitle]);
     * the playing item only.
     */
    subtitle: String? = null,
    artworkData: ByteArray? = null,
    artworkUriMapper: (String) -> Uri? = { Uri.parse(it) },
): MediaItem {
    val builder = MediaMetadata.Builder()
        .setTitle(title)
        .setSubtitle(subtitle ?: artist)
        .setArtist(artist)
        .setAlbumTitle(album)
        .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
        .setIsPlayable(true)
        .setIsBrowsable(false)
    artworkUrl?.takeIf { it.isNotBlank() }?.let { artworkUriMapper(it) }?.let { builder.setArtworkUri(it) }
    // Embedded artwork bytes populate METADATA_KEY_ALBUM_ART for controllers
    // that read the compat bitmap directly (Bluetooth AVRCP, legacy clients);
    // AAOS's car-media-common (Templates Host + CarLauncher) reads the local
    // content:// artworkUri supplied by MediaArtworkProvider instead.
    artworkData?.let { builder.setArtworkData(it) }
    if (immersive || artistLink != null) {
        builder.setExtras(
            (if (immersive) immersiveAudioExtras() else android.os.Bundle()).apply {
                artistLink?.let { putString(KEY_SUBTITLE_LINK_MEDIA_ID, it) }
            },
        )
    }
    return MediaItem.Builder()
        .setMediaId(id)
        .setUri(sourceUrl ?: "")
        .setMediaMetadata(builder.build())
        .build()
}

/**
 * The cover Android Auto shows for a queued [track]: its own, else the art its
 * resolved sources carry ([trackArtwork] is `TrackResolverCache.trackArtwork`),
 * as the phone's track rows do. The playing track uses
 * [PlaybackState.effectiveArtwork], which puts the streaming service's cover
 * first. Null leaves the car's placeholder.
 */
internal fun carArtworkFor(track: TrackEntity, trackArtwork: Map<String, String>): String? =
    track.artworkUrl?.takeIf { it.isNotBlank() }
        ?: trackArtwork[com.parachord.android.resolver.trackKey(track.title, track.artist)]

/**
 * A car browse row's text. Media3 turns a [MediaItem] into the legacy description Android
 * Auto and the AAOS Media Center draw by taking the title, then the artist, album, … in
 * `MediaMetadataCompat`'s preferred order; it reads `subtitle` only when a display title is
 * set. So a row's second line (a friend's service, "2 tracks" under Play recent listens) is
 * also set as the artist, for every kind of row, or the car shows the title alone.
 */
internal fun MediaMetadata.Builder.setCarRowText(item: com.parachord.shared.car.CarItem): MediaMetadata.Builder {
    setTitle(item.title)
    item.subtitle?.let { setSubtitle(it); setArtist(it) }
    item.description?.let { setDescription(it) }
    return this
}

/**
 * Whether a row of this kind shows its own picture (a cover, a photo, a friend's avatar);
 * otherwise only its placeholder. A Play or Shuffle row ([ACTION]) is drawn as a button.
 */
internal fun carRowShowsOwnArtwork(kind: com.parachord.shared.car.CarItemKind): Boolean =
    kind != com.parachord.shared.car.CarItemKind.ACTION

/** The `ic_car_art_*` drawable for a shared placeholder. */
internal fun carArtDrawable(art: com.parachord.shared.car.CarArt): String = when (art) {
    com.parachord.shared.car.CarArt.MUSIC -> "ic_car_art_music"
    com.parachord.shared.car.CarArt.ARTIST -> "ic_car_art_artist"
    com.parachord.shared.car.CarArt.PLAYLIST -> "ic_car_art_playlist"
    com.parachord.shared.car.CarArt.PLAY -> "ic_car_art_play"
    com.parachord.shared.car.CarArt.SHUFFLE -> "ic_car_art_shuffle"
    com.parachord.shared.car.CarArt.RADIO -> "ic_car_art_radio"
    com.parachord.shared.car.CarArt.LOVED -> "ic_car_art_loved"
}

/**
 * A shared car browse row as the Media3 item `PlaybackService` serves: its text
 * ([setCarRowText]), its own picture through [artworkUri] (the service's
 * `autoArtworkUri`: [MediaArtworkProvider] or a mosaic through its FileProvider) for
 * every row but a Play or Shuffle row ([carRowShowsOwnArtwork]), a root tab's icon,
 * else desktop's placeholder on a square, the media type, and the layout hints.
 */
internal fun carItemMediaItem(
    item: com.parachord.shared.car.CarItem,
    packageName: String,
    artworkUri: (String?) -> Uri?,
): MediaItem {
    val builder = MediaMetadata.Builder().setCarRowText(item)
    if (carRowShowsOwnArtwork(item.kind)) artworkUri(item.artworkUrl)?.let { builder.setArtworkUri(it) }
    when (item.kind) {
        com.parachord.shared.car.CarItemKind.FOLDER -> builder.setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS)
        com.parachord.shared.car.CarItemKind.ALBUM -> builder.setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS)
        com.parachord.shared.car.CarItemKind.ARTIST -> builder.setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS)
        com.parachord.shared.car.CarItemKind.ACTION -> builder.setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
        com.parachord.shared.car.CarItemKind.RECOMMENDATION, com.parachord.shared.car.CarItemKind.TRACK -> {
            item.album?.let { builder.setAlbumTitle(it) }
            builder.setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
        }
        com.parachord.shared.car.CarItemKind.PLAYLIST -> builder.setMediaType(MediaMetadata.MEDIA_TYPE_PLAYLIST)
    }
    // A root tab: desktop's icon, as a vector the car tints (android.resource).
    com.parachord.shared.car.carTabIcon(item.id)?.let { tab ->
        val name = when (tab) {
            com.parachord.shared.car.CarTabIcon.HOME -> "ic_auto_tab_home"
            com.parachord.shared.car.CarTabIcon.RECOMMENDATIONS -> "ic_auto_tab_recommendations"
            com.parachord.shared.car.CarTabIcon.COLLECTION -> "ic_auto_tab_collection"
            com.parachord.shared.car.CarTabIcon.PLAYLISTS -> "ic_auto_tab_playlists"
        }
        builder.setArtworkUri(Uri.parse("android.resource://$packageName/drawable/$name"))
    }
    // No cover we can serve (none, or a URL the provider won't take):
    // desktop's icon on a square, so nothing is a blank tile and a Play
    // or Shuffle row reads as a button. A cover that fails to load
    // falls back to the same placeholder inside the provider.
    val placeholder = com.parachord.shared.car.carPlaceholderArt(item)?.let { carArtDrawable(it) }
    if (builder.build().artworkUri == null && placeholder != null) {
        MediaArtworkProvider.uriFor(packageName, MediaArtworkProvider.placeholderUrl(placeholder))
            ?.let { builder.setArtworkUri(it) }
    } else if (placeholder != null) {
        item.artworkUrl?.let { MediaArtworkProvider.setFallback(it, placeholder) }
    }
    // How the car should draw this folder's children (grids for albums
    // and artists), carried as the standard browse content-style hint.
    val layoutExtras = carLayoutExtras(item.layout, item.group, item.itemLayout)
    if (!layoutExtras.isEmpty) builder.setExtras(layoutExtras)
    val md = builder
        .setIsBrowsable(item.isBrowsable)
        .setIsPlayable(item.isPlayable)
        .build()
    return MediaItem.Builder().setMediaId(item.id).setMediaMetadata(md).build()
}
