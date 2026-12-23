package com.parachord.shared.playback

/**
 * Shared playback and plugin-fetch timeout constants (#1033).
 *
 * Used by both Android (`NativeBridge`, `PluginDrmMediaSourceFactory`) and iOS
 * (`JsPolyfills`, `ContentView.startAVPlaybackWhenReady`) so timeout budgets
 * stay aligned across platforms.
 */
object PlaybackTimeouts {
    /** Connect timeout for fast plugin resolve/search/stream HTTP calls (ms). */
    const val PLUGIN_FETCH_CONNECT_TIMEOUT_MS: Long = 5_000L

    /** Read/request timeout for fast plugin resolve/search/stream HTTP calls (ms). */
    const val PLUGIN_FETCH_FAST_READ_TIMEOUT_MS: Long = 8_000L

    /** Call/resource timeout for fast plugin resolve/search/stream HTTP calls (ms). */
    const val PLUGIN_FETCH_FAST_CALL_TIMEOUT_MS: Long = 12_000L

    /** Read/request timeout for long-running plugin HTTP calls (AI chat/generate, library/playlist fetches) (ms). */
    const val PLUGIN_FETCH_LONG_READ_TIMEOUT_MS: Long = 60_000L

    /** Call/resource timeout for long-running plugin HTTP calls (matches `AI_CALL_TIMEOUT_MS`) (ms). */
    const val PLUGIN_FETCH_LONG_CALL_TIMEOUT_MS: Long = 120_000L

    /** Polling interval while waiting for an iOS `AVPlayerItem` to become ready (ms). */
    const val AV_PRE_PLAY_POLL_INTERVAL_MS: Long = 150L

    /** Total pre-play stall budget before failing an `AVPlayerItem` load (ms). */
    const val AV_PRE_PLAY_STALL_TIMEOUT_MS: Long = 8_000L

    /** Poll count corresponding to [AV_PRE_PLAY_STALL_TIMEOUT_MS] at [AV_PRE_PLAY_POLL_INTERVAL_MS] (~8.1 s). */
    const val AV_PRE_PLAY_STALL_POLLS: Int =
        ((AV_PRE_PLAY_STALL_TIMEOUT_MS + AV_PRE_PLAY_POLL_INTERVAL_MS - 1) / AV_PRE_PLAY_POLL_INTERVAL_MS).toInt()
}
