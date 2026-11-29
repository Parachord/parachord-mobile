package com.parachord.android.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.parachord.shared.platform.Log
import androidx.browser.customtabs.CustomTabsIntent
import com.parachord.android.BuildConfig
import com.parachord.android.data.store.SettingsStore
import com.parachord.shared.api.auth.SoundCloudAuth
import com.parachord.shared.api.auth.SoundCloudLoopback
import com.parachord.shared.api.auth.SoundCloudLoopbackPortBusyException
import com.parachord.shared.api.auth.SoundCloudLoopbackServer
import com.parachord.shared.api.auth.SpotifyRefreshOutcome
import com.parachord.shared.api.auth.classifySpotifyRefresh
import com.parachord.shared.api.auth.parseSpotifyErrorCode
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest
import java.security.SecureRandom

class OAuthManager constructor(
    private val context: Context,
    private val settingsStore: SettingsStore,
    private val okHttpClient: OkHttpClient,
    private val json: Json,
    /**
     * Lazy on purpose: SoundCloudAuth needs the shared HttpClient, whose
     * token refresher needs this class. Resolving it eagerly made a Koin
     * cycle that crashed every launch (#500). It's only needed for a
     * SoundCloud sign-in or token refresh, long after startup.
     */
    soundCloudAuthLazy: Lazy<SoundCloudAuth>,
    /** Cleared by a new Last.fm sign-in (#718). */
    private val lastFmStatus: com.parachord.shared.api.LastFmStatus? = null,
    /**
     * Lazy for the same reason as SoundCloudAuth: the scrobblers need the
     * shared HttpClient, whose token refresher needs this class (#718).
     */
    private val scrobbleManagerLazy: Lazy<com.parachord.shared.playback.scrobbler.ScrobbleManager>? = null,
) {
    private val soundCloudAuth: SoundCloudAuth by soundCloudAuthLazy

    /**
     * Listens on 127.0.0.1:8888 while a SoundCloud sign-in is open. Every
     * sign-in uses desktop's redirect URI (the built-in app's only one, and
     * the one a person's own app registers so it works everywhere); the
     * listener bounces it to parachord://auth/callback/soundcloud
     * ([SoundCloudLoopback]).
     */
    private val soundCloudLoopback = SoundCloudLoopbackServer()
    private val loopbackScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, e -> Log.e(TAG, "SoundCloud sign-in listener: ${e.message}") },
    )

    private val _soundCloudSignInError = MutableStateFlow<String?>(null)

    /** Why the last SoundCloud sign-in didn't finish, or null. Cleared when a new one starts. */
    val soundCloudSignInError: StateFlow<String?> = _soundCloudSignInError.asStateFlow()

    companion object {
        private const val TAG = "OAuthManager"
        private const val REDIRECT_URI = "parachord://auth/callback"
    }

    /**
     * PKCE + CSRF state for in-flight OAuth flows, keyed by the OAuth `state`
     * parameter. Persisted to SecureTokenStore so flows survive app-kill between
     * launching the Custom Tab and receiving the callback.
     *
     * security: H5 (state/CSRF), L4 (persistence across app-kill)
     */
    private val pendingFlows = mutableMapOf<String, PendingOAuthFlow>()

    init {
        // Restore any pending flows from a previous session (security: L4)
        restorePendingFlows()
    }

    private fun restorePendingFlows() {
        try {
            val raw = settingsStore.secureStore.get("oauth_pending_flows") ?: return
            val restored = json.decodeFromString<Map<String, PendingOAuthFlow>>(raw)
            pendingFlows.putAll(restored)
            Log.d(TAG, "Restored ${restored.size} pending OAuth flow(s)")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to restore pending flows: ${e.message}")
        }
    }

    private fun persistPendingFlows() {
        try {
            if (pendingFlows.isEmpty()) {
                settingsStore.secureStore.remove("oauth_pending_flows")
            } else {
                settingsStore.secureStore.set(
                    "oauth_pending_flows",
                    json.encodeToString(pendingFlows.toMap()),
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist pending flows: ${e.message}")
        }
    }

    /** Mutex to prevent concurrent refresh attempts. */
    private val refreshMutex = Mutex()

    /**
     * Session-scoped kill-switch for Spotify refresh. Tripped when the
     * token endpoint returns `400 invalid_grant` (refresh token revoked
     * via accounts.spotify.com/account/apps). Once set, every subsequent
     * [refreshSpotifyToken] throws [SpotifyReauthRequiredException]
     * without hitting the network — preventing the 100-POSTs-in-30s
     * thundering-herd from independent callers (device poller,
     * scrobbler, sync engine) each retrying refresh on 401.
     *
     * Cleared on successful OAuth completion via [handleSpotifyCallback].
     * Otherwise persists until process restart. Mirrors AM's
     * `amPutUnsupportedForSession` / LB's `authFailedForSession`.
     */
    @Volatile
    private var spotifyRefreshTerminallyFailedForSession: Boolean = false

    private val _spotifyReauthRequired = MutableStateFlow(false)

    /** Observable signal for UI — flips to `true` when the kill-switch trips. */
    val spotifyReauthRequired: StateFlow<Boolean> = _spotifyReauthRequired.asStateFlow()

    /**
     * Refresh the Spotify access token using the stored refresh token.
     * Returns true if the token was refreshed successfully, false on
     * transient failure (network, 5xx, unparseable body).
     *
     * Throws [SpotifyReauthRequiredException] when the refresh token has
     * been revoked (`400 invalid_grant`) — this is terminal for the
     * session; callers must surface a reconnect prompt rather than retry.
     *
     * Called automatically by SpotifyProvider and ResolverManager on HTTP 401.
     * Uses Dispatchers.IO since OkHttp execute() is a blocking call.
     */
    suspend fun refreshSpotifyToken(): Boolean =
        refreshSpotifyTokenWithConfig(settingsStore.getSpotifyClientId() ?: "")

    internal suspend fun refreshSpotifyTokenWithConfig(
        clientId: String,
    ): Boolean = refreshMutex.withLock {
        // Short-circuit if the session is already known-bad. Held outside
        // the network call so concurrent callers serialized by the mutex
        // see the trip the moment the first one detects invalid_grant.
        if (spotifyRefreshTerminallyFailedForSession) {
            throw SpotifyReauthRequiredException()
        }

        val refreshToken = settingsStore.getSpotifyRefreshToken()
        if (refreshToken == null) {
            Log.w(TAG, "No refresh token stored — re-auth required")
            return false
        }
        if (clientId.isBlank()) {
            Log.w(TAG, "No Spotify client ID configured")
            return false
        }

        return try {
            withContext(Dispatchers.IO) {
                val body = FormBody.Builder()
                    .add("grant_type", "refresh_token")
                    .add("refresh_token", refreshToken)
                    .add("client_id", clientId)
                    .build()

                val request = Request.Builder()
                    .url("https://accounts.spotify.com/api/token")
                    .post(body)
                    .build()

                val response = okHttpClient.newCall(request).execute()
                val responseBody = response.body?.string()

                if (responseBody == null) {
                    Log.e(TAG, "Spotify token refresh: empty response body")
                    return@withContext false
                }

                if (!response.isSuccessful) {
                    // Terminal (`invalid_grant`/`invalid_client` on 400/401/403)
                    // means the refresh token is dead — revoked from
                    // accounts.spotify.com/account/apps, OR expired under
                    // Spotify's six-month refresh-token TTL (effective
                    // 2026-07-20, #243). Discard the stored tokens so we never
                    // re-poke the dead grant (NOT just this session — the
                    // kill-switch is process-scoped), trip the kill-switch so
                    // the storm of concurrent retries (device poller,
                    // scrobbler, sync) stops immediately, and signal re-auth.
                    val errorCode = parseSpotifyErrorCode(responseBody)
                    if (classifySpotifyRefresh(response.code, errorCode) ==
                        SpotifyRefreshOutcome.TERMINAL
                    ) {
                        Log.w(
                            TAG,
                            "Spotify refresh token dead ($errorCode) — discarding tokens, reauth required",
                        )
                        settingsStore.clearSpotifyTokens()
                        spotifyRefreshTerminallyFailedForSession = true
                        _spotifyReauthRequired.value = true
                        throw SpotifyReauthRequiredException()
                    }
                    // Transient (429/5xx/network/unparseable) — keep the token,
                    // fail just this attempt, recover on the next refresh.
                    Log.e(TAG, "Spotify token refresh failed (${response.code}): ${com.parachord.shared.api.SecretRedaction.redactSecrets(responseBody)}")
                    return@withContext false
                }

                val tokenResponse = json.decodeFromString<SpotifyRefreshResponse>(responseBody)
                settingsStore.setSpotifyTokens(
                    tokenResponse.accessToken,
                    tokenResponse.refreshToken ?: refreshToken, // keep old if not returned
                )
                tokenResponse.expiresIn?.let { expiresIn ->
                    settingsStore.setSpotifyAccessTokenExpiresAt(
                        System.currentTimeMillis() + expiresIn * 1000L,
                    )
                }
                Log.d(TAG, "Spotify token refreshed successfully")
                true
            }
        } catch (e: SpotifyReauthRequiredException) {
            // Don't swallow — callers (worker / UI) need this to skip
            // retries and surface reconnect UX.
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Spotify token refresh error", e)
            false
        }
    }

    /** Launch Spotify OAuth flow with PKCE + state CSRF protection in a Custom Tab. */
    fun launchSpotifyAuth(clientId: String) {
        val verifier = generateCodeVerifier()
        val state = generateOAuthState()
        pendingFlows[state] = PendingOAuthFlow(
            service = "spotify",
            codeVerifier = verifier,
            createdAt = System.currentTimeMillis(),
        )
        prunePendingFlows()
        val challenge = generateCodeChallenge(verifier)

        val uri = Uri.parse("https://accounts.spotify.com/authorize")
            .buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("redirect_uri", "$REDIRECT_URI/spotify")
            .appendQueryParameter("scope", listOf(
                "user-read-playback-state",
                "user-modify-playback-state",
                "user-read-private",
                "user-library-read",
                "user-library-modify",
                "user-follow-read",
                "user-follow-modify",
                "playlist-read-private",
                "playlist-read-collaborative",
                "playlist-modify-public",
                "playlist-modify-private",
            ).joinToString(" "))
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("state", state)
            .build()

        launchCustomTab(uri)
    }

    /**
     * Launch SoundCloud OAuth 2.1 flow with PKCE + state in a Custom Tab.
     * Uses the person's own SoundCloud app when they saved one, else
     * Parachord's built-in app. Either way the redirect is desktop's loopback
     * address, so the listener runs until SoundCloud's redirect arrives. A
     * busy port is reported through [soundCloudSignInError] and the browser
     * isn't opened.
     */
    suspend fun launchSoundCloudAuth() {
        _soundCloudSignInError.value = null
        val clientId = soundCloudAuth.credentialsInUse()?.clientId
        if (clientId == null) {
            Log.w(TAG, "No SoundCloud client ID available")
            return
        }
        val redirectUri = SoundCloudLoopback.REDIRECT_URI

        val verifier = generateCodeVerifier()
        val state = generateOAuthState()
        try {
            soundCloudLoopback.start(loopbackScope, state)
        } catch (e: SoundCloudLoopbackPortBusyException) {
            _soundCloudSignInError.value = e.message
            return
        }
        pendingFlows[state] = PendingOAuthFlow(
            service = "soundcloud",
            codeVerifier = verifier,
            createdAt = System.currentTimeMillis(),
            redirectUri = redirectUri,
        )
        prunePendingFlows()
        val challenge = generateCodeChallenge(verifier)

        val uri = Uri.parse("https://secure.soundcloud.com/authorize")
            .buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("redirect_uri", redirectUri)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("state", state)
            .build()

        if (!launchCustomTab(uri)) {
            soundCloudLoopback.stop()
            pendingFlows.remove(state)
            _soundCloudSignInError.value = "Install a browser to sign in."
        }
    }

    /** Launch Last.fm authentication flow in a Custom Tab. */
    fun launchLastFmAuth(apiKey: String) {
        val uri = Uri.parse("https://www.last.fm/api/auth/")
            .buildUpon()
            .appendQueryParameter("api_key", apiKey)
            .appendQueryParameter("cb", "$REDIRECT_URI/lastfm")
            .build()

        launchCustomTab(uri)
    }

    /** Handle the OAuth redirect deep link and exchange for tokens. */
    suspend fun handleRedirect(uri: Uri): Boolean {
        val path = uri.path ?: return false
        return when {
            path.contains("spotify") -> handleSpotifyCallback(uri)
            path.contains("soundcloud") -> handleSoundCloudCallback(uri)
            path.contains("lastfm") -> handleLastFmCallback(uri)
            else -> false
        }
    }

    private suspend fun handleSpotifyCallback(uri: Uri): Boolean {
        val code = uri.getQueryParameter("code") ?: return false
        val state = uri.getQueryParameter("state")
        if (state == null) {
            Log.w(TAG, "Spotify callback missing state parameter — rejecting")
            return false
        }
        val flow = pendingFlows.remove(state)
        persistPendingFlows()
        if (flow == null || flow.service != "spotify") {
            Log.w(TAG, "Spotify callback state mismatch — possible CSRF; rejecting")
            return false
        }
        val verifier = flow.codeVerifier

        return try {
            val body = FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("code", code)
                .add("redirect_uri", "$REDIRECT_URI/spotify")
                .add("client_id", settingsStore.getSpotifyClientId() ?: "")
                .add("code_verifier", verifier)
                .build()

            val request = Request.Builder()
                .url("https://accounts.spotify.com/api/token")
                .post(body)
                .build()

            val response = okHttpClient.newCall(request).execute()
            val responseBody = response.body?.string() ?: return false

            if (!response.isSuccessful) {
                Log.e(TAG, "Spotify token exchange failed: ${com.parachord.shared.api.SecretRedaction.redactSecrets(responseBody)}")
                return false
            }

            val tokenResponse = json.decodeFromString<SpotifyTokenResponse>(responseBody)
            settingsStore.setSpotifyTokens(tokenResponse.accessToken, tokenResponse.refreshToken ?: "")
            tokenResponse.expiresIn?.let { expiresIn ->
                settingsStore.setSpotifyAccessTokenExpiresAt(
                    System.currentTimeMillis() + expiresIn * 1000L,
                )
            }
            // A new grant: its 6-month clock starts now (#352).
            settingsStore.markSpotifyAuthorized(System.currentTimeMillis())
            // Fresh credentials — clear the session kill-switch so refresh
            // works again without needing a process restart.
            spotifyRefreshTerminallyFailedForSession = false
            _spotifyReauthRequired.value = false
            Log.d(TAG, "Spotify auth successful")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Spotify token exchange error", e)
            false
        }
    }

    private suspend fun handleSoundCloudCallback(uri: Uri): Boolean {
        val state = uri.getQueryParameter("state")
        if (state == null) {
            Log.w(TAG, "SoundCloud callback missing state parameter — rejecting")
            return false
        }
        val flow = pendingFlows.remove(state)
        persistPendingFlows()
        if (flow == null || flow.service != "soundcloud") {
            Log.w(TAG, "SoundCloud callback state mismatch — possible CSRF; rejecting")
            return false
        }
        soundCloudLoopback.stop()
        val code = uri.getQueryParameter("code")
        if (code == null) {
            val error = uri.getQueryParameter("error")
            Log.w(TAG, "SoundCloud sign-in returned no code (${error ?: "no error"})")
            _soundCloudSignInError.value =
                if (error == "access_denied") null // the person said no; nothing to explain
                else "SoundCloud didn't finish signing in" + (error?.let { " ($it)" } ?: "") + ". Try again."
            return false
        }
        val verifier = flow.codeVerifier

        return try {
            // The exchange must name the redirect the authorize step used.
            soundCloudAuth.exchangeCode(code, verifier, flow.redirectUri ?: "$REDIRECT_URI/soundcloud")
            true
        } catch (e: Exception) {
            Log.e(TAG, "SoundCloud token exchange error", e)
            _soundCloudSignInError.value = e.message ?: "SoundCloud sign-in failed. Try again."
            false
        }
    }

    /**
     * Refresh the SoundCloud access token after SoundCloud rejected
     * [rejectedToken]. Shared with iOS ([SoundCloudAuth]): one refresh at a
     * time, and a token another caller already replaced is reused. Returns
     * true when a different token is now stored.
     */
    suspend fun refreshSoundCloudToken(rejectedToken: String? = null): Boolean =
        soundCloudAuth.refreshAfterRejection(rejectedToken)

    private suspend fun handleLastFmCallback(uri: Uri): Boolean {
        val token = uri.getQueryParameter("token") ?: return false

        return try {
            val apiKey = BuildConfig.LASTFM_API_KEY
            val secret = BuildConfig.LASTFM_SHARED_SECRET

            // Build the API signature: md5(api_key{val}method{val}token{val}{secret})
            val sigInput = "api_key${apiKey}methodauth.getSessiontoken${token}${secret}"
            val apiSig = md5(sigInput)

            val url = Uri.parse("https://ws.audioscrobbler.com/2.0/")
                .buildUpon()
                .appendQueryParameter("method", "auth.getSession")
                .appendQueryParameter("api_key", apiKey)
                .appendQueryParameter("token", token)
                .appendQueryParameter("api_sig", apiSig)
                .appendQueryParameter("format", "json")
                .build()

            val request = Request.Builder().url(url.toString()).get().build()
            val response = okHttpClient.newCall(request).execute()
            val responseBody = response.body?.string() ?: return false

            if (!response.isSuccessful) {
                Log.e(TAG, "Last.fm session exchange failed: ${com.parachord.shared.api.SecretRedaction.redactSecrets(responseBody)}")
                return false
            }

            val sessionResponse = json.decodeFromString<LastFmSessionResponse>(responseBody)
            val sessionKey = sessionResponse.session?.key ?: return false
            settingsStore.setLastFmSession(sessionKey)
            sessionResponse.session.name?.let { settingsStore.setLastFmUsername(it) }
            Log.d(TAG, "Last.fm auth successful (user: ${sessionResponse.session.name})")
            // A new sign-in clears the session state and sends what was
            // queued for Last.fm meanwhile (#718).
            lastFmStatus?.signedIn()
            scrobbleManagerLazy?.value?.retryQueued("lastfm")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Last.fm session exchange error", e)
            false
        }
    }

    private fun launchCustomTab(uri: Uri): Boolean {
        val customTabsIntent = CustomTabsIntent.Builder().build()
        // Prefer the currently-resumed Activity so the Chrome Custom Tab runs
        // in the same task as ParachordActivity. This lets Android pop Chrome off
        // the back stack when our OAuthRedirectActivity returns focus to
        // ParachordActivity after the OAuth callback — otherwise Chrome stays
        // alive in its own separate task. Fallback to application context
        // with NEW_TASK if no Activity is tracked (defensive; should always
        // have one since OAuth is initiated from the Settings screen).
        val activity = com.parachord.android.app.CurrentActivityHolder.current
        val launchContext: android.content.Context
        if (activity != null) {
            launchContext = activity
        } else {
            customTabsIntent.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            launchContext = context
        }
        return try {
            customTabsIntent.launchUrl(launchContext, uri)
            true
        } catch (e: android.content.ActivityNotFoundException) {
            // No Custom Tab provider — Android Automotive ships Chrome Beta or
            // the OEM's own link viewer, not the phone's Chrome. Fall back to
            // any activity that can view the URL.
            try {
                val view = Intent(Intent.ACTION_VIEW, uri)
                if (activity == null) view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                launchContext.startActivity(view)
                true
            } catch (e2: Exception) {
                Log.e(TAG, "No browser to open sign-in", e2)
                false
            }
        }
    }

    private fun generateCodeVerifier(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * Generate a cryptographically-random OAuth `state` parameter for CSRF
     * protection. 24 bytes = 192 bits of entropy, encoded URL-safe Base64.
     * security: H5
     */
    private fun generateOAuthState(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return android.util.Base64.encodeToString(
            bytes,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING,
        )
    }

    /**
     * Drop pending flows older than 10 minutes so a stale/abandoned launch
     * doesn't leak verifiers indefinitely.
     */
    private fun prunePendingFlows() {
        val cutoff = System.currentTimeMillis() - 10 * 60 * 1000L
        pendingFlows.entries.removeAll { it.value.createdAt < cutoff }
        persistPendingFlows()
    }

    private fun generateCodeChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())
        return android.util.Base64.encodeToString(digest, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
    }

    private fun md5(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}

/**
 * In-flight OAuth flow state keyed by the `state` parameter.
 * security: H5
 */
@Serializable
private data class PendingOAuthFlow(
    val service: String,
    val codeVerifier: String,
    val createdAt: Long,
    /** The redirect_uri the authorize step sent (null: flows saved before it was recorded). */
    val redirectUri: String? = null,
)

@Serializable
private data class SpotifyTokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String? = null,
    @SerialName("expires_in") val expiresIn: Long? = null,
)

@Serializable
private data class SpotifyRefreshResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String? = null,
    @SerialName("expires_in") val expiresIn: Long? = null,
)

@Serializable
private data class LastFmSessionResponse(
    val session: LastFmSession? = null,
)

@Serializable
private data class LastFmSession(
    val key: String,
    val name: String? = null,
)
