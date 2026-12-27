package com.bloom.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bloom.storage.SecureStorageManager
import com.bloom.sync.SafDocumentActions
import com.bloom.sync.rememberSafDocumentLauncher
import com.bloom.utils.AppStrings
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@OptIn(ExperimentalEncodingApi::class)
internal fun decodeValidRecoveryKey(input: String): ByteArray? {
    val trimmed = input.trim()
    if (trimmed.isEmpty()) return null
    val decoded = runCatching { Base64.Default.decode(trimmed) }.getOrNull() ?: return null
    if (decoded.size != 32) {
        decoded.fill(0)
        return null
    }
    return decoded
}

private fun isRecoveryKeyValid(input: String): Boolean {
    val bytes = decodeValidRecoveryKey(input) ?: return false
    bytes.fill(0)
    return true
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InputIdentityScreen(
    storage: SecureStorageManager? = null,
    onRestoreEntered: (userId: String, recoveryKeyBytes: ByteArray, safUri: String) -> Unit,
    onBack: () -> Unit
) {
    var idInput by remember { mutableStateOf("") }
    var recoveryKeyInput by remember { mutableStateOf("") }
    var selectedBackupUri by remember { mutableStateOf<String?>(null) }
    var idError by remember { mutableStateOf<String?>(null) }
    var keyError by remember { mutableStateOf<String?>(null) }
    var fileError by remember { mutableStateOf<String?>(null) }

    val appColors = LocalAppColors.current
    val primaryColor = appColors.primary

    val safActionsHolder = remember { arrayOfNulls<SafDocumentActions>(1) }
    val safActions = rememberSafDocumentLauncher(
        onFileCreated = {},
        onFileOpened = { uri ->
            val hasWrite = safActionsHolder[0]?.hasValidPermission(uri, true) == true
            if (hasWrite) {
                selectedBackupUri = uri
                fileError = null
            } else {
                selectedBackupUri = null
                fileError = AppStrings.get("recovery_restore_write_required")
            }
        },
        storage = storage,
        persistToStorage = false
    )
    safActionsHolder[0] = safActions

    val isIdValid = idInput.length == 8 && idInput.all { it.isLetterOrDigit() }
    val isKeyValid = remember(recoveryKeyInput) { isRecoveryKeyValid(recoveryKeyInput) }
    val hasValidBackupFile = !selectedBackupUri.isNullOrBlank() &&
        safActions.hasValidPermission(selectedBackupUri, true)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        AppStrings.get("restore_account_title"),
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
            Icon(
                Icons.Default.Fingerprint,
                contentDescription = null,
                tint = appColors.primaryAccent,
                modifier = Modifier.size(56.dp)
            )

            Spacer(Modifier.height(20.dp))

            Text(
                AppStrings.get("restore_account_heading"),
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                color = appColors.textPrimary,
                textAlign = TextAlign.Center
            )

            Spacer(Modifier.height(12.dp))

            Text(
                AppStrings.get("restore_account_subtitle"),
                style = MaterialTheme.typography.bodyMedium,
                color = appColors.textSecondary,
                textAlign = TextAlign.Center
            )

            Spacer(Modifier.height(28.dp))

            // 1. Secure ID
            OutlinedTextField(
                value = idInput,
                onValueChange = {
                    if (it.length <= 8) {
                        idInput = it.uppercase()
                        idError = null
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(AppStrings.get("restore_secure_id_label")) },
                singleLine = true,
                isError = idError != null,
                supportingText = idError?.let { msg -> { Text(msg) } },
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = primaryColor,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                )
            )

            Spacer(Modifier.height(16.dp))

            // 2. 256-bit Recovery Key (Base64)
            OutlinedTextField(
                value = recoveryKeyInput,
                onValueChange = {
                    recoveryKeyInput = it
                    keyError = if (it.isNotBlank() && !isRecoveryKeyValid(it)) {
                        AppStrings.get("restore_invalid_recovery_key")
                    } else {
                        null
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(AppStrings.get("restore_recovery_key_label")) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Password
                ),
                isError = keyError != null,
                supportingText = {
                    Text(
                        text = keyError ?: AppStrings.get("restore_recovery_key_hint"),
                        color = if (keyError != null) MaterialTheme.colorScheme.error else appColors.textSecondary
                    )
                },
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = primaryColor,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                )
            )

            Spacer(Modifier.height(16.dp))

            // 3. Backup File (.bloom) picker & status card
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = appColors.surface),
                border = BorderStroke(
                    1.dp,
                    when {
                        fileError != null -> MaterialTheme.colorScheme.error.copy(alpha = 0.6f)
                        hasValidBackupFile -> appColors.secondary.copy(alpha = 0.6f)
                        else -> MaterialTheme.colorScheme.outlineVariant
                    }
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = if (hasValidBackupFile) Icons.Default.CheckCircle else Icons.Default.FolderOpen,
                            contentDescription = null,
                            tint = if (hasValidBackupFile) appColors.secondary else primaryColor,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = if (hasValidBackupFile) {
                                AppStrings.get("restore_backup_file_selected")
                            } else {
                                AppStrings.get("restore_backup_file_not_selected")
                            },
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = appColors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (fileError != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = fileError ?: "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    Spacer(Modifier.height(12.dp))

                    OutlinedButton(
                        onClick = { safActions.openSyncFile() },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                    ) {
                        Icon(
                            Icons.Default.FolderOpen,
                            contentDescription = null,
                            tint = appColors.textPrimary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (hasValidBackupFile) {
                                AppStrings.get("restore_change_backup_file_btn")
                            } else {
                                AppStrings.get("restore_select_backup_file_btn")
                            },
                            color = appColors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }

            Spacer(Modifier.height(28.dp))

            Button(
                onClick = {
                    val uri = selectedBackupUri
                    val decodedKey = decodeValidRecoveryKey(recoveryKeyInput)
                    when {
                        !isIdValid -> {
                            decodedKey?.fill(0)
                            idError = AppStrings.get("restore_invalid_id")
                        }
                        decodedKey == null || decodedKey.size != 32 -> {
                            decodedKey?.fill(0)
                            keyError = AppStrings.get("restore_invalid_recovery_key")
                        }
                        uri.isNullOrBlank() -> {
                            decodedKey.fill(0)
                            fileError = AppStrings.get("restore_backup_file_required")
                        }
                        !safActions.hasValidPermission(uri, true) -> {
                            decodedKey.fill(0)
                            fileError = AppStrings.get("recovery_restore_write_required")
                        }
                        else -> {
                            onRestoreEntered(idInput, decodedKey, uri)
                        }
                    }
                },
                enabled = isIdValid && isKeyValid && hasValidBackupFile,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = primaryColor,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                )
            ) {
                Text(
                    AppStrings.get("restore_submit_btn"),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}
