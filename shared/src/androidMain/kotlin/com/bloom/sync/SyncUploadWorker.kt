package com.bloom.sync

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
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
    val isOwner = when (role) {
        SyncRole.OWNER -> true
        SyncRole.PARTNER -> false
        SyncRole.NONE -> targetSyncId.isNullOrEmpty() && !safFileUri.isNullOrBlank()
    }
    return isOwner && !safFileUri.isNullOrBlank() && hasSyncKey
}

class SyncUploadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    private val coordinator = SyncWorkerCoordinator(applicationContext, TAG)

    private fun checkUploadSyncKey(storage: SecureStorageManager): Boolean {
        val syncKey = storage.getSyncSecretKey()
        val hasKey = syncKey != null && syncKey.isNotEmpty()
        syncKey?.fill(0)
        return hasKey
    }

    private fun hasUploadPreconditions(storage: SecureStorageManager): Boolean {
        return evaluateUploadPreconditions(
            role = storage.getSyncRole(),
            targetSyncId = storage.getTargetSyncId(),
            safFileUri = storage.getSafFileUri(),
            hasSyncKey = checkUploadSyncKey(storage),
            hasPendingUpload = storage.hasPendingSyncUpload()
        )
    }

    private fun mapUploadOutcome(outcome: SyncManager.UploadOutcome, storage: SecureStorageManager): Result {
        return when (outcome) {
            is SyncManager.UploadOutcome.Success,
            SyncManager.UploadOutcome.NoOp -> {
                storage.setPendingSyncUpload(false)
                Result.success()
            }
            SyncManager.UploadOutcome.AuthRequired,
            SyncManager.UploadOutcome.StorageFull,
            is SyncManager.UploadOutcome.PermanentFailure -> Result.failure()
            is SyncManager.UploadOutcome.RetryableFailure -> Result.retry()
        }
    }

    override suspend fun doWork(): Result {
        if (coordinator.isUserLocked()) {
            Log.w(TAG, "User locked (Direct Boot); retrying background sync later.")
            return Result.retry()
        }

        return coordinator.executeWithResources(null) { manager, storage ->
            if (!hasUploadPreconditions(storage)) {
                return@executeWithResources Result.success()
            }
            mapUploadOutcome(manager.executeBackgroundUpload(), storage)
        }
    }

    companion object {
        private const val TAG = "SyncUploadWorker"
    }
}
