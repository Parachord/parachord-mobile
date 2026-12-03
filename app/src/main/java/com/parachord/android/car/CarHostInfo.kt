package com.parachord.android.car

import android.content.Context
import android.content.pm.PackageManager

/**
 * What this device's car environment offers, reported in Settings › About.
 *
 * Parachord's car UI is the system's own Media Center, drawing the browse tree
 * the app's `MediaLibraryService` serves (shared `CarBrowse`). It ships no
 * driving-time UI of its own, so there is no "car mode" to report — what is
 * worth reporting is the two things that decide what a car *could* draw:
 *
 * - **Media Center** (`com.android.car.media`), which draws the tree.
 * - **A Car App Library templates host** (`android.software.car.templates_host.media`).
 *   Parachord used to drive its car UI through it; templated media apps are
 *   still beta-only on Play, so it is reported and not used.
 *
 * The templates host's negotiated Car App API level would be the most useful
 * number here (a production Volvo EX90 negotiates 6, while `MediaPlaybackTemplate`
 * needs 8), but it is only readable from inside a Car App Library session, which
 * this app no longer starts. The host app's version is the observable proxy, so
 * that is what is shown.
 */
data class CarHostInfo(
    val isCar: Boolean,
    val mediaCenter: String?,
    val templatesHost: String?,
) {
    companion object {
        /** Where a car build's templates host lives, Google's and AOSP's. */
        private val TEMPLATES_HOST_PACKAGES = listOf(
            "com.google.android.apps.automotive.templates.host",
            "com.android.car.templates.host",
        )

        /** Media Center, the car's own media UI. Also the trampoline's launch target. */
        internal const val MEDIA_CENTER_PACKAGE = "com.android.car.media"

        fun of(context: Context): CarHostInfo {
            val pm = context.packageManager
            val isCar = pm.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)
            if (!isCar) return CarHostInfo(isCar = false, mediaCenter = null, templatesHost = null)
            return CarHostInfo(
                isCar = true,
                // Reported whatever the package visibility answer: a car without
                // a readable Media Center still draws its own UI.
                mediaCenter = appVersionOf(pm, MEDIA_CENTER_PACKAGE),
                templatesHost = TEMPLATES_HOST_PACKAGES.firstNotNullOfOrNull { appVersionOf(pm, it) },
            )
        }

        private fun appVersionOf(pm: PackageManager, packageName: String): String? = try {
            pm.getPackageInfo(packageName, 0).versionName
        } catch (e: PackageManager.NameNotFoundException) {
            null
        } catch (e: Exception) {
            null
        }
    }
}
