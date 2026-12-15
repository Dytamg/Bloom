package com.bloom.sync

import android.content.Context
import androidx.work.WorkerParameters
import com.bloom.storage.SecureStorageManager

internal fun evaluateUploadPreconditions(
    role: SyncRole,
    targetSyncId: String?,
    safFileUri: String?,
    hasSyncKey: Boolean,
    hasPendingUpload: Boolean
): Boolean {
    if (!hasPendingUpload) return false
    return SyncRoleResolver.isOwnerMode(
        role = role,
        targetSyncId = targetSyncId,
        safFileUri = safFileUri
    ) && !safFileUri.isNullOrBlank() && hasSyncKey
}

class SyncUploadWorker(
    appContext: Context,
    params: WorkerParameters
) : SyncWorkerBase(
    appContext = appContext,
    params = params,
    tag = TAG,
    lockedLogMessage = "User locked (Direct Boot); retrying background sync later."
) {
    override fun hasPreconditions(storage: SecureStorageManager): Boolean {
        return evaluateUploadPreconditions(
            role = storage.getSyncRole(),
            targetSyncId = storage.getTargetSyncId(),
            safFileUri = storage.getSafFileUri(),
            hasSyncKey = hasConfiguredSyncKey(storage),
            hasPendingUpload = storage.hasPendingSyncUpload()
        )
    }

    override suspend fun executeWork(manager: SyncManager, storage: SecureStorageManager): Result {
        return when (manager.executeBackgroundUpload()) {
            is SyncManager.UploadOutcome.Success -> {
                storage.setPendingSyncUpload(false)
                Result.success()
            }
            SyncManager.UploadOutcome.NoOp -> Result.success()
            SyncManager.UploadOutcome.AuthRequired,
            SyncManager.UploadOutcome.StorageFull,
            is SyncManager.UploadOutcome.PermanentFailure -> Result.failure()
            is SyncManager.UploadOutcome.RetryableFailure -> Result.retry()
        }
    }

    companion object {
        private const val TAG = "SyncUploadWorker"
    }
}
