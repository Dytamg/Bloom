@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.bloom.sync

import app.cash.sqldelight.ColumnAdapter
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.bloom.auth.SessionManager
import com.bloom.auth.SessionState
import com.bloom.auth.SessionStore
import com.bloom.db.BloomDatabase
import com.bloom.db.CycleEntry
import com.bloom.ffi.RustBridge
import com.bloom.tracker.CycleTracker
import com.bloom.tracker.resolveDashboardCyclePhase
import com.bloom.ui.components.saveOrUpdatePregnancyTest
import com.bloom.utils.AppJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import java.io.IOException
import java.util.Collections
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock

class OwnerPartnerParityAndSafFlowTest {

    private class TestDeviceStore(
        @Volatile private var userId: String? = null,
        @Volatile private var targetSyncId: String? = null,
        @Volatile private var secretKey: ByteArray? = null,
        @Volatile private var syncRole: SyncRole = SyncRole.NONE,
        @Volatile private var safUri: String? = null,
        @Volatile private var providerMode: SyncProviderMode = SyncProviderMode.SAF_FILE,
        @Volatile private var recoverySecretKey: ByteArray? = null,
        @Volatile private var recoverySafUri: String? = null
    ) : SyncKeyValueStore {
        @Volatile private var pinHash: ByteArray? = null
        @Volatile private var masterKey: ByteArray? = null
        @Volatile private var derivationSalt: ByteArray? = null
        @Volatile private var authFlowActive: Boolean = false
        @Volatile private var partnerEmail: String? = null
        @Volatile private var primarySyncFileId: String? = null
        @Volatile private var lastSyncTimestamp: Long = 0L
        @Volatile private var lastSuccessfulWallclock: Long = 0L
        @Volatile private var partnerPermsJson: String = ""
        @Volatile private var pendingUpload: Boolean = false
        @Volatile private var grantedPartnerEmail: String? = null
        @Volatile private var partnerPermissionId: String? = null
        @Volatile private var lastUploadedHash: String? = null
        @Volatile private var lastImportedVersion: Long = 0L

        fun asSessionStore(): SessionStore = object : SessionStore {
            override fun getUserId(): String? = userId
            override fun saveUserId(id: String?) { userId = id }
            override fun getTargetSyncId(): String? = targetSyncId
            override fun saveTargetSyncId(id: String?) { targetSyncId = id }
            override fun getPinHash(): ByteArray? = pinHash?.copyOf()
            override fun savePinHash(hash: ByteArray?) { pinHash = hash?.copyOf() }
            override fun getMasterKey(): ByteArray? = masterKey?.copyOf()
            override fun saveMasterKey(key: ByteArray?) { masterKey = key?.copyOf() }
            override fun isAuthFlowActive(): Boolean = authFlowActive
            override fun setAuthFlowActive(active: Boolean) { authFlowActive = active }
            override fun clearAll() {
                userId = null
                targetSyncId = null
                secretKey = null
                safUri = null
                recoverySecretKey = null
                recoverySafUri = null
                syncRole = SyncRole.NONE
            }
            override fun saveDerivationSalt(salt: ByteArray) { derivationSalt = salt.copyOf() }
            override fun saveSyncSecretKey(key: ByteArray) { secretKey = key.copyOf() }
            override fun saveSafFileUri(uri: String?) { safUri = uri }
            override fun saveRecoverySecretKey(key: ByteArray) { recoverySecretKey = key.copyOf() }
            override fun saveRecoverySafUri(uri: String?) { recoverySafUri = uri }
            override fun saveSyncProviderMode(mode: SyncProviderMode) { providerMode = mode }
            override fun saveSyncRole(role: SyncRole) { syncRole = role }
        }

        override fun hasPendingSyncUpload(): Boolean = pendingUpload
        override fun setPendingSyncUpload(pending: Boolean) { pendingUpload = pending }
        override fun getUserId(): String? = userId
        override fun getTargetSyncId(): String? = targetSyncId
        override fun saveTargetSyncId(id: String) { targetSyncId = id }
        override fun getPartnerEmail(): String? = partnerEmail
        override fun savePartnerEmail(email: String) { partnerEmail = email }
        override fun getSyncSecretKey(): ByteArray? = secretKey?.copyOf()
        override fun saveSyncSecretKey(key: ByteArray) { secretKey = key.copyOf() }
        override fun getPrimarySyncFileId(): String? = primarySyncFileId
        override fun savePrimarySyncFileId(fileId: String?) { primarySyncFileId = fileId }
        override fun getLastSyncTimestamp(): Long = lastSyncTimestamp
        override fun saveLastSyncTimestamp(timestampMs: Long) { lastSyncTimestamp = timestampMs }
        override fun saveLastSuccessfulSyncWallclock(timestampMs: Long) { lastSuccessfulWallclock = timestampMs }
        override fun getLastSuccessfulSyncWallclock(): Long = lastSuccessfulWallclock
        override fun savePartnerPermissionsJson(json: String) { partnerPermsJson = json }
        override fun getSyncProviderMode(): SyncProviderMode = providerMode
        override fun saveSyncProviderMode(mode: SyncProviderMode) { providerMode = mode }
        override fun getSyncRole(): SyncRole = syncRole
        override fun saveSyncRole(role: SyncRole) { syncRole = role }
        override fun getSafFileUri(): String? = safUri
        override fun saveSafFileUri(uri: String?) { safUri = uri }
        override fun getGrantedPartnerEmail(): String? = grantedPartnerEmail
        override fun saveGrantedPartnerEmail(email: String?) { grantedPartnerEmail = email }
        override fun getPartnerPermissionId(): String? = partnerPermissionId
        override fun savePartnerPermissionId(permissionId: String?) { partnerPermissionId = permissionId }
        override fun getLastUploadedContentHash(): String? = lastUploadedHash
        override fun saveLastUploadedContentHash(hash: String?) { lastUploadedHash = hash }
        override fun getLastImportedVersion(): Long = lastImportedVersion
        override fun saveLastImportedVersion(version: Long) { lastImportedVersion = version }
        override fun getRecoverySecretKey(): ByteArray? = recoverySecretKey?.copyOf()
        override fun saveRecoverySecretKey(key: ByteArray) { recoverySecretKey = key.copyOf() }
        override fun getRecoverySafUri(): String? = recoverySafUri
        override fun saveRecoverySafUri(uri: String?) { recoverySafUri = uri }
    }

    private class InMemorySafDriveStore : SyncBlobClient {
        private val lock = Any()
        @Volatile var currentBlob: String? = null
        @Volatile var pushCount: Int = 0
        @Volatile var pullCount: Int = 0
        @Volatile var deleteCount: Int = 0
        @Volatile var failWriteWithIo: Boolean = false
        @Volatile var failReadWithIo: Boolean = false
        @Volatile var failWriteWithSafAccessLost: Boolean = false
        @Volatile var failDeleteWithSafAccessLost: Boolean = false
        val historyBlobs: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override suspend fun pushSyncBlob(
            encryptedData: ByteArray,
            preferredFileId: String?,
            partnerEmail: String?,
            onPreferredFileNotFound: (() -> Unit)?
        ): String? = synchronized(lock) {
            if (failWriteWithSafAccessLost) throw SafAccessLostException("SAF access lost during write")
            if (failWriteWithIo) throw IOException("SAF storage offline")
            pushCount++
            val encoded = encryptedData.decodeToString()
            currentBlob = encoded
            historyBlobs.add(encoded)
            SAF_SYNC_TARGET_ID
        }

        override suspend fun pullSyncBlob(): String? = synchronized(lock) {
            if (failReadWithIo) throw IOException("SAF read offline")
            pullCount++
            currentBlob
        }

        override suspend fun downloadPublicSyncBlob(fileId: String): String? = pullSyncBlob()

        override suspend fun deleteSyncBlob(): Boolean = synchronized(lock) {
            deleteCount++
            if (failDeleteWithSafAccessLost) throw SafAccessLostException("SAF access lost during delete")
            currentBlob = "REVOKED"
            true
        }
    }

    private fun createInMemoryTestDatabase(): BloomDatabase {
        Class.forName("org.sqlite.JDBC")
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        BloomDatabase.Schema.create(driver)
        val intAdapter = object : ColumnAdapter<Int, Long> {
            override fun decode(databaseValue: Long) = databaseValue.toInt()
            override fun encode(value: Int) = value.toLong()
        }
        return BloomDatabase(
            driver = driver,
            CycleEntryAdapter = CycleEntry.Adapter(
                intensityAdapter = intAdapter,
                painLevelAdapter = intAdapter
            )
        )
    }

    private suspend fun awaitCondition(timeoutMs: Long = 15_000L, condition: () -> Boolean) {
        val start = Clock.System.now().toEpochMilliseconds()
        while (!condition()) {
            if (Clock.System.now().toEpochMilliseconds() - start > timeoutMs) {
                fail("Condition not met within $timeoutMs ms")
            }
            delay(15)
        }
    }

    private class TestCryptoWithIsolatedPermissions(
        private val bridge: RustBridge
    ) : SyncCryptoBridge {
        var permissions: PartnerPermissions = PartnerPermissions()
        override fun getPartnerPermissions(): PartnerPermissions = permissions
        override fun savePartnerPermissions(permissions: PartnerPermissions) {
            this.permissions = permissions
        }
        override fun generateRandomKey(): ByteArray = bridge.generateRandomKey()
        override fun encryptForSync(payloadJson: String, sharedKeyBase64: String): String =
            bridge.encryptForSync(payloadJson, sharedKeyBase64)
        override fun decryptFromSync(encryptedBase64: String, sharedKeyBase64: String): String =
            bridge.decryptFromSync(encryptedBase64, sharedKeyBase64)
    }

    private class RecordingSyncScheduler : SyncUploadScheduler {
        var schedulePendingCount = 0
        var cancelPendingCount = 0
        var schedulePartnerPullCount = 0
        var cancelPartnerPullCount = 0
        override fun schedulePendingUpload() { schedulePendingCount++ }
        override fun cancelPendingUpload() { cancelPendingCount++ }
        override fun schedulePeriodicPartnerPull() { schedulePartnerPullCount++ }
        override fun cancelPartnerPull() { cancelPartnerPullCount++ }
    }

    private fun createOwnerSession(
        bridge: RustBridge,
        store: TestDeviceStore,
        safUri: String,
        userId: String = "owner-saf",
        configurePartnerSync: Boolean = true
    ): Pair<SessionManager, ByteArray> {
        val session = SessionManager(bridge, store.asSessionStore())
        val key = bridge.generateRandomKey()
        val salt = bridge.generateRandomKey()
        val pinHash = bridge.generatePinHash("123456".encodeToByteArray())
        val masterKey = bridge.generateRandomKey()
        session.completeOnboarding(
            userId = userId,
            pinHash = pinHash,
            masterKey = masterKey,
            salt = salt,
            secretKey = key.copyOf(),
            safUri = safUri
        )
        if (configurePartnerSync) {
            store.saveSyncSecretKey(key.copyOf())
            store.saveSafFileUri(safUri)
        }
        assertTrue(session.state.value is SessionState.Unlocked)
        return session to key
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun decodePairingCode(
        bridge: RustBridge,
        codeBytes: ByteArray,
        currentNowMs: Long,
        expirationMs: Long = 86_400_000L
    ): Triple<ByteArray, Long, String>? {
        val raw = codeBytes.decodeToString().trim()
        val colonIdx = raw.indexOf(':')
        if (colonIdx <= 0) return null
        val ephemeralKey = raw.substring(0, colonIdx)
        val ciphertext = raw.substring(colonIdx + 1)
        val decrypted = bridge.decryptFromSync(ciphertext, ephemeralKey)
        if (decrypted.isEmpty()) return null
        val parts = decrypted.split("|")
        if (parts.size != 3) return null
        val ts = parts[1].toLongOrNull() ?: return null
        if ((currentNowMs - ts) !in -60_000L..expirationMs) return null
        return Triple(Base64.Default.decode(parts[0]), ts, parts[2])
    }

    private fun findLatestCycleStart(entries: List<CycleEntry>): String? {
        val bleedingDates = entries
            .filter { (it.intensity ?: 0) > 0 }
            .mapNotNull { runCatching { LocalDate.parse(it.date) }.getOrNull() }
            .sorted()
        if (bleedingDates.isEmpty()) return null
        var latest = bleedingDates[0]
        for (i in 1 until bleedingDates.size) {
            if (bleedingDates[i].toEpochDays() - bleedingDates[i - 1].toEpochDays() > 7L) {
                latest = bleedingDates[i]
            }
        }
        return latest.toString()
    }

    @Test
    fun testSafUploadDebounceTiming_andImmediateFlushOnStop() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val crypto = RustSyncCryptoBridge(bridge)
            val db = createInMemoryTestDatabase()
            val store = TestDeviceStore()
            val safUri = "content://com.android.externalstorage.documents/document/primary%3ABloom%2Fdebounce.bloom"
            createOwnerSession(bridge, store, safUri)
            val safStore = InMemorySafDriveStore()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

            try {
                val syncManager = SyncManager(
                    database = db,
                    rustBridge = crypto,
                    storage = store,
                    googleDriveManager = safStore,
                    scope = scope,
                    changeDebounceMs = 2_000L
                )
                awaitCondition { syncManager.observerReady.value }

                // Initial SAF upload & telemetry
                db.cycleQueries.insertEntry("2026-11-01", 3, "Initial log", null, 2, "Cramps")
                awaitCondition { store.hasPendingSyncUpload() }
                assertEquals(SAF_SYNC_TARGET_ID, syncManager.prepareAndUploadPayload())
                assertEquals(1, safStore.pushCount)
                assertNotNull(syncManager.lastUploadDurationMs.value)
                assertTrue(syncManager.lastUploadDurationMs.value!! >= 0L)
                assertFalse(store.hasPendingSyncUpload())

                // Rapid edits coalesce during 2_000ms debounce: not uploaded at t=300ms, uploaded after 2_000ms
                db.cycleQueries.insertEntry("2026-11-02", 4, "Rapid edit 1", null, 3, "Cramps")
                awaitCondition { store.hasPendingSyncUpload() }
                db.cycleQueries.insertEntry("2026-11-03", 2, "Rapid edit 2", null, 1, "Headaches")
                delay(300)
                assertEquals(1, safStore.pushCount, "Debounce must hold upload before 2_000ms elapses")
                assertTrue(store.hasPendingSyncUpload())

                awaitCondition(timeoutMs = 15_000L) { safStore.pushCount == 2 && !store.hasPendingSyncUpload() }
                assertNotNull(syncManager.lastUploadDurationMs.value)

                // ON_STOP immediate 0ms flushPendingChanges() bypasses remaining debounce window
                db.cycleQueries.insertEntry("2026-11-04", 1, "Before backgrounding", null, 0, null)
                awaitCondition { syncManager.hasPendingChangesForTest() }
                assertEquals(2, safStore.pushCount)
                assertTrue(syncManager.flushPendingChanges())
                assertEquals(3, safStore.pushCount)
                assertFalse(store.hasPendingSyncUpload())
                assertFalse(syncManager.hasPendingChangesForTest())
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun testDelayedAsyncPairing_6hValidAndOver24hExpiredRejected_whileOwnerOffline() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val crypto = RustSyncCryptoBridge(bridge)
            val safStore = InMemorySafDriveStore()

            val ownerDb = createInMemoryTestDatabase()
            val ownerStore = TestDeviceStore()
            val safUri = "content://com.google.android.apps.docs.storage/document/owner%3A123"
            createOwnerSession(bridge, ownerStore, safUri)
            val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

            val pairingCodeBytes: ByteArray
            val ownerEntriesCount: Int
            try {
                val ownerSync = SyncManager(
                    database = ownerDb,
                    rustBridge = crypto,
                    storage = ownerStore,
                    googleDriveManager = safStore,
                    scope = ownerScope,
                    changeDebounceMs = 1_500L
                )
                bridge.savePartnerPermissions(PartnerPermissions(shareCyclePhase = true, shareFlowIntensity = true))
                ownerDb.cycleQueries.insertEntry("2026-11-10", 4, null, null, null, null)
                ownerDb.cycleQueries.insertEntry("2026-11-11", 3, null, null, null, null)
                assertEquals(SAF_SYNC_TARGET_ID, ownerSync.prepareAndUploadPayload())
                pairingCodeBytes = ownerSync.generateEphemeralPayload(SAF_SYNC_TARGET_ID)
                ownerEntriesCount = ownerDb.cycleQueries.selectAllEntries().executeAsList().size
            } finally {
                ownerScope.cancel() // Owner goes completely offline
            }

            // 6 hours later (T + 21_600_000ms), Partner validates code and pulls while Owner is offline
            val sixHoursLaterMs = Clock.System.now().toEpochMilliseconds() + 21_600_000L
            val decodedWithin24h = decodePairingCode(bridge, pairingCodeBytes, sixHoursLaterMs)
            assertNotNull(decodedWithin24h, "Pairing code must remain valid 6 hours after generation (24h window)")
            val (partnerKey, codeTs, targetId) = decodedWithin24h
            assertEquals(SAF_SYNC_TARGET_ID, targetId)

            // Over 24 hours later (T + 86_400_001ms), age check rejects cleanly
            val expiredDecoded = decodePairingCode(bridge, pairingCodeBytes, codeTs + 86_400_001L)
            assertNull(expiredDecoded, "Pairing code older than 24h must fail age validation")

            val partnerDb = createInMemoryTestDatabase()
            val partnerStore = TestDeviceStore(
                safUri = "content://com.google.android.apps.docs.storage/document/partner%3A123",
                providerMode = SyncProviderMode.SAF_FILE
            )
            val partnerSession = SessionManager(bridge, partnerStore.asSessionStore())
            partnerSession.completePartnerOnboarding(
                targetId = targetId,
                pinHash = bridge.generatePinHash("654321".encodeToByteArray()),
                masterKey = bridge.generateRandomKey(),
                secretKey = partnerKey,
                salt = bridge.generateRandomKey()
            )
            val partnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val partnerSync = SyncManager(
                    database = partnerDb,
                    rustBridge = crypto,
                    storage = partnerStore,
                    googleDriveManager = safStore,
                    scope = partnerScope,
                    changeDebounceMs = 1_500L
                )
                assertTrue(partnerSync.manualRefresh())
                assertNotNull(partnerSync.lastPullDurationMs.value)
                assertEquals(ownerEntriesCount, partnerDb.cycleQueries.selectAllEntries().executeAsList().size)
            } finally {
                partnerScope.cancel()
            }
        }
    }

    @Test
    fun testOfflineEditAppRestartSelfHeal_andPartnerAsyncPull() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val crypto = RustSyncCryptoBridge(bridge)
            val safStore = InMemorySafDriveStore()

            val ownerDb = createInMemoryTestDatabase()
            val ownerStore = TestDeviceStore()
            val safUri = "content://com.android.externalstorage.documents/document/primary%3ABloom%2Fheal.bloom"
            createOwnerSession(bridge, ownerStore, safUri)
            bridge.savePartnerPermissions(PartnerPermissions(shareCyclePhase = true, shareFlowIntensity = true))

            // 1. Upload v1 online
            val ownerScope1 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val ownerSync1 = SyncManager(
                    database = ownerDb,
                    rustBridge = crypto,
                    storage = ownerStore,
                    googleDriveManager = safStore,
                    scope = ownerScope1,
                    changeDebounceMs = 80L
                )
                awaitCondition { ownerSync1.observerReady.value }
                ownerDb.cycleQueries.insertEntry("2026-11-01", 3, null, null, null, null)
                awaitCondition {
                    safStore.pushCount == 1 &&
                        !ownerStore.hasPendingSyncUpload() &&
                        !ownerSync1.hasPendingChangesForTest()
                }

                // 2. Go offline -> edit -> debounce triggers RetryableFailure -> pending flags remain true
                safStore.failWriteWithIo = true
                ownerDb.cycleQueries.insertEntry("2026-11-02", 4, null, null, null, null)
                awaitCondition {
                    ownerStore.hasPendingSyncUpload() &&
                        ownerSync1.hasPendingChangesForTest() &&
                        ownerSync1.syncWarning.value != null
                }
                assertEquals(1, safStore.pushCount)
            } finally {
                ownerScope1.coroutineContext[Job]?.cancelAndJoin() // App killed / closed before online recovery
            }

            // 3. Reopen app (new SyncManager on same storage + DB, ZERO new DB edits) while SAF write is restored
            safStore.failWriteWithIo = false
            val ownerScope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val ownerSync2 = SyncManager(
                    database = ownerDb,
                    rustBridge = crypto,
                    storage = ownerStore,
                    googleDriveManager = safStore,
                    scope = ownerScope2,
                    changeDebounceMs = 1_500L
                )
                awaitCondition {
                    safStore.pushCount == 2 &&
                        !ownerStore.hasPendingSyncUpload() &&
                        !ownerSync2.hasPendingChangesForTest()
                }
                assertNotNull(ownerSync2.lastUploadDurationMs.value)
            } finally {
                ownerScope2.coroutineContext[Job]?.cancelAndJoin() // Owner goes offline again
            }

            // 4. Partner comes online later and pulls asynchronously
            val partnerDb = createInMemoryTestDatabase()
            val partnerStore = TestDeviceStore(
                targetSyncId = SAF_SYNC_TARGET_ID,
                secretKey = ownerStore.getSyncSecretKey(),
                syncRole = SyncRole.PARTNER,
                safUri = safUri,
                providerMode = SyncProviderMode.SAF_FILE
            )
            val partnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val partnerSync = SyncManager(
                    database = partnerDb,
                    rustBridge = crypto,
                    storage = partnerStore,
                    googleDriveManager = safStore,
                    scope = partnerScope,
                    changeDebounceMs = 1_500L
                )
                assertEquals(SyncManager.PullOutcome.Success, partnerSync.executeBackgroundPull())
                assertNotNull(partnerSync.lastPullDurationMs.value)
                assertTrue(partnerStore.getLastImportedVersion() > 0L)
                assertEquals(2, partnerDb.cycleQueries.selectAllEntries().executeAsList().size)
            } finally {
                partnerScope.cancel()
            }
        }
    }

    @Test
    fun testStaleDriveCacheSafety_olderVersionHandledAsNoOpWithoutOverwrite() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val crypto = RustSyncCryptoBridge(bridge)
            val safStore = InMemorySafDriveStore()

            val ownerDb = createInMemoryTestDatabase()
            val ownerStore = TestDeviceStore()
            val safUri = "content://com.google.android.apps.docs.storage/document/stale%3A1"
            createOwnerSession(bridge, ownerStore, safUri)
            bridge.savePartnerPermissions(PartnerPermissions(shareCyclePhase = true, shareFlowIntensity = true))

            val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val ownerSync = SyncManager(ownerDb, crypto, ownerStore, safStore, ownerScope, changeDebounceMs = 50L)
                ownerDb.cycleQueries.insertEntry("2026-11-01", 3, null, null, null, null)
                assertNotNull(ownerSync.prepareAndUploadPayload()) // v1
                delay(5)
                ownerDb.cycleQueries.insertEntry("2026-11-02", 4, null, null, null, null)
                assertNotNull(ownerSync.prepareAndUploadPayload()) // v2
                delay(5)
                ownerDb.cycleQueries.insertEntry("2026-11-03", 5, null, null, null, null)
                assertNotNull(ownerSync.prepareAndUploadPayload()) // v3
            } finally {
                ownerScope.cancel()
            }
            assertEquals(3, safStore.historyBlobs.size)
            val v2Blob = safStore.historyBlobs[1]
            val v3Blob = safStore.historyBlobs[2]

            val partnerDb = createInMemoryTestDatabase()
            val partnerStore = TestDeviceStore(
                targetSyncId = SAF_SYNC_TARGET_ID,
                secretKey = ownerStore.getSyncSecretKey(),
                syncRole = SyncRole.PARTNER,
                safUri = safUri
            )
            val partnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val partnerSync = SyncManager(partnerDb, crypto, partnerStore, safStore, partnerScope, changeDebounceMs = 50L)
                safStore.currentBlob = v3Blob
                assertEquals(SyncManager.PullOutcome.Success, partnerSync.executeBackgroundPull())
                val versionAfterV3 = partnerStore.getLastImportedVersion()
                assertEquals(3, partnerDb.cycleQueries.selectAllEntries().executeAsList().size)

                // Drive returns stale cached v2 blob -> must NoOp and keep all 3 entries intact
                safStore.currentBlob = v2Blob
                assertEquals(SyncManager.PullOutcome.NoOp, partnerSync.executeBackgroundPull())
                assertEquals(versionAfterV3, partnerStore.getLastImportedVersion())
                assertEquals(3, partnerDb.cycleQueries.selectAllEntries().executeAsList().size)
            } finally {
                partnerScope.cancel()
            }
        }
    }

    @Test
    fun testOwnerPartnerFullParity_permissionsAwaitingPeriodPrivacyAndKeyRotation() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val crypto = RustSyncCryptoBridge(bridge)
            val safStore = InMemorySafDriveStore()

            val ownerDb = createInMemoryTestDatabase()
            val partnerDb = createInMemoryTestDatabase()
            val safUri = "content://com.android.externalstorage.documents/document/primary%3ABloom%2Fparity.bloom"
            val ownerStore = TestDeviceStore()
            val (_, initialKey) = createOwnerSession(bridge, ownerStore, safUri)
            val partnerStore = TestDeviceStore(
                targetSyncId = SAF_SYNC_TARGET_ID,
                secretKey = initialKey.copyOf(),
                syncRole = SyncRole.PARTNER,
                safUri = safUri
            )

            val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val partnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val ownerTracker = CycleTracker(bridge, ownerDb.cycleQueries, ownerScope)
                val partnerTracker = CycleTracker(bridge, partnerDb.cycleQueries, partnerScope, isReadOnlyMode = { true })
                val ownerSync = SyncManager(ownerDb, crypto, ownerStore, safStore, ownerScope, cycleTracker = ownerTracker, changeDebounceMs = 50L)
                val partnerSync = SyncManager(partnerDb, crypto, partnerStore, safStore, partnerScope, cycleTracker = partnerTracker, changeDebounceMs = 50L)

                val fullPermissions = PartnerPermissions(
                    shareCyclePhase = true,
                    shareFlowIntensity = true,
                    shareSymptomsMoods = true,
                    shareBirthControl = true,
                    sharePregnancyTests = true,
                    shareSexualActivity = true
                )
                bridge.savePartnerPermissions(fullPermissions)

                // 1. Awaiting-period 0-flow parity
                val localToday = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date
                val ownerGen1 = ownerTracker.refreshGeneration.value
                ownerTracker.logNewPeriod(localToday.minus(1, DateTimeUnit.DAY), intensity = 0, painLevel = 4, symptoms = "cramps")
                awaitCondition {
                    ownerTracker.refreshGeneration.value > ownerGen1 &&
                        ownerDb.cycleQueries.selectAllEntries().executeAsList().size == 1
                }
                assertNotNull(ownerSync.prepareAndUploadPayload())
                val partnerGen1 = partnerTracker.refreshGeneration.value
                assertTrue(partnerSync.manualRefresh())
                awaitCondition {
                    partnerTracker.refreshGeneration.value > partnerGen1 &&
                        partnerDb.cycleQueries.selectAllEntries().executeAsList().size == 1
                }

                assertEquals(ownerTracker.loggedDates.value, partnerTracker.loggedDates.value)
                assertTrue(ownerTracker.loggedDates.value.isEmpty())
                val awaitingOwnerPhase = resolveDashboardCyclePhase(
                    isPartner = false,
                    shareCyclePhase = true,
                    latestCycleStartDate = findLatestCycleStart(ownerDb.cycleQueries.selectAllEntries().executeAsList()),
                    avgLength = 28,
                    calculatePhase = { d, len -> bridge.calculatePhase(d, len) }
                )
                val awaitingPartnerPhase = resolveDashboardCyclePhase(
                    isPartner = true,
                    shareCyclePhase = true,
                    latestCycleStartDate = findLatestCycleStart(partnerDb.cycleQueries.selectAllEntries().executeAsList()),
                    avgLength = 28,
                    calculatePhase = { d, len -> bridge.calculatePhase(d, len) }
                )
                assertEquals("Hidden", awaitingOwnerPhase)
                assertEquals(awaitingOwnerPhase, awaitingPartnerPhase)

                // 2. Full multi-cycle parity (30-day cycles, BC, PT, symptoms, moods/notes)
                val c1 = localToday.minus(70, DateTimeUnit.DAY)
                val c2 = localToday.minus(40, DateTimeUnit.DAY)
                val c3 = localToday.minus(10, DateTimeUnit.DAY)
                val ownerGen2 = ownerTracker.refreshGeneration.value
                ownerTracker.logNewPeriodRange(c1, c1.plus(4, DateTimeUnit.DAY), intensity = 3, notes = "Cycle 1 note", painLevel = 3, symptoms = "cramps")
                ownerTracker.logNewPeriodRange(c2, c2.plus(4, DateTimeUnit.DAY), intensity = 3, notes = "Cycle 2 note", painLevel = 4, symptoms = "headaches")
                ownerTracker.logNewPeriodRange(c3, c3.plus(4, DateTimeUnit.DAY), intensity = 4, notes = "Cycle 3 note", painLevel = 2, symptoms = "cramps,nausea")
                ownerDb.cycleQueries.setBirthControlWithReminder("Combined Oral Pill", "08:30", true)
                ownerDb.cycleQueries.insertPregnancyTest(localToday.minus(3, DateTimeUnit.DAY).toString(), "Negative")
                awaitCondition {
                    ownerTracker.refreshGeneration.value >= ownerGen2 + 3 &&
                        ownerTracker.loggedDates.value.size == 15 &&
                        ownerTracker.predictedDates.value.isNotEmpty() &&
                        ownerTracker.fertileDates.value.isEmpty()
                }

                assertNotNull(ownerSync.prepareAndUploadPayload())
                val partnerGen2 = partnerTracker.refreshGeneration.value
                assertTrue(partnerSync.manualRefresh())
                awaitCondition {
                    partnerTracker.refreshGeneration.value > partnerGen2 &&
                        partnerTracker.loggedDates.value.size == 15 &&
                        partnerTracker.predictedDates.value.isNotEmpty() &&
                        partnerTracker.fertileDates.value.isEmpty()
                }

                assertEquals(ownerTracker.loggedDates.value, partnerTracker.loggedDates.value)
                assertEquals(ownerTracker.predictedDates.value, partnerTracker.predictedDates.value)
                assertEquals(ownerTracker.fertileDates.value, partnerTracker.fertileDates.value)
                assertEquals(ownerTracker.currentCycleDay.value, partnerTracker.currentCycleDay.value)

                val ownerEntries = ownerDb.cycleQueries.selectAllEntries().executeAsList().sortedBy { it.date }
                val partnerEntries = partnerDb.cycleQueries.selectAllEntries().executeAsList().sortedBy { it.date }
                val ownerAnalysis = ownerTracker.analyzeHistory(ownerEntries)
                val partnerAnalysis = partnerTracker.analyzeHistory(partnerEntries)
                assertEquals(ownerAnalysis, partnerAnalysis)

                val ownerPhase = resolveDashboardCyclePhase(false, true, findLatestCycleStart(ownerEntries), ownerAnalysis.averageLength) { d, len ->
                    bridge.calculatePhase(d, len)
                }
                val partnerPhase = resolveDashboardCyclePhase(true, true, findLatestCycleStart(partnerEntries), partnerAnalysis.averageLength) { d, len ->
                    bridge.calculatePhase(d, len)
                }
                assertEquals(ownerPhase, partnerPhase)
                assertEquals(ownerDb.cycleQueries.getBirthControl().executeAsOneOrNull()?.type, partnerDb.cycleQueries.getBirthControl().executeAsOneOrNull()?.type)
                assertEquals(ownerDb.cycleQueries.selectAllPregnancyTests().executeAsList().size, partnerDb.cycleQueries.selectAllPregnancyTests().executeAsList().size)
                assertEquals(ownerEntries.map { it.symptoms }, partnerEntries.map { it.symptoms })

                // 3. Permission-filtered subset + notes == null privacy guarantee
                val restrictedPerms = PartnerPermissions(
                    shareCyclePhase = true,
                    shareFlowIntensity = true,
                    shareSymptomsMoods = false,
                    shareBirthControl = true,
                    sharePregnancyTests = false,
                    shareSexualActivity = false
                )
                bridge.savePartnerPermissions(restrictedPerms)
                assertNotNull(ownerSync.prepareAndUploadPayload())
                val partnerGen3 = partnerTracker.refreshGeneration.value
                assertTrue(partnerSync.manualRefresh(forceResync = true))
                awaitCondition {
                    partnerTracker.refreshGeneration.value > partnerGen3 &&
                        partnerDb.cycleQueries.selectAllPregnancyTests().executeAsList().isEmpty()
                }

                assertEquals(ownerTracker.loggedDates.value, partnerTracker.loggedDates.value)
                assertEquals(ownerTracker.predictedDates.value, partnerTracker.predictedDates.value)
                assertEquals(ownerTracker.fertileDates.value, partnerTracker.fertileDates.value)
                assertEquals(ownerTracker.currentCycleDay.value, partnerTracker.currentCycleDay.value)
                val filteredPartnerEntries = partnerDb.cycleQueries.selectAllEntries().executeAsList()
                assertTrue(filteredPartnerEntries.all { it.notes == null && it.symptoms == null && it.painLevel == null })
                assertTrue(ownerDb.cycleQueries.selectAllEntries().executeAsList().any { it.notes != null })

                // 4. revokeAndRegenerate() key rotation: old key rejected cleanly, new code restores 100% match
                bridge.savePartnerPermissions(fullPermissions)
                val oldKey = ownerStore.getSyncSecretKey()!!
                assertTrue(ownerSync.revokeAndRegenerate())
                val rotatedKey = ownerStore.getSyncSecretKey()!!
                assertFalse(oldKey.contentEquals(rotatedKey))

                assertFalse(partnerSync.manualRefresh(forceResync = true))
                assertEquals("Partner access was revoked. Connect with a new Sync Code.", partnerSync.syncWarning.value)
                assertNull(partnerStore.getSafFileUri())

                val newCode = ownerSync.generateEphemeralPayload(SAF_SYNC_TARGET_ID)
                val decodedNew = decodePairingCode(bridge, newCode, Clock.System.now().toEpochMilliseconds())
                assertNotNull(decodedNew)
                partnerStore.saveTargetSyncId(SAF_SYNC_TARGET_ID)
                partnerStore.saveSafFileUri(safUri)
                partnerStore.saveSyncSecretKey(decodedNew.first)
                assertContentEquals(rotatedKey, decodedNew.first)

                val partnerGen4 = partnerTracker.refreshGeneration.value
                assertTrue(partnerSync.manualRefresh(forceResync = true))
                awaitCondition {
                    partnerTracker.refreshGeneration.value > partnerGen4 &&
                        partnerDb.cycleQueries.selectAllPregnancyTests().executeAsList().size == 1 &&
                        partnerTracker.loggedDates.value.size == 15 &&
                        partnerTracker.predictedDates.value.isNotEmpty() &&
                        partnerTracker.fertileDates.value.isEmpty()
                }
                assertEquals(ownerTracker.loggedDates.value, partnerTracker.loggedDates.value)
                assertEquals(ownerTracker.predictedDates.value, partnerTracker.predictedDates.value)
                assertEquals(ownerTracker.fertileDates.value, partnerTracker.fertileDates.value)
            } finally {
                ownerScope.cancel()
                partnerScope.cancel()
            }
        }
    }

    @Test
    fun testOwnerRecoveryVault_unfilteredRestoreSurvivesDoublePartnerRevocationAndRejectsWrongUserId() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val ownerCrypto = TestCryptoWithIsolatedPermissions(bridge)
            val partnerCrypto = TestCryptoWithIsolatedPermissions(bridge)
            val recoveryBlobClient = InMemorySafDriveStore()
            val partnerBlobClient = InMemorySafDriveStore()

            val ownerDb = createInMemoryTestDatabase()
            val ownerStore = TestDeviceStore()
            val recoveryUri = "content://drive/owner_backup.bloom"
            val partnerUri = "content://drive/partner_sync.bloom"
            val (_, originalRecoveryKey) = createOwnerSession(
                bridge = bridge,
                store = ownerStore,
                safUri = recoveryUri,
                userId = "OWNER-777",
                configurePartnerSync = false
            )
            val initialPartnerKey = bridge.generateRandomKey()
            ownerStore.saveSyncSecretKey(initialPartnerKey.copyOf())
            ownerStore.saveSafFileUri(partnerUri)

            val restrictedPerms = PartnerPermissions(
                shareCyclePhase = true,
                shareFlowIntensity = true,
                shareSymptomsMoods = false,
                shareBirthControl = false,
                sharePregnancyTests = false,
                shareSexualActivity = false
            )
            ownerCrypto.savePartnerPermissions(restrictedPerms)

            ownerDb.cycleQueries.insertEntry(
                date = "2026-11-12",
                intensity = 4,
                notes = "Confidential doctor note",
                sexualRelations = "protected",
                painLevel = 7,
                symptoms = "Cramps,Nausea"
            )
            ownerDb.cycleQueries.setBirthControlWithReminder("Combined Oral Pill", "08:30", true)
            ownerDb.cycleQueries.insertPregnancyTest("2026-11-15", "Positive")
            ownerDb.cycleQueries.insertReminder("Pill", "Daily", "08:30", "2026-11-16", true)
            ownerDb.cycleQueries.insertReminder("Pregnancy Test", "Monthly", "09:00", "2026-11-20", true)

            val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val partnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val ownerSync = SyncManager(
                    database = ownerDb,
                    rustBridge = ownerCrypto,
                    storage = ownerStore,
                    googleDriveManager = partnerBlobClient,
                    scope = ownerScope,
                    changeDebounceMs = 60_000L,
                    recoveryBlobClient = recoveryBlobClient
                )

                // Upload writes filtered partner blob AND unfiltered recovery blob
                assertNotNull(ownerSync.prepareAndUploadPayload())
                assertEquals(1, partnerBlobClient.pushCount)
                assertEquals(1, recoveryBlobClient.pushCount)
                assertTrue(partnerBlobClient.currentBlob!!.startsWith(SYNC_ENVELOPE_PREFIX))
                assertNotNull(recoveryBlobClient.currentBlob)

                // Partner only receives permitted fields
                val partnerDb = createInMemoryTestDatabase()
                val partnerStore = TestDeviceStore(
                    targetSyncId = SAF_SYNC_TARGET_ID,
                    secretKey = initialPartnerKey.copyOf(),
                    syncRole = SyncRole.PARTNER,
                    safUri = partnerUri
                )
                val partnerSync = SyncManager(partnerDb, partnerCrypto, partnerStore, partnerBlobClient, partnerScope, changeDebounceMs = 60_000L)
                assertTrue(partnerSync.manualRefresh())
                val partnerEntries = partnerDb.cycleQueries.selectAllEntries().executeAsList()
                assertEquals(1, partnerEntries.size)
                assertNull(partnerEntries[0].notes)
                assertNull(partnerEntries[0].symptoms)
                assertNull(partnerEntries[0].painLevel)
                assertNull(partnerEntries[0].sexualRelations)
                assertNull(partnerDb.cycleQueries.getBirthControl().executeAsOneOrNull())
                assertTrue(partnerDb.cycleQueries.selectAllPregnancyTests().executeAsList().isEmpty())
                assertTrue(partnerDb.cycleQueries.selectAllReminders().executeAsList().isEmpty())

                // Rotate partner key twice: recovery key must remain bit-for-bit identical
                assertTrue(ownerSync.revokeAndRegenerate())
                val keyAfterFirstRevoke = ownerStore.getSyncSecretKey()!!
                assertFalse(initialPartnerKey.contentEquals(keyAfterFirstRevoke))
                assertContentEquals(originalRecoveryKey, ownerStore.getRecoverySecretKey())

                assertTrue(ownerSync.revokeAndRegenerate())
                val keyAfterSecondRevoke = ownerStore.getSyncSecretKey()!!
                assertFalse(keyAfterFirstRevoke.contentEquals(keyAfterSecondRevoke))
                assertContentEquals(originalRecoveryKey, ownerStore.getRecoverySecretKey())

                // Wrong userId guard: INTRUDER-999 cannot restore OWNER-777's backup
                val intruderDb = createInMemoryTestDatabase()
                val intruderStore = TestDeviceStore(
                    userId = "INTRUDER-999",
                    syncRole = SyncRole.OWNER,
                    recoverySecretKey = originalRecoveryKey.copyOf(),
                    recoverySafUri = recoveryUri
                )
                val intruderSync = SyncManager(
                    database = intruderDb,
                    rustBridge = TestCryptoWithIsolatedPermissions(bridge),
                    storage = intruderStore,
                    googleDriveManager = InMemorySafDriveStore(),
                    scope = ownerScope,
                    changeDebounceMs = 60_000L,
                    recoveryBlobClient = recoveryBlobClient
                )
                assertFalse(intruderSync.restoreOwnerBackup())
                assertEquals("Account ID does not match this backup file.", intruderSync.syncWarning.value)
                assertTrue(intruderDb.cycleQueries.selectAllEntries().executeAsList().isEmpty())

                // Simulate phone loss: new empty DB + OWNER-777 + original signup recoverySecretKey restores 100%
                val restoredDb = createInMemoryTestDatabase()
                val restoredStore = TestDeviceStore()
                val restoredSession = SessionManager(bridge, restoredStore.asSessionStore())
                restoredSession.completeOnboarding(
                    userId = "OWNER-777",
                    pinHash = bridge.generatePinHash("123456".encodeToByteArray()),
                    masterKey = bridge.generateRandomKey(),
                    salt = bridge.generateRandomKey(),
                    isRestore = true,
                    secretKey = originalRecoveryKey.copyOf(),
                    safUri = recoveryUri
                )
                val restoredCrypto = TestCryptoWithIsolatedPermissions(bridge)
                val restoredSync = SyncManager(
                    database = restoredDb,
                    rustBridge = restoredCrypto,
                    storage = restoredStore,
                    googleDriveManager = InMemorySafDriveStore(),
                    scope = ownerScope,
                    changeDebounceMs = 60_000L,
                    recoveryBlobClient = recoveryBlobClient
                )
                assertTrue(restoredSync.restoreOwnerBackup())
                assertNull(restoredSync.syncWarning.value)

                val restoredEntries = restoredDb.cycleQueries.selectAllEntries().executeAsList()
                assertEquals(1, restoredEntries.size)
                assertEquals("Confidential doctor note", restoredEntries[0].notes)
                assertEquals("Cramps,Nausea", restoredEntries[0].symptoms)
                assertEquals(7, restoredEntries[0].painLevel)
                assertEquals("protected", restoredEntries[0].sexualRelations)
                assertEquals(4, restoredEntries[0].intensity)

                val restoredBc = restoredDb.cycleQueries.getBirthControl().executeAsOneOrNull()
                assertNotNull(restoredBc)
                assertEquals("Combined Oral Pill", restoredBc.type)
                assertEquals("08:30", restoredBc.reminderTime)
                assertEquals(true, restoredBc.isActive)

                val restoredTests = restoredDb.cycleQueries.selectAllPregnancyTests().executeAsList()
                assertEquals(1, restoredTests.size)
                assertEquals("Positive", restoredTests[0].result)

                val restoredReminders = restoredDb.cycleQueries.selectAllReminders().executeAsList()
                assertEquals(2, restoredReminders.size)
                assertEquals(restrictedPerms, restoredCrypto.getPartnerPermissions())
            } finally {
                ownerScope.cancel()
                partnerScope.cancel()
            }
        }
    }

    @Test
    fun testSoloOwnerCloudBackup_succeedsWithoutPartnerSafUri_forManualAndReactiveObserveChanges() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val crypto = TestCryptoWithIsolatedPermissions(bridge)
            val partnerBlobClient = InMemorySafDriveStore()
            val recoveryBlobClient = InMemorySafDriveStore()
            val ownerDb = createInMemoryTestDatabase()
            val ownerStore = TestDeviceStore()
            val recoveryUri = "content://drive/solo_owner_backup.bloom"

            createOwnerSession(
                bridge = bridge,
                store = ownerStore,
                safUri = recoveryUri,
                userId = "SOLO-OWNER-1",
                configurePartnerSync = false
            )
            assertNull(ownerStore.getSafFileUri())
            assertNull(ownerStore.getSyncSecretKey())

            ownerDb.cycleQueries.insertEntry("2026-11-18", 3, "Solo manual backup", null, 2, "Cramps")

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val syncManager = SyncManager(
                    database = ownerDb,
                    rustBridge = crypto,
                    storage = ownerStore,
                    googleDriveManager = partnerBlobClient,
                    scope = scope,
                    changeDebounceMs = 60L,
                    recoveryBlobClient = recoveryBlobClient
                )
                awaitCondition { syncManager.observerReady.value }

                val result = syncManager.prepareAndUploadPayload()
                assertEquals("saf_recovery_blob", result)
                assertEquals(1, recoveryBlobClient.pushCount)
                assertEquals(0, partnerBlobClient.pushCount)
                assertFalse(ownerStore.hasPendingSyncUpload())
                assertNull(syncManager.syncWarning.value)
                val pushCountBeforeReactive = recoveryBlobClient.pushCount

                // Reactive observeChanges() path also uploads to recoveryBlobClient without partner SAF URI
                ownerDb.cycleQueries.insertEntry("2026-11-19", 2, "Solo reactive backup", null, 1, null)
                awaitCondition(timeoutMs = 15_000L) {
                    recoveryBlobClient.pushCount >= pushCountBeforeReactive + 1 &&
                        !ownerStore.hasPendingSyncUpload() &&
                        !syncManager.hasPendingChangesForTest()
                }
                assertEquals(0, partnerBlobClient.pushCount)
                assertNull(syncManager.syncWarning.value)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun testPartnerSafRevocation_keyIdMismatchWipesDbCredentialsAndCancelsPartnerPull() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val ownerCrypto = TestCryptoWithIsolatedPermissions(bridge)
            val partnerCrypto = TestCryptoWithIsolatedPermissions(bridge)
            val sharedSafClient = InMemorySafDriveStore()
            val partnerUri = "content://drive/shared_partner_sync.bloom"

            val ownerDb = createInMemoryTestDatabase()
            val ownerStore = TestDeviceStore()
            val (_, initialPartnerKey) = createOwnerSession(bridge, ownerStore, partnerUri)
            ownerCrypto.savePartnerPermissions(
                PartnerPermissions(
                    shareCyclePhase = true,
                    shareFlowIntensity = true,
                    shareSymptomsMoods = true,
                    shareBirthControl = true,
                    sharePregnancyTests = true,
                    shareSexualActivity = true,
                    shareNotes = true,
                    shareReminders = true
                )
            )
            ownerDb.cycleQueries.insertEntry("2026-11-01", 4, "Synced entry", "protected", 3, "Cramps")
            ownerDb.cycleQueries.setBirthControlWithReminder("Mini-Pill", "21:00", true)
            ownerDb.cycleQueries.insertPregnancyTest("2026-11-05", "Negative")
            ownerDb.cycleQueries.insertReminder("Pill", "Daily", "21:00", "2026-11-06", true)

            val partnerDb = createInMemoryTestDatabase()
            val partnerStore = TestDeviceStore(
                targetSyncId = SAF_SYNC_TARGET_ID,
                secretKey = initialPartnerKey.copyOf(),
                syncRole = SyncRole.PARTNER,
                safUri = partnerUri
            )
            val partnerScheduler = RecordingSyncScheduler()

            val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val partnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val ownerSync = SyncManager(ownerDb, ownerCrypto, ownerStore, sharedSafClient, ownerScope, changeDebounceMs = 60_000L)
                val partnerSync = SyncManager(
                    database = partnerDb,
                    rustBridge = partnerCrypto,
                    storage = partnerStore,
                    googleDriveManager = sharedSafClient,
                    scope = partnerScope,
                    backgroundSyncScheduler = partnerScheduler,
                    changeDebounceMs = 60_000L
                )

                assertEquals(SAF_SYNC_TARGET_ID, ownerSync.prepareAndUploadPayload())
                assertTrue(partnerSync.manualRefresh())
                assertTrue(partnerDb.cycleQueries.selectAllEntries().executeAsList().isNotEmpty())
                assertNotNull(partnerDb.cycleQueries.getBirthControl().executeAsOneOrNull())
                assertTrue(partnerDb.cycleQueries.selectAllPregnancyTests().executeAsList().isNotEmpty())
                assertTrue(partnerDb.cycleQueries.selectAllReminders().executeAsList().isNotEmpty())
                assertFalse(partnerSync.partnerRevoked.value)

                val oldKeyId = computeSyncKeyId(initialPartnerKey)
                assertTrue(ownerSync.revokeAndRegenerate())
                val newKey = ownerStore.getSyncSecretKey()!!
                val newKeyId = computeSyncKeyId(newKey)
                assertNotEquals(oldKeyId, newKeyId)
                assertEquals(newKeyId, unwrapSyncEnvelope(sharedSafClient.currentBlob!!).first)

                // Partner detects remoteKeyId != localKeyId -> deterministic wipe across DB, keys, URI & scheduler
                assertFalse(partnerSync.manualRefresh())
                assertTrue(partnerDb.cycleQueries.selectAllEntries().executeAsList().isEmpty())
                assertNull(partnerDb.cycleQueries.getBirthControl().executeAsOneOrNull())
                assertTrue(partnerDb.cycleQueries.selectAllPregnancyTests().executeAsList().isEmpty())
                assertTrue(partnerDb.cycleQueries.selectAllReminders().executeAsList().isEmpty())
                assertTrue(partnerStore.getSyncSecretKey()?.isEmpty() == true)
                assertNull(partnerStore.getSafFileUri())
                assertEquals("", partnerStore.getTargetSyncId())
                assertTrue(partnerScheduler.cancelPartnerPullCount >= 1)
                assertEquals("Partner access was revoked. Connect with a new Sync Code.", partnerSync.syncWarning.value)
                assertTrue(partnerSync.partnerRevoked.value)
            } finally {
                ownerScope.cancel()
                partnerScope.cancel()
            }
        }
    }

    private fun restoreBackupToFreshDb(
        bridge: RustBridge,
        recoveryKey: ByteArray,
        recoveryUri: String,
        recoveryBlobClient: InMemorySafDriveStore,
        scope: CoroutineScope,
        seedStaleRow: Boolean = false
    ): BloomDatabase {
        val restoredDb = createInMemoryTestDatabase()
        if (seedStaleRow) {
            restoredDb.cycleQueries.insertPregnancyTest("2025-01-01", "Negative")
        }
        val restoredStore = TestDeviceStore()
        val restoredSession = SessionManager(bridge, restoredStore.asSessionStore())
        restoredSession.completeOnboarding(
            userId = "OWNER-PT",
            pinHash = bridge.generatePinHash("123456".encodeToByteArray()),
            masterKey = bridge.generateRandomKey(),
            salt = bridge.generateRandomKey(),
            isRestore = true,
            secretKey = recoveryKey.copyOf(),
            safUri = recoveryUri
        )
        val restoredSync = SyncManager(
            database = restoredDb,
            rustBridge = TestCryptoWithIsolatedPermissions(bridge),
            storage = restoredStore,
            googleDriveManager = InMemorySafDriveStore(),
            scope = scope,
            changeDebounceMs = 60_000L,
            recoveryBlobClient = recoveryBlobClient
        )
        runBlocking {
            assertTrue(restoredSync.restoreOwnerBackup())
        }
        return restoredDb
    }

    @Test
    fun testPregnancyTestLifecycle_addEditSameDateEditDateAndResultDeleteAndRecoveryRestore() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val ownerCrypto = TestCryptoWithIsolatedPermissions(bridge)
            val partnerCrypto = TestCryptoWithIsolatedPermissions(bridge)
            val partnerBlobClient = InMemorySafDriveStore()
            val recoveryBlobClient = InMemorySafDriveStore()
            val recoveryUri = "content://drive/pt_recovery.bloom"
            val partnerUri = "content://drive/pt_partner.bloom"

            val ownerDb = createInMemoryTestDatabase()
            val ownerStore = TestDeviceStore()
            val (_, recoveryKey) = createOwnerSession(
                bridge = bridge,
                store = ownerStore,
                safUri = recoveryUri,
                userId = "OWNER-PT",
                configurePartnerSync = false
            )
            val partnerKey = bridge.generateRandomKey()
            ownerStore.saveSyncSecretKey(partnerKey.copyOf())
            ownerStore.saveSafFileUri(partnerUri)
            ownerCrypto.savePartnerPermissions(PartnerPermissions(sharePregnancyTests = true))

            val partnerDb = createInMemoryTestDatabase()
            val partnerStore = TestDeviceStore(
                targetSyncId = SAF_SYNC_TARGET_ID,
                secretKey = partnerKey.copyOf(),
                syncRole = SyncRole.PARTNER,
                safUri = partnerUri
            )

            val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val partnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val ownerSync = SyncManager(
                    database = ownerDb,
                    rustBridge = ownerCrypto,
                    storage = ownerStore,
                    googleDriveManager = partnerBlobClient,
                    scope = ownerScope,
                    changeDebounceMs = 60_000L,
                    recoveryBlobClient = recoveryBlobClient
                )
                val partnerSync = SyncManager(
                    database = partnerDb,
                    rustBridge = partnerCrypto,
                    storage = partnerStore,
                    googleDriveManager = partnerBlobClient,
                    scope = partnerScope,
                    changeDebounceMs = 60_000L
                )

                // 1. Add test (2026-12-01, Negative) -> Partner pulls Negative
                saveOrUpdatePregnancyTest(ownerDb.cycleQueries, null, "2026-12-01", "Negative")
                assertNotNull(ownerSync.prepareAndUploadPayload())
                assertTrue(partnerSync.manualRefresh())
                var partnerTests = partnerDb.cycleQueries.selectAllPregnancyTests().executeAsList()
                assertEquals(1, partnerTests.size)
                assertEquals("2026-12-01", partnerTests[0].date)
                assertEquals("Negative", partnerTests[0].result)

                // 2. Edit result on SAME date (2026-12-01, Positive) -> Partner pulls 1 updated Positive row
                val addedRow = ownerDb.cycleQueries.selectAllPregnancyTests().executeAsList().single()
                saveOrUpdatePregnancyTest(ownerDb.cycleQueries, addedRow, "2026-12-01", "Positive")
                assertNotNull(ownerSync.prepareAndUploadPayload())
                assertTrue(partnerSync.manualRefresh())
                partnerTests = partnerDb.cycleQueries.selectAllPregnancyTests().executeAsList()
                assertEquals(1, partnerTests.size)
                assertEquals("2026-12-01", partnerTests[0].date)
                assertEquals("Positive", partnerTests[0].result)

                // 3. Edit DATE + result (2026-12-01 -> 2026-12-03, Invalid/Wrong) -> old row gone, 1 row on Partner & Restore
                val editedRow = ownerDb.cycleQueries.selectAllPregnancyTests().executeAsList().single()
                saveOrUpdatePregnancyTest(ownerDb.cycleQueries, editedRow, "2026-12-03", "Invalid/Wrong")
                val ownerAfterDateEdit = ownerDb.cycleQueries.selectAllPregnancyTests().executeAsList()
                assertEquals(1, ownerAfterDateEdit.size)
                assertEquals("2026-12-03", ownerAfterDateEdit[0].date)
                assertEquals("Invalid/Wrong", ownerAfterDateEdit[0].result)

                assertNotNull(ownerSync.prepareAndUploadPayload())
                assertTrue(partnerSync.manualRefresh())
                partnerTests = partnerDb.cycleQueries.selectAllPregnancyTests().executeAsList()
                assertEquals(1, partnerTests.size)
                assertEquals("2026-12-03", partnerTests[0].date)
                assertEquals("Invalid/Wrong", partnerTests[0].result)

                val restoredEditedDb = restoreBackupToFreshDb(bridge, recoveryKey, recoveryUri, recoveryBlobClient, ownerScope)
                val restoredEditedTests = restoredEditedDb.cycleQueries.selectAllPregnancyTests().executeAsList()
                assertEquals(1, restoredEditedTests.size)
                assertEquals("2026-12-03", restoredEditedTests[0].date)
                assertEquals("Invalid/Wrong", restoredEditedTests[0].result)

                // 4. Delete last remaining Pregnancy Test -> Partner pulls [] and SQLite table is wiped (0 rows)
                ownerDb.cycleQueries.deletePregnancyTest(ownerAfterDateEdit.single().id)
                assertTrue(ownerDb.cycleQueries.selectAllPregnancyTests().executeAsList().isEmpty())
                assertNotNull(ownerSync.prepareAndUploadPayload())
                assertTrue(partnerSync.manualRefresh())
                assertTrue(partnerDb.cycleQueries.selectAllPregnancyTests().executeAsList().isEmpty())

                val restoredDeletedDb = restoreBackupToFreshDb(
                    bridge = bridge,
                    recoveryKey = recoveryKey,
                    recoveryUri = recoveryUri,
                    recoveryBlobClient = recoveryBlobClient,
                    scope = ownerScope,
                    seedStaleRow = true
                )
                assertTrue(restoredDeletedDb.cycleQueries.selectAllPregnancyTests().executeAsList().isEmpty())
            } finally {
                ownerScope.cancel()
                partnerScope.cancel()
            }
        }
    }

    @Test
    fun testManualRefresh_withZeroCycleEntriesAndSoloPregnancyTest_uploadsCleanly() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val ownerCrypto = TestCryptoWithIsolatedPermissions(bridge)
            val partnerCrypto = TestCryptoWithIsolatedPermissions(bridge)
            val partnerBlobClient = InMemorySafDriveStore()
            val recoveryBlobClient = InMemorySafDriveStore()
            val recoveryUri = "content://drive/solo_pt_recovery.bloom"
            val partnerUri = "content://drive/solo_pt_partner.bloom"

            val ownerDb = createInMemoryTestDatabase()
            val ownerStore = TestDeviceStore()
            createOwnerSession(bridge, ownerStore, recoveryUri, userId = "SOLO-PT-OWNER", configurePartnerSync = false)
            val partnerKey = bridge.generateRandomKey()
            ownerStore.saveSyncSecretKey(partnerKey.copyOf())
            ownerStore.saveSafFileUri(partnerUri)
            ownerCrypto.savePartnerPermissions(PartnerPermissions(sharePregnancyTests = true))

            // 0 CycleEntries, 0 Reminders, null BirthControl, 1 PregnancyTest
            saveOrUpdatePregnancyTest(ownerDb.cycleQueries, null, "2026-12-04", "Positive")
            assertTrue(ownerDb.cycleQueries.selectAllEntries().executeAsList().isEmpty())
            assertEquals(1, ownerDb.cycleQueries.selectAllPregnancyTests().executeAsList().size)

            val partnerDb = createInMemoryTestDatabase()
            val partnerStore = TestDeviceStore(
                targetSyncId = SAF_SYNC_TARGET_ID,
                secretKey = partnerKey.copyOf(),
                syncRole = SyncRole.PARTNER,
                safUri = partnerUri
            )

            val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val partnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val ownerSync = SyncManager(
                    database = ownerDb,
                    rustBridge = ownerCrypto,
                    storage = ownerStore,
                    googleDriveManager = partnerBlobClient,
                    scope = ownerScope,
                    changeDebounceMs = 60_000L,
                    recoveryBlobClient = recoveryBlobClient
                )
                val partnerSync = SyncManager(
                    database = partnerDb,
                    rustBridge = partnerCrypto,
                    storage = partnerStore,
                    googleDriveManager = partnerBlobClient,
                    scope = partnerScope,
                    changeDebounceMs = 60_000L
                )

                assertTrue(ownerSync.manualRefresh())
                assertEquals(1, partnerBlobClient.pushCount)
                assertEquals(1, recoveryBlobClient.pushCount)
                assertEquals(0, partnerBlobClient.pullCount)

                assertTrue(partnerSync.manualRefresh())
                assertTrue(partnerDb.cycleQueries.selectAllEntries().executeAsList().isEmpty())
                val partnerTests = partnerDb.cycleQueries.selectAllPregnancyTests().executeAsList()
                assertEquals(1, partnerTests.size)
                assertEquals("2026-12-04", partnerTests[0].date)
                assertEquals("Positive", partnerTests[0].result)
            } finally {
                ownerScope.cancel()
                partnerScope.cancel()
            }
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun testCrossVersionV10SyncPayloadJson_retroCompatibleDeserializationAndImport() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val partnerCrypto = TestCryptoWithIsolatedPermissions(bridge)
            val safStore = InMemorySafDriveStore()
            val partnerUri = "content://drive/v10_compat.bloom"
            val sharedKey = bridge.generateRandomKey()

            val recentTs = Clock.System.now().toEpochMilliseconds() - 5_000L
            // Raw v1.0 JSON without payloadVersion, ownerUserId, or isFullOwnerBackup
            val v10Json = """
                {
                  "lastUpdated": $recentTs,
                  "entries": [],
                  "pregnancyTests": [
                    {"date": "2026-12-02", "result": "Negative"}
                  ],
                  "permissions": {
                    "share_cycle_phase": true,
                    "share_pregnancy_tests": true
                  }
                }
            """.trimIndent()

            val decoded = AppJson.decodeFromString<SyncPayload>(v10Json)
            assertEquals(recentTs, decoded.lastUpdated)
            assertEquals(0L, decoded.payloadVersion)
            assertNull(decoded.ownerUserId)
            assertFalse(decoded.isFullOwnerBackup)
            assertEquals(listOf(SyncPregnancyTest("2026-12-02", "Negative")), decoded.pregnancyTests)
            assertEquals(true, decoded.permissions?.sharePregnancyTests)

            val legacyCiphertext = bridge.encryptForSync(v10Json, Base64.Default.encode(sharedKey))
            assertTrue(legacyCiphertext.isNotEmpty())
            safStore.currentBlob = legacyCiphertext

            val partnerDb = createInMemoryTestDatabase()
            val partnerStore = TestDeviceStore(
                targetSyncId = SAF_SYNC_TARGET_ID,
                secretKey = sharedKey.copyOf(),
                syncRole = SyncRole.PARTNER,
                safUri = partnerUri
            )
            val partnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val partnerSync = SyncManager(
                    database = partnerDb,
                    rustBridge = partnerCrypto,
                    storage = partnerStore,
                    googleDriveManager = safStore,
                    scope = partnerScope,
                    changeDebounceMs = 60_000L
                )
                assertTrue(partnerSync.manualRefresh())
                assertNull(partnerSync.syncWarning.value)
                val importedTests = partnerDb.cycleQueries.selectAllPregnancyTests().executeAsList()
                assertEquals(1, importedTests.size)
                assertEquals("2026-12-02", importedTests[0].date)
                assertEquals("Negative", importedTests[0].result)
                assertTrue(partnerCrypto.getPartnerPermissions().sharePregnancyTests)
            } finally {
                partnerScope.cancel()
            }
        }
    }

    @Test
    fun testDeleteLastPregnancyTest_manualRefreshUploadsDeletionWithoutResurrection() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val ownerCrypto = TestCryptoWithIsolatedPermissions(bridge).apply {
                savePartnerPermissions(PartnerPermissions(sharePregnancyTests = true))
            }
            val partnerCrypto = TestCryptoWithIsolatedPermissions(bridge)
            val safStore = InMemorySafDriveStore()
            val ownerDb = createInMemoryTestDatabase()
            val partnerDb = createInMemoryTestDatabase()
            val sharedUri = "content://drive/last_test_delete.bloom"
            val ownerStore = TestDeviceStore()
            createOwnerSession(bridge, ownerStore, sharedUri)

            val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val partnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val ownerSync = SyncManager(
                    database = ownerDb,
                    rustBridge = ownerCrypto,
                    storage = ownerStore,
                    googleDriveManager = safStore,
                    scope = ownerScope,
                    changeDebounceMs = 60_000L
                )
                awaitCondition { ownerSync.observerReady.value }

                // Owner has 0 cycle entries and 1 PregnancyTest
                ownerDb.cycleQueries.insertPregnancyTest("2026-12-05", "Negative")
                assertTrue(ownerSync.manualRefresh())

                val partnerStore = TestDeviceStore(
                    targetSyncId = SAF_SYNC_TARGET_ID,
                    secretKey = ownerStore.getSyncSecretKey()?.copyOf(),
                    syncRole = SyncRole.PARTNER,
                    safUri = sharedUri
                )
                val partnerSync = SyncManager(
                    database = partnerDb,
                    rustBridge = partnerCrypto,
                    storage = partnerStore,
                    googleDriveManager = safStore,
                    scope = partnerScope,
                    changeDebounceMs = 60_000L
                )
                assertTrue(partnerSync.manualRefresh())
                assertEquals(1, partnerDb.cycleQueries.selectAllPregnancyTests().executeAsList().size)

                // Owner deletes their ONLY pregnancy test (all 4 SQLite tables now empty) and hits manualRefresh before debounce
                val savedTest = ownerDb.cycleQueries.selectAllPregnancyTests().executeAsList().single()
                ownerDb.cycleQueries.deletePregnancyTest(savedTest.id)
                assertTrue(ownerDb.cycleQueries.selectAllPregnancyTests().executeAsList().isEmpty())
                awaitCondition { ownerStore.hasPendingSyncUpload() && ownerSync.hasPendingChangesForTest() }

                assertTrue(ownerSync.manualRefresh(), "manualRefresh must upload empty state instead of pulling old test back")
                assertTrue(ownerDb.cycleQueries.selectAllPregnancyTests().executeAsList().isEmpty())

                assertTrue(partnerSync.manualRefresh())
                assertTrue(partnerDb.cycleQueries.selectAllPregnancyTests().executeAsList().isEmpty())
            } finally {
                ownerScope.cancel()
                partnerScope.cancel()
            }
        }
    }

    @Test
    fun ownerStopPartnerSharingWipesFileRemoteWipesPartnerAndSilencesFutureOwnerEdits() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val ownerCrypto = TestCryptoWithIsolatedPermissions(bridge)
            val partnerCrypto = TestCryptoWithIsolatedPermissions(bridge)
            val partnerBlobClient = InMemorySafDriveStore()
            val recoveryBlobClient = InMemorySafDriveStore()
            val recoveryUri = "content://drive/stop_sharing_recovery.bloom"
            val partnerUri = "content://drive/stop_sharing_partner.bloom"

            val ownerDb = createInMemoryTestDatabase()
            val ownerStore = TestDeviceStore()
            val (_, recoveryKey) = createOwnerSession(
                bridge = bridge,
                store = ownerStore,
                safUri = recoveryUri,
                userId = "OWNER-PT",
                configurePartnerSync = false
            )
            val partnerKey = bridge.generateRandomKey()
            ownerStore.saveSyncSecretKey(partnerKey.copyOf())
            ownerStore.saveSafFileUri(partnerUri)
            ownerStore.saveSyncRole(SyncRole.OWNER)
            ownerStore.savePartnerEmail("partner@example.com")
            ownerStore.saveLastSyncTimestamp(1_700_000_000_000L)
            ownerCrypto.savePartnerPermissions(
                PartnerPermissions(
                    shareCyclePhase = true,
                    shareFlowIntensity = true,
                    sharePregnancyTests = true,
                    shareSymptomsMoods = false
                )
            )

            val partnerDb = createInMemoryTestDatabase()
            val partnerStore = TestDeviceStore(
                targetSyncId = SAF_SYNC_TARGET_ID,
                secretKey = partnerKey.copyOf(),
                syncRole = SyncRole.PARTNER,
                safUri = partnerUri
            )

            val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val partnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val ownerSync = SyncManager(
                    database = ownerDb,
                    rustBridge = ownerCrypto,
                    storage = ownerStore,
                    googleDriveManager = partnerBlobClient,
                    scope = ownerScope,
                    changeDebounceMs = 100L,
                    recoveryBlobClient = recoveryBlobClient
                )
                val partnerSync = SyncManager(
                    database = partnerDb,
                    rustBridge = partnerCrypto,
                    storage = partnerStore,
                    googleDriveManager = partnerBlobClient,
                    scope = partnerScope,
                    changeDebounceMs = 60_000L
                )
                awaitCondition { ownerSync.observerReady.value && partnerSync.observerReady.value }

                ownerDb.cycleQueries.insertEntry("2026-12-01", 3, "Private diary note 1", null, 2, "Cramps")
                saveOrUpdatePregnancyTest(ownerDb.cycleQueries, null, "2026-12-02", "Positive")
                awaitCondition {
                    partnerBlobClient.pushCount >= 1 &&
                        recoveryBlobClient.pushCount >= 1 &&
                        !ownerStore.hasPendingSyncUpload() &&
                        !ownerSync.hasPendingChangesForTest() &&
                        ownerStore.getLastUploadedContentHash() != null
                }
                assertNotNull(ownerStore.getLastUploadedContentHash())

                assertTrue(partnerSync.manualRefresh())
                assertEquals(1, partnerDb.cycleQueries.selectAllEntries().executeAsList().size)
                assertNull(partnerDb.cycleQueries.selectAllEntries().executeAsList().single().notes)
                assertEquals(1, partnerDb.cycleQueries.selectAllPregnancyTests().executeAsList().size)

                assertTrue(ownerSync.stopPartnerSharing(deleteRemoteFile = false))
                assertEquals("REVOKED", partnerBlobClient.currentBlob)
                assertEquals(0, partnerBlobClient.deleteCount)
                assertNull(ownerStore.getSafFileUri())
                assertEquals("", ownerStore.getPartnerEmail())
                assertEquals(0L, ownerStore.getLastSyncTimestamp())
                assertNull(ownerStore.getLastUploadedContentHash())

                assertFalse(partnerSync.manualRefresh())
                assertEquals(0, partnerDb.cycleQueries.selectAllEntries().executeAsList().size)
                assertEquals(0, partnerDb.cycleQueries.selectAllPregnancyTests().executeAsList().size)
                assertNull(partnerStore.getSafFileUri())
                assertTrue(
                    partnerSync.syncWarning.value?.contains("revoked", ignoreCase = true) == true,
                    "Expected revoked warning, got: ${partnerSync.syncWarning.value}"
                )

                val recoveryPushBeforeEdit = recoveryBlobClient.pushCount
                val partnerPushBeforeEdit = partnerBlobClient.pushCount
                ownerDb.cycleQueries.insertEntry("2026-12-05", 4, "Private diary note 2", null, 1, "Fatigue")
                awaitCondition {
                    recoveryBlobClient.pushCount > recoveryPushBeforeEdit &&
                        !ownerStore.hasPendingSyncUpload() &&
                        !ownerSync.hasPendingChangesForTest()
                }

                assertFalse(ownerSync.safAccessLost.value)
                assertEquals("REVOKED", partnerBlobClient.currentBlob)
                assertEquals(partnerPushBeforeEdit, partnerBlobClient.pushCount)

                val restoredDb = restoreBackupToFreshDb(
                    bridge = bridge,
                    recoveryKey = recoveryKey,
                    recoveryUri = recoveryUri,
                    recoveryBlobClient = recoveryBlobClient,
                    scope = ownerScope
                )
                val restoredEntries = restoredDb.cycleQueries.selectAllEntries().executeAsList().sortedBy { it.date }
                assertEquals(2, restoredEntries.size)
                assertEquals("Private diary note 1", restoredEntries[0].notes)
                assertEquals("Private diary note 2", restoredEntries[1].notes)
                assertEquals(1, restoredDb.cycleQueries.selectAllPregnancyTests().executeAsList().size)
            } finally {
                ownerScope.cancel()
                partnerScope.cancel()
            }
        }
    }

    @Test
    fun ownerStopPartnerSharingDeletesRemoteFileAndSurvivesAlreadyDeletedDriveFile() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val ownerCrypto = TestCryptoWithIsolatedPermissions(bridge)
            val partnerBlobClient = InMemorySafDriveStore()
            val partnerUri = "content://drive/delete_remote_partner.bloom"
            val recoveryUri = "content://drive/personal_recovery_vault.bloom"

            val ownerDb = createInMemoryTestDatabase()
            val ownerStore = TestDeviceStore()
            createOwnerSession(bridge, ownerStore, partnerUri, userId = "OWNER-DELETE")
            ownerStore.saveSyncRole(SyncRole.OWNER)
            ownerStore.saveRecoverySafUri(recoveryUri)
            val initialKey = ownerStore.getSyncSecretKey()!!

            val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val ownerSync = SyncManager(
                    database = ownerDb,
                    rustBridge = ownerCrypto,
                    storage = ownerStore,
                    googleDriveManager = partnerBlobClient,
                    scope = ownerScope,
                    changeDebounceMs = 60_000L
                )
                awaitCondition { ownerSync.observerReady.value }

                assertTrue(ownerSync.stopPartnerSharing(deleteRemoteFile = true))
                assertEquals("REVOKED", partnerBlobClient.historyBlobs.lastOrNull())
                assertEquals(1, partnerBlobClient.deleteCount)
                assertNull(ownerStore.getSafFileUri())
                val keyAfterFirstStop = ownerStore.getSyncSecretKey()
                assertNotNull(keyAfterFirstStop)
                assertFalse(keyAfterFirstStop.contentEquals(initialKey))

                // Simulate Owner having already deleted the file in Drive before tapping Stop Sharing
                val secondKey = bridge.generateRandomKey()
                ownerStore.saveSyncSecretKey(secondKey.copyOf())
                ownerStore.saveSafFileUri(partnerUri)
                ownerStore.saveLastUploadedContentHash("stale-hash")
                ownerStore.saveLastSyncTimestamp(1_700_000_000_000L)
                partnerBlobClient.failWriteWithSafAccessLost = true
                partnerBlobClient.failDeleteWithSafAccessLost = true

                assertTrue(ownerSync.stopPartnerSharing(deleteRemoteFile = true))
                assertNull(ownerStore.getSafFileUri())
                assertEquals("", ownerStore.getPartnerEmail())
                assertEquals(0L, ownerStore.getLastSyncTimestamp())
                assertNull(ownerStore.getLastUploadedContentHash())
                assertFalse(ownerSync.safAccessLost.value)
                val keyAfterSecondStop = ownerStore.getSyncSecretKey()
                assertNotNull(keyAfterSecondStop)
                assertFalse(keyAfterSecondStop.contentEquals(secondKey))
            } finally {
                ownerScope.cancel()
            }
        }
    }

    @Test
    fun ownerStopPartnerSharingSkipsRemoteDeleteWhenSafUriMatchesRecoveryUri() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val ownerCrypto = TestCryptoWithIsolatedPermissions(bridge)
            val sharedUriClient = InMemorySafDriveStore()
            val sharedUri = "content://drive/shared_recovery_and_partner.bloom"

            val ownerDb = createInMemoryTestDatabase()
            val ownerStore = TestDeviceStore()
            createOwnerSession(bridge, ownerStore, sharedUri, userId = "OWNER-SHARED-URI")
            ownerStore.saveSyncRole(SyncRole.OWNER)
            ownerStore.saveRecoverySafUri(sharedUri)

            val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val ownerSync = SyncManager(
                    database = ownerDb,
                    rustBridge = ownerCrypto,
                    storage = ownerStore,
                    googleDriveManager = sharedUriClient,
                    scope = ownerScope,
                    changeDebounceMs = 60_000L
                )
                awaitCondition { ownerSync.observerReady.value }

                assertTrue(ownerSync.stopPartnerSharing(deleteRemoteFile = true))
                assertEquals("REVOKED", sharedUriClient.historyBlobs.lastOrNull())
                assertEquals(0, sharedUriClient.deleteCount, "Must skip deleteSyncBlob when safFileUri == recoverySafUri")
                assertNull(ownerStore.getSafFileUri())
                assertEquals(sharedUri, ownerStore.getRecoverySafUri())
            } finally {
                ownerScope.cancel()
            }
        }
    }

    @Test
    fun testPartnerPrivacy_shareNotesAndShareRemindersDefaultFalseAndGateExplicitly() {
        runBlocking {
            val defaultPerms = PartnerPermissions()
            assertFalse(defaultPerms.shareNotes)
            assertFalse(defaultPerms.shareReminders)

            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val ownerCrypto = TestCryptoWithIsolatedPermissions(bridge)
            val partnerCrypto = TestCryptoWithIsolatedPermissions(bridge)
            val blobClient = InMemorySafDriveStore()
            val partnerUri = "content://drive/privacy_defaults_gate.bloom"

            val ownerDb = createInMemoryTestDatabase()
            val ownerStore = TestDeviceStore()
            val (_, partnerKey) = createOwnerSession(bridge, ownerStore, partnerUri, userId = "OWNER-PRIVACY")
            ownerStore.saveSyncRole(SyncRole.OWNER)

            val gatedPerms = PartnerPermissions(
                shareCyclePhase = true,
                shareFlowIntensity = true,
                shareSymptomsMoods = true,
                shareBirthControl = true,
                sharePregnancyTests = true,
                shareSexualActivity = false
            )
            ownerCrypto.savePartnerPermissions(gatedPerms)

            ownerDb.cycleQueries.insertEntry("2026-12-01", 3, "embarazo", null, 2, "Fatigue")
            ownerDb.cycleQueries.insertEntry("2026-12-02", 2, "enceinte", null, 3, "Nausea")
            ownerDb.cycleQueries.insertEntry("2026-12-03", 1, "private journal", null, 1, "Mood")
            ownerDb.cycleQueries.insertReminder("Pill", "Daily", "08:00", "2026-12-02", true)
            ownerDb.cycleQueries.insertReminder("Pregnancy Test", "Monthly", "09:00", "2026-12-10", true)

            val partnerDb = createInMemoryTestDatabase()
            val partnerStore = TestDeviceStore(
                targetSyncId = SAF_SYNC_TARGET_ID,
                secretKey = partnerKey.copyOf(),
                syncRole = SyncRole.PARTNER,
                safUri = partnerUri
            )

            val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val partnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val ownerSync = SyncManager(ownerDb, ownerCrypto, ownerStore, blobClient, ownerScope, changeDebounceMs = 60_000L)
                val partnerSync = SyncManager(partnerDb, partnerCrypto, partnerStore, blobClient, partnerScope, changeDebounceMs = 60_000L)

                assertEquals(SAF_SYNC_TARGET_ID, ownerSync.prepareAndUploadPayload())
                assertTrue(partnerSync.manualRefresh())

                val strippedEntries = partnerDb.cycleQueries.selectAllEntries().executeAsList().sortedBy { it.date }
                assertEquals(3, strippedEntries.size)
                assertTrue(strippedEntries.all { it.notes == null }, "Notes must be stripped when shareNotes=false")
                assertEquals("Fatigue", strippedEntries[0].symptoms)
                assertTrue(
                    partnerDb.cycleQueries.selectAllReminders().executeAsList().isEmpty(),
                    "Reminders must be stripped when shareReminders=false"
                )

                delay(5)
                val enabledPerms = gatedPerms.copy(shareNotes = true, shareReminders = true)
                ownerSync.onPartnerPermissionsUpdated(enabledPerms)
                assertTrue(partnerSync.manualRefresh())

                val deliveredEntries = partnerDb.cycleQueries.selectAllEntries().executeAsList().sortedBy { it.date }
                assertEquals(listOf("embarazo", "enceinte", "private journal"), deliveredEntries.map { it.notes })
                assertEquals(2, partnerDb.cycleQueries.selectAllReminders().executeAsList().size)
            } finally {
                ownerScope.cancel()
                partnerScope.cancel()
            }
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun testRecoveryVaultIsolation_neverFallsBackToPartnerKeyOrPartnerPayload() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val crypto = TestCryptoWithIsolatedPermissions(bridge)
            val partnerKey = bridge.generateRandomKey()
            val recoveryClient = InMemorySafDriveStore()

            val db = createInMemoryTestDatabase()
            val store = TestDeviceStore(
                userId = "OWNER-ISOLATION",
                syncRole = SyncRole.OWNER,
                secretKey = partnerKey.copyOf(),
                safUri = "content://drive/partner_isolated.bloom",
                recoverySecretKey = null,
                recoverySafUri = "content://drive/recovery_isolated.bloom"
            )

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val sync = SyncManager(
                    database = db,
                    rustBridge = crypto,
                    storage = store,
                    googleDriveManager = InMemorySafDriveStore(),
                    scope = scope,
                    changeDebounceMs = 60_000L,
                    recoveryBlobClient = recoveryClient
                )

                assertNull(
                    sync.resolveRecoveryKeyBytes(createIfMissing = false),
                    "resolveRecoveryKeyBytes must never fall back to partner syncSecretKey"
                )

                val generatedRecoveryKey = sync.resolveRecoveryKeyBytes(createIfMissing = true)
                assertNotNull(generatedRecoveryKey)
                assertFalse(generatedRecoveryKey.contentEquals(partnerKey))
                assertContentEquals(generatedRecoveryKey, store.getRecoverySecretKey())
                assertContentEquals(partnerKey, store.getSyncSecretKey())

                // Encrypt a partner-scoped payload (isFullOwnerBackup = false) with the recovery key
                val partnerScopedPayload = SyncPayload(
                    lastUpdated = 1_700_000_123_000L,
                    entries = listOf(SyncEntry("2026-12-01", 3, "filtered", null, 2, "Cramps")),
                    payloadVersion = 1L,
                    ownerUserId = "OWNER-ISOLATION",
                    isFullOwnerBackup = false
                )
                val recoveryKeyBase64 = Base64.Default.encode(generatedRecoveryKey)
                val ciphertext = bridge.encryptForSync(AppJson.encodeToString(partnerScopedPayload), recoveryKeyBase64)
                recoveryClient.currentBlob = wrapSyncEnvelope(generatedRecoveryKey, ciphertext)

                assertFalse(sync.restoreOwnerBackup(), "restoreOwnerBackup must reject partner-scoped payloads")
                assertEquals("Selected file is not a full owner backup.", sync.syncWarning.value)
                assertTrue(db.cycleQueries.selectAllEntries().executeAsList().isEmpty())
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun testSyncRoleResolver_truthTable() {
        assertTrue(SyncRoleResolver.isOwnerMode(SyncRole.OWNER, targetSyncId = null))
        assertTrue(SyncRoleResolver.isOwnerMode(SyncRole.OWNER, targetSyncId = SAF_SYNC_TARGET_ID, userId = null))

        assertFalse(SyncRoleResolver.isOwnerMode(SyncRole.PARTNER, targetSyncId = null, userId = "owner-1"))
        assertFalse(SyncRoleResolver.isOwnerMode(SyncRole.PARTNER, targetSyncId = SAF_SYNC_TARGET_ID, safFileUri = "content://a", recoverySafUri = "content://b"))

        assertFalse(SyncRoleResolver.isOwnerMode(SyncRole.NONE, targetSyncId = SAF_SYNC_TARGET_ID, userId = "owner-1", safFileUri = "content://a", recoverySafUri = "content://b"))
        assertFalse(SyncRoleResolver.isOwnerMode(SyncRole.NONE, targetSyncId = null, userId = null, safFileUri = null, recoverySafUri = null))
        assertFalse(SyncRoleResolver.isOwnerMode(SyncRole.NONE, targetSyncId = "", userId = "", safFileUri = "  ", recoverySafUri = " "))

        assertTrue(SyncRoleResolver.isOwnerMode(SyncRole.NONE, targetSyncId = null, userId = "legacy-owner"))
        assertTrue(SyncRoleResolver.isOwnerMode(SyncRole.NONE, targetSyncId = "", safFileUri = "content://partner"))
        assertTrue(SyncRoleResolver.isOwnerMode(SyncRole.NONE, targetSyncId = null, recoverySafUri = "content://recovery"))
    }

    @Test
    fun testOwnerPartnerHybridIudParity_fullShare_redactedFlow_privacy_and_copperIud() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val crypto = RustSyncCryptoBridge(bridge)
            val safStore = InMemorySafDriveStore()
            val ownerDb = createInMemoryTestDatabase()
            val partnerDb = createInMemoryTestDatabase()
            val safUri = "content://com.android.externalstorage.documents/document/primary%3ABloom%2Fhybrid_parity.bloom"
            val ownerStore = TestDeviceStore()
            val (_, initialKey) = createOwnerSession(bridge, ownerStore, safUri)
            val partnerStore = TestDeviceStore(
                targetSyncId = SAF_SYNC_TARGET_ID,
                secretKey = initialKey.copyOf(),
                syncRole = SyncRole.PARTNER,
                safUri = safUri
            )
            val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val partnerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val ownerSync = SyncManager(ownerDb, crypto, ownerStore, safStore, ownerScope, changeDebounceMs = 50L)
                val partnerSync = SyncManager(partnerDb, crypto, partnerStore, safStore, partnerScope, changeDebounceMs = 50L)

                // Seed intermittent hormonal IUD history with pre-bleed PMS (learns pmsLeadDays = 2)
                val today = LocalDate.parse("2026-04-05")
                ownerDb.cycleQueries.setBirthControlWithReminder("Hormonal IUD (Mirena/Liletta)", null, true)
                ownerDb.cycleQueries.insertEntry("2026-01-03", 0, null, null, 4, "Cramps")
                ownerDb.cycleQueries.insertEntry("2026-01-05", 3, null, null, null, null)
                ownerDb.cycleQueries.insertEntry("2026-02-01", 0, null, null, 5, "Cramps")
                ownerDb.cycleQueries.insertEntry("2026-03-02", 3, null, null, null, null)
                ownerDb.cycleQueries.insertEntry("2026-04-01", 0, null, null, 5, "Cramps")

                suspend fun syncAndSnapshot(perms: PartnerPermissions): Pair<com.bloom.tracker.DashboardComputation, com.bloom.tracker.DashboardComputation> {
                    bridge.savePartnerPermissions(perms)
                    assertNotNull(ownerSync.prepareAndUploadPayload())
                    assertTrue(partnerSync.manualRefresh(forceResync = true))
                    val ownerSnap = com.bloom.tracker.computeDashboardSnapshot(
                        entries = ownerDb.cycleQueries.selectAllEntries().executeAsList(),
                        birthControl = ownerDb.cycleQueries.getBirthControl().executeAsOneOrNull(),
                        isPartnerView = false,
                        partnerPerms = PartnerPermissions(),
                        today = today,
                        rustBridge = bridge,
                        pregnancyTests = ownerDb.cycleQueries.selectAllPregnancyTests().executeAsList()
                    )
                    val partnerSnap = com.bloom.tracker.computeDashboardSnapshot(
                        entries = partnerDb.cycleQueries.selectAllEntries().executeAsList(),
                        birthControl = partnerDb.cycleQueries.getBirthControl().executeAsOneOrNull(),
                        isPartnerView = true,
                        partnerPerms = bridge.getPartnerPermissions(),
                        today = today,
                        rustBridge = bridge,
                        pregnancyTests = partnerDb.cycleQueries.selectAllPregnancyTests().executeAsList()
                    )
                    return ownerSnap to partnerSnap
                }

                // 1. Full share -> Partner matches Owner 100%, including 3-stage symptom ring segments
                val (ownerFull, partnerFull) = syncAndSnapshot(
                    PartnerPermissions(
                        shareCyclePhase = true,
                        shareFlowIntensity = true,
                        shareSymptomsMoods = true,
                        shareBirthControl = true
                    )
                )
                assertTrue(ownerFull.useSymptomCycleMode)
                assertTrue(partnerFull.useSymptomCycleMode)
                assertEquals(2, partnerFull.symptomSummary.bleedingAnchors)
                assertEquals(2, partnerFull.symptomSummary.symptomOnlyAnchors)
                assertEquals(2, partnerFull.symptomSummary.pmsLeadDays)
                assertEquals("High", partnerFull.symptomSummary.confidence)
                assertEquals(ownerFull.symptomSummary.bleedingAnchors, partnerFull.symptomSummary.bleedingAnchors)
                assertEquals(ownerFull.symptomSummary.symptomOnlyAnchors, partnerFull.symptomSummary.symptomOnlyAnchors)
                assertEquals(ownerFull.symptomSummary.pmsLeadDays, partnerFull.symptomSummary.pmsLeadDays)
                assertEquals(ownerFull.symptomSummary.estimatedCycleLength, partnerFull.symptomSummary.estimatedCycleLength)
                val partnerSegments = com.bloom.ui.computeSymptomRingSegments(
                    totalDays = partnerFull.symptomSummary.estimatedCycleLength,
                    avgEpisodeDurationDays = partnerFull.symptomSummary.avgEpisodeDuration.toIntOrNull() ?: 0,
                    pmsLeadDays = partnerFull.symptomSummary.pmsLeadDays
                )
                assertEquals(
                    listOf(
                        com.bloom.ui.SymptomRingStage.SYMPTOM_WINDOW,
                        com.bloom.ui.SymptomRingStage.QUIET_DAYS,
                        com.bloom.ui.SymptomRingStage.LEAD_IN_WINDOW
                    ),
                    partnerSegments.map { it.stage }
                )

                // 2. Redacted flow (phase=true, flow=false, symptoms=true, bc=true)
                //    Raw synced bleeding rows are redacted to intensity=1, yet Partner parity holds!
                val (_, partnerRedactedFlow) = syncAndSnapshot(
                    PartnerPermissions(
                        shareCyclePhase = true,
                        shareFlowIntensity = false,
                        shareSymptomsMoods = true,
                        shareBirthControl = true
                    )
                )
                val partnerBleedRow = partnerDb.cycleQueries.selectAllEntries().executeAsList().first { it.date == "2026-01-05" }
                assertEquals(1, partnerBleedRow.intensity, "Partner must not see raw flow intensity when shareFlowIntensity=false")
                assertTrue(partnerRedactedFlow.useSymptomCycleMode)
                assertEquals(2, partnerRedactedFlow.symptomSummary.bleedingAnchors)
                assertEquals(2, partnerRedactedFlow.symptomSummary.symptomOnlyAnchors)
                assertEquals(2, partnerRedactedFlow.symptomSummary.pmsLeadDays)
                assertEquals("High", partnerRedactedFlow.symptomSummary.confidence)

                // 3. Symptoms hidden -> zero symptom leak, empty ring segments
                val (_, partnerNoSymptoms) = syncAndSnapshot(
                    PartnerPermissions(
                        shareCyclePhase = true,
                        shareFlowIntensity = true,
                        shareSymptomsMoods = false,
                        shareBirthControl = true
                    )
                )
                assertEquals(0, partnerNoSymptoms.symptomSummary.episodesTracked)
                assertEquals(0, partnerNoSymptoms.symptomSummary.symptomOnlyAnchors)
                assertEquals(0, partnerNoSymptoms.symptomSummary.pmsLeadDays)
                assertEquals("None", partnerNoSymptoms.symptomSummary.confidence)
                assertTrue(
                    com.bloom.ui.computeSymptomRingSegments(
                        partnerNoSymptoms.symptomSummary.estimatedCycleLength,
                        partnerNoSymptoms.symptomSummary.avgEpisodeDuration.toIntOrNull() ?: 0,
                        partnerNoSymptoms.symptomSummary.pmsLeadDays
                    ).isEmpty()
                )

                // 4. Phase hidden -> HiddenByPartner
                val (_, partnerNoPhase) = syncAndSnapshot(
                    PartnerPermissions(
                        shareCyclePhase = false,
                        shareSymptomsMoods = true,
                        shareBirthControl = true
                    )
                )
                assertEquals(com.bloom.tracker.DashboardVisualState.HiddenByPartner, partnerNoPhase.visualState)
                assertFalse(partnerNoPhase.useSymptomCycleMode)

                // 5. Copper IUD overdue -> Partner gets CopperIudMissedPeriod only when shareBirthControl=true
                ownerDb.cycleQueries.setBirthControlWithReminder("Copper IUD", null, true)
                val (_, partnerCopperShared) = syncAndSnapshot(
                    PartnerPermissions(shareCyclePhase = true, shareBirthControl = true)
                )
                assertTrue(partnerCopperShared.visualState is com.bloom.tracker.DashboardVisualState.CopperIudMissedPeriod)
                val (_, partnerCopperHidden) = syncAndSnapshot(
                    PartnerPermissions(shareCyclePhase = true, shareBirthControl = false)
                )
                assertFalse(partnerCopperHidden.visualState is com.bloom.tracker.DashboardVisualState.CopperIudMissedPeriod)

                // 6. Positive pregnancy test pauses Copper IUD alert only when sharePregnancyTests=true
                ownerDb.cycleQueries.insertPregnancyTest("2026-04-01", "Positive")
                val (ownerPregnant, partnerPregnantShared) = syncAndSnapshot(
                    PartnerPermissions(shareCyclePhase = true, shareBirthControl = true, sharePregnancyTests = true)
                )
                assertTrue(ownerPregnant.hasActivePositivePregnancy)
                assertEquals(com.bloom.tracker.DashboardVisualState.PositivePregnancy(5), ownerPregnant.visualState)
                assertTrue(partnerPregnantShared.hasActivePositivePregnancy)
                assertEquals(com.bloom.tracker.DashboardVisualState.PositivePregnancy(5), partnerPregnantShared.visualState)
                val (_, partnerPregnantHidden) = syncAndSnapshot(
                    PartnerPermissions(shareCyclePhase = true, shareBirthControl = true, sharePregnancyTests = false)
                )
                assertFalse(partnerPregnantHidden.hasActivePositivePregnancy)
                assertTrue(partnerPregnantHidden.visualState is com.bloom.tracker.DashboardVisualState.CopperIudMissedPeriod)
            } finally {
                ownerScope.cancel()
                partnerScope.cancel()
            }
        }
    }
}
