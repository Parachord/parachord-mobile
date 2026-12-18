package com.parachord.android.resolver

import com.parachord.android.data.store.SettingsStore
import com.parachord.shared.resolver.ResolvedSource

/**
 * Android wrapper for the shared [com.parachord.shared.resolver.ResolverScoring].
 * Bridges the SettingsStore dependency to the shared module's function-based API.
 */
class ResolverScoring constructor(
    private val settingsStore: SettingsStore,
    /** The one "not playing" list (#707); lazy, so the graph has no cycle through the plugin host. */
    private val statusStore: Lazy<com.parachord.shared.plugin.PluginStatusStore>? = null,
) {
    private val shared = com.parachord.shared.resolver.ResolverScoring(
        getResolverOrder = { settingsStore.getResolverOrder() },
        getActiveResolvers = { settingsStore.getActiveResolvers() },
        getNotPlaying = { statusStore?.value?.notPlayingNow() ?: emptyList() },
    )

    companion object {
        val CANONICAL_RESOLVER_ORDER = com.parachord.shared.resolver.ResolverScoring.CANONICAL_RESOLVER_ORDER
        const val MIN_CONFIDENCE_THRESHOLD = com.parachord.shared.resolver.ResolverScoring.MIN_CONFIDENCE_THRESHOLD
    }

    suspend fun selectBest(
        sources: List<ResolvedSource>,
        preferredResolver: String? = null,
    ): ResolvedSource? = shared.selectBest(sources, preferredResolver)

    /** [sources] ranked as [selectBest] ranks them: the floor and active filters, then priority. */
    suspend fun selectRanked(
        sources: List<ResolvedSource>,
        preferredResolver: String? = null,
    ): List<ResolvedSource> = shared.selectRanked(sources, preferredResolver)

    /** Every one of [sources] in the user's order; nothing dropped (shared [com.parachord.shared.resolver.ResolverScoring.sortedByPriority]). */
    suspend fun sortedByPriority(sources: List<ResolvedSource>): List<ResolvedSource> =
        shared.sortedByPriority(sources)

    /** Whether a stored-ID source on [resolver] may play without waiting for a resolve (shared [com.parachord.shared.resolver.SourceReselection.storedIdPlaysAtOnce]). */
    suspend fun storedIdPlaysAtOnce(resolver: String): Boolean = shared.storedIdPlaysAtOnce(resolver)

    fun insertInCanonicalOrder(order: List<String>, newId: String): List<String> =
        shared.insertInCanonicalOrder(order, newId)
}
