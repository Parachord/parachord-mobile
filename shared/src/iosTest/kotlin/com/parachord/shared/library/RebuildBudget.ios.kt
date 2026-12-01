package com.parachord.shared.library

/**
 * Kotlin/Native's test binary is an unoptimized debug build, several times
 * slower than the app's release framework (Search's `LibraryTrackSearch` saw
 * 18 s in a debug test binary against 0.5 s optimized). The JVM bench holds
 * the one-second line; here the test only guards against a gross regression.
 * The rebuild with a 50,000-track server takes about 6.5 s on a Mac and went
 * past 10 s on GitHub's iOS runners twice in a row (#899's checks), so the
 * line is 20 s: still far below what a quadratic slip would take.
 */
internal actual val REBUILD_BUDGET_MS: Long = 20_000
