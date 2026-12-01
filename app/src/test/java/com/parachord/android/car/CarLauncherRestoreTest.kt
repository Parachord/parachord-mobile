package com.parachord.android.car

import android.content.ComponentName
import android.content.pm.PackageManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test

class CarLauncherRestoreTest {

    private val alias = ComponentName("com.parachord.android", CarLauncherRestore.PHONE_LAUNCHER_ALIAS)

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
}
