package com.parachord.shared.plugin

import com.parachord.shared.home.PlaybackLimit
import com.parachord.shared.resolver.ResolvedSource
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A signed-out plug-in leaves playback, and a refused play moves on (desktop
 * parachord#1676 / #1624): the vectors of `playback-limits.test.js` and
 * `plugin-sign-in-flow.test.js` ("a signed-out plug-in leaves playback", "a
 * refusal that ends signed out"), ported.
 */
class SignedOutPlaybackTest {
    private val amazonOut = signedOutPlaybackLimit("Amazon Music")

    @Test
    fun `a status reply saying signedIn false is the signed-out entry — named`() {
        val limit = pluginStatusEntryLimit(PluginStatusEntry(signedIn = false), "Amazon Music")
        assertEquals(amazonOut, limit)
        assertEquals(PlaybackLimit(true, "Not signed in", SIGNED_OUT_PLAN_KEY, limit!!.message, false), limit)
        assertEquals(
            "Amazon Music isn’t signed in, so Parachord won’t play from it. Sign in to it in Settings › Plug-Ins › Amazon Music.",
            limit.message,
        )
        assertTrue(isSignedOutLimit(limit))
        assertEquals("This plug-in isn’t signed in, so Parachord won’t play from it. Sign in to it in Settings › Plug-Ins › This plug-in.", signedOutPlaybackLimit(" ").message)
    }

    @Test
    fun `a failed read is never signed out — and the plug-in's own verdict wins`() {
        assertNull(pluginStatusEntryLimit(PluginStatusEntry(signedIn = false, readFailed = true), "X"))
        assertNull(pluginStatusEntryLimit(PluginStatusEntry(signedIn = true), "X"))
        val own = PlaybackLimit(false, planKey = "free")
        assertEquals(own, pluginStatusEntryLimit(PluginStatusEntry(signedIn = false, playbackLimit = own), "X"))
    }

    @Test
    fun `the map takes each plug-in's name — and a refusal's verdict over a signed-in status`() {
        val names = mapOf("amazonmusic" to "Amazon Music", "other" to "Other Player")
        val limits = pluginStatusLimits(
            mapOf("amazonmusic" to PluginStatusEntry(signedIn = true), "other" to PluginStatusEntry(signedIn = false)),
            { names[it] },
            listOf("amazonmusic"),
        )
        assertEquals(amazonOut, limits["amazonmusic"])
        assertTrue(limits.getValue("other").message!!.startsWith("Other Player isn’t signed in"))
        assertEquals(listOf("amazonmusic", "other"), planBlockedIds(limits))
        assertEquals(listOf("amazonmusic", "other"), signedOutIds(limits))
    }

    @Test
    fun `signing out and back in keeps the plan it left — no purge — nothing remembered`() {
        assertEquals(LimitTransition(false, false, null), limitTransition(LIMIT_STATE_OWNED, amazonOut))
        assertEquals(LimitTransition(false, false, null), limitTransition(LIMIT_STATE_PLAYABLE, amazonOut))
        assertFalse(isSignedOutLimit(PlaybackLimit(true, "Prime: no playback", "prime")))
    }

    @Test
    fun `a track's signed-out source is found in the user's order`() {
        fun s(r: String, c: Double = 0.95, miss: Boolean = false) =
            ResolvedSource(url = "", sourceType = "stream", resolver = r, confidence = c, noMatch = miss)
        assertEquals("amazonmusic", signedOutSourceResolver(listOf(s("spotify"), s("amazonmusic")), listOf("amazonmusic")))
        assertNull(signedOutSourceResolver(listOf(s("amazonmusic", c = 0.5)), listOf("amazonmusic")))
        assertNull(signedOutSourceResolver(listOf(s("amazonmusic", miss = true)), listOf("amazonmusic")))
        assertNull(signedOutSourceResolver(listOf(s("amazonmusic")), emptyList()))
        assertEquals("b", signedOutSourceResolver(listOf(s("a"), s("b")), listOf("a", "b"), order = listOf("b", "a")))
    }

    @Test
    fun `the store keeps a refusal's signed-out verdict until a sign in`() = runTest(UnconfinedTestDispatcher()) {
        val off = MutableStateFlow<Set<String>>(emptySet())
        var reply = """{"signedIn":true}"""
        val store = PluginStatusStore(
            statusPluginIds = { listOf("amazonmusic") },
            readStatus = { reply },
            callSession = { _, _, _ -> """{"success":true}""" },
            getPlaybackOff = { off.value },
            playbackOffFlow = off,
            scope = backgroundScope,
            nameOf = { "Amazon Music" },
        )
        store.refreshAll()
        assertEquals(emptyList(), store.notPlayingNow())
        store.markSignedOut("amazonmusic")
        assertEquals(listOf("amazonmusic"), store.notPlaying.value)
        assertEquals(amazonOut, store.limits.value["amazonmusic"])
        assertEquals(listOf("amazonmusic"), store.signedOutNow())
        store.signIn("amazonmusic", "Amazon Music")
        assertEquals(emptyList(), store.notPlayingNow())
        assertTrue(store.awaitBackInPlayback("amazonmusic"))
        reply = """{"signedIn":false}"""
        store.refresh("amazonmusic")
        assertEquals(listOf("amazonmusic"), store.notPlayingNow())
    }

    private class Flow {
        var signedIn: Boolean? = false
        var decision: String? = null
        var screen = true
        var signInResult = PluginStatusStore.SessionResult(true, "Signed in to Amazon Music")
        val signedOut = mutableListOf<String>()
        val prompt = PluginSignInPrompt(
            canPrompt = { true },
            statusSignedIn = { signedIn },
            promptDecision = { _, _ -> decision },
            signIn = { _, _ -> signInResult },
            screenShowing = { screen },
            pause = {},
            onSignedOut = { signedOut += it },
        )
    }

    @Test
    fun `ask false asks nothing — answers not offered — and reports the plug-in signed out`() = runTest {
        val f = Flow()
        assertEquals(SignInPromptResult.NOT_OFFERED, f.prompt.afterRefusal("amazonmusic", "Amazon Music", true, ask = false).result)
        assertNull(f.prompt.pending.value)
        assertEquals(listOf("amazonmusic"), f.signedOut)
        // No quiet period: a play of a track only it has still asks.
        assertTrue(f.prompt.wouldAsk("amazonmusic", personAsked = false))
    }

    @Test
    fun `ask false still takes the hiccup rule's quiet retry`() = runTest {
        val f = Flow().apply { signedIn = true; decision = """{"prompt":false,"streak":{"firstAt":1,"lastAt":1}}""" }
        assertEquals(SignInPromptResult.RETRY, f.prompt.afterRefusal("amazonmusic", "Amazon Music", true, ask = false).result)
        assertEquals(emptyList(), f.signedOut)
    }

    @Test
    fun `not now — or a sign-in closed early — after a refusal reports it signed out`() = runTest {
        val f = Flow()
        val run = async { f.prompt.afterRefusal("amazonmusic", "Amazon Music", true) }
        runCurrent()
        f.prompt.answer(f.prompt.pending.value!!.requestId, signIn = false)
        assertEquals(SignInPromptResult.DECLINED, run.await().result)
        assertEquals(listOf("amazonmusic"), f.signedOut)

        val g = Flow().apply { signInResult = PluginStatusStore.SessionResult(false, "Could not sign in") }
        val run2 = async { g.prompt.afterRefusal("amazonmusic", "Amazon Music", true) }
        runCurrent()
        g.prompt.answer(g.prompt.pending.value!!.requestId, signIn = true)
        assertEquals(SignInPromptResult.DECLINED, run2.await().result)
        assertEquals(listOf("amazonmusic"), g.signedOut)
    }

    @Test
    fun `a Sign in the person chose and then put off says nothing new`() = runTest {
        val f = Flow().apply { screen = false; decision = """{"prompt":false}"""; signedIn = true }
        val run = async { f.prompt.signInChosen("amazonmusic", "Amazon Music") }
        runCurrent()
        // forcePrompt: no hiccup retry, and it asks even with no screen check.
        f.prompt.answer(f.prompt.pending.value!!.requestId, signIn = false)
        assertEquals(SignInPromptResult.DECLINED, run.await().result)
        assertEquals(emptyList(), f.signedOut)
    }

    @Test
    fun `a forced prompt skips the hiccup rule and a sign in plays again`() = runTest {
        val f = Flow().apply { signedIn = true; decision = """{"prompt":false}""" }
        val run = async { f.prompt.afterRefusal("amazonmusic", "Amazon Music", true, forcePrompt = true) }
        runCurrent()
        f.prompt.answer(f.prompt.pending.value!!.requestId, signIn = true)
        assertEquals(SignInPromptResult.RETRY, run.await().result)
    }

    @Test
    fun `the fallback notice shows once per plug-in`() {
        val f = Flow()
        assertTrue(f.prompt.firstFallbackNotice("amazonmusic"))
        assertFalse(f.prompt.firstFallbackNotice("amazonmusic"))
        assertEquals("You’re signed out of Amazon Music. Playing via Spotify.", SignInPromptCopy.signedOutPlayingVia("Amazon Music", "Spotify"))
    }
}
