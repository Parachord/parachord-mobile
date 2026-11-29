package com.parachord.shared.library

import com.parachord.shared.model.Album
import com.parachord.shared.model.Artist
import com.parachord.shared.model.Track
import com.parachord.shared.library.CollectionLibrary.albumIdentity
import com.parachord.shared.library.CollectionLibrary.collectionAlbumId
import com.parachord.shared.library.CollectionLibrary.deriveLocalAlbums
import com.parachord.shared.library.CollectionLibrary.deriveLocalArtists
import com.parachord.shared.library.CollectionLibrary.findSavedAlbumCopy
import com.parachord.shared.library.CollectionLibrary.isJunkAlbumTitle
import com.parachord.shared.library.CollectionLibrary.mergeAlbums
import com.parachord.shared.library.CollectionLibrary.mergeArtists
import com.parachord.shared.library.CollectionLibrary.mergeLibraryFeeds
import com.parachord.shared.library.CollectionLibrary.mergeSongs
import com.parachord.shared.library.CollectionLibrary.planAlbumRemoval
import com.parachord.shared.library.CollectionLibrary.savedAlbumIdsFor
import com.parachord.shared.library.CollectionLibrary.trackAlbumKey
import com.parachord.shared.resolver.normalizeStr
import com.parachord.shared.sync.SyncTrackMatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Vectors ported from desktop's `tests/renderer/local-albums.test.js` and
 * `tests/renderer/library-feeds.test.js` (#713, desktop parachord#1532 / #1691).
 * Each test names the desktop case it ports in a comment.
 *
 * Desktop rows carry a `sources` map and a `filePath`; mobile's `Track` has
 * neither (a merged row's badges come from the resolver cache by title and
 * artist). So the `sources` / `filePath` assertions are dropped: a merged row
 * is checked to be the saved record (its id) with the file's cover and length
 * filling gaps, and "which rows merged" is checked by count and id.
 */
class CollectionLibraryTest {

    private var nextId = 1

    private fun local(
        title: String,
        album: String?,
        artist: String = "Artist",
        fileAlbumArtist: String? = null,
        trackNumber: Int? = null,
        discNumber: Int? = null,
        year: Int? = null,
        artworkUrl: String? = null,
        duration: Long? = null,
        addedAt: Long = 0L,
        inCollection: Boolean = false,
    ) = Track(
        id = "local-${nextId++}",
        title = title,
        artist = artist,
        album = album,
        resolver = "localfiles",
        sourceUrl = "content://media/external/audio/media/$nextId",
        fileAlbumArtist = fileAlbumArtist,
        trackNumber = trackNumber,
        discNumber = discNumber,
        year = year,
        artworkUrl = artworkUrl,
        duration = duration,
        addedAt = addedAt,
        inCollection = inCollection,
    )

    private fun saved(
        title: String,
        artist: String,
        album: String?,
        trackNumber: Int? = null,
        addedAt: Long = 1L,
        artworkUrl: String? = null,
    ) = Track(
        id = "spotify-${title.hashCode()}-${album.hashCode()}-${nextId++}",
        title = title,
        artist = artist,
        album = album,
        resolver = "spotify",
        spotifyId = "sp-$title",
        trackNumber = trackNumber,
        addedAt = addedAt,
        artworkUrl = artworkUrl,
        inCollection = true,
    )

    private fun savedAlbum(title: String, artist: String, addedAt: Long = 0L, art: String? = null, year: Int? = null, trackCount: Int? = null) =
        Album(id = collectionAlbumId(title, artist), title = title, artist = artist, artworkUrl = art, year = year, trackCount = trackCount, addedAt = addedAt)

    // ── deriveLocalAlbums ────────────────────────────────────────────

    // desktop: 'groups by album artist, else artist, and album title'
    @Test
    fun `groups by album artist else artist and album title`() {
        val library = listOf(
            local("b", "Kid A", artist = "Radiohead", trackNumber = 2, year = 2000, addedAt = 500),
            local("a", "Kid A", artist = "Radiohead", trackNumber = 1, artworkUrl = "file:///c.jpg", addedAt = 300),
            local("x", "Hits", artist = "One", fileAlbumArtist = "Various Artists"),
            local("y", "Hits", artist = "Two", fileAlbumArtist = "Various Artists"),
            local("z", "Kid A", artist = "Someone Else"),
        )
        val albums = deriveLocalAlbums(library)
        assertEquals(3, albums.size)
        val kidA = albums.first { it.album.artist == "Radiohead" }
        assertEquals("Kid A", kidA.album.title)
        assertEquals(2000, kidA.album.year)
        assertEquals("file:///c.jpg", kidA.album.artworkUrl)
        assertEquals(2, kidA.album.trackCount)
        assertEquals(300L, kidA.album.addedAt)
        assertTrue(kidA.isLocal)
        assertFalse(kidA.isSaved)
        assertEquals(listOf("a", "b"), kidA.tracks!!.map { it.title })
        assertSame(library[1], kidA.tracks!![0])
        val hits = albums.first { it.album.title == "Hits" }
        assertEquals("Various Artists", hits.album.artist)
        assertEquals(2, hits.album.trackCount)
    }

    // desktop: 'ids are generateAlbumId of the album artist and title, as saved albums'
    // (mobile's formula is collectionAlbumId, the one saved albums use here)
    @Test
    fun `ids are the saved albums formula of the album title and artist`() {
        val album = deriveLocalAlbums(listOf(local("t", " Björk Album ", artist = "Björk"))).single()
        assertEquals(collectionAlbumId("Björk Album", "Björk"), album.album.id)
        assertEquals("album-${"Björk Album".hashCode()}-${"Björk".hashCode()}", album.album.id)
        val cjk = deriveLocalAlbums(listOf(local("t", "初恋", artist = "宇多田ヒカル"))).single()
        assertEquals(collectionAlbumId("初恋", "宇多田ヒカル"), cjk.album.id)
        assertEquals(albumIdentity("宇多田ヒカル", "初恋"), cjk.key)
        assertNotNull(cjk.key)
    }

    // desktop: '"X" and "X - EP" by one artist, in any case, are one album; an edition is another'
    @Test
    fun `X and X - EP by one artist in any case are one album — an edition is another`() {
        val albums = deriveLocalAlbums(
            listOf(
                local("1", "Fences - EP", artist = "Band"),
                local("2", "fences", artist = "BAND"),
                local("3", "Fences (Deluxe Edition)", artist = "Band"),
            ),
        )
        assertEquals(listOf(1, 2), albums.map { it.album.trackCount }.sortedBy { it })
        assertEquals(albumIdentity("band", "Fences"), albumIdentity("Band", "Fences - Single"))
    }

    // desktop: 'albums without a title, or with a placeholder one, stay off the tab'
    @Test
    fun `albums without a title or with a placeholder one stay off the tab`() {
        val albums = deriveLocalAlbums(
            listOf(
                local("1", null),
                local("2", ""),
                local("3", "   "),
                local("4", "Unknown Album"),
                local("5", "[Unknown Album]"),
                local("6", "unknown"),
                local("7", "Single"),
                local("8", "Local Files"), // its own source's name
                local("8b", "No Album"),
                local("9", "Real Album"),
            ),
        )
        assertEquals(listOf("Real Album"), albums.map { it.album.title })
        assertFalse(isJunkAlbumTitle(local("u", "Untitled")))
        assertFalse(isJunkAlbumTitle(local("n", "None")))
        assertNull(trackAlbumKey(local("x", "Unknown Album")))
    }

    // desktop: 'an empty or missing library gives no albums'
    @Test
    fun `an empty library gives no albums`() {
        assertEquals(emptyList(), deriveLocalAlbums(emptyList()))
    }

    // mobile: a compilation's files group under their album-artist tag, in disc then track order
    @Test
    fun `a compilation groups under its album artist in disc then track order`() {
        val library = listOf(
            local("C", "Now 99", artist = "Carly", fileAlbumArtist = "Various Artists", discNumber = 2, trackNumber = 1),
            local("B", "Now 99", artist = "Bob", fileAlbumArtist = "Various Artists", discNumber = 1, trackNumber = 2),
            local("A", "Now 99", artist = "Ann", fileAlbumArtist = "Various Artists", discNumber = 1, trackNumber = 1),
        )
        val card = deriveLocalAlbums(library).single()
        assertEquals("Various Artists", card.album.artist)
        assertEquals(listOf("A", "B", "C"), card.tracks!!.map { it.title })
        assertEquals(albumIdentity("Various Artists", "Now 99"), card.key)
    }

    // ── mergeSongs ───────────────────────────────────────────────────

    // desktop: 'a song that is both local and saved shows once, with both sources, the saved id and its love'
    @Test
    fun `a song both local and saved shows once with the saved id and its love`() {
        val file = local("Reckoner", "In Rainbows", artist = "Radiohead", artworkUrl = "file:///ir.jpg", duration = 290_000)
        val song = saved("Reckoner", "Radiohead", "In Rainbows")
        val rows = mergeSongs(listOf(file), listOf(song))
        assertEquals(1, rows.size)
        assertEquals(song.id, rows[0].id)
        assertTrue(rows[0].inCollection)
        // Dropped: desktop's `sources` keys (mobile reads them from the resolver cache).
        assertEquals("file:///ir.jpg", rows[0].artworkUrl)
        assertEquals(290_000L, rows[0].duration)
    }

    // desktop: 'names compare folded, and a store suffix or a placeholder album still matches'
    @Test
    fun `names compare folded and a store suffix or a placeholder album still matches`() {
        val rows = mergeSongs(
            listOf(
                local("Twin Size Mattress", "Back on Top", artist = "The Front Bottoms"),
                local("Jóga", null, artist = "Björk"),
            ),
            listOf(
                saved("twin size mattress", "the front bottoms", "Back On Top - Single"),
                saved("Joga", "Bjork", "Homogenic"),
            ),
        )
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.resolver == "spotify" }) // both merged into the saved rows
    }

    // desktop: 'two real, different albums stay two rows'
    @Test
    fun `two real different albums stay two rows`() {
        val rows = mergeSongs(
            listOf(local("Song", "Live at Leeds", artist = "A")),
            listOf(saved("Song", "A", "Studio Album")),
        )
        assertEquals(2, rows.size)
    }

    // desktop: 'a file matches one saved row at most; unmatched rows are the same objects'
    @Test
    fun `a file matches one saved row at most — unmatched rows are the same objects`() {
        val file = local("Song", "X", artist = "A", artworkUrl = "file:///x.jpg")
        val other = local("Other", "X", artist = "A")
        val s1 = saved("Song", "A", "X")
        val s2 = saved("Song", "A", "")
        val rows = mergeSongs(listOf(file, other), listOf(s1, s2))
        assertEquals(3, rows.size)
        assertTrue(rows.any { it === other })
        assertTrue(rows.any { it === s2 })
        // Only s1 took the file's cover (it's the one merged row).
        assertEquals(listOf(s1.id), rows.filter { it.artworkUrl == "file:///x.jpg" }.map { it.id })
    }

    // desktop: 'a local-only song is not loved'
    @Test
    fun `a local-only song is not loved`() {
        val file = local("Home Demo", "Tapes", artist = "Me")
        val row = mergeSongs(listOf(file), emptyList()).single()
        assertSame(file, row)
        assertFalse(row.inCollection)
    }

    // mobile (Review Focus 1): a hearted file is both a saved row and a library
    // row. With a saved Spotify twin, it folds into the twin's row.
    @Test
    fun `a hearted file with a saved service twin is one row with the twin's id`() {
        val heartedFile = local("X", "Album", artist = "Band", inCollection = true, artworkUrl = "file:///a.jpg")
        val spotify = saved("X", "Band", "Album")
        val rows = mergeSongs(library = listOf(heartedFile), saved = listOf(spotify, heartedFile))
        assertEquals(1, rows.size)
        assertEquals(spotify.id, rows[0].id)
        assertTrue(rows[0].inCollection)
        assertEquals("file:///a.jpg", rows[0].artworkUrl)
        // Order of the saved list doesn't matter: the service row is matched first.
        val reversed = mergeSongs(library = listOf(heartedFile), saved = listOf(heartedFile, spotify))
        assertEquals(listOf(spotify.id), reversed.map { it.id })
    }

    // mobile: a hearted file with no saved twin is one row, the file's.
    @Test
    fun `a hearted file with no saved twin is one row — the file's`() {
        val heartedFile = local("Y", "Album", artist = "Band", inCollection = true)
        val rows = mergeSongs(library = listOf(heartedFile), saved = listOf(heartedFile))
        assertEquals(1, rows.size)
        assertSame(heartedFile, rows[0])
        assertTrue(rows[0].inCollection)
    }

    // mobile (Review Focus 3): no album tag, or "Unknown Album": on Songs, no album card.
    @Test
    fun `a file with no album or Unknown Album lists on Songs and makes no album card`() {
        val noAlbum = local("No Tag", null)
        val unknown = local("Unknown Tag", "Unknown Album")
        val library = listOf(noAlbum, unknown)
        assertEquals(2, mergeSongs(library, emptyList()).size)
        assertEquals(emptyList(), deriveLocalAlbums(library))
    }

    // ── mergeAlbums ──────────────────────────────────────────────────

    private val irLibrary by lazy {
        listOf(
            local("Reckoner", "In Rainbows", artist = "Radiohead", trackNumber = 7, artworkUrl = "file:///ir.jpg"),
            local("Nude", "In Rainbows", artist = "Radiohead", trackNumber = 3),
            local("Pyramid Song", "Amnesiac", artist = "Radiohead", trackNumber = 2),
        )
    }
    private val irSaved by lazy { savedAlbum("In Rainbows", "Radiohead", addedAt = 42, year = 2007, trackCount = 10) }
    private val irSavedTracks by lazy {
        listOf(
            saved("Reckoner", "Radiohead", "In Rainbows", trackNumber = 7),
            saved("15 Step", "Radiohead", "In Rainbows", trackNumber = 1),
        )
    }

    // desktop: 'a local and a saved copy of one album give one entry with the union of tracks and sources'
    @Test
    fun `a local and a saved copy of one album give one entry with the union of tracks`() {
        val songs = mergeSongs(irLibrary, irSavedTracks)
        val merged = mergeAlbums(listOf(irSaved), deriveLocalAlbums(irLibrary), emptySet(), songs)
        assertEquals(listOf("Amnesiac", "In Rainbows"), merged.map { it.album.title }.sorted())
        val ir = merged.first { it.album.title == "In Rainbows" }
        assertEquals(irSaved.id, ir.album.id)
        assertEquals(2007, ir.album.year)
        assertEquals(10, ir.album.trackCount)
        assertEquals(42L, ir.album.addedAt)
        assertEquals("file:///ir.jpg", ir.album.artworkUrl)
        assertFalse(ir.isLocal)
        assertTrue(ir.isSaved)
        assertEquals(listOf("15 Step", "Nude", "Reckoner"), ir.tracks!!.map { it.title })
        // Dropped: per-track `sources` keys. Instead: 15 Step and Reckoner are
        // saved records, Nude is the file.
        assertEquals("spotify", ir.tracks!!.first { it.title == "15 Step" }.resolver)
        assertEquals("localfiles", ir.tracks!!.first { it.title == "Nude" }.resolver)
        assertEquals("spotify", ir.tracks!!.first { it.title == "Reckoner" }.resolver)
        assertEquals(merged.size, merged.map { it.album.id }.toSet().size)
    }

    // desktop: 'a saved "X - EP" and local "X" are one entry'
    @Test
    fun `a saved X - EP and a local X are one entry`() {
        val ep = savedAlbum("Amnesiac - EP", "Radiohead")
        val songs = mergeSongs(irLibrary, irSavedTracks)
        val merged = mergeAlbums(listOf(ep), deriveLocalAlbums(irLibrary), emptySet(), songs)
        val amnesiac = merged.filter { it.album.title.contains("Amnesiac") }
        assertEquals(listOf(ep.id), amnesiac.map { it.album.id })
    }

    // desktop: "the saved album's own cover wins"
    @Test
    fun `the saved album's own cover wins`() {
        val songs = mergeSongs(irLibrary, irSavedTracks)
        val withArt = irSaved.copy(artworkUrl = "https://x/ir.jpg")
        assertEquals("https://x/ir.jpg", mergeAlbums(listOf(withArt), deriveLocalAlbums(irLibrary), emptySet(), songs)[0].album.artworkUrl)
    }

    // desktop: 'a local-only album is listed but not saved'
    @Test
    fun `a local-only album is listed but not saved`() {
        val songs = mergeSongs(irLibrary, irSavedTracks)
        val amnesiac = mergeAlbums(emptyList(), deriveLocalAlbums(irLibrary), emptySet(), songs).first { it.album.title == "Amnesiac" }
        assertTrue(amnesiac.isLocal)
        assertFalse(amnesiac.isSaved)
        assertEquals(emptyList(), amnesiac.savedIds)
    }

    // desktop: 'hidden local albums are left out; saved albums always show'
    @Test
    fun `hidden local albums are left out — saved albums always show`() {
        val songs = mergeSongs(irLibrary, irSavedTracks)
        val local = deriveLocalAlbums(irLibrary)
        val amnesiac = albumIdentity("Radiohead", "Amnesiac")!!
        val ir = albumIdentity("Radiohead", "In Rainbows")!!
        assertEquals(listOf("In Rainbows"), mergeAlbums(emptyList(), local, setOf(amnesiac), songs).map { it.album.title })
        assertEquals(listOf("In Rainbows"), mergeAlbums(listOf(irSaved), local, setOf(ir, amnesiac), songs).map { it.album.title })
    }

    // desktop: 'with no local albums the saved list is returned as is'
    @Test
    fun `with no local albums the saved list is returned as is`() {
        val list = listOf(Album(id = "x", title = "X", artist = "Y"))
        val merged = mergeAlbums(list, emptyList(), emptySet(), emptyList())
        assertEquals(1, merged.size)
        assertSame(list[0], merged[0].album)
        assertEquals(listOf("x"), merged[0].savedIds)
        assertNull(merged[0].tracks)
        assertFalse(merged[0].isLocal)
    }

    // ── saved copies of one album ────────────────────────────────────

    private val fences by lazy { savedAlbum("Fences", "Band", addedAt = 50, year = 2019) }
    private val fencesEp by lazy { savedAlbum("Fences - EP", "Band", addedAt = 10, art = "https://x/ep.jpg") }
    private val other by lazy { savedAlbum("Other", "Band", addedAt = 5) }
    private val fencesTracks by lazy {
        listOf(
            saved("One", "Band", "Fences", trackNumber = 1),
            saved("Two", "Band", "Fences - EP", trackNumber = 2),
        )
    }

    // desktop: 'two saved copies give one entry: the copy without the store suffix, the first cover, both ids, the union of tracks'
    @Test
    fun `two saved copies give one entry — the copy without the store suffix`() {
        val songs = mergeSongs(emptyList(), fencesTracks)
        val merged = mergeAlbums(listOf(fencesEp, other, fences), emptyList(), emptySet(), songs)
        assertEquals(listOf("Fences", "Other"), merged.map { it.album.title })
        val card = merged[0]
        assertEquals(fences.id, card.album.id)
        assertEquals(2019, card.album.year)
        assertEquals("https://x/ep.jpg", card.album.artworkUrl)
        assertEquals(listOf(fences.id, fencesEp.id).sorted(), card.savedIds.sorted())
        assertEquals(listOf("One", "Two"), card.tracks!!.map { it.title })
        assertFalse(card.isLocal)
        assertTrue(card.isSaved)
    }

    // desktop: 'with no copy free of a store suffix, the earliest saved wins'
    @Test
    fun `with no copy free of a store suffix the earliest saved wins`() {
        val single = Album(id = "band-fences-single", title = "Fences - Single", artist = "Band", addedAt = 30)
        val merged = mergeAlbums(listOf(single, fencesEp), emptyList(), emptySet(), emptyList())
        assertEquals(1, merged.size)
        assertEquals(fencesEp.id, merged[0].album.id)
    }

    // desktop: 'display only: the saved records are not changed'
    @Test
    fun `display only — the saved records are not changed`() {
        val list = listOf(fences, fencesEp)
        val before = list.toList()
        mergeAlbums(list, emptyList(), emptySet(), emptyList())
        assertEquals(before, list) // data classes are immutable; the inputs compare equal after
    }

    // desktop: 'removing the merged card removes every saved copy it stands for, and nothing else'
    @Test
    fun `removing the merged card removes every saved copy it stands for and nothing else`() {
        val all = listOf(fences, fencesEp, other)
        val card = mergeAlbums(all, emptyList(), emptySet(), emptyList()).first { it.album.title == "Fences" }
        assertEquals(listOf(fences.id, fencesEp.id).sorted(), savedAlbumIdsFor(card.album, all, card.savedIds).sorted())
        // Named by either title (an album page's menu), the same.
        assertEquals(
            listOf(fences.id, fencesEp.id).sorted(),
            savedAlbumIdsFor(Album(id = "", title = "Fences - EP", artist = "Band"), all).sorted(),
        )
        val plan = planAlbumRemoval(card, emptySet(), all)
        assertNull(plan.hideKey)
        assertEquals(listOf(fences.id, fencesEp.id).sorted(), plan.unsaveIds.sorted())
    }

    // desktop: 'a saved copy, a local copy and a second saved copy all merge into one'
    @Test
    fun `a saved copy a local copy and a second saved copy all merge into one`() {
        val library = listOf(
            local("Three", "Fences", artist = "Band", trackNumber = 3),
            local("One", "Fences", artist = "Band", trackNumber = 1),
        )
        val songs = mergeSongs(library, fencesTracks)
        val merged = mergeAlbums(listOf(fencesEp, fences), deriveLocalAlbums(library), emptySet(), songs)
        assertEquals(1, merged.size)
        val card = merged[0]
        assertEquals(fences.id, card.album.id)
        assertEquals(listOf(fences.id, fencesEp.id).sorted(), card.savedIds.sorted())
        assertEquals(listOf("One", "Two", "Three"), card.tracks!!.map { it.title })
        // Dropped: One's `sources` keys. One is the saved record merged with its file.
        assertEquals("spotify", card.tracks!!.first { it.title == "One" }.resolver)
    }

    // ── saving recognises an already-saved copy ──────────────────────

    // desktop: 'saving the suffixed copy when the plain one is saved writes nothing'
    @Test
    fun `saving the suffixed copy when the plain one is saved finds it`() {
        val plain = savedAlbum("Fences", "Band")
        assertSame(plain, findSavedAlbumCopy(Album(id = "", title = "Fences - EP", artist = "Band"), listOf(plain)))
    }

    // desktop: 'and the reverse'
    @Test
    fun `and the reverse`() {
        val ep = savedAlbum("Fences - EP", "Band")
        assertSame(ep, findSavedAlbumCopy(Album(id = "", title = "fences", artist = "BAND"), listOf(ep)))
    }

    // desktop: 'another album, or another edition, is still saved'
    @Test
    fun `another album or another edition is still saved`() {
        val plain = savedAlbum("Fences", "Band")
        assertNull(findSavedAlbumCopy(Album(id = "", title = "Fences (Deluxe Edition)", artist = "Band"), listOf(plain)))
        assertNull(findSavedAlbumCopy(Album(id = "", title = "Other", artist = "Band"), listOf(plain)))
    }

    // ── hiding ───────────────────────────────────────────────────────

    // desktop: 'hide and unhide' (mobile's hidden list is a Set: adding twice or
    // removing an absent key leaves it as it was)
    @Test
    fun `hide and unhide`() {
        var hidden = emptySet<String>()
        hidden = hidden + "a"
        assertEquals(setOf("a"), hidden + "a")
        hidden = hidden + "b"
        assertEquals(setOf("b"), hidden - "a")
        assertEquals(hidden, hidden - "zzz")
        // A hidden key that's then saved shows again as a saved card.
        val lib = listOf(local("Pyramid Song", "Amnesiac", artist = "Radiohead"))
        val key = albumIdentity("Radiohead", "Amnesiac")!!
        assertEquals(emptyList(), mergeAlbums(emptyList(), deriveLocalAlbums(lib), setOf(key), lib))
        val saved = savedAlbum("Amnesiac", "Radiohead")
        assertEquals(listOf(saved.id), mergeAlbums(listOf(saved), deriveLocalAlbums(lib), setOf(key), lib).map { it.album.id })
    }

    // ── planAlbumRemoval ─────────────────────────────────────────────

    private val amnesiacKey by lazy { albumIdentity("Radiohead", "Amnesiac")!! }
    private val amnesiacSaved by lazy { savedAlbum("Amnesiac", "Radiohead") }
    private fun card(album: Album, savedIds: List<String> = emptyList(), isLocal: Boolean = savedIds.isEmpty()) =
        CollectionAlbum(album, albumIdentity(album.artist, album.title), savedIds, null, isLocal)

    // desktop: 'a local-only album is hidden and nothing is unsaved'
    @Test
    fun `a local-only album is hidden and nothing is unsaved`() {
        val plan = planAlbumRemoval(card(amnesiacSaved), setOf(amnesiacKey), emptyList())
        assertEquals(AlbumRemovalPlan(hideKey = amnesiacKey, unsaveIds = emptyList()), plan)
        val bare = card(Album(id = "", title = "Amnesiac", artist = "Radiohead"))
        assertEquals(AlbumRemovalPlan(amnesiacKey, emptyList()), planAlbumRemoval(bare, setOf(amnesiacKey), emptyList()))
    }

    // desktop: 'a saved album that is also local is unsaved and hidden'
    @Test
    fun `a saved album that is also local is unsaved and hidden`() {
        val plan = planAlbumRemoval(card(amnesiacSaved, listOf(amnesiacSaved.id)), setOf(amnesiacKey), listOf(amnesiacSaved))
        assertEquals(AlbumRemovalPlan(amnesiacKey, listOf(amnesiacSaved.id)), plan)
    }

    // desktop: 'a saved album with no local files is only unsaved'
    @Test
    fun `a saved album with no local files is only unsaved`() {
        val plan = planAlbumRemoval(card(amnesiacSaved, listOf(amnesiacSaved.id)), emptySet(), listOf(amnesiacSaved))
        assertEquals(AlbumRemovalPlan(null, listOf(amnesiacSaved.id)), plan)
    }

    // ── artists ──────────────────────────────────────────────────────

    private val artistLibrary by lazy {
        listOf(
            local("1", "Puberty 2", artist = "Mitski", addedAt = 9),
            local("2", "Puberty 2", artist = "Mitski", addedAt = 4),
            local("3", "Carrie & Lowell", artist = "Guest", fileAlbumArtist = "Sufjan Stevens"),
            local("4", "Comp", artist = "Real One", fileAlbumArtist = "Various Artists"),
            local("5", "Mystery", artist = "Unknown Artist"),
        )
    }

    // desktop: 'derived from album artist, else artist; placeholders skipped'
    @Test
    fun `artists derive from album artist else artist — placeholders skipped`() {
        val artists = deriveLocalArtists(artistLibrary)
        assertEquals(listOf("Mitski", "Real One", "Sufjan Stevens"), artists.map { it.artist.name }.sorted())
        val mitski = artists.first { it.artist.name == "Mitski" }
        assertEquals(2, mitski.trackCount)
        assertEquals(4L, mitski.artist.addedAt)
        assertTrue(mitski.isLocal)
        assertEquals(normalizeStr("Mitski"), mitski.key)
        // desktop: trackArtistNameOf({ albumArtist: 'Various', artist: 'X' }) is 'X'
        val x = deriveLocalArtists(listOf(local("t", "A", artist = "X", fileAlbumArtist = "Various"))).single()
        assertEquals("X", x.artist.name)
    }

    // desktop: 'a local-only artist appears unstarred; following stars them once; unfollowing leaves them listed, unstarred'
    @Test
    fun `a local-only artist appears unfollowed — following makes one card — unfollowing leaves them listed`() {
        val local = deriveLocalArtists(artistLibrary)
        var merged = mergeArtists(emptyList(), local)
        assertEquals(1, merged.count { it.artist.name == "Mitski" })
        assertTrue(merged.first { it.artist.name == "Mitski" }.isLocal)
        val followed = Artist(id = "manual-1", name = "mitski", addedAt = 99)
        merged = mergeArtists(listOf(followed), local)
        val cards = merged.filter { it.artist.name.lowercase() == "mitski" }
        assertEquals(1, cards.size)
        assertSame(followed, cards[0].artist)
        assertEquals(99L, cards[0].artist.addedAt)
        assertEquals(2, cards[0].trackCount)
        assertFalse(cards[0].isLocal)
        merged = mergeArtists(emptyList(), local)
        assertEquals(1, merged.count { it.artist.name == "Mitski" })
        assertTrue(merged.first { it.artist.name == "Mitski" }.isLocal)
    }

    // desktop: 'merging never changes the saved lists'
    @Test
    fun `merging never changes the saved lists`() {
        val savedArtists = listOf(Artist(id = "a", name = "Mitski"))
        val savedAlbums = listOf(savedAlbum("Puberty 2", "Mitski"))
        val savedTracks = listOf(saved("1", "Mitski", "Puberty 2"))
        val snapshot = Triple(savedArtists.toList(), savedAlbums.toList(), savedTracks.toList())
        mergeArtists(savedArtists, deriveLocalArtists(artistLibrary))
        val songs = mergeSongs(artistLibrary, savedTracks)
        mergeAlbums(savedAlbums, deriveLocalAlbums(artistLibrary), emptySet(), songs)
        assertEquals(snapshot, Triple(savedArtists, savedAlbums, savedTracks))
    }

    // Skipped: desktop's 'a merged song carries its file' (filePath on the row):
    // mobile's Track has no filePath. Skipped: the 'app.js wiring' tests
    // (desktop source checks; mobile's wiring is tested in later tasks).

    // ── mergeLibraryFeeds ────────────────────────────────────────────

    private fun feedLocal(title: String = "Pyramid Song", album: String? = "Amnesiac", artworkUrl: String? = null, duration: Long? = null, trackNumber: Int? = null) =
        local(title, album, artist = "Radiohead", artworkUrl = artworkUrl, duration = duration, trackNumber = trackNumber)

    private fun feedServer(title: String = "Pyramid Song", album: String? = "Amnesiac", artworkUrl: String? = null, duration: Long? = null, trackNumber: Int? = null) =
        Track(id = "plex-${nextId++}", title = title, artist = "Radiohead", album = album, resolver = "plex", artworkUrl = artworkUrl, duration = duration, trackNumber = trackNumber, inCollection = false)

    // desktop: 'one feed: its own list, the same array and objects'
    @Test
    fun `one feed returns its own list`() {
        val tracks = listOf(feedLocal(), feedLocal(title = "Knives Out"))
        assertSame(tracks, mergeLibraryFeeds(listOf(LibraryFeed("localfiles", tracks))))
    }

    // desktop: 'no feeds, or empty ones: an empty list'
    @Test
    fun `no feeds or empty ones give an empty list`() {
        assertEquals(emptyList(), mergeLibraryFeeds(emptyList()))
        assertEquals(emptyList(), mergeLibraryFeeds(listOf(LibraryFeed("a", emptyList()), LibraryFeed("b", emptyList()))))
    }

    // desktop: "a song in two feeds is one row with both sources; the first feed's row is the base"
    @Test
    fun `a song in two feeds is one row — the first feed's row is the base`() {
        val a = feedLocal(duration = 0)
        val b = feedServer(artworkUrl = "https://art/1.jpg", duration = 383_000)
        val out = mergeLibraryFeeds(listOf(LibraryFeed("localfiles", listOf(a)), LibraryFeed("plex", listOf(b))))
        assertEquals(1, out.size)
        assertEquals(a.id, out[0].id) // dropped: the `sources` map; the base row keeps its own id
        assertEquals("https://art/1.jpg", out[0].artworkUrl)
        assertEquals(383_000L, out[0].duration)
        assertNull(a.artworkUrl) // feed rows are never mutated
    }

    // desktop: 'unmatched rows stay the same objects, in feed order'
    @Test
    fun `unmatched rows stay the same objects in feed order`() {
        val a = feedLocal(title = "Knives Out")
        val b = feedServer(title = "Dollars and Cents")
        val out = mergeLibraryFeeds(listOf(LibraryFeed("localfiles", listOf(a)), LibraryFeed("plex", listOf(b))))
        assertEquals(2, out.size)
        assertSame(a, out[0])
        assertSame(b, out[1])
    }

    // desktop: "the album rule: a placeholder album matches, two different real albums don't"
    @Test
    fun `the album rule — a placeholder album matches and two real albums don't`() {
        val merged = mergeLibraryFeeds(listOf(LibraryFeed("localfiles", listOf(feedLocal(album = "Unknown Album"))), LibraryFeed("plex", listOf(feedServer()))))
        assertEquals(1, merged.size)
        val apart = mergeLibraryFeeds(listOf(LibraryFeed("localfiles", listOf(feedLocal())), LibraryFeed("plex", listOf(feedServer(album = "I Might Be Wrong")))))
        assertEquals(2, apart.size)
    }

    // desktop: 'each row matches at most once; duplicates within a feed stay as they are'
    @Test
    fun `each row matches at most once — duplicates within a feed stay`() {
        val server = feedServer(artworkUrl = "https://art/s.jpg")
        val out = mergeLibraryFeeds(listOf(LibraryFeed("localfiles", listOf(feedLocal(), feedLocal())), LibraryFeed("plex", listOf(server))))
        assertEquals(2, out.size)
        assertEquals(1, out.count { it.artworkUrl == "https://art/s.jpg" })
    }

    // desktop: 'saved, on disk and on a server: one Songs row with all three sources'
    @Test
    fun `saved on disk and on a server is one Songs row`() {
        val lib = mergeLibraryFeeds(listOf(LibraryFeed("localfiles", listOf(feedLocal())), LibraryFeed("plex", listOf(feedServer()))))
        val s = saved("Pyramid Song", "Radiohead", "Amnesiac")
        val songs = mergeSongs(lib, listOf(s))
        assertEquals(1, songs.size)
        assertEquals(s.id, songs[0].id) // the saved record's
    }

    // desktop: 'an album in two feeds is one album'
    @Test
    fun `an album in two feeds is one album`() {
        val lib = mergeLibraryFeeds(
            listOf(
                LibraryFeed("localfiles", listOf(feedLocal(trackNumber = 1))),
                LibraryFeed("plex", listOf(feedServer(trackNumber = 1), feedServer(title = "You and Whose Army?", trackNumber = 4))),
            ),
        )
        val albums = deriveLocalAlbums(lib)
        assertEquals(1, albums.size)
        assertEquals(2, albums[0].album.trackCount)
    }

    // ── identity helpers ─────────────────────────────────────────────

    @Test
    fun `albumIdentity is null when either side folds to nothing`() {
        assertNull(albumIdentity("", "X"))
        assertNull(albumIdentity("A", "  "))
        assertNull(albumIdentity(null, "X"))
        assertEquals("${normalizeStr("Björk")}:${SyncTrackMatch.albumKey("Homogenic - Single")}", albumIdentity("Björk", "Homogenic - Single"))
    }

    @Test
    fun `the fast name fold equals normalizeStr`() {
        for (s in listOf("The Front Bottoms", "AC/DC", "Twin  Size\tMattress!", "Björk", "КИНО", "宇多田ヒカル", "", "  ", "Fences - EP", "R.E.M.")) {
            assertEquals(normalizeStr(s), CollectionLibrary.nameOf(s), "for <$s>")
            assertEquals(SyncTrackMatch.albumKey(s), CollectionLibrary.albumKey(s), "albumKey for <$s>")
        }
    }

    @Test
    fun `album search matches the title or the artist ignoring case`() {
        fun c(title: String, artist: String) = CollectionAlbum(
            Album(id = CollectionLibrary.collectionAlbumId(title, artist), title = title, artist = artist),
            CollectionLibrary.albumIdentity(artist, title), emptyList(), null, isLocal = true,
        )
        val list = listOf(c("Dummy", "Portishead"), c("Anything", "Phoebe Bridgers"), c("Punisher", "Phoebe Bridgers"))
        assertEquals(listOf("Anything", "Punisher"), CollectionLibrary.searchAlbums(list, "PHOEBE").map { it.title })
        assertEquals(listOf("Dummy"), CollectionLibrary.searchAlbums(list, " dum ").map { it.title })
        assertEquals(emptyList(), CollectionLibrary.searchAlbums(list, "  "))
    }
}
