package com.bloom.auth

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.bloom.ffi.RustBridge
import com.bloom.storage.SecureStorageManager
import com.bloom.sync.SAF_SYNC_TARGET_ID
import com.bloom.sync.SyncProviderMode
import com.bloom.sync.SyncRole
import com.bloom.sync.SyncRoleResolver
import kotlinx.coroutines.*
import app.cash.sqldelight.db.SqlDriver

sealed class SessionState {
    object Onboarding : SessionState()
    object Locked : SessionState()
    data class Unlocked(val isPartner: Boolean, val justRestored: Boolean = false) : SessionState()
}

interface SessionStore {
    fun getUserId(): String?
    fun saveUserId(id: String?)
    fun getTargetSyncId(): String?
    fun saveTargetSyncId(id: String?)
    fun getPinHash(): ByteArray?
    fun savePinHash(hash: ByteArray?)
    fun getMasterKey(): ByteArray?
    fun saveMasterKey(key: ByteArray?)
    fun isAuthFlowActive(): Boolean
    fun setAuthFlowActive(active: Boolean)
    fun clearAll()
    fun saveDerivationSalt(salt: ByteArray)
    fun saveSyncSecretKey(key: ByteArray)
    fun saveSafFileUri(uri: String?) {}
    fun saveSyncProviderMode(mode: SyncProviderMode) {}
    fun saveSyncRole(role: SyncRole) {}
    fun saveRecoverySecretKey(key: ByteArray) {}
    fun saveRecoverySafUri(uri: String?) {}
    fun getSyncRole(): SyncRole = SyncRole.NONE
}

class SessionManager(
    private val lockDatabaseAction: () -> Unit,
    private val sessionStore: SessionStore
) {
    constructor(
        rustBridge: RustBridge,
        sessionStore: SessionStore
    ) : this(
        lockDatabaseAction = { rustBridge.lockDatabase() },
        sessionStore = sessionStore
    )

    constructor(
        rustBridge: RustBridge,
        storage: SecureStorageManager
    ) : this(
        rustBridge = rustBridge,
        sessionStore = object : SessionStore {
            override fun getUserId() = storage.getUserId()
            override fun saveUserId(id: String?) { storage.saveUserId(id ?: "") }
            override fun getTargetSyncId() = storage.getTargetSyncId()
            override fun saveTargetSyncId(id: String?) { storage.saveTargetSyncId(id ?: "") }
            override fun getPinHash() = storage.getPinHash()
            override fun savePinHash(hash: ByteArray?) { hash?.let { storage.savePinHash(it) } }
            override fun getMasterKey() = storage.getMasterKey()
            override fun saveMasterKey(key: ByteArray?) { key?.let { storage.saveMasterKey(it) } }
            override fun isAuthFlowActive() = storage.isAuthFlowActive()
            override fun setAuthFlowActive(active: Boolean) { storage.setAuthFlowActive(active) }
            override fun clearAll() { storage.clearAll() }
            override fun saveDerivationSalt(salt: ByteArray) { storage.saveDerivationSalt(salt) }
            override fun saveSyncSecretKey(key: ByteArray) { storage.saveSyncSecretKey(key) }
            override fun saveSafFileUri(uri: String?) { storage.saveSafFileUri(uri) }
            override fun saveSyncProviderMode(mode: SyncProviderMode) { storage.saveSyncProviderMode(mode) }
            override fun saveSyncRole(role: SyncRole) { storage.saveSyncRole(role) }
            override fun saveRecoverySecretKey(key: ByteArray) { storage.saveRecoverySecretKey(key) }
            override fun saveRecoverySafUri(uri: String?) { storage.saveRecoverySafUri(uri) }
            override fun getSyncRole() = storage.getSyncRole()
        }
    )

    constructor(
        driver: SqlDriver,
        rustBridge: RustBridge,
        storage: SecureStorageManager
    ) : this(
        rustBridge = rustBridge,
        storage = storage
    )

    private val _state = MutableStateFlow<SessionState>(
        if ((sessionStore.getUserId() != null || !sessionStore.getTargetSyncId().isNullOrEmpty()) && sessionStore.getPinHash() != null) {
            SessionState.Locked
        }
        else SessionState.Onboarding
    )
    val state: StateFlow<SessionState> = _state.asStateFlow()

    fun unlock() {
        sessionStore.setAuthFlowActive(false)
        val isPartner = SyncRoleResolver.isPartnerMode(
            role = sessionStore.getSyncRole(),
            targetSyncId = sessionStore.getTargetSyncId(),
            userId = sessionStore.getUserId()
        )
        _state.value = SessionState.Unlocked(isPartner)
    }

    fun lock() {
        if (sessionStore.isAuthFlowActive()) return
        
        if (_state.value is SessionState.Unlocked) {
            lockDatabaseAction()
            _state.value = SessionState.Locked
        }
    }

    fun reset() {
        lockDatabaseAction()
        sessionStore.setAuthFlowActive(false)
        sessionStore.clearAll()
        _state.value = SessionState.Onboarding
    }
    
    fun completeOnboarding(
        userId: String,
        pinHash: ByteArray,
        masterKey: ByteArray,
        salt: ByteArray,
        isRestore: Boolean = false,
        secretKey: ByteArray? = null,
        safUri: String? = null,
        isPartner: Boolean = false,
        targetSyncId: String? = null
    ) {
        if (isPartner) {
            val resolvedTargetId = targetSyncId?.takeIf { it.isNotBlank() }
                ?: userId.takeIf { it.isNotBlank() }
                ?: SAF_SYNC_TARGET_ID
            completePartnerOnboarding(
                targetId = resolvedTargetId,
                pinHash = pinHash,
                masterKey = masterKey,
                secretKey = secretKey,
                salt = salt,
                safUri = safUri
            )
            return
        }
        try {
            if (sessionStore.getMasterKey() == null) {
                sessionStore.saveMasterKey(masterKey)
            }
            sessionStore.saveUserId(userId)
            sessionStore.savePinHash(pinHash)
            sessionStore.saveDerivationSalt(salt)
            sessionStore.saveSyncRole(SyncRole.OWNER)
            secretKey?.let { sessionStore.saveRecoverySecretKey(it) }
            safUri?.let {
                sessionStore.saveRecoverySafUri(it)
                sessionStore.saveSyncProviderMode(SyncProviderMode.SAF_FILE)
            }
            _state.value = SessionState.Unlocked(isPartner = false, justRestored = isRestore)
        } finally {
            masterKey.fill(0)
            pinHash.fill(0)
            salt.fill(0)
            secretKey?.fill(0)
        }
    }

    fun completePartnerOnboarding(
        targetId: String,
        pinHash: ByteArray,
        masterKey: ByteArray,
        secretKey: ByteArray? = null,
        salt: ByteArray = ByteArray(0),
        safUri: String? = null
    ) {
        try {
            if (sessionStore.getMasterKey() == null) {
                sessionStore.saveMasterKey(masterKey)
            }
            sessionStore.saveUserId(null)
            sessionStore.saveTargetSyncId(targetId.ifBlank { SAF_SYNC_TARGET_ID })
            sessionStore.savePinHash(pinHash)
            sessionStore.saveSyncRole(SyncRole.PARTNER)
            sessionStore.saveSyncProviderMode(SyncProviderMode.SAF_FILE)
            secretKey?.let { sessionStore.saveSyncSecretKey(it) }
            safUri?.let { sessionStore.saveSafFileUri(it) }
            if (salt.isNotEmpty()) {
                sessionStore.saveDerivationSalt(salt)
            }
            _state.value = SessionState.Unlocked(isPartner = true)
        } finally {
            masterKey.fill(0)
            pinHash.fill(0)
            secretKey?.fill(0)
            if (salt.isNotEmpty()) {
                salt.fill(0)
            }
        }
    }
}
