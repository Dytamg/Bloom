package com.bloom.sync

import androidx.compose.runtime.Composable
import com.bloom.storage.SecureStorageManager

enum class SafStorageLocation {
    GOOGLE_DRIVE,
    LOCAL_DOWNLOADS_OR_STORAGE,
    OTHER_CLOUD_OR_PROVIDER,
    NONE
}

private val LOCAL_SAF_AUTHORITIES = setOf(
    "com.android.providers.downloads.documents",
    "com.android.externalstorage.documents",
    "com.android.providers.media.documents",
    "media"
)

fun classifySafStorageProvider(uriString: String?): SafStorageLocation {
    val trimmed = uriString?.trim().orEmpty()
    if (!trimmed.startsWith("content://", ignoreCase = true)) {
        return SafStorageLocation.NONE
    }
    val authority = trimmed.substring("content://".length).substringBefore('/').lowercase()
    return when {
        authority.isBlank() -> SafStorageLocation.NONE
        authority.startsWith("com.google.android.apps.docs.storage") -> SafStorageLocation.GOOGLE_DRIVE
        authority in LOCAL_SAF_AUTHORITIES -> SafStorageLocation.LOCAL_DOWNLOADS_OR_STORAGE
        else -> SafStorageLocation.OTHER_CLOUD_OR_PROVIDER
    }
}

class SafDocumentActions(
    val createSyncFile: (suggestedName: String) -> Unit,
    val openSyncFile: () -> Unit,
    val hasValidPermission: (uriString: String?, requireWrite: Boolean) -> Boolean,
    val openGoogleDriveApp: () -> Unit = {},
    val openGoogleDriveSharedWithMe: () -> Unit = {},
    val sharePlainText: (text: String, chooserTitle: String) -> Unit = { _, _ -> },
    val releasePermission: (String?) -> Unit = {}
)

@Composable
expect fun rememberSafDocumentLauncher(
    onFileCreated: (String) -> Unit,
    onFileOpened: (String) -> Unit,
    storage: SecureStorageManager? = null,
    persistToStorage: Boolean = true
): SafDocumentActions

@Composable
expect fun rememberSyncBlobClient(
    storage: SecureStorageManager
): SyncBlobClient

@Composable
expect fun rememberRecoveryBlobClient(
    storage: SecureStorageManager
): SyncBlobClient
