package com.parachord.shared.ai

import com.parachord.shared.ai.tools.DjToolDefinitions
import com.parachord.shared.ai.tools.DjToolDescriptions
import com.parachord.shared.api.LastFmClient
import com.parachord.shared.api.ListenBrainzClient
import com.parachord.shared.metadata.MetadataService
import com.parachord.shared.repository.HistoryRepository
import com.parachord.shared.settings.SettingsStore
import com.parachord.shared.store.KvStore
import com.parachord.shared.store.SecureTokenStore
import com.russhwolf.settings.MapSettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * "Something like X" (#987, desktop parachord#1780).
 *
 * Asked for something like a Nine Inch Nails song, models answered with the
 * seed song, a remix of it and more NIN: what `search` returns for the song's
 * name. Whether a model follows the words can only be checked in a real chat;
 * this pins that desktop's words are here, in the same places.
 */
class ChatPromptLikeXTest {

    private class FakeSecureStore : SecureTokenStore {
        private val m = mutableMapOf<String, String>()
        override fun get(key: String): String? = m[key]
        override fun set(key: String, value: String) { m[key] = value }
        override fun remove(key: String) { m.remove(key) }
        override fun contains(key: String): Boolean = m.containsKey(key)
        override fun keys(): Set<String> = m.keys.toSet()
        override fun observe(key: String): Flow<String?> = flowOf(m[key])
    }

    private suspend fun prompt(): String {
        val http = HttpClient(MockEngine { respond("{}", headers = headersOf(HttpHeaders.ContentType, "application/json")) })
        val settings = SettingsStore(FakeSecureStore(), KvStore(MapSettings()))
        val history = HistoryRepository(
            lastFmClient = LastFmClient(http),
            listenBrainzClient = ListenBrainzClient(http),
            settingsStore = settings,
            metadataService = MetadataService(emptyList(), getDisabledProviders = { emptySet() }),
            lastFmApiKey = "KEY",
        )
        return ChatContextProvider({ ChatPlaybackSnapshot() }, settings, history).buildSystemPrompt()
    }

    private suspend fun lines() = prompt().lines()

    private suspend fun likeXRule(): String = lines().first { it.startsWith("- MUSIC LIKE X:") }

    @Test
    fun theRuleComesRightAfterTheTrackCountRule() = runTest {
        val lines = lines()
        val i = lines.indexOfFirst { it.startsWith("- MUSIC LIKE X:") }
        assertTrue(i > 0)
        assertTrue(lines[i - 1].startsWith("- HOW MANY TRACKS:"))
    }

    @Test
    fun likeXIsATenTrackMixTheModelPicksItself() = runTest {
        val rule = likeXRule()
        assertTrue("\"Something like X\"" in rule)
        assertTrue("is a mix, so it gets 10 tracks" in rule)
        assertTrue("Choose the tracks yourself" in rule)
        assertTrue("Do NOT search for X" in rule)
    }

    @Test
    fun itAsksForVariedArtistsAndOneVersionOfASong() = runTest {
        val rule = likeXRule()
        assertTrue("at most one track by X's artist" in rule)
        assertTrue("never two versions of one song" in rule)
    }

    @Test
    fun itQueuesThemInOneCall() = runTest {
        assertTrue("ONE queue_add call" in likeXRule())
        assertTrue("\"Give me something like X\" / any multi-track request →" in prompt())
    }

    @Test
    fun theActionsListNoLongerCallsSearchAWayToFindMusic() = runTest {
        val prompt = prompt()
        assertFalse("- search: Find tracks (returns results you can then play/queue)" in prompt)
        assertTrue("- search: Look up a track or artist by name. It never finds similar music (see MUSIC LIKE X)" in prompt)
    }

    @Test
    fun theToolDescriptionsMatchDesktop() {
        assertEquals(
            "Look up tracks by name: an artist, a title, or both. It only finds what you name, never similar music. " +
                "To play music like a song, choose the tracks yourself and pass them to queue_add, which finds each one without a search.",
            DjToolDescriptions.SEARCH,
        )
        assertTrue(DjToolDefinitions.search.description.startsWith(DjToolDescriptions.SEARCH))
        assertTrue(DjToolDefinitions.queueAdd.description.endsWith(DjToolDescriptions.QUEUE_ADD_FINDS_TRACKS))
        assertFalse("Search for tracks across all music sources" in DjToolDefinitions.search.description)
    }
}
