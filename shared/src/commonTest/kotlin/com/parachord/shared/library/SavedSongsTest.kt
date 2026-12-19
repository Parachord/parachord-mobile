package com.parachord.shared.library

import com.parachord.shared.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Desktop's `same-song-saved.test.js` (parachord#1240), in mobile's units and row shape (#1013). */
class SavedSongsTest {

    private val codeA = "USABC1700001"
    private val codeB = "USABC1700002"

    private fun song(title: String, album: String?, seconds: Int?, isrc: String? = null, id: String = "playing") =
        Track(id = id, title = title, artist = "FIDLAR", album = album, duration = seconds?.let { it * 1000L }, isrc = isrc)

    private fun same(a: Track, b: Track): Boolean {
        val answer = SavedSongs.sameRecording(a, b)
        assertEquals(answer, SavedSongs.sameRecording(b, a), "the order doesn't matter")
        return answer
    }

    // ── sameRecording ────────────────────────────────────────────────

    @Test
    fun theSameLengthWithNoCodesIsTheSame() {
        assertTrue(same(song("Drone", "Too", 180), song("Drone", "Drone", 180)))
        assertTrue(same(song("Drone", "Too", 180), song("Drone", "Drone - Single", 183)))
    }

    @Test
    fun anotherLengthIsAnotherVersion() {
        assertFalse(same(song("Drone", "Too", 257), song("Drone", "Drone", 222)))
        assertFalse(same(song("Drone", "Too", 180), song("Drone", "Drone", 184)))
    }

    @Test
    fun aSharedIsrcIsTheSameAndAnotherOneIsNotEvenAtTheSameLength() {
        assertTrue(same(song("Drone", "Too", 180, codeA), song("Drone", "Drone", 180, codeA)))
        assertFalse(same(song("Drone", "Too", 180, codeA), song("Drone", "Drone", 180, codeB)), "a clean edit")
        assertTrue(same(song("Drone", "Too", null, " ${codeA.lowercase()} "), song("Drone", "Drone", 180, codeA)))
    }

    @Test
    fun aSharedIsrcLosesToLengthsThatDisagree() {
        // Apple Music lacked the 215 s version, so its row carries the album cut's code.
        assertFalse(same(song("Drone", "Too", 407, codeA), song("Drone", "Early EP", 215, codeA)))
    }

    @Test
    fun aMalformedCodeIsNoCode() {
        assertTrue(same(song("Drone", "Too", 180, "nope"), song("Drone", "Drone", 180, codeA)))
    }

    @Test
    fun noLengthAndNoCodeIsNoEvidence() {
        assertFalse(same(song("Drone", "Too", 180), song("Drone", "Drone", null)))
        assertFalse(same(song("Drone", "Too", 0), song("Drone", "Drone", 0)))
    }

    @Test
    fun aLabelThatOnlyNamesTheReleaseIsDropped() {
        for ((a, b) in listOf(
            "Drone (Single Version)" to "Drone", "Drone - Album Version" to "Drone",
            "Drone [Album Version]" to "Drone – Single Version", "drone" to "Drone!",
        )) assertTrue(same(song(a, "X", 180), song(b, "Y", 180)), "$a / $b")
    }

    @Test
    fun otherVersionsKeepTheirNames() {
        for (title in listOf("Drone (Live)", "Drone (Radio Edit)", "Drone (Remix)", "Drone - 2011 Remaster", "Drone (Single Edit)")) {
            assertFalse(same(song(title, "X", 180), song("Drone", "Y", 180)), title)
        }
    }

    @Test
    fun aTitleThatIsOnlyALabelKeepsItAndNamelessTracksNeverMatch() {
        assertFalse(same(song("(Single Version)", "X", 180), song("(Album Version)", "Y", 180)))
        assertFalse(same(song("", "X", 180), song("", "Y", 180)))
    }

    @Test
    fun nonLatinNamesCompareByTheirLetters() {
        assertTrue(same(song("Молоко", "A", 180), song("Молоко", "B", 180)))
        assertFalse(same(song("Молоко", "A", 180), song("Яйца", "B", 180)))
    }

    // ── find ─────────────────────────────────────────────────────────

    @Test
    fun eitherVersionFindsTheOther() {
        val album = song("Drone", "Too", 180, id = "1")
        val single = song("Drone", "Drone - Single", 180, id = "2")
        assertEquals(album, SavedSongs.find(listOf(album), single))
        assertEquals(single, SavedSongs.find(listOf(single), album))
    }

    @Test
    fun aDifferentVersionIsNotSaved() {
        assertNull(SavedSongs.find(listOf(song("Drone", "Too", 407, id = "1")), song("Drone", "Early EP", 215)))
    }

    @Test
    fun theRowOfTheSameReleaseWinsAndNeedsNoLength() {
        val album = song("Drone", "Too", 180, id = "1")
        val single = song("Drone", "Drone", null, id = "2")
        assertEquals(single, SavedSongs.find(listOf(album, single), song("Drone", "Drone", 180)))
    }

    @Test
    fun withNoAlbumTheSameRecordingWinsOverTheSameName() {
        val long = song("Drone", "Too", 407, id = "1")
        val short = song("Drone", "Early EP", 215, id = "2")
        assertEquals(short, SavedSongs.find(listOf(long, short), song("Drone", null, 215)))
        // A chat or recommendation track knows only its names.
        assertEquals(long, SavedSongs.find(listOf(long, short), song("drone", null, null)))
        assertEquals("3", SavedSongs.find(listOf(song("Drone", "Single", null, id = "3")), song("Drone", "Too", 180))?.id)
    }

    // ── copies ───────────────────────────────────────────────────────

    @Test
    fun unlovingClearsEveryCopyAndOnlyThose() {
        val rows = listOf(
            song("Drone", "Too", 180, id = "1"), song("Drone", "Drone", 181, id = "2"),
            song("Drone", "Live", 240, id = "3"), song("Other", "Too", 180, id = "4"),
        )
        val playing = song("Drone", "Drone", 181)
        val gone = SavedSongs.copies(rows, playing)
        assertEquals(listOf("1", "2"), gone.map { it.id })
        assertNull(SavedSongs.find(rows - gone.toSet(), playing))
        assertEquals(emptyList(), SavedSongs.copies(listOf(rows[3]), playing))
    }

    @Test
    fun twoRowsOfOneReleaseBothGoWithNoLengths() {
        val rows = listOf(song("Drone", "Too", null, id = "spotify-1"), song("Drone", "Too", null, id = "isrc-1"))
        assertEquals(2, SavedSongs.copies(rows, song("Drone", "Too", 180)).size)
    }

    @Test
    fun theHeartAsksAgainWhenAnotherVersionPlays() {
        val long = song("Drone", "Too", 407)
        assertEquals(SavedSongs.heartKey(long), SavedSongs.heartKey(long.copy(artworkUrl = "x")))
        assertNotEquals(SavedSongs.heartKey(long), SavedSongs.heartKey(long.copy(duration = 215_000)))
        assertNotEquals(SavedSongs.heartKey(long), SavedSongs.heartKey(long.copy(album = "Early EP")))
    }
}
