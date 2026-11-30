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

    // ── One object: the plug-in picked, and that is only a candidate ─────

    @Test fun aSingleTrackGetsTheSameCheck() {
        // A plug-in that picked does not thereby get its answer trusted:
        // `resolvePicks` means "choose among your own results", never "whatever
        // you return plays" (parachord#1730, settled with desktop).
        val right = json("Katatonia", "Leaders", "Live Consternation")
        assertEquals(right, pickResolveAnswer(right, "Leaders", "Katatonia", "The Great Cold Distance"))
        // A wrong artist is refused, single answer or not.
        assertNull(pickResolveAnswer(json("Someone", "Leaders"), "Leaders", "Katatonia"))
        // A fan upload credited to the uploader is not the artist's track — the
        // case desktop's reviewer wanted refused.
        assertNull(
            pickResolveAnswer(
                json("some_uploader", "Breezy"), "Breezy", "Erykah Badu, The Alchemist",
            ),
        )
    }

    @Test fun aSingleTrackAndAOneItemListAnswerTheSame() {
        val single = json("Katatonia", "Leaders", "The Great Cold Distance")
        assertEquals(pickResolveAnswer(single, "Leaders", "Katatonia", "The Great Cold Distance"),
            pickResolveAnswer("[${single}]", "Leaders", "Katatonia", "The Great Cold Distance"))
        // Including when the answer is a miss.
        val wrong = json("Someone", "Leaders")
        assertEquals(pickResolveAnswer(wrong, "Leaders", "Katatonia"), pickResolveAnswer("[${wrong}]", "Leaders", "Katatonia"))
    }

    @Test fun aJointCreditIsTheSameArtistHoweverItIsJoined() {
        // Desktop's vectors: the joint row wins over the solo one that
        // containment accepts and that used to rank above it.
        val solo = json("Erykah Badu", "Breezy")
        val joint = json("Erykah Badu, The Alchemist", "Breezy")
        for (asked in listOf("Erykah Badu and The Alchemist", "Erykah Badu & The Alchemist")) {
            assertEquals(joint, pickResolveAnswer("[$solo,$joint]", "Breezy", asked))
            assertEquals(joint, pickResolveAnswer("[$joint,$solo]", "Breezy", asked))
        }
        // A different collaboration is not the one asked for.
        val otherJoint = json("Erykah Badu & Madlib", "Breezy")
        assertEquals(solo, pickResolveAnswer("[$solo,$otherJoint]", "Breezy", "Erykah Badu and The Alchemist"))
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

    @Test fun aSingleAnswersFieldsSurviveTheTrip() {
        // The chosen candidate is re-serialized, so the caller parses the same
        // fields whatever the answer's shape was.
        val single = """{"artist":"Katatonia","title":"Leaders","subsonicId":"42"}"""
        val obj = pickResolveAnswer(single, "Leaders", "Katatonia")
            ?.let { Json.parseToJsonElement(it) as JsonObject }
        assertEquals("42", (obj?.get("subsonicId") as? JsonPrimitive)?.contentOrNull)
        assertEquals(3, obj?.size)
    }
}
