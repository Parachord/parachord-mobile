package com.parachord.android.car

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import android.os.Bundle
import android.util.Log
import com.parachord.android.playback.PlaybackService
import com.parachord.android.ui.ParachordActivity

/**
 * Where the launcher icon goes.
 *
 * On a car the driver wants the car UI, not Parachord's own screens: the car's
 * Media Center draws the shared `CarBrowse` tree (For You, Albums, Artists,
 * Playlists) and its own Now Playing. So the icon hands straight over to Media
 * Center and this activity finishes, leaving nothing on the back stack.
 *
 * Parachord's own settings/setup stay reachable the documented way: Media
 * Center's gear fires `ACTION_APPLICATION_PREFERENCES`, which `ParachordActivity`
 * already answers (and which AAOS only allows while parked, since it declares no
 * `distractionOptimized`).
 *
 * Off a car this is just the phone's launcher entry: straight to
 * [ParachordActivity], exactly as the alias pointed before.
 */
class CarLaunchActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val automotive = packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)
        val target = carLaunchTarget(automotive, packageName, mediaCenterAvailable())
        try {
            startActivity(target.toIntent(this))
        } catch (e: Exception) {
            // The only failure this can see is a refusal to start (the cross-package
            // start itself is asynchronous). On a car the app is the fallback too:
            // AAOS then blocks it while driving, which is its own rule, not a dead end
            // we can fix from here — but the driver at least knows where to go.
            Log.w(TAG, "car launch target failed (${target::class.simpleName}): ${e.message}")
            if (automotive) {
                Toast.makeText(
                    this,
                    com.parachord.shared.car.CarMessages.OPEN_PARACHORD_ON_PHONE,
                    Toast.LENGTH_LONG,
                ).show()
            }
            startActivity(Intent(this, ParachordActivity::class.java))
        }
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        finish()
    }

    /**
     * Media Center is *installed and enabled* — an explicit component makes the
     * action irrelevant to `resolveActivity`, so this cannot prove the car's build
     * honours `MEDIA_TEMPLATE`; a build that ignores the action simply stays on its
     * own screen, which is still the car UI.
     */
    private fun mediaCenterAvailable(): Boolean {
        val intent = Intent(CAR_MEDIA_TEMPLATE_ACTION).setComponent(CarLaunchTarget.mediaCenterComponent)
        return try {
            packageManager.resolveActivity(intent, 0) != null
        } catch (_: Exception) {
            false
        }
    }

    private companion object {
        const val TAG = "CarLaunch"
    }
}

/** The car's own media UI, and the intent action that routes it to one app. */
internal const val CAR_MEDIA_TEMPLATE_ACTION = "android.car.intent.action.MEDIA_TEMPLATE"

/** Which activity the launcher entry should end up at. */
internal sealed class CarLaunchTarget {
    /** The car's Media Center, showing this app's browse tree. */
    data class MediaCenter(val browserServiceComponent: String) : CarLaunchTarget()

    /** Parachord's own app (a phone, or a car with no Media Center). */
    object App : CarLaunchTarget()

    /**
     * `NEW_TASK` on both: the trampoline is its own task (`taskAffinity=""`), so
     * Media Center must land in *its* task and the app in *its* own — otherwise the
     * car UI (another package) would run inside the launcher's Parachord task.
     */
    fun toIntent(context: Context): Intent = (
        when (this) {
            is MediaCenter -> Intent(CAR_MEDIA_TEMPLATE_ACTION)
                .setComponent(mediaCenterComponent)
                .putExtra(EXTRA_MEDIA_COMPONENT, browserServiceComponent)
            App -> Intent(context, ParachordActivity::class.java)
        }
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    companion object {
        const val EXTRA_MEDIA_COMPONENT = "android.car.intent.extra.MEDIA_COMPONENT"

        /**
         * Flattened as a constant so a unit test can assert it without building a
         * `ComponentName`, which returns null fields under the app's
         * `isReturnDefaultValues` test option.
         */
        const val MEDIA_CENTER_COMPONENT = "${CarHostInfo.MEDIA_CENTER_PACKAGE}/${CarHostInfo.MEDIA_CENTER_PACKAGE}.MediaDispatcherActivity"

        val mediaCenterComponent: ComponentName
            get() = ComponentName.unflattenFromString(MEDIA_CENTER_COMPONENT)!!
    }
}

/**
 * The launcher entry's destination: Media Center on a car that has it, otherwise
 * the app. Pure, so the decision is tested rather than inferred from a device.
 */
internal fun carLaunchTarget(automotive: Boolean, packageName: String, hasMediaCenter: Boolean): CarLaunchTarget =
    if (automotive && hasMediaCenter) {
        CarLaunchTarget.MediaCenter("$packageName/${PlaybackService::class.java.name}")
    } else {
        CarLaunchTarget.App
    }
