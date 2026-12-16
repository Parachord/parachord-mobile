package com.parachord.android.playback

import android.net.Uri
import androidx.annotation.DrawableRes
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.parachord.android.R
import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.shared.car.CarAudioFormat
import com.parachord.shared.car.CarNowPlayingFormat
import com.parachord.shared.car.carNowPlayingFormatFor

/**
 * The Car App Library's immersive-audio extra (`androidx.car.app.mediaextensions.
 * MetadataExtras.KEY_IMMERSIVE_AUDIO`, a long set to
 * `METADATA_VALUE_ATTRIBUTE_PRESENT`, 1). We don't ship that library, so the
 * key is spelled here. Set for Dolby Atmos (and other immersive audio) — never
 * for non-immersive Dolby Audio — so the car leaves out sound effects that
 * would interfere ("Indicate audio format", Android for Cars).
 */
const val KEY_IMMERSIVE_AUDIO = "androidx.car.app.mediaextensions.KEY_IMMERSIVE_AUDIO"
internal const val METADATA_VALUE_ATTRIBUTE_PRESENT = 1L

/**
 * The Car App Library's content-format attribution extras
 * (`androidx.car.app.mediaextensions.MetadataExtras`): local URI strings
 * pointing to tintable vector drawables rendered on AAOS / Android Auto Now
 * Playing views (`ContentFormatView`). Stored as [String] (not [Uri]) so
 * Media3's `LegacyConversions.convertToMediaMetadataCompat` forwards them to
 * legacy car controllers.
 */
const val KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI =
    "androidx.car.app.mediaextensions.KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI"
const val KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI =
    "androidx.car.app.mediaextensions.KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI"

internal const val DEFAULT_CAR_PACKAGE_NAME = "com.parachord.android"

/**
 * The Car App Library's linked-media extra (`MetadataExtras.KEY_SUBTITLE_LINK_MEDIA_ID`):
 * a browse id that Android Auto and Android Automotive open when the driver taps
 * Now Playing's subtitle, the artist line. Spelled here, like [KEY_IMMERSIVE_AUDIO],
 * since we don't ship that library.
 */
const val KEY_SUBTITLE_LINK_MEDIA_ID = "androidx.car.app.mediaextensions.KEY_SUBTITLE_LINK_MEDIA_ID"

/**
 * Map a shared [CarNowPlayingFormat] / [CarAudioFormat] icon name to its
 * compiled Android vector drawable id, validating known icon names at compile
 * time (`res/raw/keep.xml` protects every drawable from `isShrinkResources = true`
 * in release and `automotiveRelease` builds).
 */
@DrawableRes
internal fun carAudioFormatDrawableRes(iconName: String): Int? = when (iconName) {
    CarAudioFormat.ICON_SPATIAL_AUDIO_LARGE -> R.drawable.ic_car_spatial_audio_large
    CarAudioFormat.ICON_SPATIAL_AUDIO_SMALL -> R.drawable.ic_car_spatial_audio_small
    CarAudioFormat.ICON_QUALITY_HD_LARGE -> R.drawable.ic_car_fmt_quality_hd
    CarAudioFormat.ICON_QUALITY_HD_SMALL -> R.drawable.ic_car_fmt_small_hd
    CarAudioFormat.ICON_QUALITY_SD_LARGE -> R.drawable.ic_car_fmt_quality_sd
    CarAudioFormat.ICON_QUALITY_SD_SMALL -> R.drawable.ic_car_fmt_small_sd
    CarAudioFormat.ICON_QUALITY_LD_LARGE -> R.drawable.ic_car_fmt_quality_ld
    CarAudioFormat.ICON_QUALITY_LD_SMALL -> R.drawable.ic_car_fmt_small_ld

    "ic_auto_source_amazonmusic" -> R.drawable.ic_auto_source_amazonmusic
    "ic_auto_source_applemusic" -> R.drawable.ic_auto_source_applemusic
    "ic_auto_source_bandcamp" -> R.drawable.ic_auto_source_bandcamp
    "ic_auto_source_localfiles" -> R.drawable.ic_auto_source_localfiles
    "ic_auto_source_plex" -> R.drawable.ic_auto_source_plex
    "ic_auto_source_soundcloud" -> R.drawable.ic_auto_source_soundcloud
    "ic_auto_source_spotify" -> R.drawable.ic_auto_source_spotify
    "ic_auto_source_subsonic" -> R.drawable.ic_auto_source_subsonic
    "ic_auto_source_youtube" -> R.drawable.ic_auto_source_youtube

    "ic_car_fmt_amazonmusic" -> R.drawable.ic_car_fmt_amazonmusic
    "ic_car_fmt_amazonmusic_atmos" -> R.drawable.ic_car_fmt_amazonmusic_atmos
    "ic_car_fmt_amazonmusic_spatial" -> R.drawable.ic_car_fmt_amazonmusic_spatial
    "ic_car_fmt_amazonmusic_hd" -> R.drawable.ic_car_fmt_amazonmusic_hd
    "ic_car_fmt_amazonmusic_sd" -> R.drawable.ic_car_fmt_amazonmusic_sd
    "ic_car_fmt_amazonmusic_ld" -> R.drawable.ic_car_fmt_amazonmusic_ld

    "ic_car_fmt_applemusic" -> R.drawable.ic_car_fmt_applemusic
    "ic_car_fmt_bandcamp" -> R.drawable.ic_car_fmt_bandcamp

    "ic_car_fmt_localfiles" -> R.drawable.ic_car_fmt_localfiles
    "ic_car_fmt_localfiles_atmos" -> R.drawable.ic_car_fmt_localfiles_atmos
    "ic_car_fmt_localfiles_spatial" -> R.drawable.ic_car_fmt_localfiles_spatial
    "ic_car_fmt_localfiles_hd" -> R.drawable.ic_car_fmt_localfiles_hd
    "ic_car_fmt_localfiles_sd" -> R.drawable.ic_car_fmt_localfiles_sd
    "ic_car_fmt_localfiles_ld" -> R.drawable.ic_car_fmt_localfiles_ld

    "ic_car_fmt_plex" -> R.drawable.ic_car_fmt_plex
    "ic_car_fmt_plex_atmos" -> R.drawable.ic_car_fmt_plex_atmos
    "ic_car_fmt_plex_spatial" -> R.drawable.ic_car_fmt_plex_spatial
    "ic_car_fmt_plex_hd" -> R.drawable.ic_car_fmt_plex_hd
    "ic_car_fmt_plex_sd" -> R.drawable.ic_car_fmt_plex_sd
    "ic_car_fmt_plex_ld" -> R.drawable.ic_car_fmt_plex_ld

    "ic_car_fmt_soundcloud" -> R.drawable.ic_car_fmt_soundcloud
    "ic_car_fmt_spotify" -> R.drawable.ic_car_fmt_spotify

    "ic_car_fmt_subsonic" -> R.drawable.ic_car_fmt_subsonic
    "ic_car_fmt_subsonic_atmos" -> R.drawable.ic_car_fmt_subsonic_atmos
    "ic_car_fmt_subsonic_spatial" -> R.drawable.ic_car_fmt_subsonic_spatial
    "ic_car_fmt_subsonic_hd" -> R.drawable.ic_car_fmt_subsonic_hd
    "ic_car_fmt_subsonic_sd" -> R.drawable.ic_car_fmt_subsonic_sd
    "ic_car_fmt_subsonic_ld" -> R.drawable.ic_car_fmt_subsonic_ld

    "ic_car_fmt_youtube" -> R.drawable.ic_car_fmt_youtube
    else -> null
}

/**
 * Local `android.resource://` URI string for a [CarNowPlayingFormat] vector
 * drawable (`android.resource://<packageName>/drawable/<iconName>`, matching the
 * `android.resource://<pkg>/drawable/<name>` format used by car tab icons and
 * recommended by Android for Cars). Validates [iconName] against
 * [carAudioFormatDrawableRes]; `res/raw/keep.xml` protects the drawables under
 * `isShrinkResources = true`.
 */
internal fun carAudioFormatIconUri(packageName: String, iconName: String): String? {
    if (carAudioFormatDrawableRes(iconName) == null) return null
    return "android.resource://$packageName/drawable/$iconName"
}

/**
 * Build the car Now Playing format-attribution extras for [format]:
 * - [KEY_IMMERSIVE_AUDIO] = `1L` only when [CarNowPlayingFormat.isImmersive] is true
 *   (Dolby Atmos E-AC-3 JOC / AC-4 and MPEG-H; omitted for Dolby Audio and stereo);
 * - [KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI] as a `String` URI when present;
 * - [KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI] as a `String` URI when present.
 */
internal fun audioFormatExtras(
    format: CarNowPlayingFormat,
    packageName: String = DEFAULT_CAR_PACKAGE_NAME,
): android.os.Bundle =
    android.os.Bundle().apply {
        if (format.isImmersive) {
            putLong(KEY_IMMERSIVE_AUDIO, METADATA_VALUE_ATTRIBUTE_PRESENT)
        }
        format.largeIconName?.let { carAudioFormatIconUri(packageName, it) }?.let {
            putString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI, it)
        }
        format.smallIconName?.let { carAudioFormatIconUri(packageName, it) }?.let {
            putString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI, it)
        }
    }

internal fun audioFormatExtras(
    format: CarAudioFormat,
    packageName: String = DEFAULT_CAR_PACKAGE_NAME,
): android.os.Bundle = audioFormatExtras(carNowPlayingFormatFor(resolver = null, audioFormat = format), packageName)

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
 * Build a `MediaItem` from a [TrackEntity]. [audioFormat] attaches Now Playing
 * format attribution extras for the car ([KEY_IMMERSIVE_AUDIO],
 * [KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI], and
 * [KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI] for spatial/immersive formats
 * such as [CarAudioFormat.DOLBY_ATMOS] and [CarAudioFormat.IMMERSIVE_OTHER]),
 * on the currently playing item only.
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
    audioFormat: CarAudioFormat = CarAudioFormat.NONE,
    carFormat: CarNowPlayingFormat = carNowPlayingFormatFor(resolver = null, audioFormat = audioFormat),
    packageName: String = DEFAULT_CAR_PACKAGE_NAME,
    /** The browse id the artist line opens ([com.parachord.shared.car.carArtistLink]); the playing item only. */
    artistLink: String? = null,
    /**
     * Now Playing's subtitle ("22-20s", or "22-20s · Playing from CustomPlugin"
     * when no source icon is shown in `ContentFormatView`,
     * [com.parachord.shared.car.carNowPlayingSubtitle]); the playing item only.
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
    if (carFormat.hasAttribution || artistLink != null) {
        builder.setExtras(
            (if (carFormat.hasAttribution) audioFormatExtras(carFormat, packageName) else android.os.Bundle()).apply {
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
    item.detailLine?.let { setDescription(it) }
    return this
}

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
 * every row but a Play or Shuffle row (shared [com.parachord.shared.car.carRowShowsOwnArtwork]), a root tab's icon,
 * else desktop's placeholder on a square, the media type, and the layout hints.
 */
internal fun carItemMediaItem(
    item: com.parachord.shared.car.CarItem,
    packageName: String,
    artworkUri: (String?) -> Uri?,
): MediaItem {
    val builder = MediaMetadata.Builder().setCarRowText(item)
    if (com.parachord.shared.car.carRowShowsOwnArtwork(item.kind)) artworkUri(item.artworkUrl)?.let { builder.setArtworkUri(it) }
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
