package com.parachord.android.playback

import com.parachord.android.bridge.JsBridge
import com.parachord.android.data.db.entity.TrackEntity
import com.parachord.android.resolver.TrackResolverCache
import com.parachord.shared.platform.Log
import com.parachord.shared.playback.scrobbler.ScrobblePluginDispatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Android-side hand-off from [com.parachord.shared.playback.scrobbler.ScrobbleManager]
 * into the JS `window.scrobbleManager` registry (achordion's playback telemetry,
 * Subsonic's play reports). The payload is the shared [ScrobblePluginDispatch]'s,
 * as on iOS; this adds the track's resolved sources from [TrackResolverCache] and
 * runs it in the [JsBridge] WebView. Wired into the shared manager as its
 * `dispatchToPlugins` lambda (see AndroidModule).
 *
 * The <30s duration filter and per-plugin `isEnabled()` gate are enforced
 * JS-side in `__scrobbleManagerDispatch` (see `assets/js/bootstrap.html`).
 */
class JsScrobblePluginDispatcher(
    private val jsBridge: JsBridge,
    private val trackResolverCache: TrackResolverCache,
) {
    companion object {
        private const val TAG = "JsScrobbleDispatch"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Fire-and-forget dispatch of a scrobble event into the JS registry. */
    fun dispatch(eventName: String, track: TrackEntity) {
        scope.launch {
            try {
                val sources = trackResolverCache.getSources(track.title, track.artist).orEmpty()
                jsBridge.evaluate(ScrobblePluginDispatch.dispatchScript(eventName, track, sources, rowNamesPlayed = true))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "dispatch($eventName) failed: ${e.message}")
            }
        }
    }
}
