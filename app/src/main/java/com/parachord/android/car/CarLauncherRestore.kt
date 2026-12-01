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
 * The car's entry is now the app's setup/settings/sign-in surface (PE-1: a
 * driving-time media app's own activities may only do that, and only while
 * parked — `ParachordActivity` declares no `distractionOptimized`, so AAOS
 * refuses to start it while driving). Browsing and playback live in the car's
 * own Media Center, which draws the shared `CarBrowse` tree.
 */
object CarLauncherRestore {

    internal const val PHONE_LAUNCHER_ALIAS = "com.parachord.android.ui.MainActivity"

    /** Old `CarAppActivity`, removed from the manifest with CAL; kept here so its state can be cleared. */
    internal const val OLD_CAR_APP_ACTIVITY = "androidx.car.app.activity.CarAppActivity"

    fun apply(context: Context) {
        val pm = context.packageManager
        restore(pm, ComponentName(context.packageName, PHONE_LAUNCHER_ALIAS))
    }

    internal fun restore(pm: PackageManager, alias: ComponentName) {
        if (pm.getComponentEnabledSetting(alias) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) return
        pm.setComponentEnabledSetting(alias, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
    }
}
