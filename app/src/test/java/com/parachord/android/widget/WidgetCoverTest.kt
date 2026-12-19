package com.parachord.android.widget

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The widget's cover comes from where the mini player's does, and one slow answer doesn't lose it. */
@OptIn(ExperimentalCoroutinesApi::class)
class WidgetCoverTest {
    private val asked = mutableListOf<String>()

    private suspend fun cover(answers: Map<String, List<String?>>, replacement: String? = null): String? {
        val left = answers.mapValues { it.value.toMutableList() }
        return widgetCover(
            "own",
            load = { u -> asked += u; left[u]?.let { if (it.isEmpty()) null else it.removeAt(0) } },
            replacement = { replacement },
        )
    }

    @Test
    fun `a cover that loads is asked for once`() = runTest {
        assertEquals("pic", cover(mapOf("own" to listOf("pic")), replacement = "other"))
        assertEquals(listOf("own"), asked)
    }

    @Test
    fun `a cover that fails is replaced as the mini player replaces it`() = runTest {
        assertEquals("found", cover(mapOf("other" to listOf("found")), replacement = "other"))
        assertEquals(listOf("own", "other"), asked)
        assertEquals(0, currentTime)
    }

    @Test
    fun `a slow cover is tried again`() = runTest {
        assertEquals("pic", cover(mapOf("own" to listOf(null, "pic"))))
        assertEquals(WIDGET_COVER_RETRY_MS.first(), currentTime)
    }

    @Test
    fun `a cover that never loads stops being asked for`() = runTest {
        assertNull(cover(emptyMap()))
        assertEquals(1 + WIDGET_COVER_RETRY_MS.size, asked.size)
    }
}
