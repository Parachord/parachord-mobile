package com.parachord.android.resolver

import com.parachord.shared.plugin.PluginManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The Android runtime reads the track its plug-in confirmed (#1007), and marks a buy-only one (#727). */
class AndroidResolverRuntimeConfirmTest {

    private val found = """{"title":"Clover","artist":"Tundra 212","bandcampUrl":"https://t.bandcamp.com/track/clover","bandcampTrackId":7}"""
    private val plugins = mockk<PluginManager>(relaxed = true) {
        every { widevinePlugin(any()) } returns null
        every { html5StreamPlugin(any()) } returns null
        coEvery { resolve(any(), any(), any(), any()) } returns """[{"title":"Other","artist":"Someone"},$found]"""
    }
    private val runtime = AndroidResolverRuntime(
        mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), Json { ignoreUnknownKeys = true; isLenient = true },
        mockk(relaxed = true), mockk(relaxed = true), plugins,
    )

    private fun resolve(title: String = "Clover") = runBlocking {
        runtime.resolveAxe("bandcamp", "q", title, "Tundra 212", null, null, null)
    }

    @Test fun `the pick alone is checked and the answer is used`() {
        coEvery { plugins.confirmSources(any(), any()) } returns """[{"streamable":false}]"""
        val source = resolve()!!
        assertEquals(false, source.streamable)
        assertEquals("7", source.bandcampTrackId)
        assertEquals("https://t.bandcamp.com/track/clover", source.url)
        coVerify(exactly = 1) { plugins.confirmSources("bandcamp", match { Json.parseToJsonElement(it) == Json.parseToJsonElement("[$found]") }) }
    }

    @Test fun `a check that fails or answers something unreadable keeps the found source`() {
        coEvery { plugins.confirmSources(any(), any()) } throws IllegalStateException("offline")
        assertNull(resolve()!!.streamable)
        coEvery { plugins.confirmSources(any(), any()) } returns """[{"title":{"x":1},"streamable":false}]"""
        assertEquals("Clover", resolve()!!.matchedTitle)
    }

    @Test fun `nothing matched means nothing is checked`() {
        assertNull(resolve(title = "Nothing Like It"))
        coVerify(exactly = 0) { plugins.confirmSources(any(), any()) }
    }
}
