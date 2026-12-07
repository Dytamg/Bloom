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
        var savedRecoverySecretKey: ByteArray? = null
        var savedRecoverySafUri: String? = null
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
            savedRecoverySecretKey = null
            savedRecoverySafUri = null
            savedSyncProviderMode = null
            savedSyncRole = null
        }
        override fun saveDerivationSalt(salt: ByteArray) {}
        override fun saveSyncSecretKey(key: ByteArray) { savedSyncSecretKey = key.copyOf() }
        override fun saveSafFileUri(uri: String?) { savedSafFileUri = uri }
        override fun saveRecoverySecretKey(key: ByteArray) { savedRecoverySecretKey = key.copyOf() }
        override fun saveRecoverySafUri(uri: String?) { savedRecoverySafUri = uri }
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
        assertEquals(safUri, storage.savedRecoverySafUri)
        assertNull(storage.savedSafFileUri, "Owner onboarding must not touch partner safFileUri")
        assertEquals(SyncProviderMode.SAF_FILE, storage.savedSyncProviderMode)
        assertEquals(SyncRole.OWNER, storage.savedSyncRole)
        assertNotNull(storage.savedRecoverySecretKey)
        assertContentEquals(expectedKey, storage.savedRecoverySecretKey)
        assertNull(storage.savedSyncSecretKey, "Owner onboarding must not touch partner syncSecretKey")
        assertTrue(secretKey.all { it == 0.toByte() }, "Passed secretKey buffer must be zeroed")
    }

    @Test
    fun testCompleteOnboarding_ownerSlotIsolationDoesNotTouchPartnerSyncSlots() {
        val storage = FakeSecureStorageManager()
        val sessionManager = SessionManager(
            lockDatabaseAction = {},
            sessionStore = storage
        )
        val pinHash = ByteArray(32) { 1 }
        val masterKey = ByteArray(32) { 2 }
        val salt = ByteArray(16) { 3 }
        val recoveryKey = ByteArray(32) { 7 }
        val expectedRecoveryKey = recoveryKey.copyOf()
        val recoveryUri = "content://drive/owner_backup.bloom"

        sessionManager.completeOnboarding(
            userId = "OWNER-777",
            pinHash = pinHash,
            masterKey = masterKey,
            salt = salt,
            isRestore = false,
            secretKey = recoveryKey,
            safUri = recoveryUri,
            isPartner = false,
            targetSyncId = "should_be_ignored"
        )

        assertEquals(SessionState.Unlocked(isPartner = false, justRestored = false), sessionManager.state.value)
        assertEquals("OWNER-777", storage.getUserId())
        assertNull(storage.getTargetSyncId(), "Owner onboarding must not write targetSyncId")
        assertEquals(SyncRole.OWNER, storage.savedSyncRole)
        assertEquals(SyncProviderMode.SAF_FILE, storage.savedSyncProviderMode)
        assertEquals(recoveryUri, storage.savedRecoverySafUri)
        assertContentEquals(expectedRecoveryKey, storage.savedRecoverySecretKey)
        assertNull(storage.savedSafFileUri)
        assertNull(storage.savedSyncSecretKey)
        assertTrue(recoveryKey.all { it == 0.toByte() })
        assertTrue(pinHash.all { it == 0.toByte() })
        assertTrue(masterKey.all { it == 0.toByte() })
        assertTrue(salt.all { it == 0.toByte() })
    }

    @Test
    fun testCompleteOnboarding_partnerSlotIsolationDoesNotTouchOwnerRecoverySlots() {
        val storage = FakeSecureStorageManager()
        val sessionManager = SessionManager(
            lockDatabaseAction = {},
            sessionStore = storage
        )
        val pinHash = ByteArray(32) { 1 }
        val masterKey = ByteArray(32) { 2 }
        val salt = ByteArray(16) { 3 }
        val partnerKey = ByteArray(32) { 9 }
        val expectedPartnerKey = partnerKey.copyOf()
        val partnerUri = "content://drive/partner_sync.bloom"

        sessionManager.completeOnboarding(
            userId = "ignored_owner_user",
            pinHash = pinHash,
            masterKey = masterKey,
            salt = salt,
            isRestore = false,
            secretKey = partnerKey,
            safUri = partnerUri,
            isPartner = true,
            targetSyncId = "PARTNER-SYNC-42"
        )

        assertEquals(SessionState.Unlocked(isPartner = true), sessionManager.state.value)
        assertNull(storage.getUserId(), "Partner onboarding must clear/null userId")
        assertEquals("PARTNER-SYNC-42", storage.getTargetSyncId())
        assertEquals(SyncRole.PARTNER, storage.savedSyncRole)
        assertEquals(SyncProviderMode.SAF_FILE, storage.savedSyncProviderMode)
        assertEquals(partnerUri, storage.savedSafFileUri)
        assertContentEquals(expectedPartnerKey, storage.savedSyncSecretKey)
        assertNull(storage.savedRecoverySafUri, "Partner onboarding must not touch owner recoverySafUri")
        assertNull(storage.savedRecoverySecretKey, "Partner onboarding must not touch owner recoverySecretKey")
        assertTrue(partnerKey.all { it == 0.toByte() })

        // Blank targetSyncId & userId falls back to SAF_SYNC_TARGET_ID
        val fallbackStorage = FakeSecureStorageManager()
        val fallbackSession = SessionManager(lockDatabaseAction = {}, sessionStore = fallbackStorage)
        fallbackSession.completeOnboarding(
            userId = "  ",
            pinHash = ByteArray(32) { 4 },
            masterKey = ByteArray(32) { 5 },
            salt = ByteArray(0),
            secretKey = ByteArray(32) { 6 },
            safUri = partnerUri,
            isPartner = true,
            targetSyncId = "  "
        )
        assertEquals(SAF_SYNC_TARGET_ID, fallbackStorage.getTargetSyncId())
        assertEquals(SyncRole.PARTNER, fallbackStorage.savedSyncRole)
        assertNull(fallbackStorage.savedRecoverySafUri)
        assertNull(fallbackStorage.savedRecoverySecretKey)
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
