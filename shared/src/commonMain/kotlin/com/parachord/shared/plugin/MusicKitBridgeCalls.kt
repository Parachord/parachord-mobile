package com.parachord.shared.plugin

import com.parachord.shared.api.AppleMusicCatalog
import com.parachord.shared.api.FavoriteSongResult
import kotlinx.coroutines.CancellationException

/**
 * The `musicKit` host bridge's native side (desktop's `window.__parachordMusicKit`,
 * #861 step 4): what `applemusic.axe` reaches as `this.hostBridge('musicKit')`,
 * declared in its `optionalHostBridges`. Narrow on purpose, as on desktop:
 * whether the account is signed in, and favouriting one catalog song (its loves).
 *
 * Both bootstraps' `musickit-bridge` block sends each call through
 * `NativeBridge.appleMusicMusicKit(callbackId, method, arg)`; Android's
 * `NativeBridge` and iOS's Swift callable hand it here with the Music User Token
 * they read (it never reaches JavaScript) and deliver the answer to
 * `window.__amMusicKitCallbacks[callbackId]`.
 */
object MusicKitBridgeCalls {
    const val IS_SIGNED_IN = "isSignedIn"
    const val FAVORITE_SONG = "favoriteSong"

    private val CALLBACK_ID = Regex("^amk_[0-9]{1,12}$")

    /** A callback id the bridge made; anything else is never spliced into a script. */
    fun isCallbackId(id: String): Boolean = CALLBACK_ID.matches(id)

    /**
     * The JSON the block reads: `{"signedIn":<bool>}` for [IS_SIGNED_IN], else
     * [FavoriteSongResult.toJsEnvelope]. An unknown method or a failure is
     * `{"failed":0}`, which the block rejects.
     */
    suspend fun answer(method: String, arg: String, catalog: AppleMusicCatalog, userToken: String?): String = try {
        when (method) {
            IS_SIGNED_IN -> """{"signedIn":${catalog.isSignedIn(userToken)}}"""
            FAVORITE_SONG -> catalog.favoriteSong(arg, userToken).toJsEnvelope()
            else -> """{"failed":0}"""
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        """{"failed":0}"""
    }
}
