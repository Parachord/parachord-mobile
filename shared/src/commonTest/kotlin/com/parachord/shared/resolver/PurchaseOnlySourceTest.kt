package com.parachord.shared.resolver

import com.parachord.shared.deeplink.PluginTrackLink
import com.parachord.shared.model.Track
import com.parachord.shared.plugin.signedOutSourceResolver
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A buy-only source (`streamable: false`, #727) is found, and never plays. */
class PurchaseOnlySourceTest {

    private fun src(resolver: String, streamable: Boolean? = null, confidence: Double = 0.95, url: String = resolver) =
        ResolvedSource(url = url, sourceType = resolver, resolver = resolver, confidence = confidence, streamable = streamable)

    private val buyOnly = src("bandcamp", streamable = false)
    private val spotify = src("spotify")
    private val scoring = ResolverScoring(
        getResolverOrder = { listOf("bandcamp", "spotify", "soundcloud") }, getActiveResolvers = { emptyList() },
    )

    private fun track(resolver: String?) =
        Track(id = "t", title = "Clover", artist = "Tundra 212", resolver = resolver, sourceUrl = "https://x", sourceType = resolver)

    @Test fun itIsNeverChosenEvenRankedFirst() = runTest {
        assertEquals(spotify, scoring.selectBest(listOf(buyOnly, spotify)))
        assertEquals(spotify, scoring.selectBest(listOf(buyOnly, spotify), preferredResolver = "bandcamp"))
        assertNull(scoring.selectBest(listOf(buyOnly)))
    }

    @Test fun trueOrUnsaidPlays() = runTest {
        for (s in listOf(null, true)) {
            val source = src("bandcamp", streamable = s)
            assertEquals(source, scoring.selectBest(listOf(spotify, source)))
            assertTrue(ResolverBadges.isPlayable(source))
        }
    }

    @Test fun itHasNoIconAndDoesntKeepARowLit() {
        assertFalse(ResolverBadges.hasPlayableSource(listOf(buyOnly)))
        assertEquals(listOf("spotify"), ResolverBadges.badges(listOf(buyOnly, spotify), emptyList()).map { it.resolver })
    }

    @Test fun theSourceSwitcherDoesntOfferIt() {
        assertEquals(listOf(spotify), SourceReselection.switchableSources(listOf(buyOnly, spotify), emptyList()))
        assertNull(SourceReselection.sourceForSwitch(listOf(buyOnly), "bandcamp"))
    }

    @Test fun signingInIsntOfferedForIt() = assertNull(signedOutSourceResolver(listOf(buyOnly), listOf("bandcamp")))

    @Test fun aKeptListHoldsItLast() = runTest {
        assertEquals(listOf(spotify, buyOnly), scoring.rankFound(listOf(buyOnly, spotify)))
        assertEquals(listOf(buyOnly), scoring.rankFound(listOf(buyOnly, src("soundcloud", confidence = 0.5))))
    }

    @Test fun aTrackRoutedToItLosesThatRoute() {
        val cleared = SourceReselection.withoutPurchaseOnlyRoute(track("bandcamp"), listOf(buyOnly))
        assertNull(cleared.resolver); assertNull(cleared.sourceUrl); assertNull(cleared.sourceType)
        // Not its own resolver, or one that can play: as it was.
        assertEquals(track("localfiles"), SourceReselection.withoutPurchaseOnlyRoute(track("localfiles"), listOf(buyOnly)))
        assertEquals(track("bandcamp"), SourceReselection.withoutPurchaseOnlyRoute(track("bandcamp"), listOf(src("bandcamp"))))
        assertEquals(track(null), SourceReselection.withoutPurchaseOnlyRoute(track(null), listOf(buyOnly)))
    }

    @Test fun itIsntWhatPlaysAfterADeadSource() =
        assertNull(recoveredStreamSource(src("bandcamp", url = "old"), src("bandcamp", streamable = false, url = "new")))

    @Test fun aRetryUpdatesWhetherTheSameTrackStreams() {
        fun merged(saved: Boolean?, fresh: Boolean?) = ResolverRetry.merge(
            listOf(src("bandcamp", streamable = saved)),
            ResolveReport(sources = listOf(src("bandcamp", streamable = fresh)), asked = setOf("bandcamp"), failed = emptySet()),
        ).single().streamable
        assertEquals(false, merged(null, false))
        assertEquals(true, merged(false, true))
        assertEquals(false, merged(false, null))
    }

    @Test fun theCacheKeepsItAndReadsOldEntriesAsPlayable() {
        val back = ResolverCacheCodec.decode(ResolverCacheCodec.encode(mapOf("k" to listOf(buyOnly, spotify)))).getValue("k")
        assertEquals(listOf(false, null), back.map { it.streamable })
        val old = """{"k":[{"url":"u","sourceType":"bandcamp","resolver":"bandcamp","confidence":0.95}]}"""
        assertTrue(ResolverBadges.isPlayable(ResolverCacheCodec.decode(old).getValue("k").single()))
    }

    @Test fun aLinkToABuyOnlyTrackSaysSo() {
        fun link(extra: String) = PluginTrackLink.parse(
            """{"resolverId":"bandcamp","track":{"title":"Clover","artist":"Tundra 212","bandcampUrl":"https://t.bandcamp.com/track/clover"$extra}}""",
            "https://t.bandcamp.com/track/clover",
        )!!.source!!
        assertTrue(link(""","streamable":false""").purchaseOnly)
        assertFalse(link("").purchaseOnly)
    }
}
