package com.parachord.android.car

import android.content.ComponentName
import android.content.pm.PackageManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Test

class CarLauncherRestoreTest {

    private val alias = CarLauncherRestore.launcherAlias("com.parachord.android")

    @Test
    fun `the alias is package-relative so a debug install addresses its own`() {
        // Robolectric stubs ComponentName's fields, so the class name is the unit.
        assertEquals(
            "com.parachord.android.debug.ui.MainActivity",
            CarLauncherRestore.launcherAliasClassName("com.parachord.android.debug"),
        )
        assertEquals(
            "com.parachord.android.ui.MainActivity",
            CarLauncherRestore.launcherAliasClassName("com.parachord.android"),
        )
    }

    @Test
    fun `an alias the old CAL swap disabled is enabled again`() {
        val pm = mockk<PackageManager>(relaxed = true)
        every { pm.getComponentEnabledSetting(alias) } returns PackageManager.COMPONENT_ENABLED_STATE_DISABLED

        CarLauncherRestore.restore(pm, alias)

        verify {
            pm.setComponentEnabledSetting(
                alias,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
    }

    @Test
    fun `a default or enabled alias is left alone`() {
        for (state in listOf(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.COMPONENT_ENABLED_STATE_ENABLED)) {
            val pm = mockk<PackageManager>(relaxed = true)
            every { pm.getComponentEnabledSetting(alias) } returns state

            CarLauncherRestore.restore(pm, alias)

            verify(exactly = 0) { pm.setComponentEnabledSetting(any(), any(), any()) }
        }
    }

    @Test
    fun `an absent alias in automotiveRelease does not throw`() {
        val pm = mockk<PackageManager>(relaxed = true)
        every { pm.getComponentEnabledSetting(alias) } returns PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        every {
            pm.setComponentEnabledSetting(
                alias,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP,
            )
        } throws IllegalArgumentException("Component class com.parachord.android.ui.MainActivity does not exist")

        CarLauncherRestore.restore(pm, alias)
    }
}
