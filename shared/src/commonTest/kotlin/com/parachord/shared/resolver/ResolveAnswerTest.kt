package com.parachord.shared.resolver

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * [pickResolveAnswer]: which track, if any, a plug-in's `resolve` answer is
 * (mobile #719, desktop parachord#1258 step 1, desktop's
 * `tests/resolver/resolve-answer.test.js`).
 *
 * A plug-in is moving from returning one track to returning its service's
 * results as an unfiltered list, so both shapes arrive on the same call. Every
 * `.axe` resolve goes through this one function.
 */
class ResolveAnswerTest {

    private fun json(artist: String, title: String, album: String? = null, extra: String = ""): String =
        """{"artist":"$artist","title":"$title"""" +
            (album?.let { ""","album":"$it"""" } ?: "") + extra + "}"

    private fun artistOf(chosen: String?): String? =
        chosen?.let { Json.parseToJsonElement(it).jsonObject["artist"]?.jsonPrimitive?.contentOrNull }

    // ── A list: the app picks ───────────────────────────────────────────

    @Test fun aListIsRankedNotTakenInOrder() {
        val studio = json("Katatonia", "Leaders", "The Great Cold Distance")
        val live = json("Katatonia", "Leaders", "Live Consternation")
        val answer = "[${json("Someone", "Leaders")},$live,$studio]"
        assertEquals(studio, pickResolveAnswer(answer, "Leaders", "Katatonia", "The Great Cold Distance"))
    }

    @Test fun aWrongArtistAboveTheRightOneStillFindsIt() {
        // The behaviour that drove the whole change: a plug-in's own filtering
        // is being removed, so the right track can rank below a wrong one.
        val right = json("Tundra 212", "Clover")
        val answer = "[${json("Other Artist", "Clover")},${json("Other Artist", "Clover (Live)")},$right]"
        assertEquals(right, pickResolveAnswer(answer, "Clover", "Tundra 212"))
    }

    @Test fun thePluginOrderBreaksTies() {
        // Both recordings are the requested names on albums the scorer can't
        // separate; the plug-in's own relevance order decides.
        val first = json("Katatonia", "Leaders", "Album X")
        val second = json("Katatonia", "Leaders", "Album Y")
        assertEquals(first, pickResolveAnswer("[$first,$second]", "Leaders", "Katatonia", "Unknown"))
        assertEquals(second, pickResolveAnswer("[$second,$first]", "Leaders", "Katatonia", "Unknown"))
    }

    @Test fun aListHoldingNothingThatIsTheTrackIsAMiss() {
        assertNull(pickResolveAnswer("[${json("Someone", "Leaders")}]", "Leaders", "Katatonia"))
        assertNull(pickResolveAnswer("[]", "Leaders", "Katatonia"))
    }

    @Test fun aMalformedEntryIsSkippedNotFatal() {
        val right = json("Katatonia", "Leaders")
        assertNull(pickResolveAnswer("[\"a track name\",42,null]", "Leaders", "Katatonia"))
        assertEquals(right, pickResolveAnswer("[\"a track name\",42,$right]", "Leaders", "Katatonia"))
    }

    @Test fun idsAServiceSuppliesDecideBeforeTheNamesDo() {
        // A self-hosted rip tagged "Various Artists / Track 1" is the requested
        // recording when its ISRC or recording MBID agrees.
        val rip = """{"artist":"Various Artists","title":"Track 1","isrc":"USRC17607839"}"""
        val studio = json("Katatonia", "Leaders", "The Great Cold Distance")
        assertEquals(rip, pickResolveAnswer("[$studio,$rip]", "Leaders", "Katatonia", null, "usrc17607839"))
        val byMbid = """{"artist":"Katatonia","title":"Leaders (Live)","recordingMbid":"abc-123"}"""
        assertEquals(byMbid, pickResolveAnswer("[$studio,$byMbid]", "Leaders", "Katatonia", null, null, "abc-123"))
    }

    @Test fun noArtistOrTitleAskedForIsAMiss() {
        // Nothing to rank by: an answer the app can't check is not a track.
        val list = "[${json("Katatonia", "Leaders")}]"
        assertNull(pickResolveAnswer(list, "", "Katatonia"))
        assertNull(pickResolveAnswer(list, "Leaders", null))
    }

    // ── One object: the plug-in picked ──────────────────────────────────

    @Test fun aSingleTrackIsUsedAsItIs() {
        // `capabilities.resolvePicks` plug-ins (SoundCloud's own upload rule)
        // pick themselves, and their answer is not second-guessed: the
        // coordinator still re-scores it and applies the floor.
        val single = json("Katatonia", "Leaders", "Live Consternation")
        assertEquals(single, pickResolveAnswer(single, "Leaders", "Katatonia", "The Great Cold Distance"))
        val odd = json("Someone", "Leaders")
        assertEquals(odd, pickResolveAnswer(odd, "Leaders", "Katatonia"))
    }

    @Test fun aSingleTrackAndAOneItemListAnswerTheSame() {
        val single = json("Katatonia", "Leaders", "The Great Cold Distance")
        assertEquals(single, pickResolveAnswer("[${single}]", "Leaders", "Katatonia", "The Great Cold Distance"))
    }

    // ── Nothing at all ──────────────────────────────────────────────────

    @Test fun nothingIsAMissNeverAThrow() {
        assertNull(pickResolveAnswer(null, "Leaders", "Katatonia"))
        assertNull(pickResolveAnswer("", "Leaders", "Katatonia"))
        assertNull(pickResolveAnswer("null", "Leaders", "Katatonia"))
        assertNull(pickResolveAnswer("not json at all", "Leaders", "Katatonia"))
        assertNull(pickResolveAnswer("\"a track name\"", "Leaders", "Katatonia"))
        assertNull(pickResolveAnswer("42", "Leaders", "Katatonia"))
    }

    @Test fun theChosenJSONKeepsTheFieldsTheRuntimeReads() {
        // The caller extracts the id and URL from the chosen candidate exactly
        // as it does from a single object today.
        val withId = """{"artist":"Katatonia","title":"Leaders","album":"The Great Cold Distance","subsonicId":"42"}"""
        val chosen = pickResolveAnswer("[$withId]", "Leaders", "Katatonia", "The Great Cold Distance")
        val obj = chosen?.let { Json.parseToJsonElement(it) as JsonObject }
        assertEquals("42", (obj?.get("subsonicId") as? JsonPrimitive)?.contentOrNull)
        assertEquals("The Great Cold Distance", (obj?.get("album") as? JsonPrimitive)?.contentOrNull)
        assertEquals(4, obj?.size)
    }

    @Test fun anUnreadableSingleAnswerIsAParseMiss() {
        // `assertSame` documents that no re-serialization happens on the
        // single-object path: the plug-in's own JSON is what the caller parses.
        val single = json("Katatonia", "Leaders")
        assertSame(single, pickResolveAnswer(single, "Leaders", "Katatonia"))
    }
}
