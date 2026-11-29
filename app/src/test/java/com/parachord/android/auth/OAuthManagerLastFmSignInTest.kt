package com.parachord.android.auth

import android.content.Context
import android.net.Uri
import com.parachord.android.data.store.SettingsStore
import com.parachord.shared.api.LastFmClient
import com.parachord.shared.api.LastFmReplyClass
import com.parachord.shared.api.LastFmStatus
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Android's Last.fm sign-in exchanges its token through the shared
 * [LastFmClient.getSession], so the reply is classified like every other
 * Last.fm reply (#718).
 */
class OAuthManagerLastFmSignInTest {

    private fun clientAnswering(body: String, requests: MutableList<String>): LastFmClient {
        val engine = MockEngine { request ->
            requests += request.url.parameters["method"] ?: ""
            respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }
        return LastFmClient(HttpClient(engine), LastFmStatus())
    }

    private fun callback(): Uri = mockk {
        every { path } returns "/callback/lastfm"
        every { getQueryParameter("token") } returns "tok"
    }

    private fun manager(settings: SettingsStore, client: LastFmClient) = OAuthManager(
        context = mockk<Context>(relaxed = true),
        settingsStore = settings,
        okHttpClient = OkHttpClient(),
        json = Json { ignoreUnknownKeys = true },
        soundCloudAuthLazy = lazy { mockk(relaxed = true) },
        lastFmClientLazy = lazy { client },
    )

    @Test
    fun aGoodSessionIsSavedAndClearsTheSessionState() = runBlocking {
        val requests = mutableListOf<String>()
        val client = clientAnswering("""{"session":{"name":"jo","key":"sk1","subscriber":0}}""", requests)
        repeat(3) { client.status.record(LastFmReplyClass.SESSION_INVALID, signed = true) }
        assertTrue(client.status.sessionInvalid.value)
        val settings = mockk<SettingsStore>(relaxed = true)

        assertTrue(manager(settings, client).handleRedirect(callback()))

        assertTrue(requests == listOf("auth.getSession"))
        coVerify { settings.setLastFmSession("sk1") }
        coVerify { settings.setLastFmUsername("jo") }
        assertFalse(client.status.sessionInvalid.value)
    }

    @Test
    fun aRefusedKeyFailsTheSignInAndIsRecorded() = runBlocking {
        val requests = mutableListOf<String>()
        val client = clientAnswering("""{"error":10,"message":"Invalid API key"}""", requests)
        val settings = mockk<SettingsStore>(relaxed = true)

        assertFalse(manager(settings, client).handleRedirect(callback()))

        assertTrue(client.status.keyRefused.value)
        coVerify(exactly = 0) { settings.setLastFmSession(any()) }
    }
}
