package com.parachord.android.playback.storage

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.parachord.shared.platform.Log
import com.parachord.shared.storage.StorageLocation
import com.parachord.shared.storage.StorageMigrationState
import kotlinx.coroutines.CancellationException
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
        // Not expedited: on Android 11 and older an expedited job must run as a
        // foreground service with its own notification (and Android 14+ requires
        // FOREGROUND_SERVICE_DATA_SYNC). Queued while the app is in use, the job
        // starts immediately and survives backgrounding / screen sleep (#957).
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
    }

    override suspend fun doWork(): Result {
        val rawTarget = inputData.getString(KEY_TARGET)
        val target = StorageLocation.entries.firstOrNull { it.key == rawTarget }
        if (target == null) {
            Log.w(TAG, "Ignoring storage migration job with missing/invalid target: $rawTarget")
            return Result.failure()
        }
        return try {
            when (storageLocationManager.executeMigration(target)) {
                is StorageMigrationState.Completed,
                StorageMigrationState.Idle,
                -> Result.success()
                is StorageMigrationState.Failed,
                is StorageMigrationState.Migrating,
                -> Result.failure()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "StorageMigrationWorker failed unexpectedly: ${e::class.simpleName}")
            Result.failure()
        }
    }
}
