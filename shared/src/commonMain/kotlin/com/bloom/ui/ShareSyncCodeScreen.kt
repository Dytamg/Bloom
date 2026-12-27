@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.bloom.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bloom.db.BirthControl
import com.bloom.db.CycleEntry
import com.bloom.ffi.RustBridge
import com.bloom.storage.SecureStorageManager
import com.bloom.sync.SAF_SYNC_TARGET_ID
import com.bloom.sync.SafDocumentActions
import com.bloom.sync.SafStorageLocation
import com.bloom.sync.SyncManager
import com.bloom.sync.SyncProviderMode
import com.bloom.sync.SyncRole
import com.bloom.sync.classifySafStorageProvider
import com.bloom.sync.rememberSafDocumentLauncher
import com.bloom.ui.components.DriveMobileDataWalkthroughCard
import com.bloom.ui.components.SafDownloadsBlockedCard
import com.bloom.ui.components.SafPickerNavigationTipBanner
import com.bloom.ui.components.SafSharingStoppedCard
import com.bloom.ui.components.SafStopSharingDialog
import com.bloom.ui.components.SafWizardNavRow
import com.bloom.ui.components.SafWizardProgressHeader
import com.bloom.utils.AppStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Clock

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareSyncCodeScreen(
    ownerId: String,
    storage: SecureStorageManager,
    rustBridge: RustBridge,
    syncManager: SyncManager?,
    birthControl: BirthControl?,
    entries: List<CycleEntry>,
    onBack: () -> Unit,
    onOpenPermissions: () -> Unit,
    activeProviderMode: SyncProviderMode = storage.getSyncProviderMode(),
    onProviderModeChanged: (SyncProviderMode) -> Unit = {}
) {
    val appColors = LocalAppColors.current
    val primaryColor = appColors.primary
    var secretKey by remember { mutableStateOf<ByteArray?>(null) }
    var showCopiedToast by remember { mutableStateOf(false) }

    var safFileUri by remember { mutableStateOf(storage.getSafFileUri()) }
    var safPermissionTick by remember { mutableStateOf(0) }
    var pendingSafUpload by remember { mutableStateOf(false) }
    var rejectedLocalDownload by remember { mutableStateOf(false) }

    var syncCode by remember { mutableStateOf<String?>(null) }
    var codeRemainingSeconds by remember { mutableStateOf(0) }
    var isGenerating by remember { mutableStateOf(false) }
    var isRevoking by remember { mutableStateOf(false) }
    var showRevokeConfirmDialog by remember { mutableStateOf(false) }
    var deleteDriveFileOnStop by remember { mutableStateOf(false) }
    var showStoppedSharingCard by remember { mutableStateOf(false) }
    var stoppedFileWasDeleted by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var isPaired by remember {
        mutableStateOf(
            !storage.getSafFileUri().isNullOrBlank() && storage.getLastSyncTimestamp() > 0L
        )
    }
    var partnerEmailInput by remember { mutableStateOf("") }
    var showEmailCopiedNotice by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val safActionsHolder = remember { arrayOfNulls<SafDocumentActions>(1) }
    val onSafFileLinked: (String) -> Unit = { uri ->
        if (classifySafStorageProvider(uri) == SafStorageLocation.LOCAL_DOWNLOADS_OR_STORAGE) {
            rejectedLocalDownload = true
            syncCode = null
            errorMessage = null
        } else {
            val hasWritePermission = safActionsHolder[0]?.hasValidPermission(uri, true) == true
            if (!hasWritePermission) {
                syncCode = null
                errorMessage = AppStrings.get("saf_owner_write_required")
            } else {
                rejectedLocalDownload = false
                showStoppedSharingCard = false
                storage.saveSafFileUri(uri)
                storage.saveSyncProviderMode(SyncProviderMode.SAF_FILE)
                storage.saveSyncRole(SyncRole.OWNER)
                storage.saveLastUploadedContentHash(null)
                storage.saveLastSyncTimestamp(0L)
                safFileUri = uri
                safPermissionTick++
                syncCode = null
                isPaired = false
                errorMessage = null
                onProviderModeChanged(SyncProviderMode.SAF_FILE)
            }
        }
    }

    val safActions = rememberSafDocumentLauncher(
        onFileCreated = onSafFileLinked,
        onFileOpened = onSafFileLinked,
        storage = storage
    )
    safActionsHolder[0] = safActions

    val hasValidSafFile = remember(safFileUri, safPermissionTick) {
        !safFileUri.isNullOrBlank() && safActions.hasValidPermission(safFileUri, true)
    }
    val storageLocation = classifySafStorageProvider(safFileUri)
    val isSafInCloud = storageLocation != SafStorageLocation.LOCAL_DOWNLOADS_OR_STORAGE &&
        storageLocation != SafStorageLocation.NONE
    var wizardStep by remember {
        mutableStateOf(
            if (isPaired && hasValidSafFile && isSafInCloud) 4
            else if (hasValidSafFile && isSafInCloud) 2
            else 1
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            secretKey?.fill(0)
        }
    }

    LaunchedEffect(Unit) {
        val loadedKey = withContext(Dispatchers.Default) {
            storage.getSyncSecretKey() ?: rustBridge.generateRandomKey().also { generated ->
                if (generated.isNotEmpty()) {
                    storage.saveSyncSecretKey(generated)
                }
            }
        }
        if (loadedKey.isNotEmpty()) {
            secretKey?.fill(0)
            secretKey = loadedKey
        } else {
            errorMessage = AppStrings.get("sync_key_gen_failed")
        }
    }

    LaunchedEffect(syncCode) {
        if (syncCode != null) {
            codeRemainingSeconds = 86_400
            while (codeRemainingSeconds > 0) {
                delay(1_000L)
                codeRemainingSeconds--
            }
        } else {
            codeRemainingSeconds = 0
        }
    }

    LaunchedEffect(syncManager, pendingSafUpload, activeProviderMode) {
        if (!pendingSafUpload) return@LaunchedEffect
        val manager = syncManager ?: return@LaunchedEffect
        if (activeProviderMode != SyncProviderMode.SAF_FILE ||
            storage.getSyncProviderMode() != SyncProviderMode.SAF_FILE
        ) {
            return@LaunchedEffect
        }
        try {
            val uploadedFileId = withContext(Dispatchers.Default) {
                manager.prepareAndUploadPayload()
            }
            if (uploadedFileId == null) {
                errorMessage = AppStrings.get("saf_write_failed")
            } else {
                val generatedCode = withContext(Dispatchers.Default) {
                    val payloadBytes = manager.generateEphemeralPayload(SAF_SYNC_TARGET_ID)
                    payloadBytes.let { bytes ->
                        try {
                            bytes.decodeToString()
                        } finally {
                            bytes.fill(0)
                        }
                    }
                }
                if (generatedCode.isEmpty()) {
                    errorMessage = AppStrings.get("pairing_code_gen_failed")
                } else {
                    storage.saveLastSyncTimestamp(Clock.System.now().toEpochMilliseconds())
                    isPaired = true
                    showCopiedToast = false
                    syncCode = generatedCode
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            errorMessage = AppStrings.get("saf_write_failed")
        } finally {
            pendingSafUpload = false
            isGenerating = false
        }
    }

    val performSafUploadAndGenerate = {
        if (!hasValidSafFile) {
            errorMessage = AppStrings.get("saf_select_file_first")
        } else {
            isGenerating = true
            errorMessage = null
            storage.saveSyncProviderMode(SyncProviderMode.SAF_FILE)
            storage.saveSyncRole(SyncRole.OWNER)
            onProviderModeChanged(SyncProviderMode.SAF_FILE)
            pendingSafUpload = true
        }
    }

    if (showRevokeConfirmDialog) {
        SafStopSharingDialog(
            isBusy = isRevoking,
            deleteFileChecked = deleteDriveFileOnStop,
            onDeleteFileCheckedChange = { deleteDriveFileOnStop = it },
            onConfirm = {
                val deleteRequested = deleteDriveFileOnStop
                showRevokeConfirmDialog = false
                isRevoking = true
                scope.launch {
                    try {
                        handleStopPartnerSharing(
                            syncManager = syncManager,
                            storage = storage,
                            safActions = safActions,
                            previousSafUri = safFileUri,
                            deleteRemoteFile = deleteRequested,
                            currentSecretKey = secretKey,
                            onSuccess = { reloadedKey ->
                                secretKey = reloadedKey
                                safFileUri = null
                                syncCode = null
                                isPaired = false
                                partnerEmailInput = ""
                                errorMessage = null
                                rejectedLocalDownload = false
                                wizardStep = 1
                                stoppedFileWasDeleted = deleteRequested
                                showStoppedSharingCard = true
                                deleteDriveFileOnStop = false
                            },
                            onFailure = {
                                errorMessage = AppStrings.get("revoke_failed")
                            }
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        errorMessage = AppStrings.get("revoke_failed")
                    } finally {
                        isRevoking = false
                    }
                }
            },
            onDismiss = { showRevokeConfirmDialog = false }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        AppStrings.get("pair_with_partner_title"),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    IconButton(
                        onClick = onOpenPermissions,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(Icons.Default.Settings, contentDescription = null, tint = appColors.primaryAccent)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                AppStrings.get("link_your_partner"),
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                color = appColors.textPrimary,
                textAlign = TextAlign.Center
            )
            Text(
                text = AppStrings.get("saf_mode_subtitle"),
                style = MaterialTheme.typography.bodyMedium,
                color = appColors.textSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 8.dp, bottom = 12.dp)
            )

            Text(
                AppStrings.get("pairing_code_lifetime_note"),
                style = MaterialTheme.typography.bodySmall,
                color = appColors.textSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 8.dp).padding(bottom = 20.dp)
            )

            if (errorMessage != null) {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            errorMessage ?: AppStrings.get("saf_write_failed"),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(16.dp))
                        Button(
                            onClick = {
                                if (hasValidSafFile) {
                                    performSafUploadAndGenerate()
                                } else {
                                    errorMessage = null
                                    safActions.createSyncFile("bloom_partner_sync.bloom")
                                }
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            )
                        ) {
                            Text(
                                text = if (hasValidSafFile) {
                                    AppStrings.get("try_again")
                                } else {
                                    AppStrings.get("saf_create_file_btn")
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }

            AnimatedVisibility(visible = showStoppedSharingCard) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    SafSharingStoppedCard(
                        fileWasDeleted = stoppedFileWasDeleted,
                        onOpenGoogleDrive = { safActions.openGoogleDriveApp() },
                        onDismiss = { showStoppedSharingCard = false }
                    )
                    Spacer(Modifier.height(16.dp))
                }
            }

            when {
                syncCode != null -> {
                    SafActiveCodeSection(
                        syncCode = syncCode.orEmpty(),
                        codeRemainingSeconds = codeRemainingSeconds,
                        showCopiedToast = showCopiedToast,
                        onShareCode = { code ->
                            safActions.sharePlainText(
                                AppStrings.get("saf_share_code_message_template").replace("%s", code),
                                AppStrings.get("saf_share_code_sheet_btn")
                            )
                        },
                        onCopyCode = { code ->
                            storage.copyToClipboardSecurely(code)
                            showCopiedToast = true
                            (syncManager?.scope ?: scope).launch {
                                delay(60_000)
                                storage.copyToClipboardSecurely("")
                            }
                        },
                        onOpenGoogleDrive = { safActions.openGoogleDriveApp() }
                    )
                }
                isGenerating && errorMessage == null -> {
                    CircularProgressIndicator(color = appColors.primaryAccent, modifier = Modifier.padding(32.dp))
                    Text(
                        text = AppStrings.get("saf_encrypting_writing"),
                        color = appColors.textSecondary,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                errorMessage == null -> {
                    AnimatedContent(
                        targetState = wizardStep,
                        transitionSpec = { bloomStepTransition(initialState, targetState) },
                        label = "ShareSyncCodeWizardTransition",
                        modifier = Modifier.fillMaxWidth()
                    ) { step ->
                        when (step) {
                            1 -> SafOwnerStep1PickFile(
                                hasValidSafFile = hasValidSafFile,
                                isSafInCloud = isSafInCloud,
                                rejectedLocalDownload = rejectedLocalDownload,
                                onCreateFile = { safActions.createSyncFile("bloom_partner_sync.bloom") },
                                onSelectExistingFile = { safActions.openSyncFile() },
                                onNext = { wizardStep = 2 }
                            )
                            2 -> SafOwnerStep2MobileData(
                                onOpenGoogleDrive = { safActions.openGoogleDriveApp() },
                                onBack = { wizardStep = 1 },
                                onNext = { wizardStep = 3 }
                            )
                            3 -> SafOwnerStep3ShareViewer(
                                partnerEmailInput = partnerEmailInput,
                                showEmailCopiedNotice = showEmailCopiedNotice,
                                onPartnerEmailChanged = {
                                    partnerEmailInput = it
                                    showEmailCopiedNotice = false
                                },
                                onCopyEmailAndOpenDrive = {
                                    val trimmedEmail = partnerEmailInput.trim()
                                    if (trimmedEmail.isNotEmpty()) {
                                        storage.copyToClipboardSecurely(trimmedEmail)
                                        showEmailCopiedNotice = true
                                        scope.launch {
                                            delay(60_000L)
                                            storage.copyToClipboardSecurely("")
                                        }
                                    }
                                    safActions.openGoogleDriveApp()
                                },
                                onBack = { wizardStep = 2 },
                                onNext = { wizardStep = 4 }
                            )
                            else -> SafOwnerStep4GenerateCode(
                                onGenerateCode = { performSafUploadAndGenerate() },
                                onReviewSetupSteps = { wizardStep = 1 },
                                onBack = { wizardStep = 3 }
                            )
                        }
                    }
                }
            }

            if (isPaired || syncCode != null || hasValidSafFile) {
                Spacer(Modifier.height(16.dp))
                if (isRevoking) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
                } else {
                    Button(
                        onClick = {
                            deleteDriveFileOnStop = false
                            showRevokeConfirmDialog = true
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        )
                    ) {
                        Text(
                            AppStrings.get("stop_sharing_btn"),
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
    }
}

private suspend fun handleStopPartnerSharing(
    syncManager: SyncManager?,
    storage: SecureStorageManager,
    safActions: SafDocumentActions,
    previousSafUri: String?,
    deleteRemoteFile: Boolean,
    currentSecretKey: ByteArray?,
    onSuccess: (ByteArray?) -> Unit,
    onFailure: () -> Unit
) {
    val success = withContext(Dispatchers.Default) {
        syncManager?.stopPartnerSharing(deleteRemoteFile = deleteRemoteFile) == true
    }
    if (!success) {
        onFailure()
        return
    }
    if (!previousSafUri.isNullOrBlank() && previousSafUri != storage.getRecoverySafUri()) {
        safActions.releasePermission(previousSafUri)
    }
    currentSecretKey?.fill(0)
    val reloadedKey = withContext(Dispatchers.Default) {
        storage.getSyncSecretKey()
    }
    onSuccess(reloadedKey)
}

@Composable
private fun SafActiveCodeSection(
    syncCode: String,
    codeRemainingSeconds: Int,
    showCopiedToast: Boolean,
    onShareCode: (String) -> Unit,
    onCopyCode: (String) -> Unit,
    onOpenGoogleDrive: () -> Unit
) {
    val appColors = LocalAppColors.current
    val hours = codeRemainingSeconds / 3600
    val mins = ((codeRemainingSeconds % 3600) / 60).toString().padStart(2, '0')
    val secs = (codeRemainingSeconds % 60).toString().padStart(2, '0')
    val formattedRemaining = "${hours.toString().padStart(2, '0')}:$mins:$secs"

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = appColors.surface),
            border = BorderStroke(1.dp, appColors.primary.copy(alpha = 0.2f)),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(AppStrings.get("sync_code_label"), style = MaterialTheme.typography.labelMedium, color = appColors.textSecondary)
                Spacer(Modifier.height(8.dp))
                Text(syncCode, style = MaterialTheme.typography.bodySmall, color = appColors.textPrimary, textAlign = TextAlign.Center, maxLines = 4)
                Spacer(Modifier.height(12.dp))
                Text(
                    text = if (codeRemainingSeconds > 0) {
                        AppStrings.get("pairing_code_expires_in").replace("{0}", formattedRemaining)
                    } else {
                        AppStrings.get("pairing_code_expired_limit")
                    },
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = if (codeRemainingSeconds > 0) appColors.textPrimary else MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(18.dp))
                Button(
                    enabled = codeRemainingSeconds > 0,
                    onClick = { onShareCode(syncCode) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = appColors.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                ) {
                    Icon(Icons.Default.Share, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        AppStrings.get("saf_share_code_sheet_btn"),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    enabled = codeRemainingSeconds > 0,
                    onClick = { onCopyCode(syncCode) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, tint = appColors.textPrimary)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (showCopiedToast) AppStrings.get("copied_toast") else AppStrings.get("copy_code"),
                        color = appColors.textPrimary,
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        Text(
            text = AppStrings.get("saf_share_instruction"),
            style = MaterialTheme.typography.bodySmall,
            color = appColors.textSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 8.dp)
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = AppStrings.get("saf_autosync_timing_note"),
            style = MaterialTheme.typography.bodySmall,
            color = appColors.textSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 8.dp)
        )
        Spacer(Modifier.height(16.dp))
        DriveMobileDataWalkthroughCard(
            onOpenGoogleDrive = onOpenGoogleDrive,
            initiallyExpanded = false
        )
    }
}

@Composable
private fun SafOwnerStep1PickFile(
    hasValidSafFile: Boolean,
    isSafInCloud: Boolean,
    rejectedLocalDownload: Boolean,
    onCreateFile: () -> Unit,
    onSelectExistingFile: () -> Unit,
    onNext: () -> Unit
) {
    val appColors = LocalAppColors.current
    val readyInCloud = hasValidSafFile && isSafInCloud && !rejectedLocalDownload
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        SafWizardProgressHeader(
            currentStep = 1,
            totalSteps = 4,
            stepTitle = AppStrings.get("saf_step1_title"),
            stepLabelFormat = AppStrings.get("saf_wizard_step_format")
        )
        Spacer(Modifier.height(14.dp))
        SafPickerNavigationTipBanner(tipText = AppStrings.get("saf_picker_menu_tip"))
        Spacer(Modifier.height(14.dp))
        if (rejectedLocalDownload) {
            SafDownloadsBlockedCard(
                title = AppStrings.get("saf_wrong_folder_downloads_title"),
                body = AppStrings.get("saf_wrong_folder_downloads_body"),
                buttonText = AppStrings.get("saf_repick_in_drive_btn"),
                onRepickInDrive = onCreateFile
            )
            Spacer(Modifier.height(14.dp))
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = appColors.surface),
            border = BorderStroke(
                1.dp,
                if (readyInCloud) appColors.secondary.copy(alpha = 0.6f) else MaterialTheme.colorScheme.outlineVariant
            )
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                if (readyInCloud) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = appColors.secondaryAccent,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = AppStrings.get("saf_drive_verified_badge"),
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = appColors.secondaryAccent
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = onCreateFile,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                    ) {
                        Text(
                            AppStrings.get("saf_change_file_btn"),
                            color = appColors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else {
                    Button(
                        onClick = onCreateFile,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = appColors.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        )
                    ) {
                        Icon(Icons.AutoMirrored.Filled.NoteAdd, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            AppStrings.get("saf_create_file_btn"),
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    TextButton(
                        onClick = onSelectExistingFile,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) {
                        Text(
                            AppStrings.get("saf_select_existing_btn"),
                            color = appColors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = onNext,
            enabled = readyInCloud,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = appColors.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary
            )
        ) {
            Text(
                AppStrings.get("saf_next_step_btn"),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SafOwnerStep2MobileData(
    onOpenGoogleDrive: () -> Unit,
    onBack: () -> Unit,
    onNext: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        SafWizardProgressHeader(
            currentStep = 2,
            totalSteps = 4,
            stepTitle = AppStrings.get("saf_step2_wifi_title"),
            stepLabelFormat = AppStrings.get("saf_wizard_step_format")
        )
        Spacer(Modifier.height(14.dp))
        DriveMobileDataWalkthroughCard(
            onOpenGoogleDrive = onOpenGoogleDrive,
            isPartner = false,
            initiallyExpanded = true
        )
        Spacer(Modifier.height(16.dp))
        SafWizardNavRow(
            backText = AppStrings.get("saf_back_step_btn"),
            nextText = AppStrings.get("saf_step2_done_next_btn"),
            onBack = onBack,
            onNext = onNext
        )
    }
}

@Composable
private fun SafOwnerStep3ShareViewer(
    partnerEmailInput: String,
    showEmailCopiedNotice: Boolean,
    onPartnerEmailChanged: (String) -> Unit,
    onCopyEmailAndOpenDrive: () -> Unit,
    onBack: () -> Unit,
    onNext: () -> Unit
) {
    val appColors = LocalAppColors.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        SafWizardProgressHeader(
            currentStep = 3,
            totalSteps = 4,
            stepTitle = AppStrings.get("saf_step3_share_viewer_title"),
            stepLabelFormat = AppStrings.get("saf_wizard_step_format")
        )
        Spacer(Modifier.height(14.dp))
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = appColors.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = AppStrings.get("saf_step3_share_viewer_body"),
                    style = MaterialTheme.typography.bodySmall,
                    color = appColors.textPrimary
                )
                Spacer(Modifier.height(14.dp))
                OutlinedTextField(
                    value = partnerEmailInput,
                    onValueChange = onPartnerEmailChanged,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(AppStrings.get("saf_partner_email_label")) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = appColors.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                    )
                )
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = onCopyEmailAndOpenDrive,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = null,
                        tint = appColors.textPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = AppStrings.get("saf_copy_email_open_drive_btn"),
                        color = appColors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (showEmailCopiedNotice) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = AppStrings.get("saf_email_copied_toast"),
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                        color = appColors.secondaryAccent
                    )
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        SafWizardNavRow(
            backText = AppStrings.get("saf_back_step_btn"),
            nextText = AppStrings.get("saf_step3_done_next_btn"),
            onBack = onBack,
            onNext = onNext
        )
    }
}

@Composable
private fun SafOwnerStep4GenerateCode(
    onGenerateCode: () -> Unit,
    onReviewSetupSteps: () -> Unit,
    onBack: () -> Unit
) {
    val appColors = LocalAppColors.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        SafWizardProgressHeader(
            currentStep = 4,
            totalSteps = 4,
            stepTitle = AppStrings.get("saf_step4_ready_title"),
            stepLabelFormat = AppStrings.get("saf_wizard_step_format")
        )
        Spacer(Modifier.height(14.dp))
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = appColors.surface),
            border = BorderStroke(1.dp, appColors.secondary.copy(alpha = 0.5f))
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = appColors.secondaryAccent,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = AppStrings.get("saf_drive_verified_badge"),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = appColors.secondaryAccent
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = AppStrings.get("saf_autosync_timing_note"),
                    style = MaterialTheme.typography.bodySmall,
                    color = appColors.textSecondary
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = onGenerateCode,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = appColors.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary
            )
        ) {
            Text(
                AppStrings.get("saf_generate_code_btn"),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(
                onClick = onBack,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(AppStrings.get("saf_back_step_btn"), color = appColors.textSecondary)
            }
            TextButton(
                onClick = onReviewSetupSteps,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
            ) {
                Text(
                    AppStrings.get("saf_review_setup_steps_btn"),
                    color = appColors.primaryAccent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
