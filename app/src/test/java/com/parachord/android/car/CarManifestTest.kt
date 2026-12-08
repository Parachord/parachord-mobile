package com.parachord.android.car

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Google Play refuses a bundle that declares the `android.hardware.type.automotive`
 * feature (even as optional) beside Android Auto's
 * `com.google.android.gms.car.application` metadata. The v0.9.14 phone upload
 * failed with a 403 for exactly that. Only the car bundle's overlay
 * (`src/automotiveRelease`) may declare the feature, and it drops Android
 * Auto's metadata.
 */
class CarManifestTest {

    private val main = File("src/main/AndroidManifest.xml")
    private val automotive = File("src/automotiveRelease/AndroidManifest.xml")

    /** The manifest without its XML comments, which mention both names. */
    private fun declarations(file: File): String =
        file.readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")

    @Test
    fun `the phone manifest never declares the automotive feature`() {
        val text = declarations(main)
        assertTrue(text.contains("com.google.android.gms.car.application"))
        assertFalse(text.contains("android.hardware.type.automotive"))
    }

    @Test
    fun `the car overlay requires the feature and removes Android Auto's metadata`() {
        val text = declarations(automotive)
        assertTrue(
            Regex(
                """android:name="android\.hardware\.type\.automotive"\s+android:required="true"""",
            ).containsMatchIn(text),
        )
        assertTrue(
            Regex(
                """android:name="com\.google\.android\.gms\.car\.application"\s+tools:node="remove"""",
            ).containsMatchIn(text),
        )
    }
}
