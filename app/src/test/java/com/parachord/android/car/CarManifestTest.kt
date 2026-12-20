package com.parachord.android.car

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Guards the Google Play manifest rules that split the phone and Android
 * Automotive OS (`automotiveRelease`) bundles:
 * - Phone bundle must never declare `android.hardware.type.automotive` beside
 *   Android Auto's `com.google.android.gms.car.application` (Play 403 on v0.9.14).
 * - Car overlay requires `android.hardware.type.automotive`, declares
 *   `com.android.automotive`, removes Android Auto's metadata, and strips the
 *   `.ui.MainActivity` `LAUNCHER` alias so the car bundle has zero `LAUNCHER`
 *   activities (AAOS launches media apps via `MediaLibraryService`).
 * - `<application>` declares `android:appCategory="audio"`.
 */
class CarManifestTest {

    private val main = File("src/main/AndroidManifest.xml")
    private val automotive = File("src/automotiveRelease/AndroidManifest.xml")

    private fun parse(file: File): Document =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(file)

    private fun Document.elements(tag: String): List<Element> {
        val nodes = getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.androidAttr(name: String): String =
        getAttributeNS(ANDROID_NS, name)

    private fun Element.toolsAttr(name: String): String =
        getAttributeNS(TOOLS_NS, name)

    @Test
    fun `the phone manifest never declares the automotive feature`() {
        val doc = parse(main)
        assertTrue(
            doc.elements("meta-data").any {
                it.androidAttr("name") == "com.google.android.gms.car.application"
            },
        )
        assertFalse(
            doc.elements("uses-feature").any {
                it.androidAttr("name") == "android.hardware.type.automotive"
            },
        )
    }

    @Test
    fun `the main manifest declares android car as an optional uses-library`() {
        val doc = parse(main)
        assertTrue(
            "android.car must be declared with android:required=\"false\" so phones can still install the app",
            doc.elements("uses-library").any {
                it.androidAttr("name") == "android.car" &&
                    it.androidAttr("required") == "false"
            },
        )
    }

    @Test
    fun `the car overlay requires the feature and removes Android Auto's metadata`() {
        val doc = parse(automotive)
        assertTrue(
            doc.elements("uses-feature").any {
                it.androidAttr("name") == "android.hardware.type.automotive" &&
                    it.androidAttr("required") == "true"
            },
        )
        assertTrue(
            doc.elements("meta-data").any {
                it.androidAttr("name") == "com.google.android.gms.car.application" &&
                    it.toolsAttr("node") == "remove"
            },
        )
    }

    @Test
    fun `the app declares appCategory audio and the car overlay removes the only LAUNCHER entry`() {
        val mainDoc = parse(main)
        val carDoc = parse(automotive)

        val application = mainDoc.elements("application").single()
        assertEquals(
            "Android Automotive media apps must declare android:appCategory=\"audio\"",
            "audio",
            application.androidAttr("appCategory"),
        )

        // Every LAUNCHER category in src/main must live exclusively inside .ui.MainActivity's alias.
        val launcherCategories = mainDoc.elements("category").filter {
            it.androidAttr("name") == "android.intent.category.LAUNCHER"
        }
        assertEquals(
            "Expected exactly one LAUNCHER entry in src/main so removing .ui.MainActivity leaves zero in automotiveRelease",
            1,
            launcherCategories.size,
        )
        val launcherOwner = launcherCategories.single().parentNode?.parentNode as? Element
        assertEquals("activity-alias", launcherOwner?.tagName)
        assertEquals(".ui.MainActivity", launcherOwner?.androidAttr("name"))

        // automotiveRelease strips .ui.MainActivity so the car bundle has zero LAUNCHER activities.
        assertTrue(
            "automotiveRelease must remove the .ui.MainActivity launcher alias",
            carDoc.elements("activity-alias").any {
                it.androidAttr("name") == ".ui.MainActivity" &&
                    it.toolsAttr("node") == "remove"
            },
        )
    }

    @Test
    fun `no activity declares distractionOptimized`() {
        for (file in listOf(main, automotive)) {
            val doc = parse(file)
            assertFalse(
                "${file.path} must not declare distractionOptimized (PE-1 parked-only requirement)",
                doc.elements("meta-data").any {
                    it.androidAttr("name") == "distractionOptimized"
                },
            )
        }
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        const val TOOLS_NS = "http://schemas.android.com/tools"
    }
}
