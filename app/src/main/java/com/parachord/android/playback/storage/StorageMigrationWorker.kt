package com.parachord.android.playback.storage

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.parachord.android.R
import com.parachord.android.ui.ParachordActivity
import com.parachord.shared.platform.Log
import com.parachord.shared.storage.StorageLocation
import com.parachord.shared.storage.StorageLocationCopy
import com.parachord.shared.storage.StorageLocationRules
import com.parachord.shared.storage.StorageMigrationState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Schedules a storage location migration outside any UI or ViewModel lifecycle.
 *
 * Production uses [WorkManagerStorageMigrationScheduler] (a unique WorkManager
 * job matching #957's [com.parachord.android.sync.LibrarySyncWorker] pattern)
 * so large file copies survive app backgrounding and screen sleep; unit tests
 * can inject a lightweight scheduler.
 */
fun interface StorageMigrationScheduler {
    fun enqueue(target: StorageLocation)
}

class WorkManagerStorageMigrationScheduler(
    private val context: Context,
) : StorageMigrationScheduler {
    override fun enqueue(target: StorageLocation) {
        val input = Data.Builder()
            .putString(StorageMigrationWorker.KEY_TARGET, target.key)
            .build()
        // Plain one-time work that promotes itself to a dataSync foreground service
        // via setForeground() in StorageMigrationWorker.doWork() so multi-GB moves
        // bypass WorkManager's 10-minute background limit and display live progress.
        val request = OneTimeWorkRequestBuilder<StorageMigrationWorker>()
            .setInputData(input)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            StorageMigrationWorker.WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request,
        )
        Log.d(TAG, "Storage migration queued as a WorkManager job (target=${target.key})")
    }

    companion object {
        private const val TAG = "StorageMigrationWork"
    }
}

class StorageMigrationWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams), KoinComponent {

    private val storageLocationManager: AndroidStorageLocationManager by inject()

    companion object {
        private const val TAG = "StorageMigrationWorker"
        const val WORK_NAME = "storage_location_migration"
        const val KEY_TARGET = "target"
        const val CHANNEL_ID = "parachord_storage_migration"
        const val NOTIFICATION_ID = 4720
        private const val PROGRESS_THROTTLE_MS = 500L

        internal fun mapOutcomeToResult(outcome: StorageMigrationState): Result = when (outcome) {
            is StorageMigrationState.Completed,
            StorageMigrationState.Idle,
            -> Result.success()
            is StorageMigrationState.Migrating,
            -> Result.retry()
            is StorageMigrationState.Failed,
            -> Result.failure()
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val target = parseTarget() ?: StorageLocation.INTERNAL
        val current = storageLocationManager.migrationState.value as? StorageMigrationState.Migrating
            ?: StorageMigrationState.Migrating(
                target = target,
                filesMoved = 0,
                totalFiles = 0,
                bytesMoved = 0L,
                totalBytes = 0L,
            )
        return buildForegroundInfo(current)
    }

    override suspend fun doWork(): Result {
        val target = parseTarget()
        if (target == null) {
            Log.w(TAG, "Ignoring storage migration job with missing/invalid target: ${inputData.getString(KEY_TARGET)}")
            return Result.failure()
        }

        val initial = StorageMigrationState.Migrating(
            target = target,
            filesMoved = 0,
            totalFiles = 0,
            bytesMoved = 0L,
            totalBytes = 0L,
        )
        val startedInForeground = trySetForeground(initial)
        var progressJob: Job? = null
        return try {
            coroutineScope {
                if (startedInForeground) {
                    progressJob = launch {
                        var lastUpdateMs = 0L
                        var lastHadTotal = false
                        var lastFilesMoved = -1
                        storageLocationManager.migrationState.collect { state ->
                            if (state is StorageMigrationState.Migrating && state.target == target) {
                                val now = SystemClock.elapsedRealtime()
                                val hasTotal = state.totalFiles > 0 || state.totalBytes > 0L
                                val becameDeterminate = hasTotal && !lastHadTotal
                                val isComplete = state.totalFiles > 0 && state.filesMoved >= state.totalFiles
                                val progressChanged = state.filesMoved != lastFilesMoved
                                if (becameDeterminate ||
                                    (progressChanged && (isComplete || now - lastUpdateMs >= PROGRESS_THROTTLE_MS))
                                ) {
                                    lastUpdateMs = now
                                    lastHadTotal = hasTotal
                                    lastFilesMoved = state.filesMoved
                                    if (!trySetForeground(state)) {
                                        this@launch.cancel()
                                    }
                                }
                            }
                        }
                    }
                }
                val outcome = storageLocationManager.executeMigration(target)
                progressJob?.cancelAndJoin()
                mapOutcomeToResult(outcome)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "StorageMigrationWorker failed unexpectedly: ${e::class.simpleName}")
            Result.failure()
        } finally {
            progressJob?.cancel()
        }
    }

    private fun parseTarget(): StorageLocation? {
        val rawTarget = inputData.getString(KEY_TARGET)
        return StorageLocation.entries.firstOrNull { it.key == rawTarget }
    }

    private suspend fun trySetForeground(state: StorageMigrationState.Migrating): Boolean =
        try {
            setForeground(buildForegroundInfo(state))
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // On Android 12+, if WorkManager retries a stopped migration while the app is
            // in the background, starting a foreground service may be denied with
            // ForegroundServiceStartNotAllowedException (an IllegalStateException). Fall
            // back to running as a regular background worker; completed file copies are
            // preserved across retries so the move still finishes across attempts.
            Log.w(TAG, "Could not promote storage migration to foreground: ${e::class.simpleName}: ${e.message}")
            false
        }

    internal fun buildForegroundInfo(state: StorageMigrationState.Migrating): ForegroundInfo {
        ensureNotificationChannel()
        val builder = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(StorageLocationCopy.migratingLabel(state))
            .setContentText(StorageLocationCopy.migrationNotificationSubtitle(state))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(launchPendingIntent())

        val permille = StorageLocationRules.migrationProgressPermille(
            bytesMoved = state.bytesMoved,
            totalBytes = state.totalBytes,
        )
        when {
            permille != null -> builder.setProgress(
                StorageLocationRules.PROGRESS_PERMILLE_MAX,
                permille,
                false,
            )
            state.totalFiles > 0 -> builder.setProgress(
                state.totalFiles,
                state.filesMoved.coerceIn(0, state.totalFiles),
                false,
            )
            else -> builder.setProgress(0, 0, true)
        }

        val notification = builder.build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureNotificationChannel() {
        val nm = applicationContext.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            StorageLocationCopy.MIGRATION_CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun launchPendingIntent(): PendingIntent? {
        val intent = Intent(applicationContext, ParachordActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            applicationContext,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
