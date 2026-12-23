package com.parachord.shared.playback

import com.parachord.shared.resolver.ResolvedSource

/**
 * Result of classifying an exhausted pre-play fallback chain via [SourceFallbackSession.classifyExhausted].
 */
data class FallbackExhaustedOutcome(
    val failure: PlayFailure,
    val refusedMessage: String?,
    val openService: String?,
    val openUrl: String?,
)

/**
 * Shared pre-play source fallback state machine used by both Android (`PlaybackController`)
 * and iOS (`QueuePlaybackCoordinator`).
 *
 * Tracks cumulative excluded resolvers across fallback hops, single-run live re-resolution
 * state (and candidate sources so later hops do not re-resolve), and terminal failure context
 * (embed refusals, settings/auth errors, stale stream messages, and handler start failures) so
 * both platforms follow identical fallback, re-resolution, and exhaustion rules.
 */
class SourceFallbackSession {
    private val _excludedResolvers = mutableSetOf<String>()
    private val _failedResolversThisHop = mutableSetOf<String>()

    var didLiveResolve: Boolean = false
        private set
    var liveResolvedSources: List<ResolvedSource> = emptyList()
        private set

    /** The first embedded player or plugin that refused the track during this fallback chain. */
    var service: String? = null
    var pageUrl: String? = null
    var reason: String = "unplayable"

    /** Whether a Spotify source failed during this chain. */
    var spotifyFailed: Boolean = false

    /** Handler pre-play start failure (`START_FAILED` or `START_TIMED_OUT`), if any. */
    var startFailure: PlayFailure? = null

    /** Whether an Apple Music source was skipped due to unauthorized access. */
    var appleMusicUnauthorized: Boolean = false

    /** True when play-time resolve / live re-resolve could not answer (#566). */
    var resolversCouldNotAnswer: Boolean = false

    /** User-facing message for a start/settings failure. */
    var startFailedMessage: String? = null

    /** User-facing message for a refused source (plugin refusal, etc.). */
    var refusedMessage: String? = null

    /** Carried message when a plugin stream is gone/unreachable and nothing else plays. */
    var staleMessage: String? = null

    /** Plugin that refused as not signed in and will prompt for sign-in (#775). */
    var signInResolver: String? = null

    /** Plugin that refused as signed out when another source played instead (desktop #1624). */
    var signedOutResolver: String? = null

    /** Whether that plugin's quiet retry (hiccup rule) was already used on this hop. */
    var signedOutRetried: Boolean = false

    /** True when a plugin/handler reported a settings or credentials problem (stops without skipping). */
    var isSettingsError: Boolean = false

    /** True when any resolved source failed terminally pre-play during this chain. */
    var hasTerminalFailure: Boolean = false

    /**
     * True once any retryable terminal failure (network/start/stale failure, not embed/DRM/sign-out
     * refusal) occurred in this fallback chain, preserved across [forNextHop].
     */
    private var hasRetryableFailure: Boolean = false

    val excludedResolvers: Set<String> get() = _excludedResolvers.toSet()
    val failedResolversThisHop: Set<String> get() = _failedResolversThisHop.toSet()

    fun reset() {
        _excludedResolvers.clear()
        _failedResolversThisHop.clear()
        didLiveResolve = false
        liveResolvedSources = emptyList()
        service = null
        pageUrl = null
        reason = "unplayable"
        spotifyFailed = false
        startFailure = null
        appleMusicUnauthorized = false
        resolversCouldNotAnswer = false
        startFailedMessage = null
        refusedMessage = null
        staleMessage = null
        signInResolver = null
        signedOutResolver = null
        signedOutRetried = false
        isSettingsError = false
        hasTerminalFailure = false
        hasRetryableFailure = false
    }

    /**
     * Returns an isolated copy for the next hop (e.g. an asynchronous AVPlayer failure or
     * live re-resolution), preserving cumulative exclusions, live resolve candidates, and
     * carried failure messages while resetting per-route ephemeral flags. It keeps
     * [resolversCouldNotAnswer]: a source the one live re-resolve found can fail on a
     * later hop, and the queue must still stop on the track for Play rather than skip it
     * on a bad network (#566), as Android's single session does. A later clean
     * [recordLiveResolve] clears it.
     */
    fun forNextHop(): SourceFallbackSession = SourceFallbackSession().also { copy ->
        copy._excludedResolvers.addAll(_excludedResolvers)
        copy._excludedResolvers.addAll(_failedResolversThisHop)
        copy.didLiveResolve = didLiveResolve
        copy.liveResolvedSources = liveResolvedSources
        copy.resolversCouldNotAnswer = resolversCouldNotAnswer
        copy.service = service
        copy.pageUrl = pageUrl
        copy.reason = reason
        copy.spotifyFailed = spotifyFailed
        copy.startFailure = startFailure
        copy.appleMusicUnauthorized = appleMusicUnauthorized
        copy.startFailedMessage = startFailedMessage
        copy.refusedMessage = refusedMessage
        copy.staleMessage = staleMessage
        copy.isSettingsError = isSettingsError
        copy.hasTerminalFailure = hasTerminalFailure
        copy.hasRetryableFailure = hasRetryableFailure
    }

    fun isExcluded(resolver: String?): Boolean = resolver != null && resolver in _excludedResolvers

    fun exclude(resolver: String?) {
        if (!resolver.isNullOrBlank()) _excludedResolvers.add(resolver)
    }

    fun markTriedFailure(resolver: String?) {
        if (!resolver.isNullOrBlank()) {
            _failedResolversThisHop.add(resolver)
            hasRetryableFailure = true
        }
    }

    fun filterExcluded(sources: List<ResolvedSource>): List<ResolvedSource> =
        if (_excludedResolvers.isEmpty()) sources else sources.filter { it.resolver !in _excludedResolvers }

    fun remainingLiveSources(): List<ResolvedSource> = filterExcluded(liveResolvedSources)

    fun recordLiveResolve(sources: List<ResolvedSource>, couldNotAnswer: Boolean) {
        didLiveResolve = true
        liveResolvedSources = sources
        resolversCouldNotAnswer = couldNotAnswer
    }

    fun recordEmbedRefused(
        serviceName: String,
        url: String?,
        refusalReason: String,
        resolverId: String?,
    ) {
        if (service == null) {
            service = serviceName
            pageUrl = url
            reason = refusalReason
        }
        hasTerminalFailure = true
        exclude(resolverId)
    }

    /**
     * A Spotify source didn't start. With [message] (Spotify's own words, such as
     * [SpotifyPlayMessages.PREMIUM_REQUIRED]) it is a specific start failure, so it
     * replaces an earlier embed refusal's message as [recordStartFailure] does.
     */
    fun recordSpotifyFailed(resolverId: String?, message: String? = null) {
        spotifyFailed = true
        hasTerminalFailure = true
        exclude(resolverId)
        if (!message.isNullOrBlank()) {
            recordStartFailure(message = message, timedOut = false, isSettingsError = false)
        }
    }

    fun recordStartFailure(
        message: String?,
        timedOut: Boolean,
        isSettingsError: Boolean,
    ) {
        hasTerminalFailure = true
        if (startFailure == null) {
            startFailure = if (timedOut) PlayFailure.START_TIMED_OUT else PlayFailure.START_FAILED
        }
        val hasSpecificMessage = !message.isNullOrBlank() && message != PLAY_START_FAILED_MESSAGE
        if (isSettingsError || hasSpecificMessage) {
            // A subsequent specific failure (e.g. Spotify Premium required after an embed refused)
            // supersedes an earlier embed/plugin refusal so exhaustion surfaces this failure's
            // message instead of the earlier embed's "only plays on <service>".
            service = null
            pageUrl = null
            reason = "unplayable"
            refusedMessage = null
        }
        if (isSettingsError) {
            this.isSettingsError = true
            if (!message.isNullOrBlank()) startFailedMessage = message
        } else if (!message.isNullOrBlank()) {
            // Preserve the first specific user-facing message rather than letting
            // a later generic PLAY_START_FAILED_MESSAGE overwrite it.
            val current = startFailedMessage
            if (current == null || (current == PLAY_START_FAILED_MESSAGE && message != PLAY_START_FAILED_MESSAGE)) {
                startFailedMessage = message
            }
        }
    }

    fun recordPluginStreamFailure(
        isRefusal: Boolean,
        isSettings: Boolean,
        message: String,
        serviceName: String,
    ) {
        hasTerminalFailure = true
        when {
            isRefusal -> {
                if (service == null) {
                    service = serviceName
                    pageUrl = null
                    reason = "plugin"
                    refusedMessage = message
                }
            }
            isSettings -> {
                startFailure = PlayFailure.START_FAILED
                startFailedMessage = message
                isSettingsError = true
            }
            else -> recordStartFailure(message = message, timedOut = false, isSettingsError = false)
        }
    }

    fun recordStaleSource(message: String) {
        if (staleMessage == null) staleMessage = message
        hasTerminalFailure = true
    }

    /**
     * Prepare a hop after an asynchronous local/AVPlayer pre-play failure by
     * merging any resolvers that already failed on this route, excluding [failedResolver],
     * and recording [message].
     */
    fun recordPrePlayPlayerFailure(failedResolver: String?, message: String) {
        _excludedResolvers.addAll(_failedResolversThisHop)
        _failedResolversThisHop.clear()
        exclude(failedResolver)
        if (!failedResolver.isNullOrBlank()) hasRetryableFailure = true
        if (staleMessage == null) staleMessage = message
        recordStartFailure(message = message, timedOut = false, isSettingsError = false)
    }

    /**
     * True when all cached sources in this hop failed terminally while online and
     * a live re-resolve excluding all failed resolvers has not yet run.
     */
    fun shouldLiveReResolve(online: Boolean): Boolean =
        !didLiveResolve && online && !isSettingsError && hasTerminalFailure &&
            (hasRetryableFailure || _failedResolversThisHop.isNotEmpty())

    /**
     * Commit [_failedResolversThisHop] into [excludedResolvers] before starting the
     * live re-resolve hop.
     */
    fun prepareLiveReResolve() {
        _excludedResolvers.addAll(_failedResolversThisHop)
        _failedResolversThisHop.clear()
    }

    /**
     * Classify the exhausted failure and message after all candidate sources (and any
     * allowed live re-resolve) have been exhausted.
     */
    fun classifyExhausted(online: Boolean, trackTitle: String): FallbackExhaustedOutcome {
        val noSource = noSourceFailure(online = online, resolversCouldNotAnswer = resolversCouldNotAnswer)
        val carriedMessage = if (service == null) staleMessage else null
        val failure = when {
            noSource == PlayFailure.START_FAILED || isSettingsError -> PlayFailure.START_FAILED
            service != null -> PlayFailure.EMBED_REFUSED
            startFailure != null || hasTerminalFailure || carriedMessage != null ->
                terminalSourceFailure(
                    online = online,
                    isSettingsError = isSettingsError,
                    resolversCouldNotAnswer = resolversCouldNotAnswer,
                )
            else -> noSource
        }
        val message = when {
            isSettingsError -> startFailedMessage
            failure == PlayFailure.START_FAILED && !online -> null
            else -> refusedMessage
                ?: service?.let { SoundCloudWidget.refusedMessage(it, trackTitle, reason) }
                ?: carriedMessage
                ?: startFailedMessage
        }
        return FallbackExhaustedOutcome(
            failure = failure,
            refusedMessage = message,
            openService = if (failure == PlayFailure.EMBED_REFUSED) service else null,
            openUrl = if (failure == PlayFailure.EMBED_REFUSED) pageUrl else null,
        )
    }
}
