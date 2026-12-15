package com.bloom.sync

import android.content.Context
import androidx.work.WorkerParameters
import com.bloom.storage.SecureStorageManager

internal fun evaluatePullPreconditions(
    role: SyncRole,
    targetSyncId: String?,
    safFileUri: String?,
    hasSyncKey: Boolean
): Boolean {
    return SyncRoleResolver.isPartnerMode(role = role, targetSyncId = targetSyncId) &&
        !safFileUri.isNullOrBlank() &&
        hasSyncKey
}

class SyncPullWorker(
    appContext: Context,
    params: WorkerParameters
) : SyncWorkerBase(
    appContext = appContext,
    params = params,
    tag = TAG,
    lockedLogMessage = "User locked; retrying later."
) {
    override fun createScheduler(): BackgroundSyncScheduler = BackgroundSyncScheduler(applicationContext)

    override fun hasPreconditions(storage: SecureStorageManager): Boolean {
        return evaluatePullPreconditions(
            role = storage.getSyncRole(),
            targetSyncId = storage.getTargetSyncId(),
            safFileUri = storage.getSafFileUri(),
            hasSyncKey = hasConfiguredSyncKey(storage)
        )
    }

    override suspend fun executeWork(manager: SyncManager, storage: SecureStorageManager): Result {
        return when (manager.executeBackgroundPull()) {
            SyncManager.PullOutcome.Success,
            SyncManager.PullOutcome.Revoked,
            SyncManager.PullOutcome.NoOp -> Result.success()
            SyncManager.PullOutcome.AuthRequired,
            is SyncManager.PullOutcome.PermanentFailure -> Result.failure()
            is SyncManager.PullOutcome.RetryableFailure -> Result.retry()
        }
    }

    companion object {
        private const val TAG = "SyncPullWorker"
    }
}
