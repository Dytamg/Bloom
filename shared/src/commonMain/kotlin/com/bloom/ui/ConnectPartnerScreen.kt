@file:OptIn(kotlin.time.ExperimentalTime::class)
package com.bloom.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GroupAdd
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bloom.ffi.RustBridge
import com.bloom.storage.SecureStorageManager
import com.bloom.sync.SAF_SYNC_TARGET_ID
import com.bloom.sync.SafDocumentActions
import com.bloom.sync.SafStorageLocation
import com.bloom.sync.classifySafStorageProvider
import com.bloom.sync.rememberSafDocumentLauncher
import com.bloom.ui.components.DriveMobileDataWalkthroughCard
import com.bloom.ui.components.SafDownloadsBlockedCard
import com.bloom.ui.components.SafPickerNavigationTipBanner
import com.bloom.ui.components.SafWizardProgressHeader
import com.bloom.utils.AppStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock

private const val SYNC_CODE_EXPIRATION_MS = 86_400_000L // 24 hours

private data class PendingPartnerConnect(
    val targetFileId: String,
    val secretKey: ByteArray?,
    val safUri: String
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectPartnerScreen(
    rustBridge: RustBridge,
    storage: SecureStorageManager,
    onConnect: (targetFileId: String, secretKey: ByteArray?, safUri: String) -> Unit,
    onBack: () -> Unit
) {
    val appColors = LocalAppColors.current
    val primaryColor = appColors.primary
    var syncCodeInput by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var lockoutRemainingSeconds by remember { mutableStateOf(storage.getSyncCodeLockoutRemainingSeconds()) }
    var isLoading by remember { mutableStateOf(false) }
    var pendingSafKeyBytes by remember { mutableStateOf<ByteArray?>(null) }
    var pendingTargetFileId by remember { mutableStateOf(SAF_SYNC_TARGET_ID) }
    var pendingSafOnboarding by remember { mutableStateOf<PendingPartnerConnect?>(null) }
    var partnerConfirmedDriveCheck by remember { mutableStateOf(false) }
    var partnerRejectedDownloads by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    DisposableEffect(Unit) {
        onDispose {
            pendingSafKeyBytes?.fill(0)
            pendingSafOnboarding?.secretKey?.fill(0)
        }
    }

    LaunchedEffect(pendingSafOnboarding) {
        val pending = pendingSafOnboarding ?: return@LaunchedEffect
        pendingSafOnboarding = null
        onConnect(pending.targetFileId, pending.secretKey, pending.safUri)
    }

    val safActionsHolder = remember { arrayOfNulls<SafDocumentActions>(1) }
    val safActions = rememberSafDocumentLauncher(
        onFileCreated = {},
        onFileOpened = { uri ->
            if (classifySafStorageProvider(uri) == SafStorageLocation.LOCAL_DOWNLOADS_OR_STORAGE) {
                partnerRejectedDownloads = true
                errorMessage = null
                return@rememberSafDocumentLauncher
            }
            val hasReadPermission = safActionsHolder[0]?.hasValidPermission(uri, false) == true
            if (!hasReadPermission) {
                partnerRejectedDownloads = false
                errorMessage = AppStrings.get("saf_partner_permission_failed")
                return@rememberSafDocumentLauncher
            }
            val keyForOnboarding = pendingSafKeyBytes
            pendingSafKeyBytes = null
            partnerRejectedDownloads = false
            errorMessage = null
            pendingSafOnboarding = PendingPartnerConnect(
                targetFileId = pendingTargetFileId,
                secretKey = keyForOnboarding,
                safUri = uri
            )
        },
        storage = storage,
        persistToStorage = false
    )
    safActionsHolder[0] = safActions

    LaunchedEffect(lockoutRemainingSeconds > 0L) {
        while (lockoutRemainingSeconds > 0L) {
            delay(1_000L)
            val remaining = storage.getSyncCodeLockoutRemainingSeconds()
            lockoutRemainingSeconds = remaining
            if (remaining <= 0L && storage.getSyncCodeFailedAttempts() > 0) {
                errorMessage = null
            }
        }
    }

    val recordFailedSyncAttempt: (String) -> Unit = { fallbackMessage ->
        storage.recordSyncCodeFailedAttempt()
        val remaining = storage.getSyncCodeLockoutRemainingSeconds()
        lockoutRemainingSeconds = remaining
        errorMessage = if (remaining > 0L) {
            AppStrings.get("too_many_attempts_wait").replace("{0}", remaining.toString())
        } else {
            fallbackMessage
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(AppStrings.get("connect_title")) },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            pendingSafKeyBytes?.fill(0)
                            pendingSafKeyBytes = null
                            pendingSafOnboarding?.secretKey?.fill(0)
                            pendingSafOnboarding = null
                            onBack()
                        },
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        val partnerStage = when {
            pendingSafKeyBytes == null -> 1
            !partnerConfirmedDriveCheck -> 2
            else -> 3
        }
        AnimatedContent(
            targetState = partnerStage,
            transitionSpec = { bloomStepTransition(initialState, targetState) },
            label = "ConnectPartnerStepTransition",
            modifier = Modifier.fillMaxSize().padding(padding)
        ) { stage ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    if (stage > 1) Icons.Default.FolderOpen else Icons.Default.GroupAdd,
                    contentDescription = null,
                    tint = appColors.primaryAccent,
                    modifier = Modifier.size(64.dp)
                )

                Spacer(Modifier.height(20.dp))

                when (stage) {
                    2 -> SafPartnerDriveCheckStep(
                        onOpenGoogleDriveShared = { safActions.openGoogleDriveSharedWithMe() },
                        onDoneNext = { partnerConfirmedDriveCheck = true },
                        onUseDifferentCode = {
                            pendingSafKeyBytes?.fill(0)
                            pendingSafKeyBytes = null
                            partnerConfirmedDriveCheck = false
                            partnerRejectedDownloads = false
                            errorMessage = null
                        }
                    )
                    3 -> SafPartnerFileStepCard(
                        errorMessage = errorMessage,
                        partnerRejectedDownloads = partnerRejectedDownloads,
                        onSelectSharedFile = { safActions.openSyncFile() },
                        onBackToDriveCheck = {
                            partnerConfirmedDriveCheck = false
                            partnerRejectedDownloads = false
                            errorMessage = null
                        }
                    )
                    else -> {
                    Text(
                        AppStrings.get("enter_details"),
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = appColors.textPrimary
                    )

                    Spacer(Modifier.height(16.dp))

                    Text(
                        AppStrings.get("paste_code_instruction"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = appColors.textSecondary,
                        textAlign = TextAlign.Center
                    )

                    Spacer(Modifier.height(12.dp))

                    Text(
                        AppStrings.get("connect_modes_hint"),
                        style = MaterialTheme.typography.bodySmall,
                        color = appColors.textSecondary,
                        textAlign = TextAlign.Center
                    )

                    Spacer(Modifier.height(36.dp))

                    val activeSupportMessage = if (lockoutRemainingSeconds > 0L) {
                        AppStrings.get("too_many_attempts_wait").replace("{0}", lockoutRemainingSeconds.toString())
                    } else {
                        errorMessage
                    }

                    OutlinedTextField(
                        value = syncCodeInput,
                        onValueChange = {
                            syncCodeInput = it
                            if (lockoutRemainingSeconds <= 0L) {
                                errorMessage = null
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(AppStrings.get("sync_code_field")) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Password
                        ),
                        enabled = !isLoading && lockoutRemainingSeconds <= 0L,
                        isError = activeSupportMessage != null,
                        supportingText = {
                            activeSupportMessage?.let { msg ->
                                Text(
                                    text = msg,
                                    modifier = Modifier.semantics {
                                        liveRegion = LiveRegionMode.Polite
                                    }
                                )
                            }
                        },
                        shape = RoundedCornerShape(16.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = primaryColor,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                        )
                    )

                    Spacer(Modifier.height(32.dp))

                    Button(
                        onClick = {
                            scope.launch {
                                isLoading = true
                                try {
                                    val currentLockout = storage.getSyncCodeLockoutRemainingSeconds()
                                    if (currentLockout > 0L) {
                                        lockoutRemainingSeconds = currentLockout
                                        errorMessage = AppStrings.get("too_many_attempts_wait").replace("{0}", currentLockout.toString())
                                        return@launch
                                    }
                                    val cleanInput = syncCodeInput.trim()
                                    val colonIndex = cleanInput.indexOf(':')
                                    if (colonIndex == -1) {
                                        recordFailedSyncAttempt(AppStrings.get("invalid_format"))
                                        return@launch
                                    }
                                    val ephemeralKey = cleanInput.substring(0, colonIndex)
                                    val ciphertext = cleanInput.substring(colonIndex + 1)

                                    val decoded = withContext(Dispatchers.Default) {
                                        rustBridge.decryptFromSync(ciphertext, ephemeralKey)
                                    }
                                    if (decoded.isEmpty()) {
                                        recordFailedSyncAttempt(AppStrings.get("invalid_code"))
                                        return@launch
                                    }
                                    val parts = decoded.split("|")
                                    if (parts.size == 3) {
                                        val encryptionKeyBase64 = parts[0]
                                        val timestampStr = parts[1]
                                        val fileId = parts[2]

                                        val timestamp = timestampStr.toLongOrNull()
                                        val now = Clock.System.now().toEpochMilliseconds()

                                        // 24 hours (with asymmetric clock skew protection: up to 60s future skew)
                                        if (timestamp != null && (now - timestamp) in -60_000L..SYNC_CODE_EXPIRATION_MS) {
                                            @OptIn(ExperimentalEncodingApi::class)
                                            val keyBytes = withContext(Dispatchers.Default) {
                                                Base64.Default.decode(encryptionKeyBase64)
                                            }
                                            if (keyBytes.size != 32) {
                                                keyBytes.fill(0)
                                                recordFailedSyncAttempt(AppStrings.get("invalid_code"))
                                                return@launch
                                            }
                                            storage.resetSyncCodeFailedAttempts()
                                            lockoutRemainingSeconds = 0L
                                            pendingSafKeyBytes?.fill(0)
                                            pendingSafKeyBytes = keyBytes
                                            pendingTargetFileId = fileId.ifBlank { SAF_SYNC_TARGET_ID }
                                            partnerConfirmedDriveCheck = false
                                            partnerRejectedDownloads = false
                                            errorMessage = null
                                        } else {
                                            recordFailedSyncAttempt(AppStrings.get("expired_code"))
                                        }
                                    } else {
                                        recordFailedSyncAttempt(AppStrings.get("invalid_format"))
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    recordFailedSyncAttempt(AppStrings.get("invalid_code"))
                                } finally {
                                    isLoading = false
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = primaryColor,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        enabled = !isLoading && lockoutRemainingSeconds <= 0L
                    ) {
                        if (isLoading) {
                            CircularProgressIndicator(
                                color = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(24.dp)
                            )
                        } else if (lockoutRemainingSeconds > 0L) {
                            Text(
                                AppStrings.get("locked_seconds").replace("{0}", lockoutRemainingSeconds.toString()),
                                style = MaterialTheme.typography.titleMedium,
                                textAlign = TextAlign.Center
                            )
                        } else {
                            Text(
                                AppStrings.get("connect_button"),
                                style = MaterialTheme.typography.titleMedium,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                    }
                }
            }
        }
    }
}

@Composable
private fun SafPartnerDriveCheckStep(
    onOpenGoogleDriveShared: () -> Unit,
    onDoneNext: () -> Unit,
    onUseDifferentCode: () -> Unit
) {
    val appColors = LocalAppColors.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        SafWizardProgressHeader(
            currentStep = 2,
            totalSteps = 3,
            stepTitle = AppStrings.get("saf_partner_step2_title"),
            stepLabelFormat = AppStrings.get("saf_wizard_step_format")
        )
        Spacer(Modifier.height(14.dp))
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = appColors.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Text(
                text = AppStrings.get("saf_partner_step2_body"),
                style = MaterialTheme.typography.bodySmall,
                color = appColors.textPrimary,
                modifier = Modifier.padding(16.dp)
            )
        }
        Spacer(Modifier.height(14.dp))
        DriveMobileDataWalkthroughCard(
            onOpenGoogleDrive = onOpenGoogleDriveShared,
            isPartner = true,
            initiallyExpanded = true
        )
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = onDoneNext,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = appColors.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary
            )
        ) {
            Text(
                text = AppStrings.get("saf_step2_done_next_btn"),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }
        Spacer(Modifier.height(8.dp))
        TextButton(
            onClick = onUseDifferentCode,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        ) {
            Text(
                AppStrings.get("saf_use_different_code"),
                color = appColors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun SafPartnerFileStepCard(
    errorMessage: String?,
    partnerRejectedDownloads: Boolean,
    onSelectSharedFile: () -> Unit,
    onBackToDriveCheck: () -> Unit
) {
    val appColors = LocalAppColors.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        SafWizardProgressHeader(
            currentStep = 3,
            totalSteps = 3,
            stepTitle = AppStrings.get("saf_select_shared_file"),
            stepLabelFormat = AppStrings.get("saf_wizard_step_format")
        )
        Spacer(Modifier.height(14.dp))
        SafPickerNavigationTipBanner(tipText = AppStrings.get("saf_partner_picker_menu_tip"))
        Spacer(Modifier.height(14.dp))
        if (partnerRejectedDownloads) {
            SafDownloadsBlockedCard(
                title = AppStrings.get("saf_wrong_folder_downloads_title"),
                body = AppStrings.get("saf_partner_wrong_folder_body"),
                buttonText = AppStrings.get("saf_repick_in_drive_btn"),
                onRepickInDrive = onSelectSharedFile
            )
            Spacer(Modifier.height(14.dp))
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = appColors.surface),
            border = BorderStroke(1.dp, appColors.primary.copy(alpha = 0.25f))
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = AppStrings.get("saf_partner_step_body"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = appColors.textSecondary,
                    textAlign = TextAlign.Center
                )
                if (!errorMessage.isNullOrBlank()) {
                    Spacer(Modifier.height(12.dp))
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = errorMessage,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
                Spacer(Modifier.height(20.dp))
                Button(
                    onClick = onSelectSharedFile,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = appColors.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                ) {
                    Icon(Icons.Default.FolderOpen, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        AppStrings.get("saf_select_shared_file"),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
                Spacer(Modifier.height(8.dp))
                TextButton(
                    onClick = onBackToDriveCheck,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Text(
                        AppStrings.get("saf_back_step_btn"),
                        color = appColors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}
