package com.bloom.sync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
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

internal fun releasePersistableSafPermission(context: Context, uriString: String?) {
    val cleanUri = uriString?.trim()
    if (cleanUri.isNullOrEmpty()) return
    runCatching {
        context.contentResolver.releasePersistableUriPermission(
            Uri.parse(cleanUri),
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
    }
}

internal fun buildGoogleDriveInitialUri(existingSafUri: String?): Uri {
    val trimmed = existingSafUri?.trim()
    return if (classifySafStorageProvider(trimmed) == SafStorageLocation.GOOGLE_DRIVE && !trimmed.isNullOrEmpty()) {
        Uri.parse(trimmed)
    } else {
        Uri.parse("content://com.google.android.apps.docs.storage/root/")
    }
}

private fun attachDriveInitialUri(intent: Intent, existingSafUri: String?): Intent {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        intent.putExtra(
            DocumentsContract.EXTRA_INITIAL_URI,
            buildGoogleDriveInitialUri(existingSafUri)
        )
    }
    return intent
}

private fun launchDriveOrWebFallback(
    context: Context,
    storage: SecureStorageManager?,
    fallbackUrl: String
) {
    storage?.setAuthFlowActive(true)
    val appIntent = context.packageManager
        .getLaunchIntentForPackage("com.google.android.apps.docs")
        ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
    if (appIntent != null && runCatching { context.startActivity(appIntent) }.isSuccess) {
        return
    }
    val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUrl)).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(webIntent) }.onFailure {
        storage?.setAuthFlowActive(false)
    }
}

private fun launchSharePlainText(
    context: Context,
    storage: SecureStorageManager?,
    text: String,
    chooserTitle: String
) {
    storage?.setAuthFlowActive(true)
    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    val chooser = Intent.createChooser(sendIntent, chooserTitle).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(chooser) }.onFailure {
        storage?.setAuthFlowActive(false)
    }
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

    val createDocumentContract = remember {
        object : ActivityResultContracts.CreateDocument("application/octet-stream") {
            override fun createIntent(context: Context, input: String): Intent {
                return attachDriveInitialUri(
                    super.createIntent(context, input),
                    currentStorage?.getSafFileUri()
                )
            }
        }
    }

    val createLauncher = rememberLauncherForActivityResult(
        contract = createDocumentContract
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
                if (currentPersistToStorage &&
                    classifySafStorageProvider(persistedUri) != SafStorageLocation.LOCAL_DOWNLOADS_OR_STORAGE
                ) {
                    currentStorage?.saveSafFileUri(persistedUri)
                }
                currentOnFileCreated(persistedUri)
            }
        )
    }

    val openDocumentContract = remember {
        object : ActivityResultContracts.OpenDocument() {
            override fun createIntent(context: Context, input: Array<String>): Intent {
                val intent = super.createIntent(context, input).apply {
                    addFlags(
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                }
                return attachDriveInitialUri(intent, currentStorage?.getSafFileUri())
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
                launchDriveOrWebFallback(context, currentStorage, "https://drive.google.com/drive/my-drive")
            },
            openGoogleDriveSharedWithMe = {
                launchDriveOrWebFallback(context, currentStorage, "https://drive.google.com/drive/shared-with-me")
            },
            sharePlainText = { text, chooserTitle ->
                launchSharePlainText(context, currentStorage, text, chooserTitle)
            },
            releasePermission = { uri ->
                releasePersistableSafPermission(context, uri)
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
