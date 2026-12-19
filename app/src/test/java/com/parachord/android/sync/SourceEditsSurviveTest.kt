package com.parachord.android.sync

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.db.dao.AlbumDao
import com.parachord.shared.db.dao.ArtistDao
import com.parachord.shared.db.dao.PlaylistDao
import com.parachord.shared.db.dao.PlaylistTrackDao
import com.parachord.shared.db.dao.SyncPlaylistBaselineDao
import com.parachord.shared.db.dao.SyncPlaylistLinkDao
import com.parachord.shared.db.dao.SyncPlaylistNwayDao
import com.parachord.shared.db.dao.SyncPlaylistSourceDao
import com.parachord.shared.db.dao.SyncSourceDao
import com.parachord.shared.db.dao.TrackDao
import com.parachord.shared.db.dao.TrackProviderIdCacheDao
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.PlaylistTrack
import com.parachord.shared.model.SyncSource
import com.parachord.shared.sync.DeleteResult
import com.parachord.shared.sync.PlaylistSyncMode
import com.parachord.shared.sync.ProviderFeatures
import com.parachord.shared.sync.ProviderPlaylistSelection
import com.parachord.shared.sync.RemoteCreated
import com.parachord.shared.sync.SnapshotKind
import com.parachord.shared.sync.SyncEngine
import com.parachord.shared.sync.SyncProvider
import com.parachord.shared.sync.SyncSettings
import com.parachord.shared.sync.SyncSettingsProvider
import com.parachord.shared.sync.SyncedPlaylist
import com.parachord.shared.sync.TrackTombstoneService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #693: an edit made here stays an edit until the playlist's source has it. A failed
 * push to the source, and the sweep that clears `locallyModified` once the mirrors
 * are caught up, used to turn it into "no edit", and the next change on the source
 * was pulled over it.
 */
class SourceEditsSurviveTest {

    private class Harness(providers: List<SyncProvider>, settings: SyncSettingsProvider) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
        val db = ParachordDb(driver)
        val playlistDao = PlaylistDao(db)
        val playlistTrackDao = PlaylistTrackDao(db)
        val syncSourceDao = SyncSourceDao(db)
        val linkDao = SyncPlaylistLinkDao(db)
        val sourceDao = SyncPlaylistSourceDao(db)

        val engine = SyncEngine(
            db = db,
            driver = driver,
            trackDao = TrackDao(db, driver),
            albumDao = AlbumDao(db),
            artistDao = ArtistDao(db),
            playlistDao = playlistDao,
            playlistTrackDao = playlistTrackDao,
            syncSourceDao = syncSourceDao,
            syncPlaylistLinkDao = linkDao,
            syncPlaylistSourceDao = sourceDao,
            syncPlaylistBaselineDao = SyncPlaylistBaselineDao(db),
            syncPlaylistNwayDao = SyncPlaylistNwayDao(db),
            trackProviderIdCacheDao = TrackProviderIdCacheDao(db),
            settingsStore = settings,
            providers = providers,
            tombstones = TrackTombstoneService(InMemoryTombstoneStore()),
        )

        /** A playlist pulled from Apple Music at 5,000 with one track, "Old". */
        suspend fun seed(lastModified: Long = 5_000L, locallyModified: Boolean = false, title: String = "Old") {
            playlistDao.insert(Playlist(id = ID, name = "Mix", trackCount = 1, createdAt = 1_000L, updatedAt = 1_000L,
                lastModified = lastModified, locallyModified = locallyModified))
            playlistTrackDao.insertAll(listOf(track(title)))
            syncSourceDao.insert(SyncSource(itemId = ID, itemType = "playlist", providerId = "applemusic",
                externalId = "ext1", syncedAt = 5_000L))
            sourceDao.upsert(localPlaylistId = ID, providerId = "applemusic", externalId = "ext1",
                snapshotId = "snap-1", ownerId = null, syncedAt = 5_000L)
            linkDao.upsertWithSnapshot(localPlaylistId = ID, providerId = "applemusic", externalId = "ext1", snapshotId = "snap-1")
        }

        /** An edit saved the way LibraryRepository saves one. */
        suspend fun edit(title: String) {
            val now = System.currentTimeMillis()
            playlistTrackDao.replaceAll(ID, listOf(track(title)))
            playlistDao.update(playlistDao.getById(ID)!!.copy(lastModified = now, updatedAt = now, locallyModified = true))
        }

        /** A playlist made here, already on each of [services] as "ext1". */
        suspend fun seedLocal(vararg services: String) {
            playlistDao.insert(Playlist(id = LOCAL, name = "Mine", trackCount = 1, createdAt = 1_000L, updatedAt = 1_000L,
                lastModified = 9_000L, locallyModified = true))
            playlistTrackDao.insertAll(listOf(track("Edited").copy(playlistId = LOCAL)))
            for (service in services) mirror(LOCAL, service)
        }

        /** [playlistId]'s copy on [service], last sent at 5,000. */
        suspend fun mirror(playlistId: String, service: String) {
            linkDao.upsertWithSnapshot(localPlaylistId = playlistId, providerId = service, externalId = "ext1",
                snapshotId = "snap-1", syncedAt = 5_000L)
            syncSourceDao.insert(SyncSource(itemId = playlistId, itemType = "playlist", providerId = service,
                externalId = "ext1", syncedAt = 5_000L))
        }

        suspend fun titles() = playlistTrackDao.getByPlaylistIdSync(ID).map { it.trackTitle }
    }

    private companion object {
        const val ID = "applemusic-ext1"
        const val LOCAL = "local-1"
        const val LB_ID = "listenbrainz-lb1"
        fun track(title: String) = PlaylistTrack(playlistId = ID, position = 0, trackTitle = title,
            trackArtist = "Artist", trackAppleMusicId = "am-$title", trackRecordingMbid = "mbid-$title")
    }

    private class Provider(override val id: String, private val lists: Boolean = true) : SyncProvider {
        override val displayName = id
        override val features = ProviderFeatures(snapshots = SnapshotKind.DateString)
        var snapshot = "snap-1"
        var refusesWrites = false
        var sourceOnly = false
        /** The user's own playlist, even while writes to it fail. */
        var owned = false
        /** What a create made, listed from then on, as the service would. */
        var created: String? = null
        /** Answers with the tracks it was last sent, as the service would. */
        var echoes = false
        var attempts = 0
        val sent = mutableListOf<List<String>>()
        /** Runs while the service is being talked to, when an edit can land. */
        var duringFetch: suspend () -> Unit = {}
        var duringWrite: suspend () -> Unit = {}

        override suspend fun fetchPlaylists(onProgress: ((Int, Int) -> Unit)?): List<SyncedPlaylist> =
            listOfNotNull(
                if (!lists) null else SyncedPlaylist(entity = Playlist(id = "$id-ext1", name = "Mix"),
                    spotifyId = "ext1", snapshotId = snapshot, trackCount = 1, isOwned = owned || !refusesWrites, sourceOnly = sourceOnly),
                created?.let { SyncedPlaylist(entity = Playlist(id = "$id-new", name = it),
                    spotifyId = "$id-new".removePrefix("$id-"), snapshotId = null, trackCount = 0, isOwned = true) },
            )

        override suspend fun replacePlaylistTracks(externalPlaylistId: String, externalTrackIds: List<String>): String? {
            attempts++
            duringWrite()
            if (refusesWrites) throw RuntimeException("HTTP 403")
            sent += externalTrackIds
            return snapshot
        }

        override suspend fun fetchPlaylistTracks(externalPlaylistId: String): List<PlaylistTrack> {
            duringFetch()
            if (externalPlaylistId == "new") return emptyList()
            if (echoes && sent.isNotEmpty()) return sent.last().map { track(it.substringAfter("-")) }
            return listOf(track("Remote $snapshot"))
        }
        override suspend fun getPlaylistSnapshotId(externalPlaylistId: String): String? = snapshot
        override suspend fun createPlaylist(name: String, description: String?): RemoteCreated {
            created = name
            return RemoteCreated(externalId = "new", snapshotId = null)
        }
        override suspend fun updatePlaylistDetails(externalPlaylistId: String, name: String?, description: String?) {}
        override suspend fun deletePlaylist(externalPlaylistId: String): DeleteResult = DeleteResult.Success
    }

    private class FakeSettings(private val enabled: Set<String>) : SyncSettingsProvider {
        private var dataVersion = 5
        override suspend fun getSyncEngineMode(): String = "legacy"
        override suspend fun isNwayEnabled(): Boolean = false
        override suspend fun isNwayPropagateEnabled(): Boolean = false
        override suspend fun getSyncSettings() = SyncSettings(enabled = true, syncTracks = false,
            syncAlbums = false, syncArtists = false, syncPlaylists = true, pushLocalPlaylists = true)
        override suspend fun getEnabledSyncProviders() = enabled
        override suspend fun getSyncCollectionsForProvider(providerId: String) =
            setOf("playlists")
        override suspend fun getSyncDataVersion() = dataVersion
        override suspend fun setSyncDataVersion(version: Int) { dataVersion = version }
        override suspend fun setLastSyncAt(timestamp: Long) {}
        override suspend fun clearSyncSettings() {}
        override suspend fun getPlaylistSelection(providerId: String) = ProviderPlaylistSelection(PlaylistSyncMode.ALL)
        override suspend fun setPlaylistSelection(providerId: String, selection: ProviderPlaylistSelection) {}
        override suspend fun getPullPlaylists(providerId: String): Set<String> = emptySet()
        override suspend fun setPullPlaylists(providerId: String, externalIds: Set<String>) {}
        override suspend fun getPlaylistChannels(localPlaylistId: String): Set<String>? = null
        override suspend fun setPlaylistChannels(localPlaylistId: String, channels: Set<String>?) {}
        override suspend fun getTrackDedupV1Done(): Boolean = true
        override suspend fun setTrackDedupV1Done() {}
    }

    private suspend fun Harness.sync() {
        val result = engine.syncAll()
        assertTrue("sync must succeed (error=${result.error})", result.success)
    }

    @Test
    fun `an edit the source refused isn't pulled over when the source changes`() = runBlocking {
        val am = Provider("applemusic").apply { refusesWrites = true }
        val h = Harness(listOf(am), FakeSettings(setOf("applemusic")))
        h.seed(lastModified = 9_000L, locallyModified = true, title = "Edited")

        h.sync()
        assertEquals("the push was tried", 1, am.attempts)
        am.snapshot = "snap-2"
        h.sync()
        am.snapshot = "snap-3"
        h.sync()

        assertEquals(listOf("Edited"), h.titles())
    }

    @Test
    fun `a refused edit is sent once the source takes writes again`() = runBlocking {
        val am = Provider("applemusic").apply { refusesWrites = true }
        val h = Harness(listOf(am), FakeSettings(setOf("applemusic")))
        h.seed(lastModified = 9_000L, locallyModified = true, title = "Edited")
        h.sync()

        am.refusesWrites = false
        h.sync()
        assertEquals(listOf(listOf("am-Edited")), am.sent)

        // The source has it: no push again, and its next change is pulled.
        am.snapshot = "snap-2"
        h.sync()
        assertEquals(1, am.sent.size)
        assertEquals(listOf("Remote snap-2"), h.titles())
    }

    @Test
    fun `another mirror taking the edit doesn't stand in for the source`() = runBlocking {
        val am = Provider("applemusic").apply { refusesWrites = true }
        val lb = Provider("listenbrainz", lists = false)
        val h = Harness(listOf(am, lb), FakeSettings(setOf("applemusic", "listenbrainz")))
        h.seed(lastModified = 9_000L, locallyModified = true, title = "Edited")
        h.sync()
        assertEquals("ListenBrainz got the edit", 1, lb.sent.size)

        am.snapshot = "snap-2"
        h.sync()

        assertEquals(listOf("Edited"), h.titles())
    }

    @Test
    fun `an edit made while the source's tracks load is kept and sent next sync`() = runBlocking {
        val am = Provider("applemusic")
        val h = Harness(listOf(am), FakeSettings(setOf("applemusic")))
        h.seed()
        am.snapshot = "snap-2"
        am.duringFetch = { h.edit("Edited") }

        h.sync()
        assertEquals(listOf("Edited"), h.titles())
        am.duringFetch = {}
        h.sync()

        assertEquals(listOf("Edited"), h.titles())
        assertEquals(listOf(listOf("am-Edited")), am.sent)
    }

    @Test
    fun `an edit made during a push is sent next sync`() = runBlocking {
        val am = Provider("applemusic")
        val h = Harness(listOf(am), FakeSettings(setOf("applemusic")))
        h.seed(lastModified = 9_000L, locallyModified = true, title = "First")
        am.duringWrite = { kotlinx.coroutines.delay(5); h.edit("Second") }

        h.sync()
        am.duringWrite = {}
        am.snapshot = "snap-2"
        h.sync()

        assertEquals(listOf("Second"), h.titles())
        assertEquals(listOf(listOf("am-First"), listOf("am-Second")), am.sent)
    }

    @Test
    fun `the service's own playlist always takes the service's version`() = runBlocking {
        val am = Provider("applemusic").apply { refusesWrites = true; sourceOnly = true }
        val h = Harness(listOf(am), FakeSettings(setOf("applemusic")))
        h.seed(lastModified = 9_000L, locallyModified = true, title = "Edited")
        am.snapshot = "snap-2"

        h.sync()

        assertEquals("nothing is sent that can't arrive", 0, am.attempts)
        assertEquals(listOf("Remote snap-2"), h.titles())
    }

    @Test
    fun `an unedited playlist still follows its source`() = runBlocking {
        val am = Provider("applemusic")
        val h = Harness(listOf(am), FakeSettings(setOf("applemusic")))
        h.seed()
        for (n in 2..3) {
            am.snapshot = "snap-$n"
            h.sync()
            assertEquals(listOf("Remote snap-$n"), h.titles())
        }
        assertEquals(0, am.attempts)
    }

    // ── The same for a playlist's other services ──

    /** A playlist pulled from ListenBrainz, edited here, with a copy on Apple Music. */
    private suspend fun Harness.seedWithAppleMusicCopy() {
        playlistDao.insert(Playlist(id = LB_ID, name = "Mix", trackCount = 1, createdAt = 1_000L, updatedAt = 1_000L,
            lastModified = 9_000L, locallyModified = true))
        playlistTrackDao.insertAll(listOf(track("Edited").copy(playlistId = LB_ID)))
        syncSourceDao.insert(SyncSource(itemId = LB_ID, itemType = "playlist", providerId = "listenbrainz",
            externalId = "ext1", syncedAt = 5_000L))
        sourceDao.upsert(localPlaylistId = LB_ID, providerId = "listenbrainz", externalId = "ext1",
            snapshotId = "snap-1", ownerId = null, syncedAt = 5_000L)
        linkDao.upsertWithSnapshot(localPlaylistId = LB_ID, providerId = "listenbrainz", externalId = "ext1", snapshotId = "snap-1")
        mirror(LB_ID, "applemusic")
    }

    @Test
    fun `an edit a copy refused is sent to it again`() = runBlocking {
        val am = Provider("applemusic").apply { refusesWrites = true; owned = true }
        val lb = Provider("listenbrainz")
        val h = Harness(listOf(am, lb), FakeSettings(setOf("applemusic", "listenbrainz")))
        h.seedWithAppleMusicCopy()
        h.sync()
        assertEquals("the source got it", 1, lb.sent.size)

        am.refusesWrites = false
        h.sync()
        assertEquals(listOf(listOf("am-Edited")), am.sent)

        // Both have it: nothing more is sent.
        h.sync()
        assertEquals(1, am.sent.size)
        assertEquals(1, lb.sent.size)
        assertEquals(false, h.playlistDao.getById(LB_ID)!!.locallyModified)
    }

    @Test
    fun `a copy that keeps refusing doesn't make the others take the edit again`() = runBlocking {
        val am = Provider("applemusic")
        val lb = Provider("listenbrainz").apply { refusesWrites = true; owned = true }
        val h = Harness(listOf(am, lb), FakeSettings(setOf("applemusic", "listenbrainz")))
        h.seedLocal("applemusic", "listenbrainz")

        repeat(3) { h.sync() }

        assertEquals("Apple Music got it once", 1, am.sent.size)
        assertTrue("the other is tried each sync", lb.attempts >= 3)
    }

    @Test
    fun `an edit reaches every copy — not just the first`() = runBlocking {
        val am = Provider("applemusic")
        val lb = Provider("listenbrainz").apply { echoes = true }
        val h = Harness(listOf(lb, am), FakeSettings(setOf("applemusic", "listenbrainz")))
        h.seedLocal("applemusic", "listenbrainz")
        // Pulled from a service that isn't syncing now, so only the push loop sends it.
        h.sourceDao.upsert(localPlaylistId = LOCAL, providerId = "tidal", externalId = "t1",
            snapshotId = null, ownerId = null, syncedAt = 5_000L)

        repeat(2) { h.sync() }

        assertEquals(1, lb.sent.size)
        assertEquals(1, am.sent.size)
    }

    @Test
    fun `a new copy whose tracks didn't arrive never replaces the playlist — and is filled later`() = runBlocking {
        val am = Provider("applemusic", lists = false).apply { refusesWrites = true }
        val h = Harness(listOf(am), FakeSettings(setOf("applemusic")))
        h.seedLocal()

        h.sync()
        assertEquals("the copy was made", "Mine", am.created)
        h.sync()
        assertEquals("the playlist keeps its tracks", listOf("Edited"),
            h.playlistTrackDao.getByPlaylistIdSync(LOCAL).map { it.trackTitle })
        assertEquals("and stays one playlist", listOf(LOCAL), h.playlistDao.getAllSync().map { it.id })

        am.refusesWrites = false
        h.sync()
        assertEquals(listOf(listOf("am-Edited")), am.sent)
    }
}
