package com.parachord.shared.library

/**
 * Kotlin/Native's test binary is an unoptimized debug build, several times
 * slower than the app's release framework (Search's `LibraryTrackSearch` saw
 * 18 s in a debug test binary against 0.5 s optimized). The JVM bench holds
 * the one-second line; here the test only guards against a gross regression.
 */
internal actual val REBUILD_BUDGET_MS: Long = 10_000
