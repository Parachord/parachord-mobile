package com.parachord.shared.playback

import com.parachord.shared.platform.Log
import com.parachord.shared.resolver.ResolvedSource
import com.parachord.shared.resolver.recoveredStreamSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Which tracks have used their one stale-source recovery while the app runs, keyed by
 * [staleSourceAttemptKey]. A key is taken by [begin]; the platform's "is playing"
 * hook frees a track again with [clearTrack]. Port of desktop's attempt memory (#980).
 */
class StaleSourceAttempts {
    private val mutex = Mutex()
    private val used = mutableSetOf<String>()

    /** Takes [key]; false when it was already taken. */
    suspend fun begin(key: String): Boolean = mutex.withLock { used.add(key) }

    /** Marks [key] used: the plug-in was asked and had nothing new. */
    suspend fun markAsked(key: String) {
        mutex.withLock { used.add(key) }
    }

    /** Frees every attempt for [trackId], whatever the plug-in. */
    suspend fun clearTrack(trackId: String) {
        val prefix = "$trackId|"
        mutex.withLock { used.removeAll { it.startsWith(prefix) } }
    }
}

/** What to do with a plug-in stream URL before the player is given it. */
sealed interface PreflightResult {
    /** Play [url]; [source] is the source it came from (the fresh one after a recovery). */
    data class Play(val url: String, val source: ResolvedSource?) : PreflightResult

    /** The URL is dead. [couldNotAsk] when the plug-in failed to answer the re-ask. */
    data class Gone(val couldNotAsk: Boolean) : PreflightResult

    /** The plug-in named a fresh source, but no playable URL could be built for it. */
    data class NoUrlForFresh(val source: ResolvedSource) : PreflightResult
}

/**
 * Heals a dead `html5Stream` plug-in source (a Subsonic id a rescan replaced):
 * re-asks the plug-in once per track, saves a fresh answer, and says what plays
 * next. Shared by both apps; they call [checkBeforePlay] before a plug-in stream
 * plays and [onFailure] after the player fails. Never logs a stream URL.
 */
class StaleStreamRecovery(
    private val probe: StreamUrlProbe,
    val attempts: StaleSourceAttempts,
    private val resolveSingle: suspend (pluginId: String, artist: String, title: String, album: String?) -> ResolvedSource?,
    private val saveRecovered: suspend (track: RecoveredTrack, failed: ResolvedSource?, fresh: ResolvedSource) -> Unit,
    /**
     * Where a re-ask runs, apart from the play that asked: a play the person
     * skipped stops waiting, but the re-ask still finishes and saves, as desktop's does.
     */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    /** Asks [pluginId] for the track again; saves and returns a source other than [failed]. */
    suspend fun reask(
        trackKey: String,
        failed: ResolvedSource?,
        pluginId: String,
        artist: String,
        title: String,
        album: String?,
    ): ReaskResult {
        val answered = try {
            resolveSingle(pluginId, artist, title, album)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Re-asking $pluginId for \"$title\" failed: ${e::class.simpleName}")
            return ReaskResult.CouldNotAsk
        }
        val fresh = recoveredStreamSource(failed, answered) ?: return ReaskResult.NothingNew
        try {
            saveRecovered(RecoveredTrack(trackKey, title, artist, album), failed, fresh)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Best-effort: playing the fresh source comes first.
            Log.w(TAG, "Saving $pluginId's fresh source for \"$title\" failed: ${e::class.simpleName}")
        }
        Log.i(TAG, "$pluginId has a fresh source for \"$title\"")
        return ReaskResult.Recovered(fresh)
    }

    /**
     * [reask] in [scope]: a cancelled caller stops waiting, but the re-ask runs on
     * and saves, so the attempt [begin][StaleSourceAttempts.begin] took isn't wasted.
     */
    private suspend fun reaskDetached(
        trackKey: String,
        failed: ResolvedSource?,
        pluginId: String,
        artist: String,
        title: String,
        album: String?,
    ): ReaskResult = scope.async { reask(trackKey, failed, pluginId, artist, title, album) }.await()

    /** Probes [url] and, when it is gone, spends the track's one re-ask. */
    suspend fun checkBeforePlay(
        url: String,
        trackKey: String,
        failed: ResolvedSource?,
        pluginId: String,
        trackId: String,
        artist: String,
        title: String,
        album: String?,
        streamUrlFor: suspend (ResolvedSource) -> String?,
    ): PreflightResult {
        if (probe.verdict(url) != StreamVerdict.GONE) return PreflightResult.Play(url, failed)
        val key = staleSourceAttemptKey(trackId, artist, title, pluginId)
            ?: return PreflightResult.Gone(couldNotAsk = false)
        if (!attempts.begin(key)) return PreflightResult.Gone(couldNotAsk = false)
        return when (val result = reaskDetached(trackKey, failed, pluginId, artist, title, album)) {
            is ReaskResult.Recovered -> {
                val newUrl = try {
                    streamUrlFor(result.source)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "No stream URL from $pluginId for \"$title\": ${e::class.simpleName}")
                    null
                }
                if (newUrl != null && PluginStreamUrl.isPlayable(newUrl)) {
                    PreflightResult.Play(newUrl, result.source)
                } else {
                    PreflightResult.NoUrlForFresh(result.source)
                }
            }
            ReaskResult.NothingNew -> {
                attempts.markAsked(key) // begin already took the key; kept to name the outcome
                PreflightResult.Gone(couldNotAsk = false)
            }
            ReaskResult.CouldNotAsk -> PreflightResult.Gone(couldNotAsk = true)
        }
    }

    /** What a player failure does next; null leaves it to the platform's existing handling. */
    suspend fun onFailure(
        kind: StreamFailureKind,
        online: Boolean,
        trackKey: String,
        failed: ResolvedSource?,
        pluginId: String,
        trackId: String,
        artist: String,
        title: String,
        album: String?,
    ): StaleFailure? {
        if (!recoversStaleSource(kind, online)) return null
        val key = staleSourceAttemptKey(trackId, artist, title, pluginId) ?: return null
        if (!attempts.begin(key)) return staleFailureFor(null)
        return staleFailureFor(reaskDetached(trackKey, failed, pluginId, artist, title, album))
    }

    private companion object {
        const val TAG = "StaleStreamRecovery"
    }
}
