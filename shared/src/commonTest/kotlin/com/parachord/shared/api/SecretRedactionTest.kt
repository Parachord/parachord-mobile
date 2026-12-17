package com.parachord.shared.api

import com.parachord.shared.api.auth.AuthCredential
import com.parachord.shared.api.auth.AuthRealm
import com.parachord.shared.api.auth.AuthTokenProvider
import com.parachord.shared.api.auth.OAuthTokenRefresher
import com.parachord.shared.config.AppConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** API keys never reach a log line of the shared HTTP client. */
class SecretRedactionTest {

    private val stubProvider = object : AuthTokenProvider {
        override suspend fun tokenFor(realm: AuthRealm): AuthCredential? = null
        override suspend fun invalidate(realm: AuthRealm) {}
    }
    private val stubRefresher = object : OAuthTokenRefresher {
        override suspend fun refresh(realm: AuthRealm): AuthCredential.BearerToken? = null
    }

    private suspend fun logOf(debug: Boolean): List<String> {
        val lines = mutableListOf<String>()
        val client = HttpClient(MockEngine { respond("ok", HttpStatusCode.OK) }) {
            installSharedPlugins(
                Json, AppConfig(userAgent = "Parachord/test", isDebug = debug), stubProvider, stubRefresher,
                logSink = { lines += it },
            )
        }
        client.get("https://example.test/v1/models?key=QUERYSECRET1&api_key=QUERYSECRET2&alt=json") {
            header("Authorization", "Bearer HEADERSECRET0")
            header("x-api-key", "HEADERSECRET1")
            header("x-goog-api-key", "HEADERSECRET2")
            header("api-key", "HEADERSECRET3")
            header("Music-User-Token", "HEADERSECRET4")
        }
        return lines
    }

    @Test
    fun `the shared client hides secret headers and query keys`() = runTest {
        val log = logOf(debug = true).joinToString("\n")
        assertTrue(log.isNotEmpty(), "debug builds log requests")
        assertTrue("x-goog-api-key" in log.lowercase(), log)
        assertFalse("SECRET" in log, log)
        assertTrue("alt=json" in log, log)
    }

    @Test
    fun `release builds log nothing`() = runTest {
        assertEquals(emptyList(), logOf(debug = false))
    }

    @Test
    fun `query credentials are redacted`() {
        assertEquals(
            "GET https://x.test/rest/stream?u=me&t=REDACTED&s=REDACTED&id=7",
            SecretRedaction.redactSecrets("GET https://x.test/rest/stream?u=me&t=abc123&s=salt9&id=7"),
        )
        assertEquals(
            "https://ws.audioscrobbler.com/2.0/?method=x&api_key=REDACTED&format=json",
            SecretRedaction.redactSecrets("https://ws.audioscrobbler.com/2.0/?method=x&api_key=0123abcd&format=json"),
        )
        assertEquals(
            "--> GET https://g.test/m?key=REDACTED http/1.1",
            SecretRedaction.redactSecrets("--> GET https://g.test/m?key=AIzaSyA1234567890abcdefghijk http/1.1"),
        )
        assertEquals("?apikey=REDACTED&access_token=REDACTED&token=REDACTED", SecretRedaction.redactSecrets("?apikey=a&access_token=b&token=c"))
        // Parameters that only end in a secret name are kept.
        assertEquals("?artist=Cher&format=json", SecretRedaction.redactSecrets("?artist=Cher&format=json"))
    }

    @Test
    fun `a Plex sign-in in a link or a JSON answer is redacted`() {
        val line = "GET https://192-168-1-2.abc.plex.direct:32400/library/sections?X-Plex-Token=plexSecret123&type=10"
        val out = SecretRedaction.redactSecrets(line)
        assertFalse(out.contains("plexSecret123"), out)
        assertTrue(out.contains("X-Plex-Token=REDACTED&type=10"), out)
        assertFalse(SecretRedaction.redactSecrets("?x-plex-token=abc12345").contains("abc12345"))
        assertFalse(SecretRedaction.redactSecrets("""{"authToken":"plexSecret123"}""").contains("plexSecret123"))
        assertTrue(SecretRedaction.isSecretHeader("x-plex-token"))
    }

    @Test
    fun `secret headers match case-insensitively`() {
        listOf("authorization", "X-Api-Key", "X-GOOG-API-KEY", "Api-Key", "music-user-token").forEach {
            assertTrue(SecretRedaction.isSecretHeader(it), it)
        }
        assertFalse(SecretRedaction.isSecretHeader("Content-Type"))
    }

    @Test
    fun `an OAuth redirect's code and state are redacted`() {
        val out = SecretRedaction.redactSecrets("parachord://auth/callback/spotify?code=AQBsecretcode&state=xyz123")
        assertEquals("parachord://auth/callback/spotify?code=REDACTED&state=REDACTED", out)
    }

    @Test
    fun `token fields in a JSON body are redacted`() {
        val body = """{"access_token":"BQDabc","token_type":"Bearer","refresh_token": "AQDdef","expires_in":3600,"session":{"name":"jh","key":"lfmkey"}}"""
        val out = SecretRedaction.redactSecrets(body)
        assertFalse(out.contains("BQDabc"))
        assertFalse(out.contains("AQDdef"))
        assertFalse(out.contains("lfmkey"))
        assertTrue(out.contains(""""token_type":"Bearer""""))
        assertTrue(out.contains(""""name":"jh""""))
        assertTrue(out.contains(""""expires_in":3600"""))
    }

    @Test
    fun `a playlist link keeps everything but its credentials`() {
        val out = SecretRedaction.redactSecrets("https://example.test/list.xspf?id=42&token=abc")
        assertEquals("https://example.test/list.xspf?id=42&token=REDACTED", out)
    }

    @Test
    fun `a Subsonic stream URL loses its token salt and password but keeps the song id`() {
        val out = SecretRedaction.redactSecrets("https://h/rest/stream.view?u=me&t=abc&s=xyz&p=enc:6869&id=9")
        assertFalse(out.contains("abc"))
        assertFalse(out.contains("xyz"))
        assertFalse(out.contains("enc:6869"))
        assertTrue(out.contains("id=9"))
    }

    @Test
    fun `a signed CDN stream URL loses its signature`() {
        val out = SecretRedaction.redactSecrets("https://cdn/a.mp3?Signature=sig1&Key-Pair-Id=kp1&Policy=pol1&coid=c1&X-Amz-Signature=as1&X-Amz-Credential=ac1&X-Amz-Security-Token=at1&id=9")
        for (secret in listOf("sig1", "kp1", "pol1", "c1&", "as1", "ac1", "at1")) assertFalse(out.contains(secret), secret)
        assertTrue(out.contains("id=9"))
    }
}
