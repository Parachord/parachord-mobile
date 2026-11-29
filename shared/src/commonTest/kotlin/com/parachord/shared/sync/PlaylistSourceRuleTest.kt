package com.parachord.shared.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The playlist source rule (parachord#1707) over desktop's shared cases
 * ([PLAYLIST_SOURCE_RULE_CASES]), as desktop's `playlist-source-rule.test.js`
 * runs them. Add a case to desktop's fixture, then copy it here.
 */
class PlaylistSourceRuleTest {

    private val cases = Json.parseToJsonElement(PLAYLIST_SOURCE_RULE_CASES).jsonObject
    private fun group(name: String) = cases.getValue(name).jsonArray.map { it.jsonObject }
    private fun JsonObject.str(k: String) = this[k]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
    private fun JsonObject.name() = str("name")!!

    private fun candidate(o: JsonObject) = PlaylistSourceRule.Candidate(
        providerId = o.str("providerId")!!,
        externalId = o.str("externalId")!!,
        isOwnedByUser = o["isOwnedByUser"]?.jsonPrimitive?.booleanOrNull,
        rank = o["rank"]?.jsonPrimitive?.intOrNull,
        markedFrom = o["markedFrom"]?.takeIf { it !is JsonNull }?.jsonObject?.let {
            PlaylistSourceRule.MarkedFrom(it.str("providerId")!!, it.str("externalId"))
        },
    )

    private fun key(c: PlaylistSourceRule.Candidate) = "${c.providerId}:${c.externalId}"

    @Test fun markerLine() {
        for (c in group("markerLine")) {
            val s = c.getValue("source").jsonObject
            assertEquals(c.str("expect"), PlaylistSourceRule.markerLine(s.str("serviceName")!!, s.str("link")), c.name())
        }
        assertFailsWith<IllegalArgumentException> { PlaylistSourceRule.markerLine("", null) }
    }

    @Test fun parseMarker() {
        for (c in group("parseMarker")) {
            val expect = c["expect"]?.takeIf { it !is JsonNull }?.jsonObject
            val got = PlaylistSourceRule.parseMarker(c.str("description"))
            if (expect == null) {
                assertNull(got, c.name())
            } else {
                assertEquals(PlaylistSourceRule.Marker(expect.str("serviceName")!!, expect.str("link")), got, c.name())
            }
        }
    }

    @Test fun aLineItWroteReadsBackAsItself() {
        val line = PlaylistSourceRule.markerLine("Spotify", "https://open.spotify.com/playlist/abc")
        assertEquals(
            PlaylistSourceRule.Marker("Spotify", "https://open.spotify.com/playlist/abc"),
            PlaylistSourceRule.parseMarker(PlaylistSourceRule.withMarker("Songs.", line, 300)),
        )
    }

    @Test fun withMarker() {
        for (c in group("withMarker")) {
            val max = c["maxLength"]?.jsonPrimitive?.intOrNull
            val out = PlaylistSourceRule.withMarker(c.str("description"), c.str("marker")!!, max)
            assertEquals(c.str("expect"), out, c.name())
            if (max != null) assertTrue(out.length <= max, c.name())
        }
    }

    @Test fun withoutMarker() {
        for (c in group("withoutMarker")) {
            assertEquals(c.str("expect"), PlaylistSourceRule.withoutMarker(c.str("description")), c.name())
        }
    }

    @Test fun playlistNameKey() {
        for (c in group("playlistNameKey")) {
            assertEquals(c.str("expect"), PlaylistSourceRule.playlistNameKey(c.str("input")), c.name())
        }
    }

    @Test fun pickPlaylistSource() {
        for (c in group("pickPlaylistSource")) {
            val out = PlaylistSourceRule.pickPlaylistSource(c.getValue("candidates").jsonArray.map { candidate(it.jsonObject) })
            val expect: JsonElement? = c["expect"]?.takeIf { it !is JsonNull }
            if (expect == null) {
                assertNull(out, c.name())
                continue
            }
            val e = expect.jsonObject
            val list = { k: String -> e.getValue(k).jsonArray.map { it.jsonPrimitive.content } }
            assertEquals(e.str("source"), out?.source?.let(::key), c.name())
            assertEquals(list("copies"), out!!.copies.map(::key), c.name())
            assertEquals(list("others"), out.others.map(::key), c.name())
            assertEquals(e.str("reason"), out.reason.wire, c.name())
        }
    }

    @Test fun theAnswerDoesNotDependOnTheOrderThePlaylistsAreGivenIn() {
        for (c in group("pickPlaylistSource")) {
            val expect = c["expect"]?.takeIf { it !is JsonNull }?.jsonObject ?: continue
            val reversed = PlaylistSourceRule.pickPlaylistSource(
                c.getValue("candidates").jsonArray.map { candidate(it.jsonObject) }.reversed(),
            )
            assertEquals(expect.str("source"), reversed?.source?.let(::key), c.name())
        }
    }

    @Test fun theProvidersDeclareTheServiceOrder() {
        // Spotify 1, Apple Music 2, ListenBrainz 3 (desktop's playlistRules.sourceRank).
        assertEquals(1, SpotifySyncProvider.SOURCE_RANK)
        assertEquals(2, AppleMusicSyncProvider.SOURCE_RANK)
        assertEquals(3, ListenBrainzSyncProvider.SOURCE_RANK)
    }
}
