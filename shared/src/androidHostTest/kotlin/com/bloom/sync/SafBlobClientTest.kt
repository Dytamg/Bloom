package com.bloom.sync

import android.content.Intent
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SafBlobClientTest {

    @Test
    fun testTruncateAndWriteToChannelOverwritesLongerFileWithoutTrailingBytes() {
        val tempFile = File.createTempFile("saf_truncate_test_", ".enc")
        try {
            val initialBytes = ByteArray(200) { 'A'.code.toByte() }
            FileOutputStream(tempFile).use { fos ->
                truncateAndWriteToChannel(fos, initialBytes, syncFd = null)
            }
            assertEquals(200L, tempFile.length())

            val shorterBytes = ByteArray(50) { 'B'.code.toByte() }
            FileOutputStream(tempFile, true).use { fos ->
                truncateAndWriteToChannel(fos, shorterBytes, syncFd = null)
            }
            assertEquals(50L, tempFile.length(), "Overwriting 200-byte file with 50 bytes must leave exact 50 bytes")
            assertEquals(shorterBytes.toList(), tempFile.readBytes().toList())
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun testPushAndPullShrinkingOverwriteBehavior() {
        val tempFile = File.createTempFile("saf_shrink_test_", ".enc")
        try {
            val largeData = ByteArray(512) { 'X'.code.toByte() }
            tempFile.writeBytes(largeData)
            assertEquals(512L, tempFile.length())

            val smallData = ByteArray(32) { 'Y'.code.toByte() }
            FileOutputStream(tempFile).use { fos ->
                truncateAndWriteToChannel(fos, smallData, syncFd = null)
            }
            assertEquals(32L, tempFile.length())
            assertEquals(smallData.toList(), tempFile.readBytes().toList())
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun testOversizedBlobStreamRejection() {
        val tempFile = File.createTempFile("saf_oversize_test_", ".enc")
        try {
            val oversized = ByteArray(MAX_SAF_BLOB_BYTES + 1024) { 'Z'.code.toByte() }
            tempFile.writeBytes(oversized)

            tempFile.inputStream().use { input ->
                assertFailsWith<IOException> {
                    readBoundedSafStream(input, MAX_SAF_BLOB_BYTES)
                }
            }
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun testInvalidUriSchemeRejection() {
        assertFailsWith<SafAccessLostException> {
            validateSafUriSchemeAndAuthority("file:///etc/passwd", "com.bloom.android")
        }
        assertFailsWith<SafAccessLostException> {
            validateSafUriSchemeAndAuthority("http://example.com/sync", "com.bloom.android")
        }
    }

    @Test
    fun testConfusedDeputySelfAuthorityUriRejection() {
        assertFailsWith<SafAccessLostException> {
            validateSafUriSchemeAndAuthority("content://com.bloom.android.fileprovider/root/sync", "com.bloom.android")
        }
        assertFailsWith<SafAccessLostException> {
            validateSafUriSchemeAndAuthority("content://com.bloom.android/root/sync", "com.bloom.android")
        }
        assertFailsWith<SafAccessLostException> {
            validateSafUriSchemeAndAuthority("content://com.bloom.android.subprovider/sync", "com.bloom.android")
        }
    }

    @Test
    fun testDeleteSyncBlobGracefulHandling() {
        val result = runCatching {
            deleteSafUriSafely(null)
        }
        assertEquals(true, result.isSuccess)
    }

    @Test
    fun testUploadAndPullPreconditionsWithoutUserId_pureSafMode() {
        val safUri = "content://com.android.externalstorage.documents/document/primary%3ABloom%2Fsync.bloom"
        assertEquals(
            true,
            evaluateUploadPreconditions(
                role = SyncRole.OWNER,
                targetSyncId = null,
                safFileUri = safUri,
                hasSyncKey = true,
                hasPendingUpload = true
            )
        )
        assertEquals(
            false,
            evaluateUploadPreconditions(
                role = SyncRole.PARTNER,
                targetSyncId = SAF_SYNC_TARGET_ID,
                safFileUri = safUri,
                hasSyncKey = true,
                hasPendingUpload = true
            )
        )
        assertEquals(
            false,
            evaluateUploadPreconditions(
                role = SyncRole.OWNER,
                targetSyncId = null,
                safFileUri = null,
                hasSyncKey = true,
                hasPendingUpload = true
            )
        )
        assertEquals(
            true,
            evaluatePullPreconditions(
                role = SyncRole.PARTNER,
                targetSyncId = SAF_SYNC_TARGET_ID,
                safFileUri = safUri,
                hasSyncKey = true
            )
        )
        assertEquals(
            false,
            evaluatePullPreconditions(
                role = SyncRole.OWNER,
                targetSyncId = null,
                safFileUri = safUri,
                hasSyncKey = true
            )
        )
    }

    @Test
    fun testHandleSafPickerResult_ownerCreateDocumentRwSuccessAndClearsAuthFlow() {
        val externalUri = "content://com.google.android.apps.docs.storage/document/acc%3D1%3Bdoc%3D42"
        var authFlowActive = true
        var persistedUri: String? = null
        var safAccessLost = true
        val grantedFlags = mutableListOf<Int>()

        val result = handleSafPickerResult(
            uriString = externalUri,
            selfPackageName = "com.bloom.android",
            requireWrite = true,
            setAuthFlowActive = { authFlowActive = it },
            takePersistablePermission = { flags -> grantedFlags.add(flags) },
            onUriPersisted = { uri ->
                persistedUri = uri
                safAccessLost = false
            }
        )

        assertEquals(externalUri, result)
        assertFalse(authFlowActive)
        assertFalse(safAccessLost)
        assertEquals(externalUri, persistedUri)
        val expectedRw = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        assertEquals(listOf(expectedRw), grantedFlags)
    }

    @Test
    fun testHandleSafPickerResult_ownerRwSecurityExceptionReturnsNullAndDoesNotPersistUri() {
        val externalUri = "content://com.android.externalstorage.documents/document/primary%3ABloom%2Fsync.bloom"
        var authFlowActive = true
        var persistedUri: String? = null

        val result = handleSafPickerResult(
            uriString = externalUri,
            selfPackageName = "com.bloom.android",
            requireWrite = true,
            setAuthFlowActive = { authFlowActive = it },
            takePersistablePermission = { _ -> throw SecurityException("Persistable write grant denied") },
            onUriPersisted = { persistedUri = it }
        )

        assertNull(result)
        assertFalse(authFlowActive)
        assertNull(persistedUri)
    }

    @Test
    fun testHandleSafPickerResult_partnerOpenDocumentRwDeniedFallsBackToReadOnly() {
        val sharedUri = "content://com.google.android.apps.docs.storage/document/shared%3D99"
        var authFlowActive = true
        var persistedUri: String? = null
        val attemptedFlags = mutableListOf<Int>()

        val result = handleSafPickerResult(
            uriString = sharedUri,
            selfPackageName = "com.bloom.android",
            requireWrite = false,
            setAuthFlowActive = { authFlowActive = it },
            takePersistablePermission = { flags ->
                attemptedFlags.add(flags)
                if ((flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0) {
                    throw SecurityException("Read-only shared Drive file")
                }
            },
            onUriPersisted = { persistedUri = it }
        )

        assertEquals(sharedUri, result)
        assertFalse(authFlowActive)
        assertEquals(sharedUri, persistedUri)
        assertEquals(
            listOf(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            ),
            attemptedFlags
        )
    }

    @Test
    fun testHandleSafPickerResult_cancelledPickerClearsAuthFlowAndReturnsNull() {
        var authFlowActive = true
        var persistedUri: String? = null
        var permissionRequested = false

        val result = handleSafPickerResult(
            uriString = null,
            selfPackageName = "com.bloom.android",
            requireWrite = true,
            setAuthFlowActive = { authFlowActive = it },
            takePersistablePermission = { permissionRequested = true },
            onUriPersisted = { persistedUri = it }
        )

        assertNull(result)
        assertFalse(authFlowActive)
        assertNull(persistedUri)
        assertFalse(permissionRequested)
    }

    @Test
    fun testHandleSafPickerResult_selfPackageAuthoritySpoofRejected() {
        val spoofedUris = listOf(
            "content://com.bloom.android.fileprovider/root/sync.bloom",
            "content://com.bloom.android/sync.bloom",
            "file:///data/data/com.bloom.android/files/sync.bloom"
        )
        spoofedUris.forEach { spoofed ->
            var authFlowActive = true
            var persistedUri: String? = null
            var permissionRequested = false

            val result = handleSafPickerResult(
                uriString = spoofed,
                selfPackageName = "com.bloom.android",
                requireWrite = false,
                setAuthFlowActive = { authFlowActive = it },
                takePersistablePermission = { permissionRequested = true },
                onUriPersisted = { persistedUri = it }
            )

            assertNull(result, "Spoofed URI $spoofed must be rejected")
            assertFalse(authFlowActive)
            assertNull(persistedUri)
            assertFalse(permissionRequested)
        }
        assertEquals(5 * 1024 * 1024, MAX_SAF_BLOB_BYTES)
        assertTrue(SecurityException("revoked").let { SafAccessLostException("lost", it).cause is SecurityException })
    }

    @Test
    fun testHandleSafPickerResult_trimsValidUriRejectsBlankAndHandlesTotalPermissionDenial() {
        val cleanUri = "content://com.google.android.apps.docs.storage/document/owner%3Atrimmed"
        var authFlowActive = true
        var persistedUri: String? = null

        // Leading/trailing whitespace is trimmed before persisting
        val trimmedResult = handleSafPickerResult(
            uriString = "  $cleanUri  ",
            selfPackageName = "com.bloom.android",
            requireWrite = true,
            setAuthFlowActive = { authFlowActive = it },
            takePersistablePermission = {},
            onUriPersisted = { persistedUri = it }
        )
        assertEquals(cleanUri, trimmedResult)
        assertEquals(cleanUri, persistedUri)
        assertFalse(authFlowActive)

        // Blank string is rejected cleanly without requesting permission
        var permissionCalled = false
        persistedUri = null
        authFlowActive = true
        val blankResult = handleSafPickerResult(
            uriString = "   ",
            selfPackageName = "com.bloom.android",
            requireWrite = false,
            setAuthFlowActive = { authFlowActive = it },
            takePersistablePermission = { permissionCalled = true },
            onUriPersisted = { persistedUri = it }
        )
        assertNull(blankResult)
        assertFalse(authFlowActive)
        assertFalse(permissionCalled)
        assertNull(persistedUri)

        // When requireWrite=false and BOTH RW and RO persistable grants fail, returns null and skips persist
        authFlowActive = true
        val attempts = mutableListOf<Int>()
        val deniedResult = handleSafPickerResult(
            uriString = cleanUri,
            selfPackageName = "com.bloom.android",
            requireWrite = false,
            setAuthFlowActive = { authFlowActive = it },
            takePersistablePermission = { flags ->
                attempts.add(flags)
                throw SecurityException("All persistable grants denied")
            },
            onUriPersisted = { persistedUri = it }
        )
        assertNull(deniedResult)
        assertFalse(authFlowActive)
        assertNull(persistedUri)
        assertEquals(2, attempts.size)
        assertFalse(grantPersistableSafPermission(requireWrite = false) { throw SecurityException("denied") })
        assertTrue(grantPersistableSafPermission(requireWrite = true) {})
    }

    @Test
    fun testClassifySafStorageProvider_googleDriveLocalOtherAndNone() {
        assertEquals(
            SafStorageLocation.GOOGLE_DRIVE,
            classifySafStorageProvider("content://com.google.android.apps.docs.storage/document/acc%3D1%3Bdoc%3D42")
        )
        assertEquals(
            SafStorageLocation.GOOGLE_DRIVE,
            classifySafStorageProvider("  CONTENT://COM.GOOGLE.ANDROID.APPS.DOCS.STORAGE.LEGACY/document/123  ")
        )

        assertEquals(
            SafStorageLocation.LOCAL_DOWNLOADS_OR_STORAGE,
            classifySafStorageProvider("content://com.android.providers.downloads.documents/document/raw%3A%2Fstorage%2Fsync.bloom")
        )
        assertEquals(
            SafStorageLocation.LOCAL_DOWNLOADS_OR_STORAGE,
            classifySafStorageProvider("content://com.android.externalstorage.documents/document/primary%3ADownload%2Fsync.bloom")
        )
        assertEquals(
            SafStorageLocation.LOCAL_DOWNLOADS_OR_STORAGE,
            classifySafStorageProvider("content://com.android.providers.media.documents/document/document%3A55")
        )
        assertEquals(
            SafStorageLocation.LOCAL_DOWNLOADS_OR_STORAGE,
            classifySafStorageProvider("content://media/external/file/99")
        )

        assertEquals(
            SafStorageLocation.OTHER_CLOUD_OR_PROVIDER,
            classifySafStorageProvider("com.dropbox.android.provider".let { "content://$it/document/1" })
        )
        assertEquals(
            SafStorageLocation.OTHER_CLOUD_OR_PROVIDER,
            classifySafStorageProvider("content://com.microsoft.skydrive.content.StorageAccessProvider/document/42")
        )

        assertEquals(SafStorageLocation.NONE, classifySafStorageProvider(null))
        assertEquals(SafStorageLocation.NONE, classifySafStorageProvider(""))
        assertEquals(SafStorageLocation.NONE, classifySafStorageProvider("   "))
        assertEquals(SafStorageLocation.NONE, classifySafStorageProvider("file:///storage/emulated/0/sync.bloom"))
        assertEquals(SafStorageLocation.NONE, classifySafStorageProvider("https://drive.google.com/file/d/123"))
        assertEquals(SafStorageLocation.NONE, classifySafStorageProvider("content:///noauth/path"))
        assertEquals(SafStorageLocation.NONE, classifySafStorageProvider("content://"))
    }
}
