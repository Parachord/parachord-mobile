package com.parachord.shared.loves

import com.parachord.shared.model.Track
import com.parachord.shared.sync.Tombstone
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The loved-tracks import's pure core (#861): desktop's `love-import` vectors. */
class LoveImportTest {
    private val mbidA = "8f28b6df-1788-46ea-a7a4-3a0f30e10482"
    private val mbidB = "11111111-2222-3333-4444-555555555555"

    private fun love(artist: String, title: String, lovedAt: Long? = 1_700_000_000, mbid: String? = null, album: String = "", service: String = "lastfm") =
        Love(artist, title, album, mbid, lovedAt, service)

    private fun row(id: String, artist: String, title: String, mbid: String? = null) =
        Track(id = id, title = title, artist = artist, recordingMbid = mbid)

    // ── Parsing ──

    @Test fun `Last fm page maps names and dates and drops the mbid`() {
        val page = parseLastfmLovedPage(Json.parseToJsonElement("""
            {"lovedtracks":{"@attr":{"page":"1","totalPages":"281","total":"842"},"track":[
              {"artist":{"name":"Radiohead","mbid":"x"},"name":"Creep","mbid":"$mbidA","date":{"uts":"1735689600"}},
              {"artist":{"name":"Tokyo Jihen"},"name":"修羅場","date":{"uts":"1704067200"}},
              {"artist":{"name":"Low"},"name":"Words"},
              {"artist":{"#text":"New Order"},"name":"Temptation","date":{"uts":"1609459200"}},
              {"artist":{"name":""},"name":"Nameless"}
            ]}}
        """))
        assertEquals(842, page.total)
        assertEquals(281, page.totalPages)
        assertEquals(5, page.returned)
        assertEquals(1, page.skipped)
        assertEquals(Love("Radiohead", "Creep", "", null, 1735689600, "lastfm"), page.loves[0])
        assertEquals("修羅場", page.loves[1].title)
        assertNull(page.loves[2].lovedAt)
        assertEquals("New Order", page.loves[3].artist)
    }

    @Test fun `a one-track Last fm page has the track as an object`() {
        val page = parseLastfmLovedPage(Json.parseToJsonElement(
            """{"lovedtracks":{"@attr":{"total":"1","totalPages":"1"},"track":{"artist":{"name":"Wire"},"name":"Outdoor Miner","date":{"uts":"1"}}}}"""))
        assertEquals(1, page.loves.size)
        assertEquals("Wire", page.loves[0].artist)
    }

    @Test fun `ListenBrainz feedback keeps MBIDs and marks a nameless one for lookup`() {
        val page = parseListenbrainzFeedbackPage(Json.parseToJsonElement("""
            {"total_count":4,"feedback":[
              {"recording_mbid":"$mbidA","created":1700000000,"track_metadata":{"artist_name":"Radiohead","track_name":"Creep","release_name":"Pablo Honey"}},
              {"recording_mbid":"$mbidB","created":1700000001},
              {"recording_mbid":null,"created":1700000002,"track_metadata":{"artist_name":"Wire","track_name":"Map Ref"}},
              {"recording_mbid":"not-an-mbid","created":1700000003,"track_metadata":{"artist_name":"Only artist"}}
            ]}
        """))
        assertEquals(4, page.total)
        assertEquals(1, page.skipped)
        assertEquals(Love("Radiohead", "Creep", "Pablo Honey", mbidA, 1700000000, "listenbrainz"), page.loves[0])
        assertTrue(page.loves[1].needsLookup)
        assertNull(page.loves[2].mbid)
        assertFalse(page.loves[2].needsLookup)
    }

    // ── Keys and ids ──

    @Test fun `the name key folds accents punctuation and case`() {
        assertEquals(loveNameKey("Björk", "Jóga"), loveNameKey("Bjork", "Joga"))
        assertEquals(loveNameKey("AC/DC", "Back in Black"), loveNameKey("ACDC", "Back in Black"))
        assertNotEquals(loveNameKey("宇多田ヒカル", "光"), loveNameKey("宇多田ヒカル", "First Love"))
        assertEquals("!!!|heartofhearts", loveNameKey("!!!", "Heart of Hearts"))
        assertNull(loveNameKey("", "T"))
        assertNull(loveNameKey("A", " "))
    }

    @Test fun `row ids use the collection formula and non-Latin names stay apart`() {
        assertEquals("radiohead-creep-noalbum", loveRowId(love("Radiohead", "Creep")))
        val a = loveRowId(love("宇多田ヒカル", "光"))
        val b = loveRowId(love("宇多田ヒカル", "First Love"))
        assertNotEquals(a, b)
        assertTrue(a.startsWith("宇多田ヒカル"))
    }

    // ── The plan ──

    @Test fun `an MBID match wins over different names`() {
        val plan = planLoveImport(listOf(love("X", "Y", mbid = mbidA, service = "listenbrainz")),
            listOf(row("a", "Other", "Name"), row("b", "R", "C", mbidA)), null, nowMs = 0)
        assertEquals(emptyList(), plan.add)
        assertEquals(listOf("b"), plan.matchedIds)
    }

    @Test fun `a name match whatever the album and a new love dated when loved`() {
        val plan = planLoveImport(
            listOf(love("Radiohead", "Creep"), love("Radiohead", "Creep (Acoustic)", lovedAt = 1_700_000_001)),
            listOf(row("a", "radiohead", "CREEP")), null, nowMs = 0)
        assertEquals(listOf("a"), plan.matchedIds)
        assertEquals(1, plan.add.size)
        assertEquals(1_700_000_001_000, plan.add[0].addedAt)
        assertTrue(plan.add[0].inCollection)
    }

    @Test fun `two loves of one track in a batch add one row with the earlier date`() {
        val plan = planLoveImport(
            listOf(love("A", "T", lovedAt = 1_700_000_005), love("a", "t", lovedAt = 1_700_000_002)),
            emptyList(), null, nowMs = 0)
        assertEquals(1, plan.add.size)
        assertEquals(1_700_000_002_000, plan.add[0].addedAt)
        assertEquals(1, plan.merged)
    }

    @Test fun `a tombstone blocks unless the love is newer than the removal and its grace`() {
        val key = loveNameKey("A", "T")!!
        val removedAt = 1_000_000L
        val stones = mapOf(LOVE_IMPORT_BUCKET to mapOf(key to Tombstone(removedAt)))
        val within = planLoveImport(listOf(love("A", "T", lovedAt = (removedAt + 60_000) / 1000)), emptyList(), stones, nowMs = 0)
        assertEquals(1, within.tombstoned)
        assertEquals(emptyList(), within.add)
        val past = planLoveImport(
            listOf(love("A", "T", lovedAt = (removedAt + LOVE_TOMBSTONE_GRACE_MS + 1000) / 1000)), emptyList(), stones, nowMs = 0)
        assertEquals(1, past.add.size)
    }

    @Test fun `the MBID tombstone blocks a love from either service`() {
        val stones = mapOf(MBID_TOMBSTONE_BUCKET to mapOf(mbidA to Tombstone(2_000_000_000_000)))
        val plan = planLoveImport(listOf(love("X", "Y", mbid = mbidA, service = "listenbrainz")), emptyList(), stones, nowMs = 0)
        assertEquals(1, plan.tombstoned)
    }

    @Test fun `loves waiting for a name lookup are left for the runner`() {
        val plan = planLoveImport(listOf(Love("", "", "", mbidA, 1, "listenbrainz", needsLookup = true)), emptyList(), null, nowMs = 0)
        assertEquals(LoveImportPlan(emptyList(), emptyList(), 0, 0), plan)
    }

    @Test fun `a love for the MBID a heart push stored matches the hearted row`() {
        val hearted = row("hearted", "Parachord Name", "Different Title")
        val plan = planLoveImport(listOf(love("MB", "Name", mbid = mbidA, service = "listenbrainz")),
            listOf(hearted), null, markMbids = mapOf("hearted" to mbidA), nowMs = 0)
        assertEquals(listOf("hearted"), plan.matchedIds)
        assertEquals(1, planLoveImport(listOf(love("MB", "Name", mbid = mbidA)), listOf(hearted), null, nowMs = 0).add.size)
    }

    @Test fun `twenty thousand loves against twenty thousand rows plan by index`() {
        val rows = (0 until 20_000).map { row("r$it", "Artist $it", "Title $it") }
        val loves = (0 until 20_000).map { love("Artist $it", "Title $it") }
        val plan = planLoveImport(loves, rows, null, nowMs = 0)
        assertEquals(20_000, plan.matchedIds.size)
    }

    // ── Removal tombstones and marks ──

    @Test fun `a removal tombstones the name key and both MBIDs`() {
        val entries = loveRemovalTombstones(row("a", "A", "T", mbidA), mapOf("listenbrainz" to LoveMark(1, mbidB)))
        assertEquals(
            setOf("$LOVE_IMPORT_BUCKET:${loveNameKey("A", "T")}", "$MBID_TOMBSTONE_BUCKET:$mbidA", "$MBID_TOMBSTONE_BUCKET:$mbidB"),
            entries.map { "${it.providerId}:${it.externalId}" }.toSet(),
        )
    }

    @Test fun `a re-mark keeps the stored MBID and marks read both shapes`() {
        val marks = mapOf("a" to mapOf("listenbrainz" to LoveMark(1, mbidA)))
        val next = withLovesPushed(marks, listOf("a", "b"), "listenbrainz", 5)
        assertEquals(LoveMark(5, mbidA), next["a"]!!["listenbrainz"])
        assertEquals(LoveMark(5), next["b"]!!["listenbrainz"])
        assertEquals(LoveMark(7), loveMarkOf(Json.parseToJsonElement("7")))
        assertEquals(LoveMark(7, mbidA), loveMarkOf(Json.parseToJsonElement("""{"at":7,"mbid":"$mbidA"}""")))
    }

    @Test fun `the cursor moves only after a complete walk and never back`() {
        val loves = listOf(love("A", "T", lovedAt = 50), love("B", "T", lovedAt = 70))
        assertEquals(70, nextLoveCursor(10, loves, complete = true))
        assertEquals(10, nextLoveCursor(10, loves, complete = false))
        assertEquals(90, nextLoveCursor(90, loves, complete = true))
    }

    // ── The walk ──

    @Test fun `the walk stops at the first love older than the cursor`() = runTest {
        val pages = listOf(
            LovedPage(listOf(love("A", "1", lovedAt = 300), love("A", "2", lovedAt = 200)), total = 4, next = "2"),
            LovedPage(listOf(love("A", "3", lovedAt = 100), love("A", "4", lovedAt = 50)), total = 4, next = null),
        )
        var asked = 0
        val walk = collectLoves({ c -> asked++; pages[(c?.toInt() ?: 1) - 1] }, cursor = 100, pageGapMs = 0)
        assertEquals(listOf("1", "2", "3"), walk.loves.map { it.title })
        assertTrue(walk.complete)
        assertEquals(2, asked)
    }

    @Test fun `a page that keeps failing ends the walk incomplete without throwing`() = runTest {
        val walk = collectLoves(
            { c -> if (c == null) LovedPage(listOf(love("A", "1")), total = 10, next = "2") else error("boom") },
            retryDelaysMs = listOf(0, 0), pageGapMs = 0,
        )
        assertFalse(walk.complete)
        assertEquals("boom", walk.error)
        assertEquals(1, walk.loves.size)
    }

    @Test fun `a wrong username is not retried`() = runTest {
        var asked = 0
        val walk = collectLoves({ asked++; error("User not found") }, retryDelaysMs = listOf(0, 0), pageGapMs = 0)
        assertEquals(1, asked)
        assertFalse(walk.complete)
    }
}
