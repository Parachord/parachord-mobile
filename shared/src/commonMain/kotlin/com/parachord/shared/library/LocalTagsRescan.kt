package com.parachord.shared.library

import com.parachord.shared.store.KvStore

/**
 * The one-time rescan that fills the four file tags (#713) on files scanned
 * before they were stored. Both apps ask [decide] at launch and run their own
 * scan only on [Action.SCAN]; the rule is shared so they never differ.
 *
 * It never asks for permission and never starts a scan for a user who hasn't set
 * up local files: no scanned file in the library means there is nothing to fill
 * (any later scan carries the tags), and without permission it waits for the
 * next launch rather than being marked done.
 */
object LocalTagsRescan {
    const val DONE_KEY = "local_tags_rescan_713"

    enum class Action {
        /** Scan now, then call [markDone]. */
        SCAN,
        /** Already done, or there is nothing to fill: don't scan. */
        SKIP,
        /** Local files exist but the app can't read them now: try next launch. */
        LATER,
    }

    suspend fun decide(kv: KvStore, scannedFileCount: suspend () -> Int, canRead: Boolean): Action {
        if (kv.getBoolean(DONE_KEY)) return Action.SKIP
        if (scannedFileCount() == 0) {
            kv.setBoolean(DONE_KEY, true)
            return Action.SKIP
        }
        return if (canRead) Action.SCAN else Action.LATER
    }

    suspend fun markDone(kv: KvStore) = kv.setBoolean(DONE_KEY, true)
}
