package com.parachord.android.widget

import kotlinx.coroutines.delay

/** Pauses before another try at a cover that couldn't be loaded. */
internal val WIDGET_COVER_RETRY_MS = listOf(5_000L, 30_000L)

/**
 * The cover at [url] for the widget: [load]ed, else the working one
 * [replacement] finds for a broken cover (as the mini player does). Both can
 * fail because a cover host is slow (ListenBrainz's covers come from the
 * Cover Art Archive, which can take 5 to 20 seconds), and the widget, unlike a
 * view, isn't drawn again to ask again, so it tries again after [retryAfterMs].
 */
internal suspend fun <T : Any> widgetCover(
    url: String,
    load: suspend (String) -> T?,
    replacement: suspend (String) -> String?,
    retryAfterMs: List<Long> = WIDGET_COVER_RETRY_MS,
): T? {
    for (attempt in 0..retryAfterMs.size) {
        if (attempt > 0) delay(retryAfterMs[attempt - 1])
        load(url)?.let { return it }
        replacement(url)?.let { other -> load(other)?.let { return it } }
    }
    return null
}
