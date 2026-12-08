package com.parachord.android.sync

import android.content.Context
import com.parachord.shared.platform.Log
import androidx.work.*
import com.parachord.android.data.store.SettingsStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.concurrent.TimeUnit

class SyncScheduler constructor(
    private val context: Context,
    private val syncEngine: SyncEngine,
    private val settingsStore: SettingsStore,
) {
    companion object {
        private const val TAG = "SyncScheduler"
        private const val IN_APP_INTERVAL_MS = 15 * 60 * 1000L
        private const val USER_WORK_NAME = "library_sync_now"
        private const val TIMER_WORK_NAME = "library_sync_timer"
    }

    // Only the timer's loop runs here; every sync itself runs in [LibrarySyncWorker].
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var timerJob: Job? = null

    fun startInAppTimer() {
        timerJob?.cancel()
        timerJob = scope.launch {
            while (isActive) {
                delay(IN_APP_INTERVAL_MS)
                runBackgroundSync()
            }
        }
        Log.d(TAG, "In-app sync timer started (${IN_APP_INTERVAL_MS / 60000}min interval)")
    }

    fun stopInAppTimer() {
        timerJob?.cancel()
        timerJob = null
        Log.d(TAG, "In-app sync timer stopped")
    }

    /**
     * The in-app timer's sync, as a job: [LibrarySyncWorker] skips it when the
     * last sync was recent, and shows the "Synced" toast when it changed something.
     */
    private fun runBackgroundSync() {
        enqueueOneTime(TIMER_WORK_NAME, LibrarySyncWorker.TRIGGER_TIMER, providerFilter = null)
    }

    /**
     * A sync the user started (Sync now, or a service just turned on), as a
     * WorkManager job rather than a coroutine in the app (#957). A running job
     * keeps its network while the screen is off or the app is in the background;
     * a coroutine there lost it under battery optimization ("Unable to resolve
     * host api.spotify.com") and the sync failed. A second tap while one is
     * pending or running is ignored ([ExistingWorkPolicy.KEEP]).
     */
    fun runNow(providerFilter: String? = null) {
        enqueueOneTime(USER_WORK_NAME, LibrarySyncWorker.TRIGGER_USER, providerFilter)
    }

    /** True while a sync the user started is queued or running. */
    val userSyncPending: Flow<Boolean> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(USER_WORK_NAME)
            .map { infos -> infos.any { !it.state.isFinished } }

    private fun enqueueOneTime(name: String, trigger: String, providerFilter: String?) {
        val input = Data.Builder().putString(LibrarySyncWorker.KEY_TRIGGER, trigger)
        if (providerFilter != null) input.putString(LibrarySyncWorker.KEY_PROVIDER, providerFilter)
        // Not expedited: on Android 11 and older an expedited job must run as a
        // foreground service with its own notification. Queued while the app is
        // in use, the job starts at once anyway.
        val builder = OneTimeWorkRequestBuilder<LibrarySyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(input.build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
        WorkManager.getInstance(context).enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, builder.build())
        Log.d(TAG, "Sync queued as a job ($trigger${providerFilter?.let { ", $it" } ?: ""})")
    }

    fun enableWorkManagerSync() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = PeriodicWorkRequestBuilder<LibrarySyncWorker>(1, TimeUnit.HOURS)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            LibrarySyncWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
        Log.d(TAG, "WorkManager periodic sync enabled (hourly)")
    }

    fun disableWorkManagerSync() {
        WorkManager.getInstance(context).cancelUniqueWork(LibrarySyncWorker.WORK_NAME)
        Log.d(TAG, "WorkManager periodic sync disabled")
    }
}
