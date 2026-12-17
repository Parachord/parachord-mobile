package com.parachord.android.widget

import android.content.ComponentName
import org.junit.Assert.assertEquals
import org.junit.Test

class WidgetIdsTest {

    // Android Automotive cars without app-widget support (the Android 13
    // automotive image, Play's AAOS review cars) return a null
    // AppWidgetManager. Reading widget ids must give none, not crash the app
    // at launch (Play rejected car bundle 1000290 for this).
    @Test
    fun `no AppWidgetManager means no widgets to update`() {
        val ids = installedWidgetIds(manager = null, component = ComponentName("com.parachord.android", "Widget"))
        assertEquals(0, ids.size)
    }
}
