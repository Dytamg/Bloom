package com.bloom.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bloom.storage.SecureStorageManager
import com.bloom.sync.SafStorageLocation
import com.bloom.sync.classifySafStorageProvider
import com.bloom.sync.rememberSafDocumentLauncher
import com.bloom.ui.components.SafLocalBackupWarningNote
import com.bloom.utils.AppStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun RecoveryKeyWarningScreen(
    userId: String,
    recoveryKeyBase64: String,
    storage: SecureStorageManager,
    onConfirmed: (String?) -> Unit
) {
    var hasSaved by remember { mutableStateOf(false) }
    var showCopiedId by remember { mutableStateOf(false) }
    var showCopiedKey by remember { mutableStateOf(false) }
    var selectedBackupUri by remember { mutableStateOf<String?>(null) }
    val appColors = LocalAppColors.current
    val primaryColor = appColors.primary
    val scope = rememberCoroutineScope()
    val safLauncher = rememberSafDocumentLauncher(
        onFileCreated = { selectedBackupUri = it },
        onFileOpened = { selectedBackupUri = it },
        storage = storage,
        persistToStorage = false
    )

    val copyWithAutoClear: (String, (Boolean) -> Unit) -> Unit = { secret, setCopied ->
        storage.copyToClipboardSecurely(secret)
        setCopied(true)
        scope.launch {
            delay(3_000L)
            setCopied(false)
        }
        CoroutineScope(Dispatchers.Default).launch {
            delay(60_000L)
            storage.copyToClipboardSecurely("")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .background(MaterialTheme.colorScheme.background)
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(16.dp))

        Icon(
            Icons.Default.Warning,
            contentDescription = null,
            tint = primaryColor,
            modifier = Modifier.size(56.dp)
        )

        Spacer(Modifier.height(20.dp))

        Text(
            AppStrings.get("recovery_warning_title"),
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
            color = appColors.textPrimary,
            textAlign = TextAlign.Center
        )

        Spacer(Modifier.height(12.dp))

        Text(
            AppStrings.get("recovery_warning_subtitle"),
            style = MaterialTheme.typography.bodyMedium,
            color = appColors.textSecondary,
            textAlign = TextAlign.Center
        )

        Spacer(Modifier.height(24.dp))

        // Secure ID Card
        Card(
            colors = CardDefaults.cardColors(containerColor = appColors.surface),
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    AppStrings.get("recovery_secure_id_label"),
                    style = MaterialTheme.typography.labelSmall,
                    color = appColors.textSecondary
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    userId,
                    style = MaterialTheme.typography.headlineMedium.copy(
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 4.sp,
                        fontFamily = FontFamily.Monospace
                    ),
                    color = appColors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = { copyWithAutoClear(userId) { showCopiedId = it } },
                    modifier = Modifier.heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                    ),
                    shape = RoundedCornerShape(12.dp),
                    elevation = ButtonDefaults.buttonElevation(0.dp)
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (showCopiedId) AppStrings.get("copied_to_clipboard") else AppStrings.get("copy_id_btn"),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // 256-bit Recovery Key Card
        Card(
            colors = CardDefaults.cardColors(containerColor = appColors.surface),
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.35f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Icon(
                        Icons.Default.Key,
                        contentDescription = null,
                        tint = primaryColor,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        AppStrings.get("recovery_key_label"),
                        style = MaterialTheme.typography.labelSmall,
                        color = appColors.textSecondary
                    )
                }
                Spacer(Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.background)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = recoveryKeyBase64,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace
                        ),
                        color = appColors.textPrimary,
                        textAlign = TextAlign.Center
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = AppStrings.get("recovery_key_backup_note"),
                    style = MaterialTheme.typography.bodySmall,
                    color = appColors.textSecondary,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = { copyWithAutoClear(recoveryKeyBase64) { showCopiedKey = it } },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                    ),
                    shape = RoundedCornerShape(12.dp),
                    elevation = ButtonDefaults.buttonElevation(0.dp)
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (showCopiedKey) AppStrings.get("copied_to_clipboard") else AppStrings.get("copy_recovery_key_btn"),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        PersonalBackupSetupCard(
            selectedBackupUri = selectedBackupUri,
            onCreateOrChangeBackup = { safLauncher.createSyncFile("bloom_owner_backup.bloom") }
        )

        if (classifySafStorageProvider(selectedBackupUri) == SafStorageLocation.LOCAL_DOWNLOADS_OR_STORAGE) {
            Spacer(Modifier.height(10.dp))
            SafLocalBackupWarningNote(
                warningText = AppStrings.get("saf_recovery_local_warning")
            )
        }

        Spacer(Modifier.height(24.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable(role = Role.Checkbox) { hasSaved = !hasSaved }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(
                checked = hasSaved,
                onCheckedChange = null,
                colors = CheckboxDefaults.colors(checkedColor = primaryColor)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                AppStrings.get("recovery_saved_checkbox"),
                style = MaterialTheme.typography.bodyMedium,
                color = appColors.textPrimary
            )
        }

        Spacer(Modifier.height(24.dp))

        Button(
            onClick = { onConfirmed(selectedBackupUri) },
            enabled = hasSaved,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = primaryColor,
                contentColor = MaterialTheme.colorScheme.onPrimary
            )
        ) {
            Text(
                AppStrings.get("continue_to_pin_btn"),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun PersonalBackupSetupCard(
    selectedBackupUri: String?,
    onCreateOrChangeBackup: () -> Unit
) {
    val appColors = LocalAppColors.current
    val isReady = !selectedBackupUri.isNullOrBlank()
    Card(
        colors = CardDefaults.cardColors(containerColor = appColors.surface),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(
            1.dp,
            if (isReady) appColors.secondary.copy(alpha = 0.6f) else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (isReady) Icons.Default.CheckCircle else Icons.Default.CloudUpload,
                    contentDescription = null,
                    tint = if (isReady) appColors.secondary else appColors.primary,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = AppStrings.get("recovery_backup_card_title"),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = appColors.textPrimary
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = AppStrings.get("recovery_backup_card_body"),
                style = MaterialTheme.typography.bodySmall,
                color = appColors.textSecondary
            )
            AnimatedVisibility(
                visible = isReady,
                enter = fadeIn(tween(200)) + expandVertically(tween(200)),
                exit = fadeOut(tween(180)) + shrinkVertically(tween(180))
            ) {
                Row(
                    modifier = Modifier.padding(top = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = appColors.secondary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = AppStrings.get("recovery_backup_ready_label"),
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = appColors.secondary
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            if (isReady) {
                OutlinedButton(
                    onClick = onCreateOrChangeBackup,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                ) {
                    Text(
                        text = AppStrings.get("recovery_backup_change_btn"),
                        color = appColors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                Button(
                    onClick = onCreateOrChangeBackup,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                    ),
                    elevation = ButtonDefaults.buttonElevation(0.dp)
                ) {
                    Text(
                        text = AppStrings.get("recovery_backup_create_btn"),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}
