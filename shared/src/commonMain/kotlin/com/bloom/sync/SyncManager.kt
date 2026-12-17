@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.bloom.sync

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.bloom.db.BloomDatabase
import com.bloom.ffi.RustBridge
import com.bloom.storage.SecureStorageManager
import com.bloom.tracker.CycleTracker
import com.bloom.utils.AppJson
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

interface SyncUploadStateStore {
    fun hasPendingSyncUpload(): Boolean
    fun setPendingSyncUpload(pending: Boolean)
}

interface SyncKeyValueStore : SyncUploadStateStore {
    fun getUserId(): String?
    fun getTargetSyncId(): String?
    fun saveTargetSyncId(id: String)
    fun getPartnerEmail(): String?
    fun savePartnerEmail(email: String) {}
    fun getSyncSecretKey(): ByteArray?
    fun saveSyncSecretKey(key: ByteArray)
    fun getPrimarySyncFileId(): String?
    fun savePrimarySyncFileId(fileId: String?)
    fun getLastSyncTimestamp(): Long
    fun saveLastSyncTimestamp(timestampMs: Long)
    fun saveLastSuccessfulSyncWallclock(timestampMs: Long)
    fun getLastSuccessfulSyncWallclock(): Long = 0L
    fun savePartnerPermissionsJson(json: String)

    fun getSyncProviderMode(): SyncProviderMode = SyncProviderMode.SAF_FILE
    fun saveSyncProviderMode(mode: SyncProviderMode) {}
    fun getSyncRole(): SyncRole = SyncRole.NONE
    fun saveSyncRole(role: SyncRole) {}
    fun getSafFileUri(): String? = null
    fun saveSafFileUri(uri: String?) {}
    fun getGrantedPartnerEmail(): String? = null
    fun saveGrantedPartnerEmail(email: String?) {}
    fun getPartnerPermissionId(): String? = null
    fun savePartnerPermissionId(permissionId: String?) {}
    fun getLastUploadedContentHash(): String? = null
    fun saveLastUploadedContentHash(hash: String?) {}
    fun getLastImportedVersion(): Long = 0L
    fun saveLastImportedVersion(version: Long) {}
    fun getRecoverySecretKey(): ByteArray? = null
    fun saveRecoverySecretKey(key: ByteArray) {}
    fun getRecoverySafUri(): String? = null
    fun saveRecoverySafUri(uri: String?) {}
}

internal class SecureStorageSyncKeyValueStore(
    private val storage: SecureStorageManager
) : SyncKeyValueStore {
    override fun hasPendingSyncUpload(): Boolean = storage.hasPendingSyncUpload()
    override fun setPendingSyncUpload(pending: Boolean) = storage.setPendingSyncUpload(pending)
    override fun getUserId(): String? = storage.getUserId()
    override fun getTargetSyncId(): String? = storage.getTargetSyncId()
    override fun saveTargetSyncId(id: String) = storage.saveTargetSyncId(id)
    override fun getPartnerEmail(): String? = storage.getPartnerEmail()
    override fun savePartnerEmail(email: String) = storage.savePartnerEmail(email)
    override fun getSyncSecretKey(): ByteArray? = storage.getSyncSecretKey()
    override fun saveSyncSecretKey(key: ByteArray) = storage.saveSyncSecretKey(key)
    override fun getPrimarySyncFileId(): String? = storage.getPrimarySyncFileId()
    override fun savePrimarySyncFileId(fileId: String?) = storage.savePrimarySyncFileId(fileId)
    override fun getLastSyncTimestamp(): Long = storage.getLastSyncTimestamp()
    override fun saveLastSyncTimestamp(timestampMs: Long) = storage.saveLastSyncTimestamp(timestampMs)
    override fun saveLastSuccessfulSyncWallclock(timestampMs: Long) = storage.saveLastSuccessfulSyncWallclock(timestampMs)
    override fun getLastSuccessfulSyncWallclock(): Long = storage.getLastSuccessfulSyncWallclock()
    override fun savePartnerPermissionsJson(json: String) = storage.savePartnerPermissionsJson(json)
    override fun getSyncProviderMode(): SyncProviderMode = storage.getSyncProviderMode()
    override fun saveSyncProviderMode(mode: SyncProviderMode) = storage.saveSyncProviderMode(mode)
    override fun getSyncRole(): SyncRole = storage.getSyncRole()
    override fun saveSyncRole(role: SyncRole) = storage.saveSyncRole(role)
    override fun getSafFileUri(): String? = storage.getSafFileUri()
    override fun saveSafFileUri(uri: String?) = storage.saveSafFileUri(uri)
    override fun getGrantedPartnerEmail(): String? = storage.getGrantedPartnerEmail()
    override fun saveGrantedPartnerEmail(email: String?) = storage.saveGrantedPartnerEmail(email)
    override fun getPartnerPermissionId(): String? = storage.getPartnerPermissionId()
    override fun savePartnerPermissionId(permissionId: String?) = storage.savePartnerPermissionId(permissionId)
    override fun getLastUploadedContentHash(): String? = storage.getLastUploadedContentHash()
    override fun saveLastUploadedContentHash(hash: String?) = storage.saveLastUploadedContentHash(hash)
    override fun getLastImportedVersion(): Long = storage.getLastImportedVersion()
    override fun saveLastImportedVersion(version: Long) = storage.saveLastImportedVersion(version)
    override fun getRecoverySecretKey(): ByteArray? = storage.getRecoverySecretKey()
    override fun saveRecoverySecretKey(key: ByteArray) = storage.saveRecoverySecretKey(key)
    override fun getRecoverySafUri(): String? = storage.getRecoverySafUri()
    override fun saveRecoverySafUri(uri: String?) = storage.saveRecoverySafUri(uri)
}

internal class PendingSyncCoordinator(
    private val stateStore: SyncUploadStateStore,
    private val scheduler: SyncUploadScheduler?
) {
    fun markPendingAndSchedule(isOwnerMode: Boolean) {
        if (!isOwnerMode) return
        stateStore.setPendingSyncUpload(true)
        scheduler?.schedulePendingUpload()
    }

    fun clearPendingAndCancel() {
        stateStore.setPendingSyncUpload(false)
        scheduler?.cancelPendingUpload()
    }
}

interface SyncCryptoBridge {
    fun getPartnerPermissions(): PartnerPermissions
    fun savePartnerPermissions(permissions: PartnerPermissions)
    fun generateRandomKey(): ByteArray
    fun encryptForSync(payloadJson: String, sharedKeyBase64: String): String
    fun decryptFromSync(encryptedBase64: String, sharedKeyBase64: String): String
}

internal class RustSyncCryptoBridge(
    private val bridge: RustBridge
) : SyncCryptoBridge {
    override fun getPartnerPermissions(): PartnerPermissions = bridge.getPartnerPermissions()
    override fun savePartnerPermissions(permissions: PartnerPermissions) = bridge.savePartnerPermissions(permissions)
    override fun generateRandomKey(): ByteArray = bridge.generateRandomKey()
    override fun encryptForSync(payloadJson: String, sharedKeyBase64: String): String =
        bridge.encryptForSync(payloadJson, sharedKeyBase64)
    override fun decryptFromSync(encryptedBase64: String, sharedKeyBase64: String): String =
        bridge.decryptFromSync(encryptedBase64, sharedKeyBase64)
}

class StaleSyncPayloadException(message: String) : Exception(message)

@OptIn(FlowPreview::class)
class SyncManager(
    private val database: BloomDatabase,
    private val rustBridge: SyncCryptoBridge,
    private val storage: SyncKeyValueStore,
    private val googleDriveManager: SyncBlobClient,
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val cycleTracker: CycleTracker? = null,
    private val backgroundSyncScheduler: SyncUploadScheduler? = null,
    private val changeDebounceMs: Long = 1_000L,
    private val recoveryBlobClient: SyncBlobClient? = null,
    private val startObservers: Boolean = true,
    private val onPartnerRevoked: (() -> Unit)? = null
) {
    constructor(
        database: BloomDatabase,
        rustBridge: RustBridge,
        storage: SecureStorageManager,
        googleDriveManager: SyncBlobClient,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        cycleTracker: CycleTracker? = null,
        backgroundSyncScheduler: SyncUploadScheduler? = null,
        changeDebounceMs: Long = 1_000L,
        recoveryBlobClient: SyncBlobClient? = null,
        startObservers: Boolean = true,
        onPartnerRevoked: (() -> Unit)? = null
    ) : this(
        database = database,
        rustBridge = RustSyncCryptoBridge(rustBridge),
        storage = SecureStorageSyncKeyValueStore(storage),
        googleDriveManager = googleDriveManager,
        scope = scope,
        cycleTracker = cycleTracker,
        backgroundSyncScheduler = backgroundSyncScheduler,
        changeDebounceMs = changeDebounceMs,
        recoveryBlobClient = recoveryBlobClient,
        startObservers = startObservers,
        onPartnerRevoked = onPartnerRevoked
    )

    sealed interface UploadOutcome {
        data class Success(val fileId: String) : UploadOutcome
        data object NoOp : UploadOutcome
        data object AuthRequired : UploadOutcome
        data object StorageFull : UploadOutcome
        data class RetryableFailure(val cause: Throwable?) : UploadOutcome
        data class PermanentFailure(val cause: Throwable?) : UploadOutcome
    }

    sealed interface PullOutcome {
        data object Success : PullOutcome
        data object Revoked : PullOutcome
        data object NoOp : PullOutcome
        data object AuthRequired : PullOutcome
        data class RetryableFailure(val cause: Throwable?) : PullOutcome
        data class PermanentFailure(val cause: Throwable?) : PullOutcome
    }

    private val queries = database.cycleQueries
    private val uploadMutex = Mutex()
    private val syncAttemptTimestamps = mutableListOf<Long>()
    private val hasPendingChanges = MutableStateFlow(storage.hasPendingSyncUpload())
    private var lastOutgoingPayloadVersion: Long = 0L
    private val pendingSyncCoordinator = PendingSyncCoordinator(
        stateStore = storage,
        scheduler = backgroundSyncScheduler
    )

    private val _syncStatusMessage = MutableStateFlow<String?>(null)
    val syncStatusMessage: StateFlow<String?> = _syncStatusMessage.asStateFlow()

    private val _syncWarning = MutableStateFlow<String?>(null)
    val syncWarning: StateFlow<String?> = _syncWarning.asStateFlow()

    private val _syncAuthRequired = MutableStateFlow(false)
    val syncAuthRequired: StateFlow<Boolean> = _syncAuthRequired.asStateFlow()

    private val _lastSuccessfulSyncWallclock = MutableStateFlow(storage.getLastSuccessfulSyncWallclock())
    val lastSuccessfulSyncWallclock: StateFlow<Long> = _lastSuccessfulSyncWallclock.asStateFlow()

    private val _safAccessLost = MutableStateFlow(false)
    val safAccessLost: StateFlow<Boolean> = _safAccessLost.asStateFlow()

    private val _partnerRevoked = MutableStateFlow(false)
    val partnerRevoked: StateFlow<Boolean> = _partnerRevoked.asStateFlow()

    private val _lastUploadDurationMs = MutableStateFlow<Long?>(null)
    val lastUploadDurationMs: StateFlow<Long?> = _lastUploadDurationMs.asStateFlow()

    private val _lastPullDurationMs = MutableStateFlow<Long?>(null)
    val lastPullDurationMs: StateFlow<Long?> = _lastPullDurationMs.asStateFlow()

    private val _observerReady = MutableStateFlow(false)
    val observerReady: StateFlow<Boolean> = _observerReady.asStateFlow()

    internal fun hasPendingChangesForTest(): Boolean = hasPendingChanges.value

    private fun recordSuccessfulSyncWallclock(timestampMs: Long = Clock.System.now().toEpochMilliseconds()) {
        storage.saveLastSuccessfulSyncWallclock(timestampMs)
        _lastSuccessfulSyncWallclock.value = timestampMs
    }

    private fun isOwnerMode(): Boolean = SyncRoleResolver.isOwnerMode(storage)

    fun clearSyncStatus() {
        _syncStatusMessage.value = null
        _syncWarning.value = null
        _syncAuthRequired.value = false
        _safAccessLost.value = false
        _partnerRevoked.value = false
    }

    internal fun checkRateLimit(now: Long = Clock.System.now().toEpochMilliseconds()): Boolean {
        syncAttemptTimestamps.removeAll { now - it > 60_000 }
        if (syncAttemptTimestamps.size >= 15) {
            return false
        }
        syncAttemptTimestamps.add(now)
        return true
    }

    init {
        if (startObservers) {
            observeChanges()
            val partnerFileId = storage.getTargetSyncId()
            if (!isOwnerMode() && !partnerFileId.isNullOrEmpty()) {
                backgroundSyncScheduler?.schedulePeriodicPartnerPull()
            }
        }
    }

    private fun flushPendingChangesOnStartup() {
        if (!isOwnerMode()) return
        if (!hasPendingChanges.value && !storage.hasPendingSyncUpload()) return
        hasPendingChanges.value = true
        scope.launch {
            try {
                prepareAndUploadPayload()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _syncWarning.value = e.message ?: "Sync startup flush failed."
            }
        }
    }

    private fun markObserverReady() {
        if (!_observerReady.value) _observerReady.value = true
    }

    private fun handleObservedDbChange() {
        if (isOwnerMode()) {
            hasPendingChanges.value = true
            pendingSyncCoordinator.markPendingAndSchedule(isOwnerMode = true)
        }
    }

    private suspend fun flushObservedDbChange() {
        if (isOwnerMode() && hasPendingChanges.value) {
            prepareAndUploadPayload()
        }
    }

    private fun observeChanges() {
        flushPendingChangesOnStartup()
        val birthControlFlow = queries.getBirthControl().asFlow().mapToOneOrNull(Dispatchers.IO)
        val entriesFlow = queries.selectAllEntries().asFlow().mapToList(Dispatchers.IO)
        val ptFlow = queries.selectAllPregnancyTests().asFlow().mapToList(Dispatchers.IO)
        val remindersFlow = queries.selectAllReminders().asFlow().mapToList(Dispatchers.IO)

        combine(birthControlFlow, entriesFlow, ptFlow, remindersFlow) { _, _, _, _ -> Unit }
            .onEach { markObserverReady() }
            .drop(1)
            .onEach { handleObservedDbChange() }
            .debounce(changeDebounceMs.milliseconds)
            .onEach { flushObservedDbChange() }
            .catch { e ->
                if (e is CancellationException) throw e
                _syncWarning.value = e.message ?: "Sync change observer failed."
            }
            .launchIn(scope)
    }

    suspend fun flushPendingChanges(): Boolean {
        if (!isOwnerMode() || (!hasPendingChanges.value && !storage.hasPendingSyncUpload())) return true
        hasPendingChanges.value = true
        return prepareAndUploadPayload() != null
    }

    suspend fun onPartnerPermissionsUpdated(permissions: PartnerPermissions) {
        rustBridge.savePartnerPermissions(permissions)
        storage.savePartnerPermissionsJson(AppJson.encodeToString(permissions))
        storage.saveLastUploadedContentHash(null)
        val ownerMode = isOwnerMode()
        hasPendingChanges.value = ownerMode
        pendingSyncCoordinator.markPendingAndSchedule(ownerMode)
        prepareAndUploadPayload()
    }

    suspend fun prepareAndUploadPayload(): String? = withContext(Dispatchers.IO) {
        uploadMutex.withLock {
            if (!isOwnerMode()) {
                hasPendingChanges.value = false
                pendingSyncCoordinator.clearPendingAndCancel()
                return@withContext null
            }
            if (!checkRateLimit()) {
                _syncWarning.value = "Rate limit reached. Please wait before syncing again."
                return@withContext null
            }
            prepareAndUploadPayloadLocked()
        }
    }

    suspend fun executeBackgroundUpload(): UploadOutcome = withContext(Dispatchers.IO) {
        uploadMutex.withLock {
            val outcome = executeUploadLocked()
            when (outcome) {
                is UploadOutcome.Success -> storage.setPendingSyncUpload(false)
                is UploadOutcome.RetryableFailure -> if (isOwnerMode()) hasPendingChanges.value = true
                else -> Unit
            }
            outcome
        }
    }

    private fun ensureSafSecretKeyIfNeeded() {
        if (storage.getSafFileUri().isNullOrBlank()) return
        val existingKey = storage.getSyncSecretKey()
        if (existingKey != null && existingKey.isNotEmpty()) {
            existingKey.fill(0)
            return
        }
        val generated = rustBridge.generateRandomKey()
        try {
            if (generated.isNotEmpty()) {
                storage.saveSyncSecretKey(generated)
            }
        } finally {
            generated.fill(0)
        }
    }

    private suspend fun prepareAndUploadPayloadLocked(): String? {
        ensureSafSecretKeyIfNeeded()
        return when (val outcome = executeUploadLocked()) {
            is UploadOutcome.Success -> {
                pendingSyncCoordinator.clearPendingAndCancel()
                outcome.fileId
            }
            UploadOutcome.NoOp -> null
            UploadOutcome.AuthRequired,
            UploadOutcome.StorageFull,
            is UploadOutcome.PermanentFailure -> {
                backgroundSyncScheduler?.cancelPendingUpload()
                null
            }
            is UploadOutcome.RetryableFailure -> {
                val ownerMode = isOwnerMode()
                hasPendingChanges.value = ownerMode
                pendingSyncCoordinator.markPendingAndSchedule(ownerMode)
                null
            }
        }
    }

    private fun hasPriorSyncState(): Boolean =
        storage.getLastSyncTimestamp() > 0L || !storage.getLastUploadedContentHash().isNullOrBlank()

    internal fun resolveRecoveryKeyBytes(createIfMissing: Boolean = false): ByteArray? {
        val existing = storage.getRecoverySecretKey()?.takeIf { it.isNotEmpty() }
        if (existing != null) return existing
        if (!createIfMissing) return null
        val generated = rustBridge.generateRandomKey()
        if (generated.isEmpty()) return null
        storage.saveRecoverySecretKey(generated)
        return generated
    }

    private suspend fun executeUploadLocked(): UploadOutcome {
        if (!isOwnerMode()) {
            hasPendingChanges.value = false
            pendingSyncCoordinator.clearPendingAndCancel()
            return UploadOutcome.NoOp
        }
        hasPendingChanges.value = false

        val hasPartnerTarget = !storage.getSafFileUri().isNullOrBlank()
        val hasRecoveryTarget = recoveryBlobClient != null && !storage.getRecoverySafUri().isNullOrBlank()
        if (!hasPartnerTarget && !hasRecoveryTarget) {
            handleMissingSafUri(hasPriorSyncState())
            return UploadOutcome.NoOp
        }

        val mark = TimeSource.Monotonic.markNow()
        return try {
            val outcome = performDualVaultUpload(hasPartnerTarget, hasRecoveryTarget)
            if (outcome is UploadOutcome.Success) {
                _lastUploadDurationMs.value = mark.elapsedNow().inWholeMilliseconds
            }
            outcome
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mapUploadExceptionToOutcome(e)
        }
    }

    private suspend fun performDualVaultUpload(
        hasPartnerTarget: Boolean,
        hasRecoveryTarget: Boolean
    ): UploadOutcome {
        val nowMs = Clock.System.now().toEpochMilliseconds()
        val partnerOutcome = if (hasPartnerTarget) uploadPartnerTarget(nowMs) else UploadOutcome.NoOp
        val partnerFailed = partnerOutcome !is UploadOutcome.Success && partnerOutcome !is UploadOutcome.NoOp
        val recoveryOutcome = if (hasRecoveryTarget) uploadRecoveryTarget(nowMs, partnerFailed) else UploadOutcome.NoOp
        return resolveDualVaultOutcome(partnerOutcome, recoveryOutcome)
    }

    private fun resolveDualVaultOutcome(
        partnerOutcome: UploadOutcome,
        recoveryOutcome: UploadOutcome
    ): UploadOutcome {
        if (partnerOutcome !is UploadOutcome.Success && partnerOutcome !is UploadOutcome.NoOp) {
            return partnerOutcome
        }
        if (recoveryOutcome !is UploadOutcome.Success && recoveryOutcome !is UploadOutcome.NoOp) {
            return recoveryOutcome
        }
        return if (partnerOutcome is UploadOutcome.Success) partnerOutcome else recoveryOutcome
    }

    private suspend fun uploadPartnerTarget(nowMs: Long): UploadOutcome {
        val encryptionKeyBytes = storage.getSyncSecretKey()
        if (encryptionKeyBytes == null || encryptionKeyBytes.isEmpty()) {
            encryptionKeyBytes?.fill(0)
            handleMissingKey(hasPriorSyncState())
            return UploadOutcome.NoOp
        }
        return executePartnerUploadWithKey(encryptionKeyBytes, nowMs)
    }

    private suspend fun uploadRecoveryTarget(nowMs: Long, preserveWarning: Boolean): UploadOutcome {
        val client = recoveryBlobClient ?: return UploadOutcome.NoOp
        val recoveryKeyBytes = resolveRecoveryKeyBytes(createIfMissing = true)
        if (recoveryKeyBytes == null) {
            handleMissingKey(hasPriorSyncState())
            return UploadOutcome.NoOp
        }
        return try {
            @OptIn(ExperimentalEncodingApi::class)
            val keyBase64 = Base64.Default.encode(recoveryKeyBytes)
            val backupJson = buildFullOwnerBackupPayload(nextPayloadVersion(nowMs)).decodeToString()
            val encryptedBase64 = rustBridge.encryptForSync(backupJson, keyBase64)
            if (encryptedBase64.isEmpty()) return UploadOutcome.PermanentFailure(null)
            val result = client.pushSyncBlob(
                encryptedData = encryptedBase64.encodeToByteArray(),
                preferredFileId = "saf_recovery_blob",
                partnerEmail = null,
                onPreferredFileNotFound = null
            )
            handleRecoveryUploadPushResult(result, nowMs, preserveWarning)
        } finally {
            recoveryKeyBytes.fill(0)
        }
    }

    private fun handleRecoveryUploadPushResult(
        result: String?,
        nowMs: Long,
        preserveWarning: Boolean
    ): UploadOutcome {
        return if (result != null) {
            if (!preserveWarning) clearStatusFlags()
            recordSuccessfulSyncWallclock(nowMs)
            UploadOutcome.Success("saf_recovery_blob")
        } else {
            _syncWarning.value = "Failed to write recovery backup file."
            UploadOutcome.RetryableFailure(null)
        }
    }

    private fun handleMissingSafUri(hasPriorSync: Boolean) {
        if (hasPriorSync) {
            _safAccessLost.value = true
            _syncWarning.value = "Sync file access lost. Please reconnect your sync file."
        } else {
            pendingSyncCoordinator.clearPendingAndCancel()
        }
    }

    private fun handleMissingKey(hasPriorSync: Boolean) {
        if (hasPriorSync) {
            _syncWarning.value = "Sync secret key missing. Please regenerate a sync code in Share Sync Code to resume syncing."
        } else {
            pendingSyncCoordinator.clearPendingAndCancel()
        }
    }

    private fun nextPayloadVersion(nowMs: Long): Long {
        val next = maxOf(nowMs, storage.getLastSyncTimestamp() + 1L, lastOutgoingPayloadVersion + 1L)
        lastOutgoingPayloadVersion = next
        return next
    }

    private fun computeCanonicalHash(payload: SyncPayload): String {
        val canonicalJson = AppJson.encodeToString(payload.copy(lastUpdated = 0L, payloadVersion = 0L))
        return sha256Hex(canonicalJson.encodeToByteArray())
    }

    private fun establishedTargetId(): String? {
        return if (!storage.getSafFileUri().isNullOrBlank()) SAF_SYNC_TARGET_ID else null
    }

    private fun handleSkippedUpload(targetId: String, nowMs: Long): UploadOutcome {
        clearStatusFlags()
        recordSuccessfulSyncWallclock(nowMs)
        storage.setPendingSyncUpload(false)
        return UploadOutcome.Success(targetId)
    }

    private suspend fun executePartnerUploadWithKey(
        encryptionKeyBytes: ByteArray,
        nowMs: Long
    ): UploadOutcome {
        return try {
            val payloadObj = buildSyncPayload(nowMs)
            val canonicalHash = computeCanonicalHash(payloadObj)
            val existingTarget = establishedTargetId()
            if (existingTarget != null && canonicalHash == storage.getLastUploadedContentHash()) {
                handleSkippedUpload(existingTarget, nowMs)
            } else {
                performEncryptedUpload(payloadObj, canonicalHash, encryptionKeyBytes)
            }
        } finally {
            encryptionKeyBytes.fill(0)
        }
    }

    private suspend fun performEncryptedUpload(
        payloadObj: SyncPayload,
        canonicalHash: String,
        encryptionKeyBytes: ByteArray
    ): UploadOutcome {
        @OptIn(ExperimentalEncodingApi::class)
        val encryptionKeyBase64 = Base64.Default.encode(encryptionKeyBytes)
        val payloadJson = AppJson.encodeToString(payloadObj)
        val encryptedBase64 = rustBridge.encryptForSync(payloadJson, encryptionKeyBase64)
        if (encryptedBase64.isEmpty()) return UploadOutcome.PermanentFailure(null)

        val wrappedPayload = wrapSyncEnvelope(encryptionKeyBytes, encryptedBase64)
        val result = googleDriveManager.pushSyncBlob(
            encryptedData = wrappedPayload.encodeToByteArray(),
            preferredFileId = SAF_SYNC_TARGET_ID,
            partnerEmail = null,
            onPreferredFileNotFound = null
        )
        return handleUploadPushResult(result, canonicalHash)
    }

    private fun handleUploadPushResult(
        result: String?,
        canonicalHash: String
    ): UploadOutcome {
        return if (result != null) {
            storage.saveLastUploadedContentHash(canonicalHash)
            clearStatusFlags()
            recordSuccessfulSyncWallclock()
            UploadOutcome.Success(result)
        } else {
            _syncWarning.value = "Failed to write sync file."
            UploadOutcome.RetryableFailure(null)
        }
    }

    fun buildFullOwnerBackupPayload(payloadVersion: Long): ByteArray {
        val snapshot = SyncPayloadMapper.readSnapshot(database, rustBridge.getPartnerPermissions())
        val payload = SyncPayloadMapper.buildFullOwnerBackupPayload(
            snapshot = snapshot,
            nowMs = Clock.System.now().toEpochMilliseconds(),
            payloadVersion = payloadVersion,
            ownerUserId = storage.getUserId()
        )
        return AppJson.encodeToString(payload).encodeToByteArray()
    }

    private fun buildSyncPayload(nowMs: Long): SyncPayload {
        val snapshot = SyncPayloadMapper.readSnapshot(database, rustBridge.getPartnerPermissions())
        return SyncPayloadMapper.buildPartnerPayload(
            snapshot = snapshot,
            nowMs = nowMs,
            payloadVersion = nextPayloadVersion(nowMs)
        )
    }

    private fun mapUploadExceptionToOutcome(e: Exception): UploadOutcome {
        if (e is SafAccessLostException) {
            recordSafAccessLost()
            return UploadOutcome.AuthRequired
        }
        _syncWarning.value = e.message ?: "Sync upload failed."
        return UploadOutcome.RetryableFailure(e)
    }

    private fun recordSafAccessLost() {
        if (syncAttemptTimestamps.isNotEmpty()) {
            syncAttemptTimestamps.removeAt(syncAttemptTimestamps.lastIndex)
        }
        _safAccessLost.value = true
        _syncAuthRequired.value = true
        _syncWarning.value = "Sync file access lost. Please reconnect your sync file."
    }

    suspend fun forceResync(): Boolean = manualRefresh(forceResync = true)

    suspend fun executeBackgroundPull(): PullOutcome = uploadMutex.withLock {
        withContext(Dispatchers.IO) {
            val partnerFileId = storage.getTargetSyncId()
            val isOwner = isOwnerMode()
            if (isOwner || partnerFileId.isNullOrBlank()) {
                return@withContext PullOutcome.NoOp
            }
            executePullLocked(partnerFileId = partnerFileId, isOwner = false, forceResync = false)
        }
    }

    private fun hasLocalOwnerData(): Boolean {
        return queries.selectAllEntries().executeAsList().isNotEmpty() ||
            queries.selectAllPregnancyTests().executeAsList().isNotEmpty() ||
            queries.selectAllReminders().executeAsList().isNotEmpty() ||
            queries.getBirthControl().executeAsOneOrNull() != null
    }

    private fun hasPendingOrPriorState(forceResync: Boolean): Boolean {
        if (hasPendingChanges.value || storage.hasPendingSyncUpload()) return true
        return !forceResync && hasPriorSyncState()
    }

    private fun shouldUploadOnManualRefresh(isOwner: Boolean, forceResync: Boolean): Boolean {
        if (!isOwner) return false
        return hasLocalOwnerData() || hasPendingOrPriorState(forceResync)
    }

    suspend fun manualRefresh(forceResync: Boolean = false): Boolean = uploadMutex.withLock {
        if (!forceResync && !checkRateLimit()) {
            _syncWarning.value = "Rate limit reached. Please wait before syncing again."
            return@withLock false
        }
        withContext(Dispatchers.IO) {
            val partnerFileId = storage.getTargetSyncId()
            val isOwner = isOwnerMode()

            if (shouldUploadOnManualRefresh(isOwner, forceResync)) {
                return@withContext prepareAndUploadPayloadLocked() != null
            }

            if (!isOwner && !partnerFileId.isNullOrEmpty()) {
                backgroundSyncScheduler?.schedulePeriodicPartnerPull()
            }

            executePullLocked(partnerFileId = partnerFileId, isOwner = isOwner, forceResync = forceResync) == PullOutcome.Success
        }
    }

    private suspend fun executePullLocked(
        partnerFileId: String?,
        isOwner: Boolean,
        forceResync: Boolean
    ): PullOutcome {
        if (storage.getSafFileUri().isNullOrBlank()) {
            recordSafAccessLost()
            return PullOutcome.AuthRequired
        }
        val mark = TimeSource.Monotonic.markNow()
        return try {
            val encryptedBase64 = if (isOwner) googleDriveManager.pullSyncBlob() else fetchPartnerBlob(partnerFileId)
            if (encryptedBase64.isNullOrEmpty()) {
                _syncWarning.value = "No sync data found or failed to read sync file."
                return PullOutcome.RetryableFailure(null)
            }
            if (encryptedBase64 == "REVOKED") {
                return handleRevokedBlob(isOwner)
            }
            val outcome = processPulledBlob(encryptedBase64, isOwner, forceResync)
            if (outcome == PullOutcome.Success) {
                _lastPullDurationMs.value = mark.elapsedNow().inWholeMilliseconds
            }
            outcome
        } catch (e: CancellationException) {
            throw e
        } catch (e: StaleSyncPayloadException) {
            _syncWarning.value = e.message
            PullOutcome.NoOp
        } catch (e: Exception) {
            mapPullExceptionToOutcome(e)
        }
    }

    private suspend fun fetchPartnerBlob(partnerFileId: String?): String? {
        return if (!partnerFileId.isNullOrEmpty()) {
            googleDriveManager.downloadPublicSyncBlob(partnerFileId)
        } else {
            googleDriveManager.pullSyncBlob()
        }
    }

    private fun handleRevokedBlob(isOwner: Boolean): PullOutcome {
        if (!isOwner) {
            wipePartnerStateSilently()
            return PullOutcome.Revoked
        }
        _syncWarning.value = "Sync file has been revoked and cannot be restored."
        return PullOutcome.PermanentFailure(null)
    }

    private fun isPartnerKeyMismatched(remoteKeyId: String): Boolean {
        val partnerKey = storage.getSyncSecretKey() ?: return false
        return try {
            partnerKey.isNotEmpty() && !constantTimeEquals(computeSyncKeyId(partnerKey), remoteKeyId)
        } finally {
            partnerKey.fill(0)
        }
    }

    private fun processPulledBlob(
        encryptedBase64: String,
        isOwner: Boolean,
        forceResync: Boolean
    ): PullOutcome {
        val (remoteKeyId, innerCiphertext) = unwrapSyncEnvelope(encryptedBase64)
        if (!isOwner && remoteKeyId != null && isPartnerKeyMismatched(remoteKeyId)) {
            return handleRevokedBlob(isOwner = false)
        }
        val previousWarning = _syncWarning.value
        _syncWarning.value = null
        val success = importEncryptedSyncPayloadInternal(innerCiphertext, forceResync = forceResync)
        return if (success) {
            clearStatusFlags()
            recordSuccessfulSyncWallclock()
            PullOutcome.Success
        } else {
            if (_syncWarning.value == null) {
                _syncWarning.value = previousWarning?.takeIf { it.isNotBlank() }
                    ?: "Failed to decrypt or validate sync payload."
            }
            PullOutcome.PermanentFailure(null)
        }
    }

    private fun mapPullExceptionToOutcome(e: Exception): PullOutcome {
        if (e is SafAccessLostException) {
            recordSafAccessLost()
            return PullOutcome.AuthRequired
        }
        _syncWarning.value = e.message ?: "Sync refresh failed."
        return PullOutcome.RetryableFailure(e)
    }

    private fun wipePartnerStateSilently() {
        database.transaction {
            queries.deleteAllEntries()
            queries.deleteAllPregnancyTests()
            queries.deleteAllReminders()
            queries.deleteBirthControl()
        }
        storage.saveTargetSyncId("")
        storage.saveSyncSecretKey(ByteArray(0))
        storage.saveSafFileUri(null)
        storage.savePartnerPermissionsJson("")
        storage.saveLastSyncTimestamp(0L)
        storage.saveLastSuccessfulSyncWallclock(0L)
        storage.saveLastImportedVersion(0L)
        rustBridge.savePartnerPermissions(PartnerPermissions())
        backgroundSyncScheduler?.cancelPartnerPull()
        cycleTracker?.refreshCycleState()
        _lastSuccessfulSyncWallclock.value = 0L
        _syncWarning.value = "Partner access was revoked. Connect with a new Sync Code."
        _syncAuthRequired.value = false
        _safAccessLost.value = false
        _syncStatusMessage.value = null
        _partnerRevoked.value = true
        onPartnerRevoked?.invoke()
    }

    private fun importEncryptedSyncPayloadInternal(
        encryptedBase64: String,
        forceResync: Boolean = false
    ): Boolean {
        if (encryptedBase64.length > 2 * 1024 * 1024) {
            _syncWarning.value = "Sync payload exceeds maximum allowed size."
            return false
        }
        val decryptionKeyBytes = storage.getSyncSecretKey()
        if (decryptionKeyBytes == null) {
            _syncWarning.value = "Sync secret key missing on this device. Please re-link partner or regenerate a sync code."
            return false
        }
        return try {
            decryptAndProcessPayload(encryptedBase64, decryptionKeyBytes, forceResync)
        } finally {
            decryptionKeyBytes.fill(0)
        }
    }

    private fun decryptAndProcessPayload(
        encryptedBase64: String,
        decryptionKeyBytes: ByteArray,
        forceResync: Boolean
    ): Boolean {
        @OptIn(ExperimentalEncodingApi::class)
        val decryptionKeyBase64 = Base64.Default.encode(decryptionKeyBytes)
        val rawJson = rustBridge.decryptFromSync(encryptedBase64, decryptionKeyBase64)
        if (rawJson.isEmpty()) {
            _syncWarning.value = "Failed to decrypt sync payload (key mismatch or revoked access)."
            return false
        }

        val payload = SyncPayloadMapper.decodeAndValidatePayloadHeader(
            rawJson = rawJson,
            forceResync = forceResync,
            lastImportedVersion = storage.getLastImportedVersion(),
            lastSyncTimestamp = storage.getLastSyncTimestamp(),
            onWarning = { _syncWarning.value = it }
        ) ?: return false
        return applyValidatedPayload(payload)
    }

    private fun applyValidatedPayload(payload: SyncPayload): Boolean {
        val validatedData = SyncPayloadMapper.validatePayloadItems(payload)
        payload.permissions?.let {
            storage.savePartnerPermissionsJson(AppJson.encodeToString(it))
            rustBridge.savePartnerPermissions(it)
        }
        SyncPayloadMapper.commitPayloadToDatabase(database, payload, validatedData)
        cycleTracker?.refreshCycleState()
        if (payload.lastUpdated > 0L) {
            storage.saveLastSyncTimestamp(payload.lastUpdated)
        }
        if (payload.payloadVersion > 0L) {
            storage.saveLastImportedVersion(payload.payloadVersion)
        }
        return true
    }

    suspend fun restoreOwnerBackup(): Boolean = uploadMutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                restoreOwnerBackupLocked()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mapPullExceptionToOutcome(e)
                false
            }
        }
    }

    private suspend fun pullRecoveryRawBlob(): String? {
        val client = recoveryBlobClient ?: return googleDriveManager.pullSyncBlob()
        return client.pullSyncBlob()
    }

    private suspend fun restoreOwnerBackupLocked(): Boolean {
        val rawBlob = pullRecoveryRawBlob()
        if (rawBlob.isNullOrBlank()) {
            _syncWarning.value = "No backup data found or failed to read backup file."
            return false
        }
        if (rawBlob == "REVOKED") {
            _syncWarning.value = "Backup file has been revoked and cannot be restored."
            return false
        }
        val innerCiphertext = unwrapSyncEnvelope(rawBlob).second
        if (innerCiphertext.length > 2 * 1024 * 1024) {
            _syncWarning.value = "Sync payload exceeds maximum allowed size."
            return false
        }
        val recoveryKey = resolveRecoveryKeyBytes(createIfMissing = false)
        if (recoveryKey == null) {
            _syncWarning.value = "Recovery key missing on this device."
            return false
        }
        return try {
            decryptAndApplyOwnerBackup(innerCiphertext, recoveryKey)
        } finally {
            recoveryKey.fill(0)
        }
    }

    private fun matchesOwnerUserId(payloadOwnerId: String?): Boolean {
        val localUserId = storage.getUserId()
        if (payloadOwnerId.isNullOrBlank() || localUserId.isNullOrBlank()) return true
        return payloadOwnerId.equals(localUserId, ignoreCase = true)
    }

    private fun decryptAndApplyOwnerBackup(
        encryptedBase64: String,
        decryptionKeyBytes: ByteArray
    ): Boolean {
        @OptIn(ExperimentalEncodingApi::class)
        val decryptionKeyBase64 = Base64.Default.encode(decryptionKeyBytes)
        val rawJson = rustBridge.decryptFromSync(encryptedBase64, decryptionKeyBase64)
        if (rawJson.isEmpty()) {
            _syncWarning.value = "Failed to decrypt backup file (key mismatch)."
            return false
        }
        val payload = SyncPayloadMapper.decodePayloadOrNull(rawJson) { _syncWarning.value = it } ?: return false
        if (!payload.isFullOwnerBackup) {
            _syncWarning.value = "Selected file is not a full owner backup."
            return false
        }
        if (!SyncPayloadMapper.validatePayloadItemCounts(payload) { _syncWarning.value = it }) return false
        if (!matchesOwnerUserId(payload.ownerUserId)) {
            _syncWarning.value = "Account ID does not match this backup file."
            return false
        }
        if (!applyValidatedPayload(payload)) return false
        clearStatusFlags()
        recordSuccessfulSyncWallclock()
        return true
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun generateEphemeralPayload(fileId: String): ByteArray {
        val timestamp = Clock.System.now().toEpochMilliseconds()
        val encryptionKeyBytes = storage.getSyncSecretKey() ?: return ByteArray(0)
        val ephemeralTransportKeyBytes = rustBridge.generateRandomKey()
        try {
            val encryptionKeyBase64 = Base64.Default.encode(encryptionKeyBytes)
            val dynamicPayload = "$encryptionKeyBase64|$timestamp|$fileId"

            val ephemeralTransportKeyBase64 = Base64.Default.encode(ephemeralTransportKeyBytes)
            val encryptedBase64 = rustBridge.encryptForSync(dynamicPayload, ephemeralTransportKeyBase64)
            return "$ephemeralTransportKeyBase64:$encryptedBase64".encodeToByteArray()
        } finally {
            encryptionKeyBytes.fill(0)
            ephemeralTransportKeyBytes.fill(0)
        }
    }

    suspend fun revokeAndRegenerate(): Boolean = withContext(Dispatchers.IO) {
        uploadMutex.withLock {
            if (!isOwnerMode()) return@withLock false
            try {
                revokeAndRegenerateSafLocked()
            } catch (e: CancellationException) {
                throw e
            } catch (e: SafAccessLostException) {
                recordSafAccessLost()
                false
            } catch (e: Exception) {
                _syncWarning.value = e.message ?: "Failed to revoke sync access."
                false
            }
        }
    }

    private fun clearRevokedOwnerMetadata() {
        storage.saveGrantedPartnerEmail(null)
        storage.savePartnerPermissionId(null)
        storage.saveLastUploadedContentHash(null)
    }

    private fun rotateSyncSecretKey(): ByteArray {
        val newKey = rustBridge.generateRandomKey()
        storage.saveSyncSecretKey(newKey)
        return newKey
    }

    private fun clearStatusFlags() {
        _syncWarning.value = null
        _syncAuthRequired.value = false
        _safAccessLost.value = false
        _syncStatusMessage.value = null
    }

    private suspend fun revokeAndRegenerateSafLocked(): Boolean {
        clearRevokedOwnerMetadata()
        hasPendingChanges.value = false
        pendingSyncCoordinator.clearPendingAndCancel()
        val newKey = rotateSyncSecretKey()
        if (storage.getSafFileUri().isNullOrBlank()) {
            newKey.fill(0)
            clearStatusFlags()
            return true
        }
        val nowMs = Clock.System.now().toEpochMilliseconds()
        val outcome = executePartnerUploadWithKey(encryptionKeyBytes = newKey, nowMs = nowMs)
        return if (outcome is UploadOutcome.Success) {
            clearStatusFlags()
            true
        } else {
            false
        }
    }

    suspend fun stopPartnerSharing(deleteRemoteFile: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        uploadMutex.withLock {
            if (!isOwnerMode()) return@withLock false
            stopPartnerSharingLocked(deleteRemoteFile)
        }
    }

    private suspend fun stopPartnerSharingLocked(deleteRemoteFile: Boolean): Boolean {
        val currentUri = storage.getSafFileUri()
        hasPendingChanges.value = false
        pendingSyncCoordinator.clearPendingAndCancel()
        if (!currentUri.isNullOrBlank()) {
            val canDeleteRemote = deleteRemoteFile && currentUri != storage.getRecoverySafUri()
            writeRevocationTombstoneBestEffort(canDeleteRemote)
        }
        unlinkPartnerSyncLocalState()
        return true
    }

    private suspend fun writeRevocationTombstoneBestEffort(deleteRemoteFile: Boolean) {
        try {
            googleDriveManager.pushSyncBlob("REVOKED".encodeToByteArray(), SAF_SYNC_TARGET_ID, null, null)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {}
        if (deleteRemoteFile) {
            try {
                googleDriveManager.deleteSyncBlob()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {}
        }
    }

    private fun unlinkPartnerSyncLocalState() {
        clearRevokedOwnerMetadata()
        val newKey = rotateSyncSecretKey()
        newKey.fill(0)
        storage.saveSafFileUri(null)
        storage.savePartnerEmail("")
        storage.saveLastSyncTimestamp(0L)
        clearStatusFlags()
    }
}
