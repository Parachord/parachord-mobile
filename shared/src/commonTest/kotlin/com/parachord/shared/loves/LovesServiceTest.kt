package com.parachord.shared.loves

import com.parachord.shared.api.RecordingTitleLookup
import com.parachord.shared.model.Track
import com.parachord.shared.settings.SettingsStore
import com.parachord.shared.store.KvStore
import com.parachord.shared.store.SecureTokenStore
import com.parachord.shared.sync.Tombstone
import com.parachord.shared.sync.TombstoneStore
import com.parachord.shared.sync.TrackTombstoneService
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Loves through providers on both apps (#861): push, retry, removal, Send and Import. */
class LovesServiceTest {
    private val mbidA = "8f28b6df-1788-46ea-a7a4-3a0f30e10482"
    private val mbidB = "11111111-2222-3333-4444-555555555555"

    private class FakeSecureStore : SecureTokenStore {
        private val m = mutableMapOf<String, String>()
        override fun get(key: String): String? = m[key]
        override fun set(key: String, value: String) { m[key] = value }
        override fun remove(key: String) { m.remove(key) }
        override fun contains(key: String): Boolean = m.containsKey(key)
        override fun keys(): Set<String> = m.keys.toSet()
        override fun observe(key: String): Flow<String?> = flowOf(m[key])
    }

    private class MemTombstones : TombstoneStore {
        var data = mutableMapOf<String, MutableMap<String, Tombstone>>()
        override fun read() = data.mapValues { it.value.toMutableMap() }.toMutableMap()
        override fun write(data: Map<String, Map<String, Tombstone>>) {
            this.data = data.mapValues { it.value.toMutableMap() }.toMutableMap()
        }
    }

    private class FakeProvider(
        override val id: String,
        override val loves: LoveDescriptor = LoveDescriptor("Love", LoveNeeds.NAME, canImport = true),
        var signedIn: Boolean = true,
        var account: String? = "me",
        val ref: String? = null,
        val noMatch: Set<String> = emptySet(),
        val failFor: Set<String> = emptySet(),
        val pages: List<LovedPage> = emptyList(),
    ) : LoveProvider {
        override val name = id.uppercase()
        override val pageSize = 2
        val loved = mutableListOf<String>()
        override suspend fun isSignedIn() = signedIn
        override suspend fun loveTrack(track: Track): LoveResult {
            if (track.id in failFor) error("boom")
            if (track.id in noMatch) return LoveResult.NoMatch
            loved += track.id
            return LoveResult.Loved(ref)
        }
        override suspend fun getLovedPage(cursor: String?, account: String) = pages[(cursor?.toInt() ?: 0)]
        override suspend fun importAccount() = account
        override suspend fun rowState() = LoveRowState(signedIn, account != null, "Sign in", "Add your $name username first", "Signed out")
    }

    private class Harness(vararg providers: FakeProvider, loved: List<Track> = emptyList(), lookup: (String) -> RecordingTitleLookup = { RecordingTitleLookup.Missing }) {
        val settings = SettingsStore(FakeSecureStore(), KvStore(MapSettings()))
        val stones = MemTombstones()
        val collection = loved.toMutableList()
        val notices = mutableListOf<String>()
        val service = LovesService(
            builtIn = providers.toList(),
            settingsStore = settings,
            tombstones = TrackTombstoneService(stones),
            lovedTracks = { collection.toList() },
            insertImported = { rows ->
                val fresh = rows.filter { r -> collection.none { it.id == r.id } }
                collection += fresh
                fresh.map { it.id }
            },
            lookupRecordingTitle = { lookup(it) },
            notify = { notices += it },
            sendGapMs = 0, pageGapMs = 0, retryDelaysMs = listOf(0, 0),
            clock = { 1_000_000L },
        )
    }

    private fun track(id: String, artist: String = "Artist", title: String = "Song $id", mbid: String? = null) =
        Track(id = id, title = title, artist = artist, recordingMbid = mbid)

    @Test fun `a heart goes only to services with push on`() = runTest {
        val lfm = FakeProvider("lastfm")
        val lb = FakeProvider("listenbrainz", ref = mbidA)
        val h = Harness(lfm, lb, loved = listOf(track("a")))
        h.settings.setLovePushEnabled("listenbrainz", true)
        h.service.pushLovedNow(track("a"), justAdded = true)
        assertEquals(emptyList(), lfm.loved)
        assertEquals(listOf("a"), lb.loved)
        assertEquals(LoveMark(1_000_000L, mbidA), h.settings.getLovePushedKeys()["a"]!!["listenbrainz"])
    }

    @Test fun `no match or a failure queues a retry and a later success clears it`() = runTest {
        val lb = FakeProvider("listenbrainz", noMatch = setOf("a"))
        val h = Harness(lb, loved = listOf(track("a")))
        h.settings.setLovePushEnabled("listenbrainz", true)
        h.service.pushLovedNow(track("a"), justAdded = true)
        assertTrue(h.settings.getLovePushedKeys().isEmpty())
        assertEquals(setOf("a"), h.service.queuedRetries())
    }

    @Test fun `a retry of a removed track pushes nothing`() = runTest {
        val lfm = FakeProvider("lastfm", failFor = setOf("a"))
        val h = Harness(lfm, loved = listOf(track("a")))
        h.settings.setLovePushEnabled("lastfm", true)
        h.service.pushLovedNow(track("a"), justAdded = true)
        h.collection.clear()
        h.service.pushLovedNow(track("a"))
        assertEquals(emptySet(), h.service.queuedRetries())
    }

    @Test fun `a removal tombstones the love and drops its mark`() = runTest {
        val h = Harness(FakeProvider("listenbrainz"))
        h.settings.setLovePushedKeys(mapOf("a" to mapOf("listenbrainz" to LoveMark(5, mbidB))))
        h.service.onLoveRemoved(track("a", "A", "T"))
        assertTrue(h.settings.getLovePushedKeys().isEmpty())
        assertTrue(h.stones.data[LOVE_IMPORT_BUCKET]!!.containsKey(loveNameKey("A", "T")))
        assertTrue(h.stones.data[MBID_TOMBSTONE_BUCKET]!!.containsKey(mbidB))
        h.service.onLoveAdded(track("a", "A", "T"))
        assertNull(h.stones.data[LOVE_IMPORT_BUCKET])
    }

    @Test fun `Send pushes only what the service lacks and says how it went`() = runTest {
        val lb = FakeProvider("listenbrainz", loves = LoveDescriptor("Love", LoveNeeds.MBID, true), noMatch = setOf("c"))
        val h = Harness(lb, loved = listOf(track("a"), track("b"), track("c")))
        h.settings.setLovePushedKeys(mapOf("a" to mapOf("listenbrainz" to LoveMark(1))))
        val message = h.service.runBackfill("listenbrainz")
        assertEquals(listOf("b"), lb.loved)
        assertEquals("Backfilled 1 love to LISTENBRAINZ (1 skipped: no MBID)", message)
    }

    @Test fun `Send asks for a sign in first`() = runTest {
        val h = Harness(FakeProvider("lastfm", signedIn = false), loved = listOf(track("a")))
        assertEquals("Sign in to LASTFM to sync loved tracks", h.service.runBackfill("lastfm"))
    }

    @Test fun `an import adds new loves marks them for their service and moves the cursor`() = runTest {
        val page = LovedPage(
            listOf(
                Love("Artist", "Song a", lovedAt = 300, service = "lastfm"),
                Love("New", "Track", lovedAt = 200, service = "lastfm"),
            ),
            total = 2, next = null,
        )
        val lfm = FakeProvider("lastfm", pages = listOf(page))
        val h = Harness(lfm, loved = listOf(track("a")))
        assertEquals(LoveImportStart.Ready, h.service.prepareImport("lastfm"))
        val message = h.service.runImport("lastfm")
        assertEquals("Imported 1 from LASTFM. 1 already in your collection, 0 skipped", message)
        val added = h.collection.single { it.title == "Track" }
        assertEquals(200_000L, added.addedAt)
        val marks = h.settings.getLovePushedKeys()
        assertTrue(marks["a"]!!.containsKey("lastfm"))
        assertTrue(marks[added.id]!!.containsKey("lastfm"))
        assertEquals(300L, h.settings.getLoveImportCursors()["lastfm"])
        assertEquals(emptyList(), lfm.loved)
    }

    @Test fun `an import leaves out what the person removed`() = runTest {
        val page = LovedPage(listOf(Love("Gone", "Song", lovedAt = 1, service = "lastfm")), total = 1, next = null)
        val h = Harness(FakeProvider("lastfm", pages = listOf(page)))
        h.service.onLoveRemoved(track("x", "Gone", "Song"))
        assertEquals("Imported 0 from LASTFM. 0 already in your collection, 0 skipped, 1 you removed", h.service.runImport("lastfm"))
    }

    @Test fun `an import with no username says what to add`() = runTest {
        val h = Harness(FakeProvider("lastfm", account = null))
        assertEquals(LoveImportStart.Blocked("Add your LASTFM username first"), h.service.prepareImport("lastfm"))
        assertEquals(listOf("Add your LASTFM username first"), h.notices)
    }

    @Test fun `an import asks before it also loves on another service and sends only what it added`() = runTest {
        val page = LovedPage(listOf(Love("New", "Track", lovedAt = 9, service = "lastfm")), total = 1, next = null)
        val lfm = FakeProvider("lastfm", pages = listOf(page))
        val lb = FakeProvider("listenbrainz")
        val h = Harness(lfm, lb, loved = listOf(track("old")))
        h.settings.setLovePushEnabled("listenbrainz", true)
        val start = h.service.prepareImport("lastfm")
        start as LoveImportStart.Confirm
        assertEquals(
            "Tracks you import from LASTFM will also be loved on LISTENBRAINZ, because “Push loves to LISTENBRAINZ” is on. This can’t be undone from Parachord.",
            start.message,
        )
        assertEquals(LovePhase.CONFIRM, h.service.importProgress.value["lastfm"]?.phase)
        h.service.runImport("lastfm", crossConfirmed = true)
        h.service.idle()
        assertEquals(listOf(h.collection.single { it.title == "Track" }.id), lb.loved)
    }

    @Test fun `a ListenBrainz love with no names is looked up first`() = runTest {
        val page = LovedPage(listOf(Love("", "", "", mbidA, 5, "listenbrainz", needsLookup = true)), total = 1, next = null)
        val h = Harness(
            FakeProvider("listenbrainz", pages = listOf(page)),
            lookup = { RecordingTitleLookup.Found("Radiohead", "Creep", "Pablo Honey", it) },
        )
        h.service.runImport("listenbrainz")
        val row = h.collection.single()
        assertEquals("Creep", row.title)
        assertEquals(mbidA, row.recordingMbid)
    }

    @Test fun `MusicBrainz out of reach holds the cursor`() = runTest {
        val page = LovedPage(listOf(Love("", "", "", mbidA, 5, "listenbrainz", needsLookup = true)), total = 1, next = null)
        val h = Harness(FakeProvider("listenbrainz", pages = listOf(page)), lookup = { RecordingTitleLookup.Transient })
        val message = h.service.runImport("listenbrainz")!!
        assertTrue(message.contains("Couldn’t reach MusicBrainz for 1 of them"))
        assertNull(h.settings.getLoveImportCursors()["listenbrainz"])
    }

    @Test fun `the rows follow the desktop words`() {
        val view = loveRowsView(
            name = "Last.fm",
            loves = LoveDescriptor("Love", LoveNeeds.NAME, true),
            state = LoveRowState(false, true, "Sign in to scrobble first", "Add your Last.fm username first", "Signed out"),
            pushOn = true, importProgress = null, hasImported = true, sendProgress = null, unpushedCount = 3,
        )
        assertEquals("Import loved tracks", view.importLabel)
        assertEquals("Add your Last.fm loves to your Collection", view.importHint)
        assertEquals("Import new", view.importButton)
        assertEquals("Push loves to Last.fm", view.pushLabel)
        assertEquals("Sign in to scrobble first", view.pushHint)
        assertEquals(false, view.pushChecked)
        assertEquals(false, view.sendShown)
    }
}
