package com.bloom.sync

import android.content.Context
import android.os.UserManager
import android.util.Log
import androidx.work.ListenableWorker
import app.cash.sqldelight.db.SqlDriver
import com.bloom.db.DriverFactory
import com.bloom.db.createDatabase
import com.bloom.ffi.RustBridge
import com.bloom.storage.SecureStorageManager
import com.bloom.utils.AppJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import java.io.IOException

class SyncWorkerCoordinator(private val context: Context, private val tag: String) {

    fun isUserLocked(): Boolean {
        val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
        return userManager != null && !userManager.isUserUnlocked
    }

    fun obtainStorage(): SecureStorageManager? {
        return try {
            SecureStorageManager(context)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(tag, "SecureStorageManager unavailable; retrying sync.", e)
            null
        }
    }

    fun setupRustBridge(storage: SecureStorageManager): RustBridge {
        val rustBridge = RustBridge()
        val savedPermsJson = storage.getPartnerPermissionsJson()
        if (!savedPermsJson.isNullOrBlank()) {
            decodeAndApplyPermissions(rustBridge, savedPermsJson)
        }
        return rustBridge
    }

    private fun decodeAndApplyPermissions(rustBridge: RustBridge, jsonStr: String) {
        try {
            val perms = AppJson.decodeFromString<PartnerPermissions>(jsonStr)
            rustBridge.savePartnerPermissions(perms)
        } catch (e: Exception) {
            Log.w(tag, "Failed to decode saved PartnerPermissions; keeping defaults.", e)
        }
    }

    private fun createSafBlobClient(storage: SecureStorageManager): SyncBlobClient {
        return SafBlobClient(context) { storage.getSafFileUri() }
    }

    private fun createRecoveryBlobClient(storage: SecureStorageManager): SyncBlobClient {
        return SafBlobClient(context) { storage.getRecoverySafUri() }
    }

    private fun classifySyncWorkerFailure(e: Exception): ListenableWorker.Result {
        return when (e) {
            is SafAccessLostException -> {
                Log.w(tag, "SAF sync file access lost; failing without retry loop.", e)
                ListenableWorker.Result.failure()
            }
            is IOException -> {
                Log.w(tag, "IOException during sync; retrying.", e)
                ListenableWorker.Result.retry()
            }
            else -> {
                Log.w(tag, "Unexpected error during sync; retrying.", e)
                ListenableWorker.Result.retry()
            }
        }
    }

    private fun closeResources(manager: SyncManager?, driver: SqlDriver?) {
        manager?.scope?.cancel()
        try { driver?.close() } catch (_: Exception) {}
    }

    private suspend fun initializeSyncEnvironment(
        storage: SecureStorageManager,
        backgroundSyncScheduler: BackgroundSyncScheduler?
    ): Pair<SqlDriver, SyncManager> {
        val (openedDriver, database) = createDatabase(DriverFactory(context), storage)
        val rustBridge = setupRustBridge(storage)
        val blobClient = createSafBlobClient(storage)
        val recoveryClient = createRecoveryBlobClient(storage)
        val manager = SyncManager(
            database = database,
            rustBridge = rustBridge,
            storage = storage,
            googleDriveManager = blobClient,
            backgroundSyncScheduler = backgroundSyncScheduler,
            recoveryBlobClient = recoveryClient,
            startObservers = false
        )
        return openedDriver to manager
    }

    suspend fun executeWithResources(
        backgroundSyncScheduler: BackgroundSyncScheduler?,
        block: suspend (SyncManager, SecureStorageManager) -> ListenableWorker.Result
    ): ListenableWorker.Result {
        val storage = obtainStorage() ?: return ListenableWorker.Result.retry()
        var driver: SqlDriver? = null
        var syncManager: SyncManager? = null

        return try {
            val (openedDriver, manager) = initializeSyncEnvironment(storage, backgroundSyncScheduler)
            driver = openedDriver
            syncManager = manager
            block(manager, storage)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            classifySyncWorkerFailure(e)
        } finally {
            closeResources(syncManager, driver)
        }
    }
}
