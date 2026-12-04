package com.parachord.android.backup

import android.content.Context
import android.content.Intent
import com.parachord.shared.platform.Log

/**
 * Restarts the app in place.
 *
 * A restore replaces the database, every setting and every sign-in, and the
 * running process holds far too much of the old state for that to be safe
 * (the playback engine's current track, each repository's cached lists, the
 * plug-in manager's loaded configs). So it starts a fresh task and exits;
 * Android relaunches the activity from there.
 */
object AppRestart {

    /** @return false when the launch intent is missing, so the caller can say what to do instead. */
    fun restart(context: Context): Boolean {
        val app = context.applicationContext
        // Explicitly the app, never the launcher entry: on a car that entry is a
        // trampoline into Media Center (CarLaunchActivity), and a restore has to
        // reopen Parachord itself.
        val intent = Intent(app, com.parachord.android.ui.ParachordActivity::class.java)
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
        app.startActivity(intent)
        Runtime.getRuntime().exit(0)
        return true
    }

    private const val TAG = "AppRestart"
}
