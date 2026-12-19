package com.parachord.shared.ui.icons

/**
 * How a service's mark is drawn on its colour, a port of desktop's `ServiceMark`
 * (`src/renderer/components/service-mark.js`): its logo, else the Music icon, so a
 * plug-in with no logo is never an empty square (#952). Both apps draw from this.
 */
object ServiceMarkRules {
    /** The logo's share of the square (desktop's 22 of 36). */
    const val LOGO_SHARE = 22f / 36f

    /** A wide logo's share (Libre.fm's wordmark; desktop's 30 of 36). */
    const val WIDE_LOGO_SHARE = 30f / 36f

    /** The fallback icon's share. */
    const val FALLBACK_SHARE = 0.5f

    val FALLBACK_ICON = AppIcon.Music

    /** Whether the service has a logo: a vector one, or the bitmap each app bundles. */
    fun hasLogo(serviceId: String): Boolean =
        serviceId.lowercase() in ServiceLogos.BITMAPS || ServiceLogos.badgeOrLarge(serviceId) != null

    /** What to draw for a service without a bundled bitmap: its logo, else the fallback icon. */
    fun specOrFallback(serviceId: String): IconSpec =
        ServiceLogos.badgeOrLarge(serviceId) ?: FALLBACK_ICON.spec

    /** The mark's share of the square it's drawn on. */
    fun share(serviceId: String): Float {
        if (!hasLogo(serviceId)) return FALLBACK_SHARE
        if (serviceId.lowercase() in ServiceLogos.BITMAPS) return LOGO_SHARE
        val spec = specOrFallback(serviceId)
        return if (spec.height > 0f && spec.width / spec.height > 1.5f) WIDE_LOGO_SHARE else LOGO_SHARE
    }
}
