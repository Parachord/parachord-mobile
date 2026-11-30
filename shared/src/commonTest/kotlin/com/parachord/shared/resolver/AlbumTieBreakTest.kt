package com.parachord.shared.resolver

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The album breaks a tie in [selectBestMatch], never a gate — desktop's
 * `tests/chat/track-match.test.js` vectors (parachord#1258 step 1). Desktop's
 * parity doc (its `docs/architecture/android-parity.md`, not in this repo) holds
 * this matcher to `pickTrackMatch`'s ties for the same reason (mobile #719).
 *
 * Two recordings of one song can share artist AND title exactly — a studio cut
 * and a live album's copy of it, neither tagged "(Live)" — so both score 0.95,
 * the 0.60 floor can't catch it, and the plug-in's order decided: Katatonia's
 * "Leaders" played live from *Live Consternation* while *The Great Cold
 * Distance* sat on the same server.
 */
class AlbumTieBreakTest {

    private data class R(val artist: String, val title: String, val album: String? = null)

    private fun pick(
        results: List<R>,
        artist: String,
        title: String,
        album: String? = null,
    ): R? = selectBestMatch(
        results, title, artist,
        titleOf = { it.title },
        artistOf = { it.artist },
        targetAlbum = album,
        albumOf = { it.album },
    )

    private val studio = R("Katatonia", "Leaders", "The Great Cold Distance")
    private val live = R("Katatonia", "Leaders", "Live Consternation")

    @Test fun theRequestedAlbumWinsEvenWhenTheOtherRecordingIsListedFirst() {
        assertEquals(studio, pick(listOf(live, studio), "Katatonia", "Leaders", "The Great Cold Distance"))
        assertEquals(live, pick(listOf(studio, live), "Katatonia", "Leaders", "Live Consternation"))
    }

    @Test fun noAlbumAskedForIsNoOpinion() =
        assertEquals(live, pick(listOf(live, studio), "Katatonia", "Leaders"))

    @Test fun aLibraryThatTagsTheAlbumItsOwnWayStillResolves() {
        // A hit naming another album is never refused for that alone.
        val tagged = R("Katatonia", "Leaders", "Viva Emptiness")
        assertEquals(tagged, pick(listOf(tagged), "Katatonia", "Leaders", "The Great Cold Distance"))
        assertEquals(live, pick(listOf(live), "Katatonia", "Leaders", "Viva Emptiness"))
    }

    @Test fun aNearEqualAlbumRanksWithTheEqualOne() {
        // A library tags "Great Cold Distance" where the request says "The Great
        // Cold Distance". Ranked below an untagged copy, the correctly tagged one
        // would lose to an untagged rip — the one case "no album" must not win.
        val untagged = R("Katatonia", "Leaders")
        val tagged = R("Katatonia", "Leaders", "Great Cold Distance")
        assertEquals(tagged, pick(listOf(untagged, tagged), "Katatonia", "Leaders", "The Great Cold Distance"))
        assertEquals(tagged, pick(listOf(tagged, untagged), "Katatonia", "Leaders", "The Great Cold Distance"))
    }

    @Test fun aJointCreditIsTheSameArtistHoweverItIsJoined() {
        // The exact tier takes the credit as a set: a request for the joint
        // credit is the joint row, not the solo row containment accepts and that
        // used to rank above it (parachord#1258 step 1 review, desktop's vectors).
        val solo = R("Erykah Badu", "Breezy")
        val joint = R("Erykah Badu, The Alchemist", "Breezy")
        for (asked in listOf("Erykah Badu and The Alchemist", "Erykah Badu & The Alchemist", "Erykah Badu, The Alchemist")) {
            assertEquals(joint, pick(listOf(solo, joint), asked, "Breezy"))
            assertEquals(joint, pick(listOf(joint, solo), asked, "Breezy"))
        }
        // A different collaboration is not the one asked for.
        val otherJoint = R("Erykah Badu & Madlib", "Breezy")
        assertEquals(solo, pick(listOf(solo, otherJoint), "Erykah Badu and The Alchemist", "Breezy"))
        // And a solo request still gets the solo row.
        assertEquals(solo, pick(listOf(joint, solo), "Erykah Badu", "Breezy"))
    }

    @Test fun editionSuffixesAreNotADifferentAlbum() {
        val deluxe = R("Katatonia", "Leaders", "The Great Cold Distance (Deluxe Edition)")
        assertEquals(deluxe, pick(listOf(live, deluxe), "Katatonia", "Leaders", "The Great Cold Distance"))
    }

    @Test fun aHitWithNoAlbumSitsBetweenTheTwo() {
        val noAlbum = R("Katatonia", "Leaders")
        // After: a plug-in that omits the album must not beat a hit naming the
        // album asked for.
        assertEquals(studio, pick(listOf(noAlbum, studio), "Katatonia", "Leaders", "The Great Cold Distance"))
        // Before: still a candidate once nothing agrees.
        assertEquals(noAlbum, pick(listOf(live, noAlbum), "Katatonia", "Leaders", "The Great Cold Distance"))
    }

    @Test fun aSymbolOnlyAlbumIsComparedAsWritten() {
        // Same rule the album page folds a title with: "÷" folds to nothing, so
        // it is compared as written and its own deluxe edition still wins.
        val deluxe = R("Ed Sheeran", "Eraser", "÷ (Deluxe)")
        val other = R("Ed Sheeran", "Eraser", "Live at Wembley")
        assertEquals(deluxe, pick(listOf(other, deluxe), "Ed Sheeran", "Eraser", "÷"))
    }

    @Test fun theSamePreferenceInsideTheContainmentTiers() {
        // No version word on either side, or isOtherVersion would drop one and
        // the case would pass without the album mattering (desktop's fix to the
        // same test).
        val otherPart = R("Katatonia", "Leaders - Part 2", "Live Consternation")
        val wantedPart = R("Katatonia", "Leaders - Part 1", "The Great Cold Distance")
        assertEquals(
            wantedPart,
            pick(listOf(otherPart, wantedPart), "Katatonia", "Leaders", "The Great Cold Distance"),
        )
    }

    @Test fun identityBeatsTheAlbum() {
        // A matching ISRC or recording MBID is the same recording whatever the
        // names (and the album) say — the ids are checked before any name tier.
        val byIsrc = R("Katatonia", "Leaders", "Live Consternation")
        val other = R("Katatonia", "Leaders", "Other Album")
        val picked = selectBestMatch(
            listOf(other, byIsrc), "Leaders", "Katatonia",
            titleOf = { it.title },
            artistOf = { it.artist },
            targetMbid = null,
            targetIsrc = "USRC17607839",
            isrcOf = { if (it === byIsrc) "usrc17607839" else null },
            targetAlbum = "Other Album",
            albumOf = { it.album },
        )
        assertEquals(byIsrc, picked)
    }

    @Test fun aRecordingMbidDecidesWhateverCaseEitherSideTaggedItIn() {
        // Desktop's tier 1, and [scoreConfidence]'s identity tier: trimmed and
        // lower-cased on both sides, so a service that upper-cases its tag is
        // still the same recording (and never loses to the album).
        val tagged = R("Katatonia", "Leaders", "Live Consternation")
        val other = R("Katatonia", "Leaders", "Other Album")
        val picked = selectBestMatch(
            listOf(other, tagged), "Leaders", "Katatonia",
            titleOf = { it.title },
            artistOf = { it.artist },
            targetMbid = "ABC-123",
            mbidOf = { if (it === tagged) " abc-123 " else null },
            targetAlbum = "Other Album",
            albumOf = { it.album },
        )
        assertEquals(tagged, picked)
    }

    @Test fun anEmptyMbidIsNoId() {
        // A blank id on either side must not match itself and short-circuit the
        // name tiers.
        val first = R("Katatonia", "Leaders", "Live Consternation")
        val second = R("Katatonia", "Leaders", "The Great Cold Distance")
        val picked = selectBestMatch(
            listOf(first, second), "Leaders", "Katatonia",
            titleOf = { it.title },
            artistOf = { it.artist },
            targetMbid = "  ",
            mbidOf = { "  " },
            targetAlbum = "The Great Cold Distance",
            albumOf = { it.album },
        )
        assertEquals(second, picked)
    }

    @Test fun nothingMatchesStillReturnsNull() {
        assertNull(pick(listOf(live), "Someone Else", "Leaders", "The Great Cold Distance"))
        assertNull(pick(emptyList(), "Katatonia", "Leaders", "The Great Cold Distance"))
    }
}
