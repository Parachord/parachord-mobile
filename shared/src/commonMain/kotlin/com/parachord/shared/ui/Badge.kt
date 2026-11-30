package com.parachord.shared.ui

import com.parachord.shared.playback.resolverDisplayName

/**
 * The small status pill (desktop `badge.js`): a playlist's "Shared", the
 * services it syncs to, a friend's service. One per platform, Android
 * `ParachordBadge` and iOS `PCBadge`: 12 / 600 on a full pill that never
 * wraps, with a [BadgeTone]'s colours, or a service's colour: the pill tinted
 * with it at [SERVICE_TINT_ALPHA], a dot of it before the label and primary
 * text.
 */
object BadgeSpec {
    const val TEXT_SIZE = 12
    const val TEXT_WEIGHT = 600
    const val LINE_HEIGHT = 16
    const val PADDING_V = 2
    const val PADDING_H = 8
    /** Between the dot or icon and the label. */
    const val GAP = 4
    const val DOT_SIZE = 8
    const val ICON_SIZE = 12
    /** A service-coloured pill's fill (desktop's `color-mix(… 16%, transparent)`). */
    const val SERVICE_TINT_ALPHA = 0.16f
    /** The info tone's fill, `text-info` at 12%. */
    const val INFO_TINT_ALPHA = 0.12f
}

/**
 * A badge's colours when it has no service colour: neutral (`bg-secondary`,
 * secondary text), info (`text-info` on itself at 12%), accent
 * (`accent-surface`, the accent) and surface (the card's colour and shadow,
 * primary text: over a cover).
 */
enum class BadgeTone { NEUTRAL, INFO, ACCENT, SURFACE }

/**
 * A playlist's services on its page (#898's sync line, shared
 * [com.parachord.shared.playlist.PlaylistSyncLine]): the order its mirrors
 * show in, and each copy's page on its service.
 */
object PlaylistSyncBadges {
    /** The order a playlist's services show in; another service follows, by name. */
    val ORDER = listOf("spotify", "applemusic", "listenbrainz")

    /** [providerIds] in [ORDER], each once. */
    fun sorted(providerIds: Collection<String>): List<String> =
        providerIds.distinct()
            .sortedWith(compareBy<String>({ ORDER.indexOf(it).let { i -> if (i < 0) ORDER.size else i } }, { it }))

    /** The playlist's page on that service, or null when it has none to open. */
    fun pageUrl(providerId: String, externalId: String): String? = when (providerId) {
        "spotify" -> "https://open.spotify.com/playlist/$externalId"
        "listenbrainz" -> "https://listenbrainz.org/playlist/$externalId/"
        "applemusic" -> "https://music.apple.com/library/playlist/$externalId"
        else -> null
    }
}

/**
 * A release's type badge off the art (desktop's `.release-badge`, the album
 * page's type and the release list rows): capitals in the type's colour
 * ([DesignTokens.releaseTypeColor]) on a [TINT_ALPHA] tint of it, radius
 * [RADIUS]. One per platform: Android `ReleaseTypeBadge`, iOS `PCReleaseBadge`.
 * On the art it's [CardPill] instead. Desktop's text is 10 px; mobile's type
 * scale starts at 11.
 */
object ReleaseBadgeSpec {
    const val TEXT_SIZE = 11
    const val TEXT_WEIGHT = 600
    /** Desktop's `letter-spacing: 0.08em`. */
    const val LETTER_SPACING_EM = 0.08f
    const val PADDING_V = 3
    const val PADDING_H = 8
    const val RADIUS = 4
    /** Desktop's `color-mix(… 8%, transparent)`. */
    const val TINT_ALPHA = 0.08f

    /** The badge's words: "EP", else the type in capitals. */
    fun label(type: String): String = if (type.equals("ep", ignoreCase = true)) "EP" else type.uppercase()

    /**
     * Whether the album page shows the badge (desktop #1238): only Live, EP,
     * Single, Compilation and the like say what they are; "Album" isn't
     * worth a badge.
     */
    fun showsOnAlbumPage(type: String?): Boolean = !type.isNullOrBlank() && !type.equals("album", ignoreCase = true)
}
