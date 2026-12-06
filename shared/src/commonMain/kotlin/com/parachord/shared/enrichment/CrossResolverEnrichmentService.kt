package com.parachord.shared.enrichment

import com.parachord.shared.api.AchordionClient
import com.parachord.shared.api.SubmitTrackLinksRequest
import com.parachord.shared.api.TrackLink
import com.parachord.shared.db.dao.TrackDao
import com.parachord.shared.metadata.MbidEnrichmentService
import com.parachord.shared.metadata.TrackEnrichmentRequest
import com.parachord.shared.model.Track
import com.parachord.shared.platform.Log
import com.parachord.shared.platform.currentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Slow-trickle enrichment of local-files-only tracks: tries to find
 * streaming-service IDs (Spotify / Apple Music / SoundCloud) via the
 * resolver cascade and pushes the matches to Achordion's match cache.
 *
 * Mirrors desktop's slow-trickle path (docs/agents/resolvers-and-metadata.md "Cross-Resolver
 * Enrichment (Eager Gate + Slow Trickle)"). The purpose isn't user-
 * facing speed-up — it's the **Achordion contribution loop** for the
 * ~30% of users whose libraries are local-files only. Without this,
 * those users never feed track-links back to Achordion's match cache.
 *
 * Throttled per-track to avoid hammering streaming-service APIs:
 *
 *  - At most [BATCH_SIZE] tracks per run (default 20).
 *  - [DELAY_BETWEEN_TRACKS_MS] between tracks (default 3000ms).
 *  - Cooldown of [COOLDOWN_MS] before revisiting a previously-enriched
 *    track (default 30 days).
 *
 * Per-track flow:
 *
 *  1. If the track lacks `recordingMbid`, kick the [MbidEnrichmentService]
 *     synchronously and re-read.
 *  2. Run [resolveTrack] to find streaming-service matches.
 *  3. Persist any new IDs to the track row (additive — never overwrites
 *     an existing populated ID).
 *  4. If MBID is now present AND we have >=1 streaming ID, submit to
 *     Achordion via [AchordionClient.submitTrackLinks].
 *  5. Stamp `crossResolverEnrichedAt = now` regardless of outcome (so a
 *     track with no findable matches isn't retried until the cooldown
 *     elapses).
 *
 * Lives in shared/commonMain so iOS inherits. Generic over the resolver:
 * takes a `(title, artist, album) -> ResolvedSources` lambda so the service
 * itself doesn't depend on `:app`-only `ResolverManager`. The Android
 * Koin binding closes over `ResolverManager.resolveWithHints` and applies
 * the per-source confidence gate at 0.95.
 *
 * The album rides along: a local file's row knows which album the file is on,
 * and a service's results for one song can hold a studio cut and a live album's
 * copy of it with the same artist and title (mobile #719), so without it the
 * enrichment could write the live cut's id onto the studio file.
 */
class CrossResolverEnrichmentService(
    private val trackDao: TrackDao,
    private val mbidEnrichmentService: MbidEnrichmentService,
    private val achordionClient: AchordionClient,
    private val resolveTrack: suspend (title: String, artist: String, album: String?) -> ResolvedSources,
) {
    /** Bundle of IDs that the resolver cascade can return. Any can be null. */
    data class ResolvedSources(
        val spotifyId: String? = null,
        val appleMusicId: String? = null,
        val soundcloudId: String? = null,
        /** ISRC of the matched recording, when a resolver supplied one (#216) —
         *  lets ISRC-only tracks submit to Achordion even without an MBID. */
        val isrc: String? = null,
    ) {
        val isEmpty: Boolean
            get() = spotifyId.isNullOrBlank() && appleMusicId.isNullOrBlank() && soundcloudId.isNullOrBlank()

        companion object {
            /** Only near-certain matches are written to a track row or sent to Achordion. */
            const val MIN_CONFIDENCE: Double = 0.95

            /**
             * The IDs to keep from one resolve (both platforms' `resolveTrack`):
             * per service, its most confident source at [MIN_CONFIDENCE] or above, and
             * the ISRC from those sources (#216, desktop precedence #217).
             */
            fun fromSources(sources: List<com.parachord.shared.resolver.ResolvedSource>): ResolvedSources {
                fun pick(name: String) = sources
                    .filter { it.resolver == name && (it.confidence ?: 0.0) >= MIN_CONFIDENCE }
                    .maxByOrNull { it.confidence ?: 0.0 }
                val spotify = pick("spotify")
                val apple = pick("applemusic")
                val soundcloud = pick("soundcloud")
                return ResolvedSources(
                    spotifyId = spotify?.spotifyId,
                    appleMusicId = apple?.appleMusicId,
                    soundcloudId = soundcloud?.soundcloudId,
                    isrc = com.parachord.shared.resolver.pickTrackIsrc(null, listOfNotNull(spotify, apple, soundcloud)),
                )
            }
        }
    }

    companion object {
        private const val TAG = "CrossResolverEnrichmentService"
        const val BATCH_SIZE: Int = 20
        const val DELAY_BETWEEN_TRACKS_MS: Long = 3_000L
        const val COOLDOWN_MS: Long = 30L * 24L * 60L * 60L * 1000L // 30 days
    }

    /**
     * One run of the slow trickle. Picks up to [BATCH_SIZE] candidates,
     * walks them sequentially with a [DELAY_BETWEEN_TRACKS_MS] gap, and
     * reports counts.
     */
    suspend fun runOnce(): RunResult {
        val cutoff = currentTimeMillis() - COOLDOWN_MS
        val candidates = trackDao.selectCrossResolverEnrichmentCandidates(cutoff, BATCH_SIZE)
        if (candidates.isEmpty()) {
            return RunResult(visited = 0, enrichedAnyId = 0, submittedToAchordion = 0)
        }
        Log.d(TAG, "Slow-trickle run starting: ${candidates.size} candidate(s)")
        var enrichedAnyId = 0
        var submittedToAchordion = 0
        for ((index, track) in candidates.withIndex()) {
            if (index > 0) delay(DELAY_BETWEEN_TRACKS_MS)
            val outcome = enrichOne(track)
            if (outcome.gainedAnyStreamingId) enrichedAnyId++
            if (outcome.submittedToAchordion) submittedToAchordion++
        }
        Log.d(
            TAG,
            "Slow-trickle run done: visited=${candidates.size} enrichedAnyId=$enrichedAnyId submittedToAchordion=$submittedToAchordion",
        )
        return RunResult(
            visited = candidates.size,
            enrichedAnyId = enrichedAnyId,
            submittedToAchordion = submittedToAchordion,
        )
    }

    /** Per-run outcome. */
    data class RunResult(val visited: Int, val enrichedAnyId: Int, val submittedToAchordion: Int)

    private data class PerTrackOutcome(val gainedAnyStreamingId: Boolean, val submittedToAchordion: Boolean)

    private suspend fun enrichOne(originalTrack: Track): PerTrackOutcome {
        var track = originalTrack
        try {
            // 1. MBID backfill if missing.
            if (track.recordingMbid.isNullOrBlank()) {
                try {
                    mbidEnrichmentService.enrichTrack(
                        TrackEnrichmentRequest(track.id, track.artist, track.title),
                    )
                    // Re-read for the freshly-populated MBID.
                    val refreshed = trackDao.getById(track.id)
                    if (refreshed != null) track = refreshed
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.d(TAG, "MBID enrichment failed for ${track.artist} - ${track.title}: ${e.message}")
                    // Continue — we may still find streaming IDs even without MBID
                    // (just can't submit to Achordion).
                }
            }

            // 2. Resolve streaming-service matches.
            val resolved = try {
                resolveTrack(track.title, track.artist, track.album)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "Resolve failed for ${track.artist} - ${track.title}: ${e.message}")
                ResolvedSources()
            }

            // 3. Persist additively. Don't overwrite existing IDs.
            val newSpotify = resolved.spotifyId?.takeIf { it.isNotBlank() && track.spotifyId.isNullOrBlank() }
            val newAppleMusic = resolved.appleMusicId?.takeIf { it.isNotBlank() && track.appleMusicId.isNullOrBlank() }
            val newSoundCloud = resolved.soundcloudId?.takeIf { it.isNotBlank() && track.soundcloudId.isNullOrBlank() }
            val gainedAny = newSpotify != null || newAppleMusic != null || newSoundCloud != null

            if (gainedAny) {
                trackDao.backfillResolverIds(
                    trackId = track.id,
                    spotifyId = newSpotify,
                    spotifyUri = newSpotify?.let { "spotify:track:$it" },
                    appleMusicId = newAppleMusic,
                    soundcloudId = newSoundCloud,
                )
                track = trackDao.getById(track.id) ?: track
            }

            // 4. Submit to Achordion when a recording key (MBID OR ISRC, #216) +
            //    at least one streaming ID is present. ISRC isn't a DB column, so
            //    it comes off the just-resolved sources, not the track row.
            val mbid = track.recordingMbid?.takeIf { it.isNotBlank() }
            val isrc = resolved.isrc?.takeIf { it.isNotBlank() }
            val submitted = if (mbid != null || isrc != null) {
                val links = buildList {
                    track.spotifyId?.takeIf { it.isNotBlank() }?.let {
                        add(TrackLink("https://open.spotify.com/track/$it", "spotify.com", "Spotify"))
                    }
                    track.appleMusicId?.takeIf { it.isNotBlank() }?.let {
                        add(TrackLink("https://music.apple.com/song/$it", "music.apple.com", "Apple Music"))
                    }
                    track.soundcloudId?.takeIf { it.isNotBlank() }?.let {
                        add(TrackLink("https://soundcloud.com/$it", "soundcloud.com", "SoundCloud"))
                    }
                }
                if (links.isNotEmpty()) {
                    try {
                        achordionClient.submitTrackLinks(
                            SubmitTrackLinksRequest(
                                mbid = mbid,
                                isrc = isrc,
                                links = links,
                                trackName = track.title,
                                artistName = track.artist,
                                albumName = track.album,
                            ),
                        )
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.d(TAG, "Achordion submit failed for ${track.artist} - ${track.title}: ${e.message}")
                        false
                    }
                } else false
            } else false

            return PerTrackOutcome(gainedAnyStreamingId = gainedAny, submittedToAchordion = submitted)
        } finally {
            // 5. ALWAYS stamp the cooldown — even on failure — so a track
            // with no findable matches isn't revisited until the next
            // cooldown window. Otherwise the loop would thrash on the
            // same un-findable tracks every run.
            try {
                trackDao.markCrossResolverEnriched(track.id, currentTimeMillis())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to mark enrichment timestamp for ${track.id}: ${e.message}")
            }
        }
    }
}
