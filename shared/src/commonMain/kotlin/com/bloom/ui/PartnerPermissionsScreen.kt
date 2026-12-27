package com.bloom.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bloom.ffi.RustBridge
import com.bloom.storage.SecureStorageManager
import com.bloom.sync.PartnerPermissions
import com.bloom.sync.SafStorageLocation
import com.bloom.sync.classifySafStorageProvider
import com.bloom.sync.rememberSafDocumentLauncher
import com.bloom.ui.components.SafLocalBackupWarningNote
import com.bloom.utils.AppStrings

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PartnerPermissionsScreen(
    rustBridge: RustBridge,
    isBiometricsEnabled: Boolean,
    onToggleBiometrics: (Boolean) -> Unit,
    onBack: () -> Unit,
    onSave: (PartnerPermissions) -> Unit = {},
    storage: SecureStorageManager? = null,
    onBackupUriChanged: ((String) -> Unit)? = null
) {
    var permissions by remember { mutableStateOf(rustBridge.getPartnerPermissions()) }
    var recoverySafUri by remember(storage) { mutableStateOf(storage?.getRecoverySafUri()) }
    val primaryColor = LocalAppColors.current.primary

    var showBiometricPrompt by remember { mutableStateOf(0) }

    val safLauncher = storage?.let { safeStorage ->
        rememberSafDocumentLauncher(
            onFileCreated = { uri ->
                safeStorage.saveRecoverySafUri(uri)
                recoverySafUri = uri
                onBackupUriChanged?.invoke(uri)
            },
            onFileOpened = { uri ->
                safeStorage.saveRecoverySafUri(uri)
                recoverySafUri = uri
                onBackupUriChanged?.invoke(uri)
            },
            storage = safeStorage,
            persistToStorage = false
        )
    }

    com.bloom.auth.BiometricPromptEffect(
        trigger = showBiometricPrompt,
        title = "Confirm Fingerprint",
        subtitle = "Verify your biometrics to enable quick unlock.",
        onSuccess = {
            onToggleBiometrics(true)
        },
        onError = {
        }
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Partner Permissions", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)) },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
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
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(20.dp)
        ) {
            Text(
                "Security",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                modifier = Modifier.padding(bottom = 8.dp)
            )
            
            PermissionItem(
                title = "Biometric Unlock",
                description = "Use fingerprint or face unlock to access the app.",
                checked = isBiometricsEnabled,
                onCheckedChange = {
                    if (it) {
                        showBiometricPrompt++
                    } else {
                        onToggleBiometrics(false)
                    }
                }
            )

            Spacer(modifier = Modifier.height(24.dp))

            Text(
                "Partner Sharing",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                modifier = Modifier.padding(bottom = 8.dp)
            )

            Text(
                "Control what data your partner can see. Changes take effect on the next sync.",
                style = MaterialTheme.typography.bodyMedium,
                color = LocalAppColors.current.textSecondary,
                modifier = Modifier.padding(bottom = 24.dp)
            )

            PermissionItem(
                title = "Cycle Phase & Predictions",
                description = "Shares your current phase and next period prediction.",
                enabled = true, // On by default, maybe fixed?
                checked = permissions.shareCyclePhase,
                onCheckedChange = { permissions = permissions.copy(shareCyclePhase = it) }
            )

            PermissionItem(
                title = "Flow Intensity Logs",
                description = "Shares your daily bleeding intensity entries.",
                checked = permissions.shareFlowIntensity,
                onCheckedChange = { permissions = permissions.copy(shareFlowIntensity = it) }
            )

            PermissionItem(
                title = "Symptoms & Moods",
                description = "Shares logged physical and emotional symptoms.",
                checked = permissions.shareSymptomsMoods,
                onCheckedChange = { permissions = permissions.copy(shareSymptomsMoods = it) }
            )

            PermissionItem(
                title = "Birth Control Status",
                description = "Shares pill taken or reminder status.",
                checked = permissions.shareBirthControl,
                onCheckedChange = { permissions = permissions.copy(shareBirthControl = it) }
            )

            PermissionItem(
                title = "Pregnancy Tests",
                description = "Shares your logged pregnancy test results.",
                checked = permissions.sharePregnancyTests,
                onCheckedChange = { permissions = permissions.copy(sharePregnancyTests = it) }
            )

            PermissionItem(
                title = "Sexual Activity Logs",
                description = "Shares your logged sexual relations.",
                checked = permissions.shareSexualActivity,
                onCheckedChange = { permissions = permissions.copy(shareSexualActivity = it) }
            )

            PermissionItem(
                title = AppStrings.get("perm_notes_title"),
                description = AppStrings.get("perm_notes_desc"),
                checked = permissions.shareNotes,
                onCheckedChange = { permissions = permissions.copy(shareNotes = it) }
            )

            PermissionItem(
                title = AppStrings.get("perm_reminders_title"),
                description = AppStrings.get("perm_reminders_desc"),
                checked = permissions.shareReminders,
                onCheckedChange = { permissions = permissions.copy(shareReminders = it) }
            )

            if (storage != null && safLauncher != null) {
                PersonalRecoveryBackupCard(
                    recoverySafUri = recoverySafUri,
                    onSelectBackup = { safLauncher.createSyncFile("bloom_owner_backup.bloom") }
                )
                if (classifySafStorageProvider(recoverySafUri) == SafStorageLocation.LOCAL_DOWNLOADS_OR_STORAGE) {
                    Spacer(modifier = Modifier.height(10.dp))
                    SafLocalBackupWarningNote(
                        warningText = AppStrings.get("saf_recovery_local_warning")
                    )
                }
                Spacer(modifier = Modifier.height(24.dp))
            }

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = {
                    rustBridge.savePartnerPermissions(permissions)
                    onSave(permissions)
                    onBack()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .navigationBarsPadding()
                    .padding(vertical = 8.dp),
                shape = RoundedCornerShape(16.dp),
                contentPadding = PaddingValues(vertical = 16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = primaryColor, contentColor = LocalAppColors.current.onPrimary)
            ) {
                Text("Save Permissions", style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

@Composable
private fun PersonalRecoveryBackupCard(
    recoverySafUri: String?,
    onSelectBackup: () -> Unit
) {
    val appColors = LocalAppColors.current
    val isLinked = !recoverySafUri.isNullOrBlank()
    Card(
        colors = CardDefaults.cardColors(containerColor = Color.White),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(
            1.dp,
            if (isLinked) appColors.secondary.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (isLinked) Icons.Default.CheckCircle else Icons.Default.CloudUpload,
                    contentDescription = null,
                    tint = if (isLinked) appColors.secondaryAccent else appColors.primaryAccent,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Personal Recovery Backup",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = Color(0xFF3E3636)
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = AppStrings.get("recovery_backup_card_body"),
                style = MaterialTheme.typography.bodySmall,
                color = appColors.textSecondary,
                lineHeight = 16.sp
            )
            AnimatedVisibility(
                visible = isLinked,
                enter = fadeIn(tween(200)) + expandVertically(tween(200)),
                exit = fadeOut(tween(180)) + shrinkVertically(tween(180))
            ) {
                Text(
                    text = AppStrings.get("recovery_backup_ready_label"),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = appColors.secondaryAccent,
                    modifier = Modifier.padding(top = 10.dp)
                )
            }
            Spacer(Modifier.height(14.dp))
            OutlinedButton(
                onClick = onSelectBackup,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Text(
                    text = AppStrings.get(
                        if (isLinked) "recovery_backup_change_btn" else "recovery_backup_create_btn"
                    ),
                    color = Color(0xFF3E3636),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
fun PermissionItem(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = Color.White),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)
    ) {
        Row(
            modifier = Modifier.padding(20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Color(0xFF3E3636))
                Text(description, style = MaterialTheme.typography.bodySmall, color = LocalAppColors.current.textSecondary, lineHeight = 16.sp)
            }
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                enabled = enabled,
                colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = LocalAppColors.current.primaryAccent)
            )
        }
    }
}
