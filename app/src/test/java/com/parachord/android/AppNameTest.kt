package com.parachord.android

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Guards that the Android `debug` build displays as "Parachord Debug" (distinct
 * from the release "Parachord" app when installed side-by-side via
 * `applicationIdSuffix = ".debug"`), while `src/main` stays "Parachord" for
 * release and automotiveRelease builds.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AppNameTest {

    private fun readAppName(file: File): String? {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val strings = doc.getElementsByTagName("string")
        return (0 until strings.length)
            .map { strings.item(it) }
            .firstOrNull { it.attributes.getNamedItem("name")?.nodeValue == "app_name" }
            ?.textContent
    }

    @Test
    fun `main strings keep release name and debug variant overrides it`() {
        assertEquals("Parachord", readAppName(File("src/main/res/values/strings.xml")))
        assertEquals("Parachord Debug", readAppName(File("src/debug/res/values/strings.xml")))

        val expected = if (BuildConfig.DEBUG) "Parachord Debug" else "Parachord"
        assertEquals(expected, RuntimeEnvironment.getApplication().getString(R.string.app_name))
    }
}
