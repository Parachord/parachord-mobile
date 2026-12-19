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
import com.parachord.shared.sync.RemotePresence
import com.parachord.shared.sync.SnapshotKind
import com.parachord.shared.sync.SpotifySyncProvider
import com.parachord.shared.sync.SyncEngine
import com.parachord.shared.sync.SyncProvider
import com.parachord.shared.sync.SyncSettings
import com.parachord.shared.sync.SyncSettingsProvider
import com.parachord.shared.sync.SyncedPlaylist
import com.parachord.shared.sync.TombstoneStore
import com.parachord.shared.sync.Tombstone
import com.parachord.shared.sync.TrackTombstoneService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Integration coverage for the probe-gated dead-mirror reconcile wired into
 * [SyncEngine.syncPlaylists]. Two workstreams:
 *   B) the removal cleanups only delete a non-local pull-sourced row when the
 *      provider's targeted existence probe CONFIRMS a 404 — a partial/transient
 *      fetch must never mass-delete (tests B1/B2).
 *   A) the push dedup's stale-link branch probes before re-creating: confirmed
 *      gone → detach (override-exclude + drop link); still-exists → keep the
 *      link, never re-create (tests A1/A2).
 *
 * Mirrors the in-memory JDBC harness from NwaySourceAuthorityTest, with a
 * settings fake that actually STORES channel overrides (so detach is assertable)
 * and a provider fake whose fetch list + existence probe are both controllable.
 */
class DeadMirrorReconcileIntegrationTest {

    // ── B1 — helper path: a partial fetch must NOT delete a still-live AM-sourced row ──
    @Test
    fun `B1 helper — partial fetch keeps a non-local provider-sourced playlist`() = runBlocking {
        val am = FakeProvider("applemusic")
        val h = Harness(listOf(am))
        // A non-local, applemusic-sourced row (a pulled AM playlist).
        h.seed("applemusic-keepme", "Keep Me", sourceUrl = null)
        h.seedSource("applemusic-keepme", "applemusic", "keepme-ext")
        // The fetch came back EMPTY (truncated/partial) but the playlist still
        // exists — the probe says so.
        am.remotePlaylistsList = emptyList()
        am.goneExternalIds = emptySet() // "keepme-ext" still exists

        h.engine.syncAll()

        assertNotNull(
            "a still-live mirror absent from a partial fetch must NOT be removed",
            h.playlistDao.getById("applemusic-keepme"),
        )
        assertTrue(
            "its sync_source survives (not falsely cleaned up)",
            h.syncSourceDao.getByProvider("applemusic", "playlist").isNotEmpty(),
        )
    }

    // NOTE: the inline Spotify pull path (`syncPlaylists`) casts its provider to
    // the concrete SpotifySyncProvider, so it can't be exercised with a fake the
    // way the generic per-provider helper can. It reuses the SAME
    // `confirmedGoneMirrors` removal gate as the helper path (covered by B1) and
    // the pure-function tests, plus on-device verification.

    // ── A1 — confirmed-gone mirror on a local-* row: detach (drop link + override-exclude), preserve other live mirrors ──
    @Test
    fun `A1 detach — confirmed-gone mirror drops link and excludes provider, preserving the live one`() = runBlocking {
        val am = FakeProvider("applemusic")
        val h = Harness(listOf(am))
        // A user-created local playlist mirrored to BOTH Apple Music (now deleted)
        // and ListenBrainz (still live; no LB provider in this run).
        h.seed("local-x", "My Mix", sourceUrl = null)
        h.linkMirror("local-x", "applemusic", "am-dead")
        h.linkMirror("local-x", "listenbrainz", "lb-live")
        am.remotePlaylistsList = emptyList()
        am.goneExternalIds = setOf("am-dead") // probe → 404

        h.engine.syncAll()

        assertEquals(
            "channel override now excludes the dead provider but keeps the live LB mirror",
            setOf("listenbrainz"),
            h.settings.getPlaylistChannels("local-x"),
        )
        assertNull(
            "the dead Apple Music link is dropped",
            h.linkDao.selectForLink("local-x", "applemusic"),
        )
        assertNotNull(
            "the live ListenBrainz link is untouched",
            h.linkDao.selectForLink("local-x", "listenbrainz"),
        )
        assertNotNull(
            "the local playlist row itself is never deleted",
            h.playlistDao.getById("local-x"),
        )
        assertEquals("no new mirror was created", 0, am.createCount)
    }

    // ── A1b — #527: deleted between the list fetch and the push ─────────────────────
    @Test
    fun `A1b a 404 on a listed mirror is not re-created and detaches on the next sync`() = runBlocking {
        val lb = FakeProvider("listenbrainz")
        val h = Harness(listOf(lb))
        h.seed("local-z", "Race", sourceUrl = null)
        h.linkMirror("local-z", "listenbrainz", "lb-race")
        h.playlistTrackDao.replaceAll("local-z", listOf(track("local-z", 0, appleMusicId = null).copy(trackRecordingMbid = "mbid-1")))
        lb.remotePlaylistsList = listOf(synced("local-z", "lb-race", "Race", "s1"))
        lb.replaceFailure = com.parachord.shared.api.ListenBrainzHttpException(404, "gone")
        lb.tracksById = emptyMap()

        h.engine.syncAll()

        assertEquals("the failed push attempted the replace", 1, lb.replaceAttempts)
        assertNotNull("this cycle keeps the link, since the list still showed it", h.linkDao.selectForLink("local-z", "listenbrainz"))
        assertEquals("nothing is re-created", 0, lb.createCount)

        // The next list no longer has it, and the probe confirms the 404.
        lb.remotePlaylistsList = emptyList()
        lb.goneExternalIds = setOf("lb-race")

        h.engine.syncAll()

        assertNull("the dead link is dropped", h.linkDao.selectForLink("local-z", "listenbrainz"))
        assertEquals("the provider is excluded so it stays gone", emptySet<String>(), h.settings.getPlaylistChannels("local-z"))
        assertEquals("no further push reached the dead mirror", 1, lb.replaceAttempts)
        assertEquals("still nothing re-created", 0, lb.createCount)
    }

    // ── A2 — stale link but probe says it EXISTS (partial fetch): keep the link, never re-create ──
    @Test
    fun `A2 partial — stale link with probe-exists is kept and not re-created`() = runBlocking {
        val am = FakeProvider("applemusic")
        val h = Harness(listOf(am))
        h.seed("local-y", "Keepers", sourceUrl = null)
        h.linkMirror("local-y", "applemusic", "am-live")
        am.remotePlaylistsList = emptyList() // partial fetch: the mirror is absent…
        am.goneExternalIds = emptySet()       // …but the probe says it still EXISTS

        h.engine.syncAll()

        assertNotNull(
            "a stale-in-fetch but still-live link must be KEPT, not cleared",
            h.linkDao.selectForLink("local-y", "applemusic"),
        )
        assertNull(
            "no override is written when the mirror still exists",
            h.settings.getPlaylistChannels("local-y"),
        )
        assertEquals("the push loop did NOT re-create a duplicate mirror", 0, am.createCount)
    }

    // ── B3 — a playlist deleted on its source stays here, tracks and all (#693) ──
    @Test
    fun `B3 a playlist deleted on its source is kept here and no longer synced with it`() = runBlocking {
        val am = FakeProvider("applemusic")
        val h = Harness(listOf(am))
        h.seed("applemusic-gone", "Deleted Upstream", sourceUrl = null)
        h.seedSource("applemusic-gone", "applemusic", "gone-ext")
        h.playlistTrackDao.insertAll(listOf(track("applemusic-gone", 0, appleMusicId = "1")))
        am.remotePlaylistsList = emptyList()
        am.goneExternalIds = setOf("gone-ext") // probe → 404

        h.engine.syncAll()
        h.engine.syncAll() // and the next sync doesn't make it again there

        assertNotNull("the playlist stays", h.playlistDao.getById("applemusic-gone"))
        assertEquals("with its tracks", 1, h.playlistTrackDao.getByPlaylistIdSync("applemusic-gone").size)
        assertNull("it's no longer synced from there", h.syncSourceDao.get("applemusic-gone", "playlist", "applemusic"))
        assertEquals("its Apple Music icon goes", emptySet<String>(), h.settings.getPlaylistChannels("applemusic-gone"))
        assertEquals("nothing is made on Apple Music", 0, am.createCount)
    }

    // ── B-mass — an implausible mass disappearance is treated as a partial fetch (floor) ──
    @Test
    fun `B mass-floor — over-floor suspected mirrors are NOT removed`() = runBlocking {
        val am = FakeProvider("applemusic")
        val h = Harness(listOf(am))
        // 31 non-local AM-sourced rows; the fetch dropped ALL of them at once,
        // which is almost certainly partial, so the floor (30) skips the whole
        // reconcile WITHOUT probing or removing any — even though every probe
        // WOULD have said "gone".
        val ids = (0 until 31).map { "applemusic-mass-$it" }
        for ((i, id) in ids.withIndex()) {
            h.seed(id, "Mass $i", sourceUrl = null)
            h.seedSource(id, "applemusic", "mass-ext-$i")
        }
        am.remotePlaylistsList = emptyList()
        am.goneExternalIds = ids.indices.map { "mass-ext-$it" }.toSet()

        h.engine.syncAll()

        assertEquals(
            "the mass-disappearance floor refuses to remove any row on a likely-partial fetch",
            31,
            ids.count { h.playlistDao.getById(it) != null },
        )
    }

    // ── A3 — single dead mirror → the override goes EMPTY (not null), link dropped ──
    @Test
    fun `A3 detach — single dead mirror writes an empty override and drops the link`() = runBlocking {
        val am = FakeProvider("applemusic")
        val h = Harness(listOf(am))
        h.seed("local-w", "Solo", sourceUrl = null)
        h.linkMirror("local-w", "applemusic", "am-only")
        am.remotePlaylistsList = emptyList()
        am.goneExternalIds = setOf("am-only")

        h.engine.syncAll()

        assertEquals(
            "detaching the only mirror leaves an EMPTY override (syncs with nothing), not null",
            emptySet<String>(),
            h.settings.getPlaylistChannels("local-w"),
        )
        assertNull("the dead link is dropped", h.linkDao.selectForLink("local-w", "applemusic"))
        assertNotNull("the local row survives", h.playlistDao.getById("local-w"))
    }

    // ── A-mass — over-floor stale push links → no detach-probe, all links + overrides intact ──
    @Test
    fun `A mass-floor — over-floor stale links skip the detach-probe and keep every link`() = runBlocking {
        val am = FakeProvider("applemusic")
        val h = Harness(listOf(am))
        // 31 user-created local playlists, each mirrored ONLY to Apple Music. The
        // provider fetch came back EMPTY (truncated/partial), so every link looks
        // stale (absent from remoteById). Even though each probe WOULD report a
        // 404, the mass-floor (30) must treat this as a partial fetch and skip the
        // dead-mirror detach-probe entirely — no probing, no detaching, no
        // re-creation. (Companion to `B mass-floor` on the removal side.)
        val ids = (0 until 31).map { "local-mass-$it" }
        for ((i, id) in ids.withIndex()) {
            h.seed(id, "Mass $i", sourceUrl = null)
            h.linkMirror(id, "applemusic", "am-dead-$i")
        }
        am.remotePlaylistsList = emptyList()
        am.goneExternalIds = ids.indices.map { "am-dead-$it" }.toSet() // every probe WOULD say GONE

        h.engine.syncAll()

        assertEquals(
            "no stale link is dropped — the mass-floor refuses to detach on a likely-partial fetch",
            31,
            ids.count { h.linkDao.selectForLink(it, "applemusic") != null },
        )
        assertTrue(
            "no channel override is written for any playlist (nothing was detached)",
            ids.all { h.settings.getPlaylistChannels(it) == null },
        )
        assertEquals(
            "the detach-probe never ran (no probe-storm through the rate-limit gate)",
            0,
            am.probeCount,
        )
        assertEquals("no mirror was re-created", 0, am.createCount)
    }

    // ── A4 — a pre-existing override is respected: detach never re-enables a user-disabled provider ──
    @Test
    fun `A4 detach — respects a pre-existing override and never re-enables a disabled provider`() = runBlocking {
        val am = FakeProvider("applemusic")
        val h = Harness(listOf(am))
        // User syncs this playlist ONLY to Apple Music (override excludes the live
        // ListenBrainz mirror). AM then dies. Detach must NOT resurrect LB.
        h.seed("local-z", "Curated", sourceUrl = null)
        h.linkMirror("local-z", "applemusic", "am-dead")
        h.linkMirror("local-z", "listenbrainz", "lb-live")
        h.settings.setPlaylistChannels("local-z", setOf("applemusic"))
        am.remotePlaylistsList = emptyList()
        am.goneExternalIds = setOf("am-dead")

        h.engine.syncAll()

        assertEquals(
            "override goes empty — the user's disabled ListenBrainz is NOT resurrected",
            emptySet<String>(),
            h.settings.getPlaylistChannels("local-z"),
        )
        assertNull("the dead AM link is dropped", h.linkDao.selectForLink("local-z", "applemusic"))
        assertNotNull("the live (but user-disabled) LB link is left intact", h.linkDao.selectForLink("local-z", "listenbrainz"))
    }

    // ── C1 — stale CHIP on a surviving multi-mirror row: drop the chip, keep the playlist + other mirror ──
    @Test
    fun `C1 stale-chip — prefix-derived LB chip on a surviving row is dropped, other mirror kept`() = runBlocking {
        val lb = FakeProvider("listenbrainz")
        val h = Harness(listOf(lb))
        // A `listenbrainz-*` row (its LB chip is PREFIX-derived — no sync_source) that
        // ALSO mirrors to Spotify. The user deleted it on ListenBrainz; the row survives
        // (it has the Spotify mirror). It's not a push candidate for LB and has no LB
        // push-link, so neither the push detach nor the source-row removal touches it —
        // only the stale-chip reconcile can drop the dead chip.
        h.seed("listenbrainz-deadmbid", "Shared Mix", sourceUrl = null)
        h.linkMirror("listenbrainz-deadmbid", "spotify", "sp-live")
        lb.remotePlaylistsList = emptyList()
        lb.goneExternalIds = setOf("deadmbid") // probe → 404

        h.engine.syncAll()

        assertNotNull("the playlist is kept (chip drop is non-destructive)", h.playlistDao.getById("listenbrainz-deadmbid"))
        assertEquals(
            "the dead ListenBrainz chip is dropped; the Spotify mirror stays",
            setOf("spotify"),
            h.settings.getPlaylistChannels("listenbrainz-deadmbid"),
        )
        assertNotNull("the Spotify link is untouched", h.linkDao.selectForLink("listenbrainz-deadmbid", "spotify"))
    }

    // ── C2 — stale CHIP on an LB-only survivor: chip dropped (empty override), playlist KEPT (never deleted) ──
    @Test
    fun `C2 stale-chip — LB-only prefix chip is dropped to an empty override, playlist kept`() = runBlocking {
        val lb = FakeProvider("listenbrainz")
        val h = Harness(listOf(lb))
        h.seed("listenbrainz-solo", "Solo", sourceUrl = null) // prefix LB chip, no sync_source, no other mirror
        lb.remotePlaylistsList = emptyList()
        lb.goneExternalIds = setOf("solo")

        h.engine.syncAll()

        assertNotNull("never deletes the playlist — the chip just goes away", h.playlistDao.getById("listenbrainz-solo"))
        assertEquals(
            "the only chip is dropped → empty override (syncs with nothing), not null",
            emptySet<String>(),
            h.settings.getPlaylistChannels("listenbrainz-solo"),
        )
    }

    // ── C3 — probe says the chip's remote EXISTS (partial fetch): chip kept, no override ──
    @Test
    fun `C3 stale-chip — a probe-exists chip is kept (partial-fetch safety)`() = runBlocking {
        val lb = FakeProvider("listenbrainz")
        val h = Harness(listOf(lb))
        h.seed("listenbrainz-live", "Live", sourceUrl = null)
        lb.remotePlaylistsList = emptyList() // absent from the (partial) fetch…
        lb.goneExternalIds = emptySet()       // …but the probe says it still EXISTS

        h.engine.syncAll()

        assertNull(
            "a still-live chip is NOT detached on a partial fetch (no override written)",
            h.settings.getPlaylistChannels("listenbrainz-live"),
        )
    }

    // ── D1 — a pull source the provider's LIST left out is fetched by id and pulled ──
    @Test
    fun `D1 unlisted pull source — fetched by id and refreshed, not probed`() = runBlocking {
        val am = FakeProvider("applemusic")
        val h = Harness(listOf(am))
        // A pulled Apple Music playlist whose tracks predate the catalog-id fix.
        h.seed("applemusic-unlisted", "Ruled By Women", sourceUrl = null)
        h.seedSource("applemusic-unlisted", "applemusic", "unlisted")
        h.playlistTrackDao.insertAll(listOf(track("applemusic-unlisted", 0, appleMusicId = null)))
        // Apple's library list leaves it out, but it exists and answers by id.
        am.remotePlaylistsList = emptyList()
        am.byId = mapOf("unlisted" to synced("applemusic-unlisted", "unlisted", "Ruled By Women", "2026-10-30T00:00:00Z"))
        am.tracksById = mapOf("unlisted" to listOf(track("applemusic-unlisted", 0, appleMusicId = "1440000001")))

        h.engine.syncAll()

        assertEquals(
            "the playlist is re-pulled: its tracks now carry the Apple Music id",
            listOf("1440000001"),
            h.playlistTrackDao.getByPlaylistIdSync("applemusic-unlisted").map { it.trackAppleMusicId },
        )
        assertEquals(
            "the link records the fetched snapshot",
            "2026-10-30T00:00:00Z",
            h.linkDao.selectForLink("applemusic-unlisted", "applemusic")?.snapshotId,
        )
        assertEquals("a playlist fetched by id needs no existence probe", 0, am.probeCount)
        assertEquals("the local name is passed for a nameless answer", "Ruled By Women", am.lastKnownName)
        assertNotNull(h.playlistDao.getById("applemusic-unlisted"))
    }

    // ── D2 — fetchPlaylist only runs for this provider's OWN pull sources ──
    @Test
    fun `D2 unlisted — a push mirror missing from the list is not fetched by id`() = runBlocking {
        val am = FakeProvider("applemusic")
        val h = Harness(listOf(am))
        // Pulled from Spotify, mirrored to Apple Music (link only, no AM sync_source).
        h.seed("spotify-x", "Mirrored", sourceUrl = null)
        h.seedSource("spotify-x", "spotify", "sp-x")
        h.linkMirror("spotify-x", "applemusic", "am-x")
        am.remotePlaylistsList = emptyList()
        am.byId = mapOf("am-x" to synced("spotify-x", "am-x", "Mirrored", "s1"))

        h.engine.syncAll()

        assertEquals("fetchPlaylist isn't called for a push mirror", 0, am.fetchByIdCount)
    }

    private companion object {
        const val CONTROL = "control-ext"
    }

    // ── #1009: a 404 counts only while the service is answering ──

    /** Every kind of mirror that a confirmed 404 acts on, all answering 404 at once. */
    private suspend fun Harness.seedOneOfEach(am: FakeProvider) {
        seed("applemusic-pulled", "Pulled", sourceUrl = null)
        seedSource("applemusic-pulled", "applemusic", "pulled-ext")
        seed("local-pushed", "Pushed", sourceUrl = null)
        linkMirror("local-pushed", "applemusic", "pushed-ext")
        seed("applemusic-chip", "Chip", sourceUrl = null) // its icon comes from the id alone
        am.goneExternalIds = setOf("pulled-ext", "pushed-ext", "chip")
    }

    private suspend fun Harness.assertNothingActedOn(am: FakeProvider) {
        assertTrue("the source row stays", syncSourceDao.getByProvider("applemusic", "playlist").any { it.itemId == "applemusic-pulled" })
        assertNotNull("the link stays", linkDao.selectForLink("local-pushed", "applemusic"))
        for (id in listOf("applemusic-pulled", "local-pushed", "applemusic-chip")) {
            assertNotNull(playlistDao.getById(id))
            assertNull("$id keeps its channels", settings.getPlaylistChannels(id))
        }
        assertEquals("no duplicate is made", 0, am.createCount)
    }

    @Test
    fun `E1 outage — nothing is acted on when the listed playlist 404s too`() = runBlocking {
        val am = FakeProvider("applemusic")
        val h = Harness(listOf(am))
        h.seedOneOfEach(am)
        am.goneExternalIds += CONTROL

        h.engine.syncAll()

        assertTrue("the listed playlist was asked about", CONTROL in am.probed)
        h.assertNothingActedOn(am)
    }

    @Test
    fun `E2 outage — nothing is acted on when the service can't answer for the listed playlist`() = runBlocking {
        val am = FakeProvider("applemusic")
        val h = Harness(listOf(am))
        h.seedOneOfEach(am)
        am.unknownExternalIds = setOf(CONTROL)

        h.engine.syncAll()

        h.assertNothingActedOn(am)
    }

    @Test
    fun `E3 an empty list confirms nothing`() = runBlocking {
        val am = FakeProvider("applemusic")
        val h = Harness(listOf(am))
        h.seedOneOfEach(am)
        am.listsControl = false

        h.engine.syncAll()

        h.assertNothingActedOn(am)
    }

    @Test
    fun `E4 one 404 while the service is answering acts on that playlist alone`() = runBlocking {
        val am = FakeProvider("applemusic")
        val h = Harness(listOf(am))
        h.seedOneOfEach(am)
        am.goneExternalIds = setOf("pushed-ext")

        h.engine.syncAll()

        assertNull(h.linkDao.selectForLink("local-pushed", "applemusic"))
        assertNotNull(h.syncSourceDao.get("applemusic-pulled", "playlist", "applemusic"))
        assertNull(h.settings.getPlaylistChannels("applemusic-chip"))
        assertEquals("the listed playlist is asked about last, once", listOf("pushed-ext", CONTROL), am.probed.take(2))
        assertEquals(1, am.probed.count { it == CONTROL })
    }

    @Test
    fun `E5 without a 404 there is no extra request`() = runBlocking {
        val am = FakeProvider("applemusic")
        val h = Harness(listOf(am))
        h.seedOneOfEach(am)
        am.goneExternalIds = emptySet()

        h.engine.syncAll()

        assertTrue("the missing ones were asked about", am.probed.isNotEmpty())
        assertTrue("the listed one was not", CONTROL !in am.probed)
    }

    private fun synced(localId: String, externalId: String, name: String, snapshot: String) = SyncedPlaylist(
        entity = Playlist(
            id = localId, name = name, trackCount = 1, createdAt = 1_000L, updatedAt = 1_000L,
            lastModified = 1_000L, locallyModified = false,
        ),
        spotifyId = externalId,
        snapshotId = snapshot,
        trackCount = 1,
        isOwned = true,
    )

    private fun track(playlistId: String, position: Int, appleMusicId: String?) = PlaylistTrack(
        playlistId = playlistId, position = position, trackTitle = "Thinning", trackArtist = "Snail Mail",
        trackResolver = "applemusic", trackAppleMusicId = appleMusicId,
    )

    // ──────────────────────────────────────────────────────────────────────
    // Harness
    // ──────────────────────────────────────────────────────────────────────

    private class Harness(providers: List<FakeProvider>) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ParachordDb.Schema.create(it) }
        val db = ParachordDb(driver)
        val playlistDao = PlaylistDao(db)
        val linkDao = SyncPlaylistLinkDao(db)
        val sourceDao = SyncPlaylistSourceDao(db)
        val syncSourceDao = SyncSourceDao(db)
        val playlistTrackDao = PlaylistTrackDao(db)
        val settings = ChannelStoringSettings(providers.map { it.id }.toSet())

        val engine = SyncEngine(
            db = db, driver = driver, trackDao = TrackDao(db, driver), albumDao = AlbumDao(db),
            artistDao = ArtistDao(db), playlistDao = playlistDao, playlistTrackDao = playlistTrackDao,
            syncSourceDao = syncSourceDao, syncPlaylistLinkDao = linkDao, syncPlaylistSourceDao = sourceDao,
            syncPlaylistBaselineDao = SyncPlaylistBaselineDao(db), syncPlaylistNwayDao = SyncPlaylistNwayDao(db),
            trackProviderIdCacheDao = TrackProviderIdCacheDao(db),
            settingsStore = settings, providers = providers,
            tombstones = TrackTombstoneService(InMemTombstoneStore()),
        )

        suspend fun seed(id: String, name: String, sourceUrl: String?) {
            playlistDao.insert(
                Playlist(
                    id = id, name = name, trackCount = 0, createdAt = 1_000L, updatedAt = 1_000L,
                    lastModified = 1_000L, locallyModified = false, sourceUrl = sourceUrl,
                ),
            )
        }

        suspend fun linkMirror(localId: String, providerId: String, externalId: String) =
            linkDao.upsertWithSnapshot(localId, providerId, externalId, snapshotId = null, syncedAt = 1_000L)

        /** Seed a pulled (non-local) playlist's pull source — BOTH the generic
         *  `sync_source` row the removal cleanup keys on AND the `sync_playlist_source`
         *  pull-source row (so the push loop's syncedFrom guard skips it). */
        suspend fun seedSource(localId: String, providerId: String, externalId: String) {
            syncSourceDao.insert(
                SyncSource(itemId = localId, itemType = "playlist", providerId = providerId, externalId = externalId, syncedAt = 1_000L),
            )
            sourceDao.upsert(localId, providerId, externalId, snapshotId = null, ownerId = null, syncedAt = 1_000L)
        }
    }

    // Settings fake that STORES channel overrides (the real no-op fake can't
    // assert detach). N-way disabled (orthogonal); high data-version skips the
    // one-time Spotify dedup migration.
    private class ChannelStoringSettings(private val enabled: Set<String>) : SyncSettingsProvider {
        private val channels = mutableMapOf<String, Set<String>>()
        override suspend fun getSyncSettings() = SyncSettings(
            enabled = true, syncTracks = false, syncAlbums = false, syncArtists = false,
            syncPlaylists = true, pushLocalPlaylists = true,
        )
        override suspend fun getEnabledSyncProviders() = enabled
        override suspend fun getSyncCollectionsForProvider(providerId: String) = setOf("playlists")
        override suspend fun getSyncDataVersion() = 999
        override suspend fun setSyncDataVersion(version: Int) {}
        override suspend fun setLastSyncAt(timestamp: Long) {}
        override suspend fun clearSyncSettings() {}
        override suspend fun getPlaylistSelection(providerId: String) = ProviderPlaylistSelection(PlaylistSyncMode.ALL)
        override suspend fun setPlaylistSelection(providerId: String, selection: ProviderPlaylistSelection) {}
        override suspend fun getPullPlaylists(providerId: String): Set<String> = emptySet()
        override suspend fun setPullPlaylists(providerId: String, externalIds: Set<String>) {}
        override suspend fun getPlaylistChannels(localPlaylistId: String): Set<String>? = channels[localPlaylistId]
        override suspend fun setPlaylistChannels(localPlaylistId: String, channels: Set<String>?) {
            if (channels == null) this.channels.remove(localPlaylistId) else this.channels[localPlaylistId] = channels
        }
        override suspend fun getTrackDedupV1Done(): Boolean = true
        override suspend fun setTrackDedupV1Done() {}
        override suspend fun isNwayEnabled(): Boolean = false
        override suspend fun isNwayPropagateEnabled(): Boolean = false
    }

    private class InMemTombstoneStore : TombstoneStore {
        private var data: MutableMap<String, MutableMap<String, Tombstone>> = mutableMapOf()
        override fun read() = data
        override fun write(d: Map<String, Map<String, Tombstone>>) {
            data = d.mapValues { it.value.toMutableMap() }.toMutableMap()
        }
    }

    // Provider fake: fetch list + existence probe are independently controllable.
    private class FakeProvider(override val id: String) : SyncProvider {
        override val displayName = "$id (dead-mirror fake)"
        override val features = ProviderFeatures(snapshots = SnapshotKind.None)

        var remotePlaylistsList: List<SyncedPlaylist> = emptyList()
        var goneExternalIds: Set<String> = emptySet()
        var createCount = 0
            private set
        var probeCount = 0
            private set

        var byId: Map<String, SyncedPlaylist> = emptyMap()
        var tracksById: Map<String, List<PlaylistTrack>> = emptyMap()
        var fetchByIdCount = 0
            private set

        /** A live playlist the service lists, which is what a 404 is checked against (#1009). */
        var listsControl = true

        override suspend fun fetchPlaylists(onProgress: ((current: Int, total: Int) -> Unit)?): List<SyncedPlaylist> =
            if (!listsControl) remotePlaylistsList else remotePlaylistsList + SyncedPlaylist(
                entity = Playlist(id = "$id-$CONTROL", name = "Control", writable = true),
                spotifyId = CONTROL, snapshotId = null, trackCount = 0, isOwned = true,
            )

        var lastKnownName: String? = null
            private set

        override suspend fun fetchPlaylist(externalPlaylistId: String, knownName: String?): SyncedPlaylist? {
            fetchByIdCount++
            lastKnownName = knownName
            return byId[externalPlaylistId]
        }

        /** Ids the service can't answer for (an error, a rate limit). */
        var unknownExternalIds: Set<String> = emptySet()
        val probed = mutableListOf<String>()

        override suspend fun remotePlaylistPresence(externalPlaylistId: String): RemotePresence {
            probeCount++
            probed += externalPlaylistId
            return when (externalPlaylistId) {
                in goneExternalIds -> RemotePresence.Gone
                in unknownExternalIds -> RemotePresence.Unknown
                else -> RemotePresence.Exists
            }
        }

        override suspend fun fetchPlaylistTracks(externalPlaylistId: String): List<PlaylistTrack> =
            tracksById[externalPlaylistId].orEmpty()
        override suspend fun getPlaylistSnapshotId(externalPlaylistId: String): String? = null
        override suspend fun createPlaylist(name: String, description: String?): RemoteCreated {
            createCount++
            return RemoteCreated(externalId = "$id-new-$createCount", snapshotId = null)
        }
        var replaceFailure: Exception? = null
        var replaceAttempts = 0
            private set

        override suspend fun replacePlaylistTracks(externalPlaylistId: String, externalTrackIds: List<String>): String? {
            replaceAttempts++
            replaceFailure?.let { throw it }
            return null
        }
        override suspend fun updatePlaylistDetails(externalPlaylistId: String, name: String?, description: String?) {}
        override suspend fun deletePlaylist(externalPlaylistId: String): DeleteResult = DeleteResult.Success
    }
}
