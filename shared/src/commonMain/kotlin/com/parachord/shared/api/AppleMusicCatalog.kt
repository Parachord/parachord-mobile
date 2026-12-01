package com.parachord.shared.api

import com.parachord.shared.platform.Log
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Read-only access to Apple Music's catalog API with the app's developer token,
 * for the plugin host's Apple Music hooks (`appleMusicSearchWithMusicKit`,
 * `appleMusicLookupSong` / `Album` / `Playlist`). `applemusic.axe` calls those
 * hooks for search, resolve, URL / album / playlist lookups; desktop answers
 * them through MusicKit, whose `api.music(path)` is this same catalog GET.
 *
 * Without the hooks the plugin falls back to iTunes Search / Lookup, whose
 * index lags new releases by days or weeks: "I Know!" by Swapmeet (2026-10)
 * was in the catalog but not in iTunes Search, so it never resolved to Apple
 * Music.
 *
 * Both platforms' native Apple Music resolve uses it too
 * ([com.parachord.shared.resolver.AppleMusicCatalogResolver]).
 *
 * Only `/v1/catalog/` paths are served (no library, no user data; the
 * developer token itself never reaches JavaScript). Calls go through the
 * shared [MusicKitCatalogLimiter], with one retry on a 429 or a transient
 * failure.
 *
 * [developerToken] is read on every call: Android's is the one saved in
 * Settings while it's current, else the build's
 * (`SettingsStore.getAppleMusicDeveloperToken`).
 */
class AppleMusicCatalog(
    private val httpClient: HttpClient,
    private val developerToken: suspend () -> String?,
    private val limiter: MusicKitCatalogLimiter,
) {
    /** A fixed token (iOS's build token, tests). */
    constructor(httpClient: HttpClient, developerToken: String, limiter: MusicKitCatalogLimiter) :
        this(httpClient, { developerToken }, limiter)

    suspend fun isAvailable(): Boolean = !developerToken().isNullOrBlank()

    /**
     * GET `https://api.music.apple.com` + [path] (path and query, starting with
     * `/v1/catalog/`). The response body, or null when there's no token, the
     * path isn't a catalog path, the limiter is cooling down, or the request
     * failed. A null answer sends the plugin to its iTunes fallback.
     */
    suspend fun get(path: String): String? {
        if (!isCatalogPath(path)) return null
        val token = developerToken()?.takeIf { it.isNotBlank() } ?: return null
        val url = "https://api.music.apple.com$path"
        repeat(2) { attempt ->
            val outcome = limiter.runThrottled { fetchOnce(url, token) } ?: return null // cooling down
            when (outcome) {
                is Attempt.Ok -> { limiter.reportSuccess(); return outcome.body }
                Attempt.RateLimited -> limiter.reportRateLimit()
                Attempt.Transient -> {}
                is Attempt.Failed -> {
                    Log.w(TAG, "Catalog GET returned ${outcome.status}: $path")
                    return null
                }
            }
            if (attempt == 0) delay(600)
        }
        return null
    }

    /**
     * The signed-in user's personal recommendations: `GET /v1/me/recommendations`
     * with the developer token and the Music User Token ([userToken], read by
     * the platform; it never reaches JS). For `applemusic.axe`'s
     * `getRecommendations` through the host hook
     * `appleMusicPersonalRecommendations`, a port of desktop's. Narrow on
     * purpose: this one account call, never a general proxy. [limit] is
     * clamped to 1-30.
     *
     * Not signed in, no developer token or a 401 / 403 is [PersonalRecommendationsResult.NotReady],
     * so the Recommendations page doesn't cache a refusal as "nothing for you";
     * any other failure (a rate limit included) is [PersonalRecommendationsResult.Failed].
     */
    suspend fun personalRecommendations(limit: Int, userToken: String?): PersonalRecommendationsResult {
        val token = developerToken()?.takeIf { it.isNotBlank() }
            ?: return PersonalRecommendationsResult.NotReady("no-developer-token")
        val mut = userToken?.takeIf { it.isNotBlank() }
            ?: return PersonalRecommendationsResult.NotReady("not-signed-in")
        val url = "https://api.music.apple.com/v1/me/recommendations?limit=${limit.coerceIn(1, 30)}"
        val outcome = limiter.runThrottled {
            try {
                val resp = httpClient.get(url) {
                    header("Authorization", "Bearer $token")
                    header("Music-User-Token", mut)
                }
                val status = resp.status.value
                val text = resp.bodyAsText()
                when {
                    status in 200..299 && text.isNotBlank() -> PersonalRecommendationsResult.Ok(text)
                    status == 401 || status == 403 -> PersonalRecommendationsResult.NotReady("token-refused")
                    else -> PersonalRecommendationsResult.Failed(status)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PersonalRecommendationsResult.Failed(0)
            }
        } ?: return PersonalRecommendationsResult.Failed(429) // cooling down
        when {
            outcome is PersonalRecommendationsResult.Ok -> limiter.reportSuccess()
            outcome is PersonalRecommendationsResult.Failed && outcome.status == 429 -> limiter.reportRateLimit()
        }
        if (outcome is PersonalRecommendationsResult.Failed) Log.w(TAG, "Personal recommendations failed: ${outcome.status}")
        return outcome
    }

    /**
     * Whether the account is signed in for the plug-in's `musicKit` host bridge
     * (desktop's `isSignedIn`): a Music User Token ([userToken]) and a developer
     * token.
     */
    suspend fun isSignedIn(userToken: String?): Boolean =
        !userToken.isNullOrBlank() && !developerToken().isNullOrBlank()

    /**
     * Favourite one catalog song: a personal rating of 1 with
     * `PUT /v1/me/ratings/songs/{id}` (desktop's `favoriteSong`,
     * `lib/apple-music-api.js`; Apple's "Favorite" in the Music app). For
     * `applemusic.axe`'s `loveTrack` through the `musicKit` host bridge. Never a
     * dislike, never a removal. Narrow on purpose: this one account call.
     *
     * A library id ("i.…") or anything that isn't a catalog id is refused
     * without asking ([FavoriteSongResult.NoMatch] `not-catalog`); a song Apple
     * doesn't have (404) is `not-found`. No sign-in, no developer token or a
     * 401 / 403 is [FavoriteSongResult.NotReady]; anything else, a rate limit
     * included, is [FavoriteSongResult.Failed], so the love push retries it.
     * Desktop also re-checks the user token once on a refusal; the phones have
     * one token of record, so a refusal is final here.
     */
    suspend fun favoriteSong(catalogId: String, userToken: String?): FavoriteSongResult {
        if (!isFavoritableSongId(catalogId)) return FavoriteSongResult.NoMatch("not-catalog")
        val token = developerToken()?.takeIf { it.isNotBlank() }
            ?: return FavoriteSongResult.NotReady("no-developer-token")
        val mut = userToken?.takeIf { it.isNotBlank() }
            ?: return FavoriteSongResult.NotReady("not-signed-in")
        val url = "https://api.music.apple.com/v1/me/ratings/songs/$catalogId"
        val outcome = limiter.runThrottled {
            try {
                val resp = httpClient.put(url) {
                    header("Authorization", "Bearer $token")
                    header("Music-User-Token", mut)
                    contentType(ContentType.Application.Json)
                    setBody(FAVORITE_BODY)
                }
                when (val status = resp.status.value) {
                    in 200..299 -> FavoriteSongResult.Ok
                    404 -> FavoriteSongResult.NoMatch("not-found")
                    401, 403 -> FavoriteSongResult.NotReady("token-refused")
                    else -> FavoriteSongResult.Failed(status)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FavoriteSongResult.Failed(0)
            }
        } ?: return FavoriteSongResult.Failed(429) // cooling down
        when {
            outcome is FavoriteSongResult.Ok -> limiter.reportSuccess()
            outcome is FavoriteSongResult.Failed && outcome.status == 429 -> limiter.reportRateLimit()
        }
        if (outcome is FavoriteSongResult.Failed) Log.w(TAG, "Favorite failed: ${outcome.status}")
        return outcome
    }

    private suspend fun fetchOnce(url: String, token: String): Attempt = try {
        val resp = httpClient.get(url) { header("Authorization", "Bearer $token") }
        val status = resp.status.value
        val text = resp.bodyAsText()
        when {
            status in 200..299 && text.isNotBlank() -> Attempt.Ok(text)
            status == 429 -> Attempt.RateLimited
            status >= 500 || text.isBlank() -> Attempt.Transient
            else -> Attempt.Failed(status)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Attempt.Transient
    }

    private sealed interface Attempt {
        data class Ok(val body: String) : Attempt
        data object RateLimited : Attempt
        data object Transient : Attempt
        data class Failed(val status: Int) : Attempt
    }

    companion object {
        private const val TAG = "AppleMusicCatalog"

        /** Catalog reads only: `/v1/catalog/…`, no `..`, no scheme or host. */
        fun isCatalogPath(path: String): Boolean =
            path.startsWith("/v1/catalog/") && ".." !in path && "://" !in path && '\\' !in path
    }
}

/** The answer to [AppleMusicCatalog.personalRecommendations]. */
sealed interface PersonalRecommendationsResult {
    /** Apple's JSON response body. */
    data class Ok(val body: String) : PersonalRecommendationsResult

    /** Not ready, not empty: [code] is `no-developer-token`, `not-signed-in` or `token-refused`. */
    data class NotReady(val code: String) : PersonalRecommendationsResult

    /** Any other failure ([status] 0 when the request itself failed). */
    data class Failed(val status: Int) : PersonalRecommendationsResult

    /**
     * What both hosts hand the JS hook: `{"ok":<body>}`, `{"notReady":"<code>"}`
     * or `{"failed":<status>}`. The hook turns the last two into rejections.
     * A body that isn't JSON goes as `{"failed":0}`: spliced into the JS call
     * it would be a syntax error, and the hook would never answer.
     */
    fun toJsEnvelope(): String = when (this) {
        is Ok -> if (isJson(body)) """{"ok":$body}""" else """{"failed":0}"""
        is NotReady -> """{"notReady":"$code"}"""
        is Failed -> """{"failed":$status}"""
    }

    /**
     * Apple's body is a JSON object. kotlinx's parser tolerates unquoted
     * tokens, so each bare value is checked too: only a number, `true`,
     * `false` or `null` is valid JSON (and a valid JS expression).
     */
    private fun isJson(text: String): Boolean = try {
        val root = kotlinx.serialization.json.Json.parseToJsonElement(text)
        root is kotlinx.serialization.json.JsonObject && strictJson(root)
    } catch (e: Exception) {
        false
    }

    private fun strictJson(e: kotlinx.serialization.json.JsonElement): Boolean = when (e) {
        is kotlinx.serialization.json.JsonObject -> e.values.all { strictJson(it) }
        is kotlinx.serialization.json.JsonArray -> e.all { strictJson(it) }
        is kotlinx.serialization.json.JsonPrimitive ->
            e.isString || e.content == "true" || e.content == "false" || e is kotlinx.serialization.json.JsonNull ||
                JSON_NUMBER.matches(e.content)
    }
}

private val JSON_NUMBER = Regex("""-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?""")

/** Apple's rating body for a favourite: a like (1), never a dislike. */
private const val FAVORITE_BODY = """{"type":"rating","attributes":{"value":1}}"""

/** A catalog song id: digits only (desktop's `isCatalogSongId`; a library "i.…" id can't be favourited). */
fun isFavoritableSongId(id: String?): Boolean = !id.isNullOrEmpty() && id.all { it in '0'..'9' }

/** [AppleMusicCatalog.favoriteSong]'s answer. */
sealed interface FavoriteSongResult {
    data object Ok : FavoriteSongResult

    /** A song it can't take: `not-catalog` or `not-found`. The love push reads it as no match. */
    data class NoMatch(val reason: String) : FavoriteSongResult

    /** Not ready: `no-developer-token`, `not-signed-in` or `token-refused`. */
    data class NotReady(val code: String) : FavoriteSongResult

    /** Any other failure ([status] 0 when the request itself failed). */
    data class Failed(val status: Int) : FavoriteSongResult

    /**
     * What both hosts hand the `musicKit` bridge: `{"ok":true}`,
     * `{"ok":false,"reason":"…"}`, `{"notReady":"…"}` or `{"failed":N}`. The
     * bridge resolves the first two and rejects the others, so a failure throws
     * in the plug-in and the push retries.
     */
    fun toJsEnvelope(): String = when (this) {
        Ok -> """{"ok":true}"""
        is NoMatch -> """{"ok":false,"reason":"$reason"}"""
        is NotReady -> """{"notReady":"$code"}"""
        is Failed -> """{"failed":$status}"""
    }
}
