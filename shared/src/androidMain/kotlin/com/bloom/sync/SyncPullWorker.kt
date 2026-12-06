package com.bloom.sync

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.bloom.storage.SecureStorageManager

internal fun evaluatePullPreconditions(
    role: SyncRole,
    targetSyncId: String?,
    safFileUri: String?,
    hasSyncKey: Boolean
): Boolean {
    val isOwner = when (role) {
        SyncRole.OWNER -> true
        SyncRole.PARTNER -> false
        SyncRole.NONE -> targetSyncId.isNullOrEmpty()
    }
    return !isOwner && !safFileUri.isNullOrBlank() && hasSyncKey
}

class SyncPullWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    private val coordinator = SyncWorkerCoordinator(applicationContext, "SyncPullWorker")

    private fun checkSyncKey(storage: SecureStorageManager): Boolean {
        val syncKey = storage.getSyncSecretKey()
        val hasKey = syncKey != null && syncKey.isNotEmpty()
        syncKey?.fill(0)
        return hasKey
    }

    private fun hasPullPreconditions(storage: SecureStorageManager): Boolean {
        return evaluatePullPreconditions(
            role = storage.getSyncRole(),
            targetSyncId = storage.getTargetSyncId(),
            safFileUri = storage.getSafFileUri(),
            hasSyncKey = checkSyncKey(storage)
        )
    }

    private fun mapPullOutcome(outcome: SyncManager.PullOutcome): Result {
        return when (outcome) {
            SyncManager.PullOutcome.Success,
            SyncManager.PullOutcome.Revoked,
            SyncManager.PullOutcome.NoOp -> Result.success()
            SyncManager.PullOutcome.AuthRequired,
            is SyncManager.PullOutcome.PermanentFailure -> Result.failure()
            is SyncManager.PullOutcome.RetryableFailure -> Result.retry()
        }
    }

    override suspend fun doWork(): Result {
        if (coordinator.isUserLocked()) {
            Log.w("SyncPullWorker", "User locked; retrying later.")
            return Result.retry()
        }

        return coordinator.executeWithResources(BackgroundSyncScheduler(applicationContext)) { manager, storage ->
            if (!hasPullPreconditions(storage)) {
                return@executeWithResources Result.success()
            }
            mapPullOutcome(manager.executeBackgroundPull())
        }
    }
}
