package com.parachord.android.car

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * Puts back the launcher entry that the deleted CAL drive UI used to take away.
 *
 * Before #922 the app swapped its launcher entry for the Car App Library drive
 * app on any car with a templates host (`CarLauncherMode`): it disabled
 * `.ui.MainActivity` (the `<activity-alias>` over `.ui.ParachordActivity`) and
 * enabled `CarAppActivity`. That is a PackageManager setting, so it survives an
 * app update — and with CAL gone there is nothing left to open, which would
 * leave an upgraded car with no Parachord icon at all.
 *
 * Runs at process start and is idempotent: it only writes when the alias is
 * still in the disabled state the old code left it in. A fresh install never
 * matches, and no component state is written twice.
 *
 * The car's entry is now the trampoline into the car's own Media Center
 * ([CarLaunchActivity]); Parachord's own setup/settings/sign-in surface is reached
 * from Media Center's gear (PE-1: a driving-time media app's own activities may
 * only do that, and only while parked — `ParachordActivity` declares no
 * `distractionOptimized`, so AAOS refuses to start it while driving). Browsing and
 * playback live in Media Center, which draws the shared `CarBrowse` tree.
 */
object CarLauncherRestore {

    /**
     * The phone launcher entry. Built from the running package's name, so a debug
     * install (`…android.debug`) addresses its own alias — the component is
     * package-relative in the manifest.
     */
    internal fun launcherAliasClassName(packageName: String) = "$packageName.ui.MainActivity"

    internal fun launcherAlias(packageName: String) =
        ComponentName(packageName, launcherAliasClassName(packageName))

    fun apply(context: Context) {
        restore(context.packageManager, launcherAlias(context.packageName))
    }

    internal fun restore(pm: PackageManager, alias: ComponentName) {
        try {
            if (pm.getComponentEnabledSetting(alias) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) return
            pm.setComponentEnabledSetting(
                alias,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP,
            )
        } catch (_: IllegalArgumentException) {
            // automotiveRelease removes the .ui.MainActivity alias so Play's AAOS
            // bundle ships zero LAUNCHER entries; upgrading from a pre-#922 build
            // where the alias was disabled throws when toggling an absent component.
        }
    }
}
