package com.parachord.shared.library

/**
 * The 100,000-track rebuild's ceiling on the JVM (#713). The spec's bench is a
 * developer machine, where it takes 420–644 ms; CI runners are slower and went
 * over 1 s now and then, failing unrelated PRs. 3 s still catches a real
 * regression (a quadratic merge takes far longer); the test prints the time.
 */
internal actual val REBUILD_BUDGET_MS: Long = 3_000
