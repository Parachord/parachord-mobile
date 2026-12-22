package com.parachord.shared.repository

import com.parachord.shared.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Loads the Recommendations page ([page]) and, alongside it in [background],
 * Home's history mixes ([mixes]), both with [force]. The page needs the mix
 * ids even when Home hasn't been visited (desktop `app.js` ~L29172), since its
 * Playlists row leaves them out. The mixes never hold back or fail the page;
 * their own load is throttled unless forced. Both apps' page loads call this.
 */
suspend fun loadRecommendationsPage(
    force: Boolean,
    background: CoroutineScope,
    mixes: suspend (force: Boolean) -> Unit,
    page: suspend (force: Boolean) -> Unit,
) {
    background.launch {
        try {
            mixes(force)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("RecommendationsPageLoad", "History mixes load failed: ${e.message}")
        }
    }
    page(force)
}

/**
 * Warms Recommendations, Home's history mixes, Home feeds, and friend activity
 * on cold start so headless sessions (AAOS Media Center in `SETTINGS_ONLY` mode,
 * Android Auto, and CarPlay) populate before any UI screen mounts.
 *
 * [loadHomeFeeds] and [refreshFriends] run concurrently in [background] because
 * they do not depend on JS `.axe` plugins, while [ensurePlugins] finishes before
 * [loadRecommendationsPage] asks plugin providers.
 */
suspend fun warmRecommendationsAndHome(
    background: CoroutineScope,
    ensurePlugins: suspend () -> Unit,
    loadMixes: suspend (force: Boolean) -> Unit,
    loadRecommendations: suspend (force: Boolean) -> Unit,
    loadHomeFeeds: suspend () -> Unit = {},
    refreshFriends: suspend () -> Unit = {},
) {
    background.launch {
        try {
            loadHomeFeeds()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("RecommendationsPageLoad", "Warm home feeds failed: ${e.message}")
        }
    }
    background.launch {
        try {
            refreshFriends()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("RecommendationsPageLoad", "Warm friends failed: ${e.message}")
        }
    }
    try {
        ensurePlugins()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("RecommendationsPageLoad", "Plugin init failed during warm-up: ${e.message}")
    }
    try {
        loadRecommendationsPage(
            force = false,
            background = background,
            mixes = loadMixes,
            page = loadRecommendations,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("RecommendationsPageLoad", "Warm recommendations failed: ${e.message}")
    }
}

/**
 * Pure car/headless warm-up predicates shared so phone-only `PlaybackService`
 * launches do not trigger [warmRecommendationsAndHome] unless Android Automotive
 * OS is present or an external/car media browser connects.
 */
fun shouldWarmCarOnServiceCreate(isAutomotive: Boolean): Boolean = isAutomotive

fun shouldWarmCarOnControllerConnect(
    controllerPackage: String?,
    androidAutoPackage: String,
): Boolean = controllerPackage == androidAutoPackage

fun shouldWarmCarOnLibraryRoot(
    browserPackage: String?,
    androidAutoPackage: String,
    isRecent: Boolean,
): Boolean = !isRecent && browserPackage == androidAutoPackage

fun shouldWarmCarOnGetChildren(
    browserPackage: String?,
    ownPackage: String?,
    isRecent: Boolean,
): Boolean = !isRecent && !browserPackage.isNullOrBlank() && browserPackage != ownPackage
