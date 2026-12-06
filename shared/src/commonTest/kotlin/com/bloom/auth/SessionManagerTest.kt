package com.bloom.auth

import com.bloom.sync.SAF_SYNC_TARGET_ID
import com.bloom.sync.SyncProviderMode
import com.bloom.sync.SyncRole
import kotlin.test.*

class SessionManagerTest {

    private class FakeSecureStorageManager : SessionStore {
        private var _userId: String? = null
        private var _targetSyncId: String? = null
        private var _pinHash: ByteArray? = null
        private var _masterKey: ByteArray? = null
        private var _authFlowActive = false
        var cleared = false
        var savedSyncSecretKey: ByteArray? = null
        var savedSafFileUri: String? = null
        var savedSyncProviderMode: SyncProviderMode? = null
        var savedSyncRole: SyncRole? = null

        override fun getUserId(): String? = _userId
        override fun saveUserId(id: String?) { _userId = id }
        override fun getTargetSyncId(): String? = _targetSyncId
        override fun saveTargetSyncId(id: String?) { _targetSyncId = id }
        override fun getPinHash(): ByteArray? = _pinHash
        override fun savePinHash(hash: ByteArray?) { _pinHash = hash }
        override fun getMasterKey(): ByteArray? = _masterKey
        override fun saveMasterKey(key: ByteArray?) { _masterKey = key }
        override fun isAuthFlowActive(): Boolean = _authFlowActive
        override fun setAuthFlowActive(active: Boolean) { _authFlowActive = active }
        override fun clearAll() {
            cleared = true
            _userId = null
            _targetSyncId = null
            _pinHash = null
            _masterKey = null
            savedSyncSecretKey = null
            savedSafFileUri = null
            savedSyncProviderMode = null
            savedSyncRole = null
        }
        override fun saveDerivationSalt(salt: ByteArray) {}
        override fun saveSyncSecretKey(key: ByteArray) { savedSyncSecretKey = key.copyOf() }
        override fun saveSafFileUri(uri: String?) { savedSafFileUri = uri }
        override fun saveSyncProviderMode(mode: SyncProviderMode) { savedSyncProviderMode = mode }
        override fun saveSyncRole(role: SyncRole) { savedSyncRole = role }
    }

    @Test
    fun testInitialStateLockedWhenPinAndUserIdExist() {
        val storage = FakeSecureStorageManager().apply {
            saveUserId("user_123")
            savePinHash(ByteArray(32) { 1 })
        }
        var lockCalled = false

        val sessionManager = SessionManager(
            lockDatabaseAction = { lockCalled = true },
            sessionStore = storage
        )
        assertEquals(SessionState.Locked, sessionManager.state.value)
    }

    @Test
    fun testInitialStateOnboardingWhenNoPin() {
        val storage = FakeSecureStorageManager()
        var lockCalled = false

        val sessionManager = SessionManager(
            lockDatabaseAction = { lockCalled = true },
            sessionStore = storage
        )
        assertEquals(SessionState.Onboarding, sessionManager.state.value)
    }

    @Test
    fun testUnlockStateTransition() {
        val storage = FakeSecureStorageManager().apply {
            saveUserId("user_123")
            savePinHash(ByteArray(32) { 1 })
            setAuthFlowActive(false)
        }
        var lockCalled = false

        val sessionManager = SessionManager(
            lockDatabaseAction = { lockCalled = true },
            sessionStore = storage
        )
        sessionManager.unlock()

        assertTrue(sessionManager.state.value is SessionState.Unlocked)
    }

    @Test
    fun testResetFromPartnerSessionLocksDbClearsAuthFlowAndReturnsToOnboarding() {
        val storage = FakeSecureStorageManager().apply {
            saveTargetSyncId("saf_local_file")
            savePinHash(ByteArray(32) { 2 })
            setAuthFlowActive(true)
        }
        var lockCount = 0
        val sessionManager = SessionManager(
            lockDatabaseAction = { lockCount++ },
            sessionStore = storage
        )
        sessionManager.unlock()
        assertEquals(SessionState.Unlocked(isPartner = true), sessionManager.state.value)

        storage.setAuthFlowActive(true)
        sessionManager.reset()

        assertEquals(SessionState.Onboarding, sessionManager.state.value)
        assertTrue(storage.cleared, "reset() must clear persisted credentials")
        assertFalse(storage.isAuthFlowActive(), "reset() must clear authFlowActive")
        assertEquals(1, lockCount, "reset() must lock the native database")
    }

    @Test
    fun testResetOnboardingStageClearsBiometricsCredentialsAndReturnsWelcome() {
        val hash = byteArrayOf(1, 2, 3)
        val masterKey = byteArrayOf(4, 5, 6)
        val salt = byteArrayOf(7, 8, 9)
        val secretKey = byteArrayOf(10, 11, 12)
        val staleBiometrics = com.bloom.ui.OnboardingStage.BiometricsSetup(
            userId = "partner-target",
            hash = hash,
            masterKey = masterKey,
            salt = salt,
            isPartner = true,
            isRestore = false,
            secretKey = secretKey
        )

        val resetStage = com.bloom.ui.resetOnboardingStage(staleBiometrics)

        assertTrue(resetStage is com.bloom.ui.OnboardingStage.Welcome)
        assertTrue(hash.all { it == 0.toByte() })
        assertTrue(masterKey.all { it == 0.toByte() })
        assertTrue(salt.all { it == 0.toByte() })
        assertTrue(secretKey.all { it == 0.toByte() })
    }

    @Test
    fun testCompleteOnboardingWithSecretKeyAndSafUriPersistsSafStateAndJustRestored() {
        val storage = FakeSecureStorageManager()
        val sessionManager = SessionManager(
            lockDatabaseAction = {},
            sessionStore = storage
        )
        val pinHash = ByteArray(32) { 1 }
        val masterKey = ByteArray(32) { 2 }
        val salt = ByteArray(16) { 3 }
        val secretKey = ByteArray(32) { 4 }
        val expectedKey = secretKey.copyOf()
        val safUri = "content://com.android.externalstorage.documents/document/primary%3ABloom%2Fbackup.bloom"

        sessionManager.completeOnboarding(
            userId = "saf_owner",
            pinHash = pinHash,
            masterKey = masterKey,
            salt = salt,
            isRestore = true,
            secretKey = secretKey,
            safUri = safUri
        )

        assertEquals(SessionState.Unlocked(isPartner = false, justRestored = true), sessionManager.state.value)
        assertEquals("saf_owner", storage.getUserId())
        assertEquals(safUri, storage.savedSafFileUri)
        assertEquals(SyncProviderMode.SAF_FILE, storage.savedSyncProviderMode)
        assertEquals(SyncRole.OWNER, storage.savedSyncRole)
        assertNotNull(storage.savedSyncSecretKey)
        assertContentEquals(expectedKey, storage.savedSyncSecretKey)
        assertTrue(secretKey.all { it == 0.toByte() }, "Passed secretKey buffer must be zeroed")
    }

    @Test
    fun testCompletePartnerOnboardingWithSafTargetSetsPartnerRoleAndSafMode() {
        val storage = FakeSecureStorageManager()
        val sessionManager = SessionManager(
            lockDatabaseAction = {},
            sessionStore = storage
        )
        val pinHash = ByteArray(32) { 1 }
        val masterKey = ByteArray(32) { 2 }
        val secretKey = ByteArray(32) { 5 }

        sessionManager.completePartnerOnboarding(
            targetId = SAF_SYNC_TARGET_ID,
            pinHash = pinHash,
            masterKey = masterKey,
            secretKey = secretKey
        )

        assertEquals(SessionState.Unlocked(isPartner = true), sessionManager.state.value)
        assertEquals(SAF_SYNC_TARGET_ID, storage.getTargetSyncId())
        assertEquals(SyncRole.PARTNER, storage.savedSyncRole)
        assertEquals(SyncProviderMode.SAF_FILE, storage.savedSyncProviderMode)
    }
}
