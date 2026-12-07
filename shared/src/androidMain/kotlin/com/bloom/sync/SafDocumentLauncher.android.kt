package com.bloom.sync

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import com.bloom.storage.SecureStorageManager

internal fun grantPersistableSafPermission(
    requireWrite: Boolean,
    takePersistablePermission: (flags: Int) -> Unit
): Boolean {
    val rwFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    return try {
        takePersistablePermission(rwFlags)
        true
    } catch (_: SecurityException) {
        if (requireWrite) return false
        try {
            takePersistablePermission(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        } catch (_: SecurityException) {
            false
        }
    }
}

internal fun handleSafPickerResult(
    uriString: String?,
    selfPackageName: String,
    requireWrite: Boolean,
    setAuthFlowActive: (Boolean) -> Unit,
    takePersistablePermission: (flags: Int) -> Unit,
    onUriPersisted: (String) -> Unit
): String? {
    setAuthFlowActive(false)
    val cleanUri = uriString?.trim()
    if (cleanUri.isNullOrEmpty()) return null
    val isValidUri = runCatching {
        validateSafUriSchemeAndAuthority(cleanUri, selfPackageName)
    }.isSuccess
    if (!isValidUri) return null
    if (!grantPersistableSafPermission(requireWrite, takePersistablePermission)) return null
    onUriPersisted(cleanUri)
    return cleanUri
}

private fun checkSafUriPermission(
    context: Context,
    uriString: String?,
    requireWrite: Boolean
): Boolean {
    val cleanUri = uriString?.trim()
    if (cleanUri.isNullOrEmpty()) return false
    return runCatching {
        val targetUri = Uri.parse(cleanUri)
        val matched = context.contentResolver.persistedUriPermissions.firstOrNull { it.uri == targetUri }
        matched != null && matched.isReadPermission && (!requireWrite || matched.isWritePermission)
    }.getOrDefault(false)
}

@Composable
actual fun rememberSafDocumentLauncher(
    onFileCreated: (String) -> Unit,
    onFileOpened: (String) -> Unit,
    storage: SecureStorageManager?,
    persistToStorage: Boolean
): SafDocumentActions {
    val context = LocalContext.current
    val currentOnFileCreated by rememberUpdatedState(onFileCreated)
    val currentOnFileOpened by rememberUpdatedState(onFileOpened)
    val currentStorage by rememberUpdatedState(storage)
    val currentPersistToStorage by rememberUpdatedState(persistToStorage)

    val createLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        handleSafPickerResult(
            uriString = uri?.toString(),
            selfPackageName = context.packageName,
            requireWrite = true,
            setAuthFlowActive = { currentStorage?.setAuthFlowActive(it) },
            takePersistablePermission = { flags ->
                if (uri != null) {
                    context.contentResolver.takePersistableUriPermission(uri, flags)
                }
            },
            onUriPersisted = { persistedUri ->
                if (currentPersistToStorage) {
                    currentStorage?.saveSafFileUri(persistedUri)
                }
                currentOnFileCreated(persistedUri)
            }
        )
    }

    val openDocumentContract = remember {
        object : ActivityResultContracts.OpenDocument() {
            override fun createIntent(context: Context, input: Array<String>): Intent {
                return super.createIntent(context, input).apply {
                    addFlags(
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                }
            }
        }
    }

    val openLauncher = rememberLauncherForActivityResult(
        contract = openDocumentContract
    ) { uri ->
        handleSafPickerResult(
            uriString = uri?.toString(),
            selfPackageName = context.packageName,
            requireWrite = false,
            setAuthFlowActive = { currentStorage?.setAuthFlowActive(it) },
            takePersistablePermission = { flags ->
                if (uri != null) {
                    context.contentResolver.takePersistableUriPermission(uri, flags)
                }
            },
            onUriPersisted = { persistedUri ->
                currentOnFileOpened(persistedUri)
            }
        )
    }

    return remember(context, createLauncher, openLauncher) {
        SafDocumentActions(
            createSyncFile = { suggestedName ->
                currentStorage?.setAuthFlowActive(true)
                runCatching { createLauncher.launch(suggestedName) }.onFailure {
                    currentStorage?.setAuthFlowActive(false)
                }
            },
            openSyncFile = {
                currentStorage?.setAuthFlowActive(true)
                runCatching { openLauncher.launch(arrayOf("*/*")) }.onFailure {
                    currentStorage?.setAuthFlowActive(false)
                }
            },
            hasValidPermission = { uriString, requireWrite ->
                checkSafUriPermission(context, uriString, requireWrite)
            },
            openGoogleDriveApp = {
                val intent = context.packageManager
                    .getLaunchIntentForPackage("com.google.android.apps.docs")
                    ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                    ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://drive.google.com")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                runCatching { context.startActivity(intent) }
            }
        )
    }
}

@Composable
actual fun rememberSyncBlobClient(
    storage: SecureStorageManager
): SyncBlobClient {
    val context = LocalContext.current
    return remember(context, storage) {
        SafBlobClient(context.applicationContext) { storage.getSafFileUri() }
    }
}

@Composable
actual fun rememberRecoveryBlobClient(
    storage: SecureStorageManager
): SyncBlobClient {
    val context = LocalContext.current
    return remember(context, storage) {
        SafBlobClient(context.applicationContext) { storage.getRecoverySafUri() }
    }
}
