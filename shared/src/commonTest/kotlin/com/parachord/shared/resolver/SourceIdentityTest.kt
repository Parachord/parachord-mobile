package com.parachord.shared.resolver

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceIdentityTest {
    private fun src(
        url: String = "",
        resolver: String = "subsonic",
        pluginTrackId: String? = null,
        noMatch: Boolean = false,
        matchedTitle: String? = null,
    ) = ResolvedSource(
        url = url, sourceType = "stream", resolver = resolver,
        pluginTrackId = pluginTrackId, noMatch = noMatch, matchedTitle = matchedTitle,
    )

    private fun found(id: String) = src(url = "subsonic:track:$id", pluginTrackId = id)
    private val miss = src(noMatch = true)

    @Test fun `plugin track id names the source`() = assertEquals("a", sourceIdentity(src(pluginTrackId = "a")))
    @Test fun `placeholder url names the source`() = assertEquals("b", sourceIdentity(src(url = "subsonic:track:b")))
    @Test fun `no match has no identity`() = assertEquals("", sourceIdentity(miss))
    @Test fun `null has no identity`() = assertEquals("", sourceIdentity(null))
    @Test fun `bandcamp id comes before the url`() =
        assertEquals("9", sourceIdentity(src(url = "https://x/y").copy(bandcampTrackId = "9")))
    @Test fun `title only falls back to the fields`() = assertEquals("T||", sourceIdentity(src(matchedTitle = "T")))
    @Test fun `nothing at all is empty`() = assertEquals("", sourceIdentity(src()))

    @Test fun `nothing saved is replaced by anything`() {
        assertTrue(replacesSavedSource(null, miss))
        assertTrue(replacesSavedSource(null, found("a")))
    }
    @Test fun `no update replaces nothing`() = assertFalse(replacesSavedSource(found("a"), null))
    @Test fun `no match never replaces a real source`() = assertFalse(replacesSavedSource(found("a"), miss))
    @Test fun `a real source replaces a saved no match`() = assertTrue(replacesSavedSource(miss, found("a")))
    @Test fun `the same id is no change`() = assertFalse(replacesSavedSource(found("a"), found("a")))
    @Test fun `a different id replaces`() = assertTrue(replacesSavedSource(found("a"), found("b")))

    @Test fun `recovered is null for the same id`() = assertNull(recoveredStreamSource(found("a"), found("a")))
    @Test fun `recovered is null for a no match`() = assertNull(recoveredStreamSource(found("a"), miss))
    @Test fun `recovered is null for no answer`() = assertNull(recoveredStreamSource(found("a"), null))
    @Test fun `recovered is the new source`() = assertEquals(found("b"), recoveredStreamSource(found("a"), found("b")))

    @Test fun `withReplacedSource replaces the matching resolver and keeps order`() {
        val other = src(url = "x:track:z", resolver = "other", pluginTrackId = "z")
        val out = withReplacedSource(listOf(other, found("a")), found("b"))
        assertEquals(listOf(other, found("b")), out)
    }
    @Test fun `withReplacedSource adds when absent`() {
        val other = src(url = "x:track:z", resolver = "other", pluginTrackId = "z")
        assertEquals(listOf(other, found("a")), withReplacedSource(listOf(other), found("a")))
    }
    @Test fun `withReplacedSource keeps a found source against no match`() {
        val list = listOf(found("a"))
        assertEquals(list, withReplacedSource(list, miss))
    }

    @Test fun `pluginTrackIdOf reads the id or the placeholder for that plugin`() {
        assertEquals("a", pluginTrackIdOf(src(pluginTrackId = "a"), "subsonic"))
        assertEquals("b", pluginTrackIdOf(src(url = "subsonic:track:b"), "subsonic"))
        assertNull(pluginTrackIdOf(src(url = "other:track:b"), "subsonic"))
        assertNull(pluginTrackIdOf(null, "subsonic"))
    }
}
