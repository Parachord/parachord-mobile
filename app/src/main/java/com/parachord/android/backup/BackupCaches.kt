package com.parachord.android.backup

import android.content.Context
import com.parachord.shared.backup.BackupRules
import com.parachord.shared.platform.Log
import java.io.File

/**
 * Drops this device's derived caches after a restore.
 *
 * Everything here is rebuilt from the data the restore replaced — resolver
 * results, cover and photo lookups, chart and recommendation answers, a
 * server's library. Left in place, they'd hand the restored library the old
 * one's sources and artwork. The list of names is shared with iOS
 * ([BackupRules.derivedCacheFiles]) so the two apps clear the same things.
 */
object BackupCaches {

    fun clear(context: Context) {
        var removed = 0
        val dirs = listOf(context.filesDir, context.cacheDir)
        for (dir in dirs) {
            val files = dir.listFiles() ?: continue
            for (file in files) {
                if (file.isFile && BackupRules.isDerivedCacheFile(file.name)) {
                    if (file.delete()) removed++
                }
            }
        }
        // Car artwork is served from disk across restarts, so it outlives the
        // library it was fetched for.
        File(context.cacheDir, "car_artwork").deleteRecursively()
        Log.i(TAG, "cleared $removed derived cache files")
    }

    private const val TAG = "BackupCaches"
}
