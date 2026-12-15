package com.bloom.sync

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.bloom.storage.SecureStorageManager

abstract class SyncWorkerBase(
    appContext: Context,
    params: WorkerParameters,
    private val tag: String,
    private val lockedLogMessage: String
) : CoroutineWorker(appContext, params) {

    private val coordinator = SyncWorkerCoordinator(applicationContext, tag)

    protected open fun createScheduler(): BackgroundSyncScheduler? = null

    protected abstract fun hasPreconditions(storage: SecureStorageManager): Boolean

    protected abstract suspend fun executeWork(
        manager: SyncManager,
        storage: SecureStorageManager
    ): Result

    protected fun hasConfiguredSyncKey(storage: SecureStorageManager): Boolean {
        val syncKey = storage.getSyncSecretKey()
        val hasKey = syncKey != null && syncKey.isNotEmpty()
        syncKey?.fill(0)
        return hasKey
    }

    override suspend fun doWork(): Result {
        if (coordinator.isUserLocked()) {
            Log.w(tag, lockedLogMessage)
            return Result.retry()
        }
        return coordinator.executeWithResources(createScheduler()) { manager, storage ->
            if (!hasPreconditions(storage)) {
                return@executeWithResources Result.success()
            }
            executeWork(manager, storage)
        }
    }
}
