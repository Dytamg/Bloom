@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.bloom.ui

import kotlinx.datetime.*
import kotlin.time.Clock
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneOrNull
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.bloom.db.BloomDatabase
import com.bloom.db.PregnancyTest
import com.bloom.ffi.RustBridge
import com.bloom.tracker.CycleTracker
import com.bloom.db.CycleEntry
import com.bloom.storage.SecureStorageManager
import com.bloom.auth.SessionManager
import com.bloom.auth.SessionState
import com.bloom.auth.BiometricPromptEffect
import com.bloom.sync.SyncManager
import com.bloom.sync.SyncProviderMode
import com.bloom.sync.SyncRole
import com.bloom.sync.SafDocumentActions
import com.bloom.sync.rememberRecoveryBlobClient
import com.bloom.sync.rememberSafDocumentLauncher
import com.bloom.sync.rememberSyncBlobClient
import com.bloom.utils.AppJson
import com.bloom.utils.AppStrings
import kotlinx.coroutines.withContext
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

import androidx.compose.material.icons.filled.HealthAndSafety
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

sealed class Screen {
    object Home : Screen()
    object Calendar : Screen()
    object Hub : Screen()
    object PartnerPermissions : Screen()
    object ShareSyncCode : Screen()
    object PartnerSettings : Screen()
}

sealed class OnboardingStage {
    open fun clearCredentials() {}
    object Welcome : OnboardingStage()
    data class RecoveryWarning(val userId: String, val secretKey: ByteArray? = null) : OnboardingStage() {
        override fun clearCredentials() {
            secretKey?.fill(0)
        }
    }
    object Restore : OnboardingStage()
    object ConnectPartner : OnboardingStage()
    data class CreatePin(
        val userId: String,
        val isPartner: Boolean = false,
        val isRestore: Boolean = false,
        val secretKey: ByteArray? = null,
        val safUri: String? = null
    ) : OnboardingStage() {
        override fun clearCredentials() {
            secretKey?.fill(0)
        }
    }
    data class BiometricsSetup(
        val userId: String,
        val hash: ByteArray,
        val masterKey: ByteArray,
        val salt: ByteArray,
        val isPartner: Boolean,
        val isRestore: Boolean,
        val secretKey: ByteArray?,
        val safUri: String? = null
    ) : OnboardingStage() {
        override fun clearCredentials() {
            hash.fill(0)
            masterKey.fill(0)
            salt.fill(0)
            secretKey?.fill(0)
        }
    }
}

internal fun resetOnboardingStage(current: OnboardingStage): OnboardingStage {
    current.clearCredentials()
    return OnboardingStage.Welcome
}

private fun onboardingStageOrder(stage: OnboardingStage): Int = when (stage) {
    is OnboardingStage.Welcome -> 0
    is OnboardingStage.RecoveryWarning,
    is OnboardingStage.Restore,
    is OnboardingStage.ConnectPartner -> 1
    is OnboardingStage.CreatePin -> 2
    is OnboardingStage.BiometricsSetup -> 3
}

@Composable
private fun BloomNavBarIcon(icon: ImageVector, selected: Boolean) {
    val scale by animateFloatAsState(
        targetValue = if (selected) 1.08f else 1.0f,
        animationSpec = tween(durationMillis = 180),
        label = "NavIconScale"
    )
    Icon(
        imageVector = icon,
        contentDescription = null,
        modifier = Modifier.graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
    )
}

private fun performFullSessionReset(
    backgroundSyncScheduler: com.bloom.sync.SyncUploadScheduler?,
    storage: SecureStorageManager,
    rustBridge: RustBridge,
    onProviderModeChanged: (SyncProviderMode) -> Unit,
    cycleQueries: com.bloom.db.CycleQueries,
    flushScope: CoroutineScope,
    onOnboardingStageChange: (OnboardingStage) -> Unit,
    onScreenChange: (Screen) -> Unit,
    onShowLogScreenChange: (Boolean) -> Unit,
    sessionManager: SessionManager
) {
    backgroundSyncScheduler?.cancelPartnerPull()
    backgroundSyncScheduler?.cancelPeriodicOwnerUpload()
    backgroundSyncScheduler?.cancelPendingUpload()
    storage.saveSyncRole(SyncRole.NONE)
    storage.saveSafFileUri(null)
    rustBridge.savePartnerPermissions(com.bloom.sync.PartnerPermissions())
    onProviderModeChanged(SyncProviderMode.SAF_FILE)
    flushScope.launch {
        cycleQueries.transaction {
            cycleQueries.deleteAllEntries()
            cycleQueries.deleteAllPregnancyTests()
            cycleQueries.deleteAllReminders()
            cycleQueries.deleteBirthControl()
        }
    }
    onShowLogScreenChange(false)
    onScreenChange(Screen.Home)
    onOnboardingStageChange(OnboardingStage.Welcome)
    sessionManager.reset()
}

private fun isOwnerSyncMode(storage: SecureStorageManager): Boolean {
    return com.bloom.sync.SyncRoleResolver.isOwnerMode(
        role = storage.getSyncRole(),
        targetSyncId = storage.getTargetSyncId(),
        userId = storage.getUserId(),
        safFileUri = storage.getSafFileUri(),
        recoverySafUri = storage.getRecoverySafUri()
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App(
    database: BloomDatabase,
    driver: SqlDriver,
    rustBridge: RustBridge,
    storage: SecureStorageManager,
    notificationScheduler: com.bloom.notifications.NotificationScheduler,
    backgroundSyncScheduler: com.bloom.sync.BackgroundSyncScheduler? = null
) {
    var isInitializing by remember { mutableStateOf(true) }
    var criticalError by remember { mutableStateOf<String?>(null) }
    
    val sessionManager = remember { SessionManager(driver, rustBridge, storage) }
    val sessionState by sessionManager.state.collectAsState()

    val cycleQueries = database.cycleQueries
    val coroutineScope = rememberCoroutineScope { GlobalExceptionHandler }
    val flushScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    val cycleTracker = remember(rustBridge, cycleQueries, coroutineScope, storage) { 
        CycleTracker(rustBridge, cycleQueries, coroutineScope).apply {
            isReadOnlyMode = { !isOwnerSyncMode(storage) }
        }
    }

    var syncProviderMode by remember { mutableStateOf(SyncProviderMode.SAF_FILE) }
    var permsVersion by remember { mutableStateOf(0) }
    val syncBlobClient = rememberSyncBlobClient(storage)
    val recoveryBlobClient = rememberRecoveryBlobClient(storage)
    val syncManager = remember(database, rustBridge, storage, syncBlobClient, recoveryBlobClient, cycleTracker, backgroundSyncScheduler, isInitializing) { 
        if (isInitializing) null else SyncManager(
            database = database,
            rustBridge = rustBridge,
            storage = storage,
            googleDriveManager = syncBlobClient,
            cycleTracker = cycleTracker,
            backgroundSyncScheduler = backgroundSyncScheduler,
            changeDebounceMs = 1_500L,
            recoveryBlobClient = recoveryBlobClient
        ) 
    }

    DisposableEffect(syncManager) {
        onDispose {
            syncManager?.scope?.cancel()
        }
    }

    val isOwnerSession = sessionState is SessionState.Unlocked &&
        !(sessionState as SessionState.Unlocked).isPartner &&
        isOwnerSyncMode(storage)

    LaunchedEffect(syncManager, isOwnerSession, syncProviderMode) {
        if (syncManager != null && isOwnerSession) {
            backgroundSyncScheduler?.schedulePeriodicOwnerUpload()
        }
    }

    // SECURITY: Flush pending outbound changes & Auto-Lock on Background
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentSyncManager by rememberUpdatedState(syncManager)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                val currentState = sessionManager.state.value
                if (!storage.isAuthFlowActive() && currentState is SessionState.Unlocked && !currentState.isPartner) {
                    currentSyncManager?.let { manager ->
                        flushScope.launch {
                            manager.flushPendingChanges()
                        }
                    }
                }
                sessionManager.lock()
            } else if (event == Lifecycle.Event.ON_RESUME) {
                if (storage.isAuthFlowActive()) {
                    storage.setAuthFlowActive(false)
                }
                val currentState = sessionManager.state.value
                if (currentState is SessionState.Unlocked && currentState.isPartner) {
                    storage.getPartnerPermissionsJson()?.let { savedPermsJson ->
                        runCatching {
                            AppJson.decodeFromString<com.bloom.sync.PartnerPermissions>(savedPermsJson)
                        }.getOrNull()?.let { perms ->
                            rustBridge.savePartnerPermissions(perms)
                        }
                    }
                    permsVersion++
                    currentSyncManager?.let { manager ->
                        manager.scope.launch(Dispatchers.IO) {
                            manager.manualRefresh()
                            withContext(Dispatchers.Main) {
                                permsVersion++
                            }
                        }
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
    
    var onboardingStage by remember { mutableStateOf<OnboardingStage>(OnboardingStage.Welcome) }
    LaunchedEffect(sessionState) {
        if (sessionState is SessionState.Onboarding && onboardingStage !is OnboardingStage.Welcome) {
            onboardingStage = resetOnboardingStage(onboardingStage)
        }
    }
    val screenStack = remember { mutableStateListOf<Screen>(Screen.Home) }
    val currentScreen = screenStack.lastOrNull() ?: Screen.Home
    val onScreenChange: (Screen) -> Unit = { newScreen ->
        if (newScreen == Screen.Home) {
            screenStack.clear()
            screenStack.add(Screen.Home)
        } else {
            screenStack.remove(newScreen)
            screenStack.add(newScreen)
        }
    }
    val popBackStack: () -> Unit = {
        if (screenStack.size > 1) {
            screenStack.removeAt(screenStack.lastIndex)
        } else {
            onScreenChange(Screen.Home)
        }
    }
    var showLogScreen by remember { mutableStateOf(false) }

    val latestEntries by remember(isInitializing) {
        if (isInitializing) kotlinx.coroutines.flow.flowOf(emptyList())
        else cycleQueries.selectAllEntries().asFlow().mapToList(Dispatchers.IO)
    }.collectAsState(initial = emptyList())

    val birthControl by remember(isInitializing) {
        if (isInitializing) kotlinx.coroutines.flow.flowOf(null)
        else cycleQueries.getBirthControl().asFlow().mapToOneOrNull(Dispatchers.IO)
    }.collectAsState(initial = null)

    val allPregnancyTests by remember(isInitializing) {
        if (isInitializing) kotlinx.coroutines.flow.flowOf(emptyList())
        else cycleQueries.selectAllPregnancyTests().asFlow().mapToList(Dispatchers.IO)
    }.collectAsState(initial = emptyList())
    val allReminders by remember(isInitializing) {
        if (isInitializing) kotlinx.coroutines.flow.flowOf(emptyList())
        else cycleQueries.selectAllReminders().asFlow().mapToList(Dispatchers.IO)
    }.collectAsState(initial = emptyList())
    var triggerStepUpAuth by remember { mutableStateOf(0) }
    var stepUpFallbackTrigger by remember { mutableStateOf(0) }
    var retryTrigger by remember { mutableStateOf(0) }

    // Initialization Logic Audit: Move to background thread
    LaunchedEffect(retryTrigger) {
        try {
            withContext(Dispatchers.IO) {
                // Perform any necessary disk/native migrations or initial checks here
                // Force load queries to check DB health
                database.cycleQueries.getBirthControl().executeAsOneOrNull()
                
                val savedPermsJson = storage.getPartnerPermissionsJson()
                if (savedPermsJson != null) {
                    try {
                        val perms = com.bloom.utils.AppJson.decodeFromString<com.bloom.sync.PartnerPermissions>(savedPermsJson)
                        rustBridge.savePartnerPermissions(perms)
                    } catch (e: Exception) {
    
                    }
                }
                
                delay(500) // Aesthetic delay for splash
            }

            isInitializing = false
            cycleTracker.refreshCycleState()
        } catch (e: Throwable) {

            criticalError = e.message ?: "Critical initialization failure"
        }
    }

    BiometricPromptEffect(
        trigger = triggerStepUpAuth,
        title = "Confirm Identity",
        subtitle = "Secure authentication required to access Partner settings.",
        onSuccess = {
            onScreenChange(Screen.PartnerPermissions)
        },
        onError = {
            stepUpFallbackTrigger++
        }
    )

    DisposableEffect(Unit) {
        onDispose {
            val currentState = sessionManager.state.value
            if (currentState is SessionState.Unlocked && !currentState.isPartner) {
                currentSyncManager?.let { manager ->
                    flushScope.launch {
                        manager.flushPendingChanges()
                    }
                }
            }
            sessionManager.lock()
        }
    }

    var currentThemeName by remember { mutableStateOf(storage.getThemePreference() ?: "Default") }
    val appColors = if (currentThemeName == "Baby Blue") BabyBlueThemeColors else DefaultThemeColors

    val bloomColorScheme = lightColorScheme(
        primary = appColors.primary,
        onPrimary = appColors.onPrimary,
        primaryContainer = appColors.primary.copy(alpha = 0.2f),
        onPrimaryContainer = appColors.textPrimary,
        secondary = appColors.secondary,
        onSecondary = appColors.onSecondary,
        secondaryContainer = appColors.primary.copy(alpha = 0.2f),
        onSecondaryContainer = appColors.textPrimary,
        tertiary = appColors.secondary,
        onTertiary = appColors.onSecondary,
        tertiaryContainer = appColors.secondaryVariant,
        onTertiaryContainer = appColors.textPrimary,
        background = appColors.background,
        onBackground = appColors.textPrimary,
        surface = appColors.surface,
        onSurface = appColors.textPrimary,
        surfaceVariant = appColors.background,
        onSurfaceVariant = appColors.textSecondary,
        surfaceTint = appColors.primary,
        surfaceContainer = appColors.surface,
        surfaceContainerHigh = appColors.surface,
        surfaceContainerHighest = appColors.surface,
        surfaceContainerLow = appColors.surface,
        surfaceContainerLowest = appColors.surface
    )

    CompositionLocalProvider(LocalAppColors provides appColors) {
        MaterialTheme(colorScheme = bloomColorScheme) {
        Surface(color = MaterialTheme.colorScheme.background) {
            if (criticalError != null) {
                FallbackErrorScreen(message = criticalError ?: "An unexpected error occurred") {
                    criticalError = null
                    isInitializing = true
                    retryTrigger++
                }
            } else if (isInitializing) {
                SplashScreen()
            } else {
                AppContent(
                    sessionState = sessionState,
                    onboardingStage = onboardingStage,
                    onOnboardingStageChange = { newStage ->
                        onboardingStage.clearCredentials()
                        onboardingStage = newStage
                    },
                    currentScreen = currentScreen,
                    onScreenChange = onScreenChange,
                    showLogScreen = showLogScreen,
                    onShowLogScreenChange = { showLogScreen = it },
                    sessionManager = sessionManager,
                    syncManager = syncManager,
                    cycleQueries = cycleQueries,
                    latestEntries = latestEntries,
                    birthControl = birthControl,
                    pregnancyTests = allPregnancyTests,
                    allReminders = allReminders,
                    cycleTracker = cycleTracker,
                    flushScope = flushScope,
                    userId = if (sessionState is SessionState.Unlocked) {
                        val unlocked = sessionState as SessionState.Unlocked
                        if (unlocked.isPartner) storage.getTargetSyncId() ?: "" else storage.getUserId() ?: ""
                    } else "",
                    storage = storage,
                    rustBridge = rustBridge,
                    notificationScheduler = notificationScheduler,
                    backgroundSyncScheduler = backgroundSyncScheduler,
                    onTriggerStepUpAuth = { triggerStepUpAuth++ },
                    stepUpFallbackTrigger = stepUpFallbackTrigger,
                    currentThemeName = currentThemeName,
                    onThemeChange = { newTheme ->
                        currentThemeName = newTheme
                        storage.saveThemePreference(newTheme)
                    },
                    syncProviderMode = syncProviderMode,
                    onProviderModeChanged = { newMode ->
                        syncProviderMode = newMode
                    },
                    permsVersion = permsVersion,
                    onIncrementPermsVersion = { permsVersion++ },
                    canGoBack = screenStack.size > 1,
                    onBack = popBackStack
                )
            }
        }
    }
    }
}

@Composable
fun BloomStartupLoadingSurface() {
    CompositionLocalProvider(LocalAppColors provides DefaultThemeColors) {
        SplashScreen()
    }
}

@Composable
fun SplashScreen() {
    val colors = LocalAppColors.current
    Box(modifier = Modifier.fillMaxSize().background(colors.background), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Default.Favorite, contentDescription = null, tint = colors.primary, modifier = Modifier.size(64.dp))
            Spacer(Modifier.height(24.dp))
            CircularProgressIndicator(color = colors.primary)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalEncodingApi::class)
@Composable
fun AppContent(
    sessionState: SessionState,
    onboardingStage: OnboardingStage,
    onOnboardingStageChange: (OnboardingStage) -> Unit,
    currentScreen: Screen,
    onScreenChange: (Screen) -> Unit,
    showLogScreen: Boolean,
    onShowLogScreenChange: (Boolean) -> Unit,
    sessionManager: SessionManager,
    syncManager: SyncManager?,
    cycleQueries: com.bloom.db.CycleQueries,
    latestEntries: List<CycleEntry>,
    birthControl: com.bloom.db.BirthControl?,
    pregnancyTests: List<PregnancyTest> = emptyList(),
    allReminders: List<com.bloom.db.Reminder> = emptyList(),
    cycleTracker: CycleTracker,
    flushScope: CoroutineScope,
    userId: String,
    storage: SecureStorageManager,
    rustBridge: RustBridge,
    notificationScheduler: com.bloom.notifications.NotificationScheduler,
    backgroundSyncScheduler: com.bloom.sync.SyncUploadScheduler? = null,
    onTriggerStepUpAuth: () -> Unit,
    stepUpFallbackTrigger: Int = 0,
    currentThemeName: String,
    onThemeChange: (String) -> Unit,
    syncProviderMode: SyncProviderMode,
    onProviderModeChanged: (SyncProviderMode) -> Unit,
    permsVersion: Int = 0,
    onIncrementPermsVersion: () -> Unit = {},
    canGoBack: Boolean,
    onBack: () -> Unit
) {
    val appColors = LocalAppColors.current
    var editingEntry by remember { mutableStateOf<CycleEntry?>(null) }
    var editingEndDate by remember { mutableStateOf<String?>(null) }
    var showStepUpPinScreen by remember { mutableStateOf(false) }
    var stepUpFailedAttempts by remember { mutableStateOf(storage.getFailedPinAttempts()) }
    var stepUpLockedUntil by remember { mutableStateOf(storage.getPinLockoutUntil()) }
    val partnerRevoked by (syncManager?.partnerRevoked ?: remember { kotlinx.coroutines.flow.MutableStateFlow(false) }).collectAsState()
    var showPartnerRevokedDialog by remember { mutableStateOf(false) }

    LaunchedEffect(partnerRevoked, sessionState) {
        if (partnerRevoked && sessionState is SessionState.Unlocked && sessionState.isPartner) {
            showPartnerRevokedDialog = true
            performFullSessionReset(
                backgroundSyncScheduler = backgroundSyncScheduler,
                storage = storage,
                rustBridge = rustBridge,
                onProviderModeChanged = onProviderModeChanged,
                cycleQueries = cycleQueries,
                flushScope = flushScope,
                onOnboardingStageChange = onOnboardingStageChange,
                onScreenChange = onScreenChange,
                onShowLogScreenChange = onShowLogScreenChange,
                sessionManager = sessionManager
            )
            syncManager?.clearSyncStatus()
        }
    }

    if (showPartnerRevokedDialog) {
        AlertDialog(
            onDismissRequest = { showPartnerRevokedDialog = false },
            containerColor = appColors.surface,
            title = { Text(AppStrings.get("partner_revoked_title"), fontWeight = FontWeight.Bold) },
            text = { Text(AppStrings.get("partner_revoked_body")) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showPartnerRevokedDialog = false
                        onOnboardingStageChange(OnboardingStage.ConnectPartner)
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(AppStrings.get("partner_revoked_connect_btn"), color = appColors.primary)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showPartnerRevokedDialog = false },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(AppStrings.get("stop_sharing_dismiss_btn"))
                }
            }
        )
    }

    LaunchedEffect(stepUpFallbackTrigger) {
        if (stepUpFallbackTrigger > 0) {
            showStepUpPinScreen = true
        }
    }
    AnimatedContent(
        targetState = sessionState,
        transitionSpec = { bloomSessionTransition() },
        contentKey = { state ->
            when (state) {
                is SessionState.Onboarding -> "onboarding"
                is SessionState.Locked -> "locked"
                is SessionState.Unlocked -> "unlocked_${state.isPartner}"
            }
        },
        label = "SessionStateTransition"
    ) { state ->
        when (state) {
            is SessionState.Onboarding -> {
                AppBackHandler(enabled = onboardingStage !is OnboardingStage.Welcome) {
                    onOnboardingStageChange(OnboardingStage.Welcome)
                }
                AnimatedContent(
                    targetState = onboardingStage,
                    transitionSpec = {
                        bloomStepTransition(
                            initialOrder = onboardingStageOrder(initialState),
                            targetOrder = onboardingStageOrder(targetState)
                        )
                    },
                    contentKey = { it::class.simpleName ?: "stage" },
                    label = "OnboardingStageTransition"
                ) { stage ->
                    when (stage) {
                is OnboardingStage.Welcome -> LoginScreen(
                    onLogin = { id ->
                        val generatedKey = rustBridge.generateRandomKey()
                        onOnboardingStageChange(OnboardingStage.RecoveryWarning(id, generatedKey))
                    },
                    onRestore = { onOnboardingStageChange(OnboardingStage.Restore) },
                    onPartnerConnect = { onOnboardingStageChange(OnboardingStage.ConnectPartner) }
                )
                is OnboardingStage.RecoveryWarning -> {
                    val recoveryKeyBase64 = remember(stage.secretKey) {
                        stage.secretKey?.let { Base64.Default.encode(it) } ?: ""
                    }
                    RecoveryKeyWarningScreen(
                        userId = stage.userId,
                        recoveryKeyBase64 = recoveryKeyBase64,
                        storage = storage,
                        onConfirmed = { recoveryUri ->
                            onOnboardingStageChange(
                                OnboardingStage.CreatePin(
                                    userId = stage.userId,
                                    isPartner = false,
                                    secretKey = stage.secretKey?.copyOf(),
                                    safUri = recoveryUri
                                )
                            )
                        }
                    )
                }
                is OnboardingStage.Restore -> InputIdentityScreen(
                    storage = storage,
                    onRestoreEntered = { id, keyBytes, safUri ->
                        onOnboardingStageChange(
                            OnboardingStage.CreatePin(
                                userId = id,
                                isPartner = false,
                                isRestore = true,
                                secretKey = keyBytes,
                                safUri = safUri
                            )
                        )
                    },
                    onBack = { onOnboardingStageChange(OnboardingStage.Welcome) }
                )
                is OnboardingStage.ConnectPartner -> ConnectPartnerScreen(
                    rustBridge = rustBridge,
                    storage = storage,
                    onConnect = { targetFileId, keyBytes, safUri ->
                        onOnboardingStageChange(
                            OnboardingStage.CreatePin(
                                userId = targetFileId,
                                isPartner = true,
                                secretKey = keyBytes,
                                safUri = safUri
                            )
                        )
                    },
                    onBack = { onOnboardingStageChange(OnboardingStage.Welcome) }
                )
                is OnboardingStage.CreatePin -> CreatePinScreen(
                    rustBridge = rustBridge,
                    onPinCreated = { hash, masterKey, salt ->
                        onOnboardingStageChange(OnboardingStage.BiometricsSetup(
                            userId = stage.userId,
                            hash = hash,
                            masterKey = masterKey,
                            salt = salt,
                            isPartner = stage.isPartner,
                            isRestore = stage.isRestore,
                            secretKey = stage.secretKey?.copyOf(),
                            safUri = stage.safUri
                        ))
                    }
                )
                is OnboardingStage.BiometricsSetup -> {
                    val finishOnboarding: (Boolean) -> Unit = { enableBiometrics ->
                        storage.setBiometricsEnabled(enableBiometrics)
                        if (stage.isPartner || stage.safUri != null) {
                            onProviderModeChanged(SyncProviderMode.SAF_FILE)
                        }
                        sessionManager.completeOnboarding(
                            userId = stage.userId,
                            pinHash = stage.hash,
                            masterKey = stage.masterKey,
                            salt = stage.salt,
                            isRestore = stage.isRestore,
                            secretKey = stage.secretKey,
                            safUri = stage.safUri,
                            isPartner = stage.isPartner,
                            targetSyncId = if (stage.isPartner) stage.userId else null
                        )
                        onOnboardingStageChange(OnboardingStage.Welcome)
                    }
                    BiometricsSetupScreen(
                        onEnable = { finishOnboarding(true) },
                        onSkip = { finishOnboarding(false) }
                    )
                }
                    }
                }
            }
            is SessionState.Locked -> {
            LockScreen(
                rustBridge = rustBridge,
                storage = storage,
                pinHash = storage.getPinHash(),
                onUnlocked = { sessionManager.unlock() },
                onReset = {
                    performFullSessionReset(
                        backgroundSyncScheduler = backgroundSyncScheduler,
                        storage = storage,
                        rustBridge = rustBridge,
                        onProviderModeChanged = onProviderModeChanged,
                        cycleQueries = cycleQueries,
                        flushScope = flushScope,
                        onOnboardingStageChange = onOnboardingStageChange,
                        onScreenChange = onScreenChange,
                        onShowLogScreenChange = onShowLogScreenChange,
                        sessionManager = sessionManager
                    )
                }
            )
        }
        is SessionState.Unlocked -> {
            LaunchedEffect(cycleQueries, syncManager) {
                val flows = buildList {
                    add(cycleQueries.selectAllEntries().asFlow().map { Unit })
                    add(cycleQueries.getBirthControl().asFlow().map { Unit })
                    add(cycleQueries.selectAllPregnancyTests().asFlow().map { Unit })
                    add(cycleQueries.selectAllReminders().asFlow().map { Unit })
                    if (syncManager != null) {
                        add(syncManager.lastSuccessfulSyncWallclock.map { Unit })
                    }
                }
                merge(*flows.toTypedArray()).collect {
                    kotlinx.coroutines.yield()
                    onIncrementPermsVersion()
                }
            }
            val partnerPerms = remember(latestEntries, birthControl, pregnancyTests, permsVersion) {
                rustBridge.getPartnerPermissions()
            }
            var hasPlayedRingSweep by remember(state) { mutableStateOf(false) }
            val dashboardComputation by produceState(
                initialValue = com.bloom.tracker.DashboardComputation.INITIAL,
                key1 = latestEntries,
                key2 = birthControl,
                key3 = partnerPerms
            ) {
                value = withContext(Dispatchers.Default) {
                    val today = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date
                    val cycleStats = com.bloom.tracker.computeCycleStats(latestEntries, today)
                    val bleedingAnalysis = cycleTracker.analyzeHistory(latestEntries)
                    val phase = com.bloom.tracker.resolveDashboardCyclePhase(
                        isPartner = state.isPartner,
                        shareCyclePhase = partnerPerms.shareCyclePhase,
                        latestCycleStartDate = cycleStats.latestCycleStartDate,
                        avgLength = bleedingAnalysis.averageLength,
                        calculatePhase = { startDate, length -> rustBridge.calculatePhase(startDate, length) }
                    )
                    val useSymptomMode = com.bloom.tracker.shouldUseSymptomCycleMode(
                        birthControl = birthControl,
                        cycleStats = cycleStats,
                        bleedingAvgLength = bleedingAnalysis.averageLength,
                        isPartnerView = state.isPartner,
                        shareCyclePhase = partnerPerms.shareCyclePhase
                    )
                    val includeSymptoms = !state.isPartner || partnerPerms.shareSymptomsMoods
                    val symptomSummary = if (useSymptomMode && includeSymptoms) {
                        val rustSymptomAnalysis = cycleTracker.analyzeSymptomCycle(
                            entries = latestEntries,
                            latestBleedingDate = cycleStats.latestBleedingDate,
                            priorCycleLength = bleedingAnalysis.averageLength
                        )
                        com.bloom.tracker.SymptomCycleSummary.fromRustAnalysis(
                            result = rustSymptomAnalysis,
                            includeSymptoms = true
                        )
                    } else {
                        com.bloom.tracker.SymptomCycleSummary.EMPTY
                    }
                    val visualState = com.bloom.tracker.resolveDashboardVisualState(
                        isPartnerView = state.isPartner,
                        shareCyclePhase = partnerPerms.shareCyclePhase,
                        isLoading = false,
                        hasEntries = latestEntries.isNotEmpty(),
                        currentPhase = phase,
                        bleedingCycleStats = cycleStats,
                        bleedingAvgLength = bleedingAnalysis.averageLength,
                        useSymptomCycleMode = useSymptomMode,
                        symptomSummary = symptomSummary,
                        isCopperIud = com.bloom.tracker.isCopperIudMethod(birthControl)
                    )
                    com.bloom.tracker.DashboardComputation(
                        isLoading = false,
                        bleedingAnalysis = bleedingAnalysis,
                        cycleStats = cycleStats,
                        currentPhase = phase,
                        useSymptomCycleMode = useSymptomMode,
                        symptomSummary = symptomSummary,
                        visualState = visualState
                    )
                }
            }

            // Auto-Refresh on Unlock + Foreground Partner Polling
            var hasRunUnlockRefresh by remember(state) { mutableStateOf(false) }
            LaunchedEffect(syncManager, syncProviderMode, state) {
                if (syncManager == null || syncProviderMode != storage.getSyncProviderMode()) {
                    return@LaunchedEffect
                }
                if (!hasRunUnlockRefresh) {
                    hasRunUnlockRefresh = true
                    try {
                        cycleTracker.refreshCycleState()
                        when {
                            state.justRestored -> {
                                withContext(Dispatchers.IO) {
                                    syncManager.restoreOwnerBackup()
                                }
                                cycleTracker.refreshCycleState()
                                onIncrementPermsVersion()
                            }
                            state.isPartner -> {
                                withContext(Dispatchers.IO) {
                                    val forceInitialSaf = syncProviderMode == SyncProviderMode.SAF_FILE &&
                                        storage.getLastSyncTimestamp() == 0L
                                    syncManager.manualRefresh(forceResync = forceInitialSaf)
                                }
                                cycleTracker.refreshCycleState()
                                onIncrementPermsVersion()
                            }
                            !storage.getRecoverySafUri().isNullOrBlank() &&
                                syncManager.lastSuccessfulSyncWallclock.value == 0L -> {
                                withContext(Dispatchers.IO) {
                                    syncManager.prepareAndUploadPayload()
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        println("BloomSync: Startup sync failed: ${e::class.simpleName}: ${e.message}")
                    }
                }
                if (state.isPartner) {
                    while (isActive) {
                        delay(45_000L)
                        try {
                            withContext(Dispatchers.IO) {
                                syncManager.manualRefresh()
                            }
                            cycleTracker.refreshCycleState()
                            onIncrementPermsVersion()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            println("BloomSync: Foreground partner poll failed: ${e::class.simpleName}: ${e.message}")
                        }
                    }
                }
            }
            
            val canAppGoBack = showStepUpPinScreen || showLogScreen || editingEntry != null || canGoBack
            AppBackHandler(enabled = canAppGoBack) {
                if (showStepUpPinScreen) {
                    showStepUpPinScreen = false
                } else if (showLogScreen || editingEntry != null) {
                    onShowLogScreenChange(false)
                    editingEntry = null
                    editingEndDate = null
                } else if (canGoBack) {
                    onBack()
                }
            }

            var cachedLogEntry by remember { mutableStateOf<CycleEntry?>(null) }
            var cachedLogEndDate by remember { mutableStateOf<String?>(null) }
            if (editingEntry != null) {
                cachedLogEntry = editingEntry
                cachedLogEndDate = editingEndDate
            } else if (showLogScreen) {
                cachedLogEntry = null
                cachedLogEndDate = null
            }
            val isLogOverlayVisible = showLogScreen || editingEntry != null

            Box(modifier = Modifier.fillMaxSize()) {
                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    bottomBar = {
                        NavigationBar(
                            containerColor = Color.White.copy(alpha = 0.95f),
                            tonalElevation = 8.dp
                        ) {
                            NavigationBarItem(
                                icon = { BloomNavBarIcon(Icons.Default.Home, currentScreen is Screen.Home) },
                                label = { Text("Home", style = MaterialTheme.typography.labelSmall) },
                                selected = currentScreen is Screen.Home,
                                onClick = { onScreenChange(Screen.Home) },
                                colors = NavigationBarItemDefaults.colors(selectedIconColor = appColors.secondary, indicatorColor = appColors.secondary.copy(alpha=0.1f))
                            )
                            if (!state.isPartner) {
                                NavigationBarItem(
                                    icon = { BloomNavBarIcon(Icons.Default.CalendarMonth, currentScreen is Screen.Calendar) },
                                    label = { Text("Calendar", style = MaterialTheme.typography.labelSmall) },
                                    selected = currentScreen is Screen.Calendar,
                                    onClick = { onScreenChange(Screen.Calendar) },
                                    colors = NavigationBarItemDefaults.colors(selectedIconColor = appColors.secondary, indicatorColor = appColors.secondary.copy(alpha=0.1f))
                                )
                                NavigationBarItem(
                                    icon = { BloomNavBarIcon(Icons.Default.Favorite, currentScreen is Screen.Hub) },
                                    label = { Text("Hub", style = MaterialTheme.typography.labelSmall) },
                                    selected = currentScreen is Screen.Hub,
                                    onClick = { onScreenChange(Screen.Hub) },
                                    colors = NavigationBarItemDefaults.colors(selectedIconColor = appColors.secondary, indicatorColor = appColors.secondary.copy(alpha=0.1f))
                                )
                                NavigationBarItem(
                                    icon = { BloomNavBarIcon(Icons.Default.Group, currentScreen is Screen.ShareSyncCode || currentScreen is Screen.PartnerPermissions) },
                                    label = { Text("Partner", style = MaterialTheme.typography.labelSmall) },
                                    selected = currentScreen is Screen.ShareSyncCode || currentScreen is Screen.PartnerPermissions,
                                    onClick = { 
                                        onScreenChange(Screen.ShareSyncCode)
                                    },
                                    colors = NavigationBarItemDefaults.colors(selectedIconColor = appColors.secondary, indicatorColor = appColors.secondary.copy(alpha=0.1f))
                                )
                            } else {
                                // Partner: show tabs based on owner-granted permissions
                                val showCalendarTab = partnerPerms.shareCyclePhase ||
                                    partnerPerms.shareFlowIntensity ||
                                    partnerPerms.shareSymptomsMoods ||
                                    partnerPerms.shareNotes ||
                                    partnerPerms.shareSexualActivity ||
                                    partnerPerms.sharePregnancyTests
                                if (showCalendarTab) {
                                    NavigationBarItem(
                                        icon = { BloomNavBarIcon(Icons.Default.CalendarMonth, currentScreen is Screen.Calendar) },
                                        label = { Text("Calendar", style = MaterialTheme.typography.labelSmall) },
                                        selected = currentScreen is Screen.Calendar,
                                        onClick = { onScreenChange(Screen.Calendar) },
                                        colors = NavigationBarItemDefaults.colors(selectedIconColor = appColors.secondary, indicatorColor = appColors.secondary.copy(alpha=0.1f))
                                    )
                                }
                                if (partnerPerms.shareBirthControl || partnerPerms.sharePregnancyTests) {
                                    NavigationBarItem(
                                        icon = { BloomNavBarIcon(Icons.Default.Favorite, currentScreen is Screen.Hub) },
                                        label = { Text("Hub", style = MaterialTheme.typography.labelSmall) },
                                        selected = currentScreen is Screen.Hub,
                                        onClick = { onScreenChange(Screen.Hub) },
                                        colors = NavigationBarItemDefaults.colors(selectedIconColor = appColors.secondary, indicatorColor = appColors.secondary.copy(alpha=0.1f))
                                    )
                                }
                            }
                        }
                    }
                ) { padding ->
                    // Auto-redirect partner to Home if they are on the Hub but both permissions are revoked
                    LaunchedEffect(state.isPartner, currentScreen, partnerPerms.shareBirthControl, partnerPerms.sharePregnancyTests) {
                        if (state.isPartner && currentScreen is Screen.Hub) {
                            if (!partnerPerms.shareBirthControl && !partnerPerms.sharePregnancyTests) {
                                onScreenChange(Screen.Home)
                            }
                        }
                    }
                    
                    val syncWarning by (syncManager?.syncWarning ?: kotlinx.coroutines.flow.MutableStateFlow(null)).collectAsState()
                    val safAccessLostFromManager by (syncManager?.safAccessLost ?: kotlinx.coroutines.flow.MutableStateFlow(false)).collectAsState()
                    val lastSuccessfulSyncWallclock by (
                        syncManager?.lastSuccessfulSyncWallclock
                            ?: kotlinx.coroutines.flow.MutableStateFlow(storage.getLastSuccessfulSyncWallclock())
                        ).collectAsState()
                    val syncStatusMsg = syncManager?.syncStatusMessage?.collectAsState()?.value
                    val activeWarning = syncWarning ?: syncStatusMsg
                    val bannerScope = rememberCoroutineScope()
                    var isSyncBannerBusy by remember { mutableStateOf(false) }
                    var safRevision by remember { mutableStateOf(0) }
                    var safResyncRequestId by remember { mutableStateOf(0) }
                    val handledSafResyncId = remember { intArrayOf(0) }
                    var safBannerDismissed by remember { mutableStateOf(false) }
                    var safOwnerWriteError by remember { mutableStateOf<String?>(null) }
                    val isOwner = isOwnerSyncMode(storage)
                    val safActionsHolder = remember { arrayOfNulls<SafDocumentActions>(1) }

                    val onSafAccessRestored: (String) -> Unit = { uri ->
                        val isOwnerWritable = state.isPartner || safActionsHolder[0]?.hasValidPermission(uri, true) == true
                        if (!isOwnerWritable) {
                            safOwnerWriteError = AppStrings.get("saf_owner_write_required")
                            safBannerDismissed = false
                        } else {
                            storage.saveSafFileUri(uri)
                            storage.saveSyncProviderMode(SyncProviderMode.SAF_FILE)
                            storage.saveSyncRole(if (state.isPartner) SyncRole.PARTNER else SyncRole.OWNER)
                            if (!state.isPartner) {
                                storage.saveLastUploadedContentHash(null)
                            }
                            onProviderModeChanged(SyncProviderMode.SAF_FILE)
                            safOwnerWriteError = null
                            safBannerDismissed = false
                            safRevision++
                            syncManager?.clearSyncStatus()
                            safResyncRequestId++
                        }
                    }

                    val safActions = rememberSafDocumentLauncher(
                        onFileCreated = onSafAccessRestored,
                        onFileOpened = onSafAccessRestored,
                        storage = storage
                    )
                    safActionsHolder[0] = safActions

                    LaunchedEffect(syncManager, syncProviderMode, safResyncRequestId) {
                        if (safResyncRequestId <= handledSafResyncId[0]) return@LaunchedEffect
                        val manager = syncManager ?: return@LaunchedEffect
                        if (syncProviderMode != SyncProviderMode.SAF_FILE) return@LaunchedEffect
                        handledSafResyncId[0] = safResyncRequestId
                        withContext(Dispatchers.IO) {
                            if (state.isPartner) {
                                manager.manualRefresh(forceResync = true)
                            } else {
                                manager.prepareAndUploadPayload()
                            }
                        }
                        cycleTracker.refreshCycleState()
                        onIncrementPermsVersion()
                    }

                    val configuredSafUri = storage.getSafFileUri()
                    val hasConfiguredSafSync = !configuredSafUri.isNullOrBlank()
                    LaunchedEffect(safAccessLostFromManager) {
                        if (safAccessLostFromManager) {
                            safBannerDismissed = false
                        }
                    }
                    LaunchedEffect(configuredSafUri) {
                        safBannerDismissed = false
                    }

                    val safPermissionMissing = remember(syncProviderMode, configuredSafUri, isOwner, safRevision) {
                        syncProviderMode == SyncProviderMode.SAF_FILE &&
                            hasConfiguredSafSync &&
                            !safActions.hasValidPermission(configuredSafUri, isOwner)
                    }
                    val showSafAccessLostBanner = (safOwnerWriteError != null) || (
                        syncProviderMode == SyncProviderMode.SAF_FILE &&
                            (safAccessLostFromManager || safPermissionMissing) &&
                            !safBannerDismissed
                        )
                    val isSyncConfigured = state.isPartner ||
                        (syncProviderMode == SyncProviderMode.SAF_FILE && hasConfiguredSafSync)

                    Column(modifier = Modifier.padding(padding).fillMaxSize()) {
                        if (showSafAccessLostBanner) {
                            SafAccessLostBanner(
                                message = safOwnerWriteError ?: activeWarning ?: AppStrings.get("saf_access_lost_banner"),
                                isError = safOwnerWriteError != null,
                                isOwner = isOwner,
                                onReconnect = { safActions.openSyncFile() },
                                onCreateNew = { safActions.createSyncFile("bloom_partner_sync.bloom") },
                                onDismiss = {
                                    safOwnerWriteError = null
                                    safBannerDismissed = true
                                    syncManager?.clearSyncStatus()
                                }
                            )
                        }

                        // Unified Drive sync warning banner
                        if (activeWarning != null && !showSafAccessLostBanner) {
                            val isClockSkewOrRollback = activeWarning.contains("force resync", ignoreCase = true) ||
                                activeWarning.contains("clock", ignoreCase = true) ||
                                activeWarning.contains("older than last sync", ignoreCase = true)

                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                shape = RoundedCornerShape(12.dp),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            Icons.Default.Warning,
                                            contentDescription = AppStrings.get("sync_warning_cd"),
                                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Text(
                                            text = activeWarning,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Medium,
                                            modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                                        )
                                        IconButton(
                                            onClick = { syncManager?.clearSyncStatus() },
                                            modifier = Modifier.size(48.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.Close,
                                                contentDescription = AppStrings.get("sync_banner_dismiss"),
                                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                    if (syncManager != null) {
                                        Spacer(Modifier.height(8.dp))
                                        Row(
                                            horizontalArrangement = Arrangement.End,
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            when {
                                                isClockSkewOrRollback -> {
                                                    Button(
                                                        enabled = !isSyncBannerBusy,
                                                        onClick = {
                                                            isSyncBannerBusy = true
                                                            bannerScope.launch {
                                                                try {
                                                                    withContext(Dispatchers.IO) {
                                                                        syncManager.forceResync()
                                                                    }
                                                                    cycleTracker.refreshCycleState()
                                                                    onIncrementPermsVersion()
                                                                } finally {
                                                                    isSyncBannerBusy = false
                                                                }
                                                            }
                                                        },
                                                        colors = ButtonDefaults.buttonColors(
                                                            containerColor = MaterialTheme.colorScheme.primary,
                                                            contentColor = MaterialTheme.colorScheme.onPrimary
                                                        ),
                                                        shape = RoundedCornerShape(8.dp),
                                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                                        modifier = Modifier.heightIn(min = 48.dp)
                                                    ) {
                                                        Text(
                                                            AppStrings.get("sync_banner_force_resync"),
                                                            style = MaterialTheme.typography.labelMedium
                                                        )
                                                    }
                                                }
                                                else -> {
                                                    Button(
                                                        enabled = !isSyncBannerBusy,
                                                        onClick = {
                                                            isSyncBannerBusy = true
                                                            bannerScope.launch {
                                                                try {
                                                                    withContext(Dispatchers.IO) {
                                                                        if (state.isPartner) {
                                                                            syncManager.manualRefresh()
                                                                        } else {
                                                                            syncManager.prepareAndUploadPayload() ?: syncManager.manualRefresh()
                                                                        }
                                                                    }
                                                                    cycleTracker.refreshCycleState()
                                                                    onIncrementPermsVersion()
                                                                } finally {
                                                                    isSyncBannerBusy = false
                                                                }
                                                            }
                                                        },
                                                        colors = ButtonDefaults.buttonColors(
                                                            containerColor = MaterialTheme.colorScheme.primary,
                                                            contentColor = MaterialTheme.colorScheme.onPrimary
                                                        ),
                                                        shape = RoundedCornerShape(8.dp),
                                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                                        modifier = Modifier.heightIn(min = 48.dp)
                                                    ) {
                                                        Text(
                                                            AppStrings.get("sync_banner_retry"),
                                                            style = MaterialTheme.typography.labelMedium
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        AnimatedContent(
                            targetState = currentScreen,
                            transitionSpec = { bloomScreenTransition(initialState, targetState) },
                            label = "TabMenuSlideTransition",
                            modifier = Modifier.fillMaxSize()
                        ) { targetScreen ->
                            Box(modifier = Modifier.fillMaxSize().background(appColors.background)) {
                            val isNoBleedDefault = dashboardComputation.useSymptomCycleMode ||
                                (latestEntries.none { (it.intensity ?: 0) > 0 } &&
                                    com.bloom.tracker.isAmenorrheicBirthControl(birthControl))
                            when (targetScreen) {
                                is Screen.Home -> MainDashboard(
                                    cycleTracker = cycleTracker,
                                    birthControl = birthControl,
                                    userId = userId,
                                    isPartnerView = state.isPartner,
                                    syncManager = syncManager,
                                    partnerPerms = partnerPerms,
                                    onSyncComplete = { onIncrementPermsVersion() },
                                    allReminders = allReminders,
                                    dashboardComputation = dashboardComputation,
                                    hasPlayedRingSweep = hasPlayedRingSweep,
                                    onInitialSweepStarted = { hasPlayedRingSweep = true },
                                    onOpenHub = { onScreenChange(Screen.Hub) },
                                    onLogClick = {
                                        if (latestEntries.none { (it.intensity ?: 0) > 0 } || isNoBleedDefault) {
                                            val todayStr = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date.toString()
                                            editingEntry = CycleEntry(
                                                id = 0L,
                                                date = todayStr,
                                                intensity = if (isNoBleedDefault) 0 else 3,
                                                notes = "",
                                                sexualRelations = null,
                                                painLevel = null,
                                                symptoms = ""
                                            )
                                            editingEndDate = todayStr
                                        }
                                        onShowLogScreenChange(true)
                                    },
                                    onSettingsClick = { 
                                        if (state.isPartner) {
                                            onScreenChange(Screen.PartnerSettings)
                                        } else {
                                            onTriggerStepUpAuth()
                                        }
                                    },
                                    onPairClick = { onScreenChange(Screen.ShareSyncCode) },
                                    currentThemeName = currentThemeName,
                                    onThemeChange = onThemeChange,
                                    notificationScheduler = notificationScheduler,
                                    isSyncConfigured = isSyncConfigured,
                                    syncProviderMode = syncProviderMode
                                )
                                is Screen.Calendar -> {
                                    val hasCalPerms = partnerPerms.shareCyclePhase ||
                                        partnerPerms.shareFlowIntensity ||
                                        partnerPerms.shareSymptomsMoods ||
                                        partnerPerms.shareNotes ||
                                        partnerPerms.shareSexualActivity ||
                                        partnerPerms.sharePregnancyTests
                                    if (state.isPartner && !hasCalPerms) {
                                        LaunchedEffect(Unit) { onScreenChange(Screen.Home) }
                                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("Access revoked by partner") }
                                    } else {
                                        val visiblePregnancyTests = remember(pregnancyTests, state.isPartner, partnerPerms.sharePregnancyTests) {
                                            if (state.isPartner && !partnerPerms.sharePregnancyTests) emptyList() else pregnancyTests
                                        }
                                        CalendarScreen(
                                            cycleTracker = cycleTracker, 
                                            entries = latestEntries,
                                            isPartner = state.isPartner,
                                            partnerPerms = partnerPerms,
                                            onEditEntry = { entry, end -> 
                                                editingEntry = entry
                                                editingEndDate = end
                                            },
                                            onDeleteEntry = if (state.isPartner) {{ /* read-only */ }} else {{ cycleTracker.deleteEntry(it) }},
                                            onDeleteEntries = if (state.isPartner) {{ /* read-only */ }} else {{ cycleTracker.deleteEntries(it) }},
                                            pregnancyTests = visiblePregnancyTests,
                                            onSavePregnancyTest = { existing, date, res ->
                                                if (!state.isPartner) {
                                                    cycleTracker.savePregnancyTest(
                                                        date = date,
                                                        result = res,
                                                        notes = null,
                                                        existingDate = existing?.date
                                                    )
                                                }
                                            },
                                            onDeletePregnancyTest = { test ->
                                                if (!state.isPartner) {
                                                    cycleTracker.deletePregnancyTest(test.date)
                                                }
                                            },
                                            defaultLogIntensity = if (isNoBleedDefault) 0 else 3
                                        )
                                    }
                                }
                                is Screen.Hub -> {
                                    val hasHubPerms = partnerPerms.shareBirthControl || partnerPerms.sharePregnancyTests
                                    if (state.isPartner && !hasHubPerms) {
                                        LaunchedEffect(Unit) { onScreenChange(Screen.Home) }
                                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("Access revoked by partner") }
                                    } else {
                                        HealthHubScreen(
                                            currentMethod = birthControl?.takeIf { it.isActive != false && !it.type.equals("None", ignoreCase = true) }?.type,
                                            onMethodSelected = if (state.isPartner) { {} } else { { type ->
                                                if (type.equals("None", ignoreCase = true)) {
                                                    cycleTracker.saveBirthControl("None", null, false)
                                                } else {
                                                    cycleTracker.saveBirthControl(type, null, true)
                                                }
                                                allReminders
                                                    .filter { !it.type.replace(" ", "").equals("PregnancyTest", ignoreCase = true) }
                                                    .forEach { reminder ->
                                                        notificationScheduler.cancelNotification(
                                                            com.bloom.notifications.reminderNotificationId(reminder.type, reminder.frequency)
                                                        )
                                                        cycleTracker.deleteReminder(reminder.id)
                                                    }
                                            } },
                                            isPartner = state.isPartner,
                                            partnerPerms = partnerPerms,
                                            queries = cycleQueries,
                                            cycleTracker = cycleTracker,
                                            notificationScheduler = notificationScheduler
                                        )
                                    }
                                }
                                is Screen.PartnerPermissions -> if (state.isPartner) { LaunchedEffect(Unit) { onScreenChange(Screen.Home) } } else PartnerPermissionsScreen(
                                    rustBridge = rustBridge,
                                    isBiometricsEnabled = storage.isBiometricsEnabled(),
                                    onToggleBiometrics = { enabled ->
                                        storage.setBiometricsEnabled(enabled)
                                    },
                                    onBack = onBack,
                                    onSave = { perms ->
                                        onIncrementPermsVersion()
                                        val manager = syncManager
                                        if (manager != null) {
                                            manager.scope.launch {
                                                manager.onPartnerPermissionsUpdated(perms)
                                            }
                                        } else {
                                            rustBridge.savePartnerPermissions(perms)
                                            storage.savePartnerPermissionsJson(AppJson.encodeToString(perms))
                                            storage.setPendingSyncUpload(true)
                                        }
                                    },
                                    storage = storage,
                                    onBackupUriChanged = {
                                        syncManager?.let { manager ->
                                            manager.scope.launch {
                                                manager.prepareAndUploadPayload()
                                            }
                                        }
                                    }
                                )
                                is Screen.PartnerSettings -> if (!state.isPartner) { LaunchedEffect(Unit) { onScreenChange(Screen.Home) } } else PartnerSettingsScreen(
                                    partnerPerms = partnerPerms,
                                    syncProviderMode = syncProviderMode,
                                    hasValidSafPermission = !safPermissionMissing,
                                    lastSuccessfulSyncWallclock = lastSuccessfulSyncWallclock,
                                    isPartner = state.isPartner,
                                    onReconnectSafFile = { safActions.openSyncFile() },
                                    onOpenGoogleDrive = { safActions.openGoogleDriveApp() },
                                    onBack = onBack,
                                    onDisconnect = {
                                        performFullSessionReset(
                                            backgroundSyncScheduler = backgroundSyncScheduler,
                                            storage = storage,
                                            rustBridge = rustBridge,
                                            onProviderModeChanged = onProviderModeChanged,
                                            cycleQueries = cycleQueries,
                                            flushScope = flushScope,
                                            onOnboardingStageChange = onOnboardingStageChange,
                                            onScreenChange = onScreenChange,
                                            onShowLogScreenChange = onShowLogScreenChange,
                                            sessionManager = sessionManager
                                        )
                                    }
                                )
                                is Screen.ShareSyncCode -> if (state.isPartner) { LaunchedEffect(Unit) { onScreenChange(Screen.Home) } } else ShareSyncCodeScreen(
                                    ownerId = userId,
                                    storage = storage,
                                    rustBridge = rustBridge,
                                    syncManager = syncManager,
                                    birthControl = birthControl,
                                    entries = latestEntries,
                                    onBack = onBack,
                                    onOpenPermissions = { onTriggerStepUpAuth() },
                                    activeProviderMode = syncProviderMode,
                                    onProviderModeChanged = onProviderModeChanged
                                )
                            }
                            }
                        }
                    } // Column
                }

                AnimatedVisibility(
                    visible = isLogOverlayVisible && !showStepUpPinScreen,
                    enter = bloomOverlayEnter(),
                    exit = bloomOverlayExit()
                ) {
                    Scaffold(containerColor = MaterialTheme.colorScheme.background) { overlayPadding ->
                        Box(modifier = Modifier.padding(overlayPadding).fillMaxSize()) {
                            LogEntryScreen(
                                initialEntry = cachedLogEntry,
                                initialEndDate = cachedLogEndDate,
                                isReadOnly = state.isPartner,
                                onSave = { startDate, endDate, intensity, notes, sexualRelations, painLevel, symptoms ->
                                    if (!state.isPartner) {
                                        cycleTracker.logNewPeriodRange(
                                            kotlinx.datetime.LocalDate.parse(startDate),
                                            kotlinx.datetime.LocalDate.parse(endDate),
                                            intensity, notes, sexualRelations, painLevel, symptoms
                                        )
                                    }
                                    onShowLogScreenChange(false)
                                    editingEntry = null
                                    editingEndDate = null
                                },
                                onCancel = {
                                    onShowLogScreenChange(false)
                                    editingEntry = null
                                    editingEndDate = null
                                }
                            )
                        }
                    }
                }

                AnimatedVisibility(
                    visible = showStepUpPinScreen,
                    enter = bloomOverlayEnter(),
                    exit = bloomOverlayExit()
                ) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        stepUpLockedUntil = storage.getPinLockoutUntil()
                        stepUpFailedAttempts = storage.getFailedPinAttempts()
                        val stepUpNow = Clock.System.now().toEpochMilliseconds()
                        if (stepUpFailedAttempts >= 5 && stepUpNow < stepUpLockedUntil) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(
                                    "Too many failed attempts. Please wait 30 seconds.",
                                    color = Color.Red,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    modifier = Modifier.padding(32.dp)
                                )
                            }
                        } else {
                            LockScreen(
                                rustBridge = rustBridge,
                                storage = storage,
                                pinHash = storage.getPinHash(),
                                onUnlocked = {
                                    stepUpFailedAttempts = 0
                                    storage.saveFailedPinAttempts(0)
                                    storage.savePinLockoutUntil(0L)
                                    showStepUpPinScreen = false
                                    onScreenChange(Screen.PartnerPermissions)
                                },
                                onReset = {
                                    stepUpFailedAttempts++
                                    storage.saveFailedPinAttempts(stepUpFailedAttempts)
                                    if (stepUpFailedAttempts >= 5) {
                                        stepUpLockedUntil = Clock.System.now().toEpochMilliseconds() + 30_000L
                                        storage.savePinLockoutUntil(stepUpLockedUntil)
                                    }
                                    showStepUpPinScreen = false
                                }
                            )
                        }
                    }
                }
            }
        }
    }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SafAccessLostBanner(
    message: String,
    isError: Boolean,
    isOwner: Boolean,
    onReconnect: () -> Unit,
    onCreateNew: () -> Unit,
    onDismiss: () -> Unit
) {
    val containerColor = if (isError) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = if (isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }
    val actionContainerColor = if (isError) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.primary
    }
    val actionContentColor = if (isError) {
        MaterialTheme.colorScheme.onError
    } else {
        MaterialTheme.colorScheme.onPrimary
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = AppStrings.get("sync_warning_cd"),
                    tint = contentColor,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = message,
                    color = contentColor,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = AppStrings.get("sync_banner_dismiss"),
                        tint = contentColor,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (isOwner) {
                    OutlinedButton(
                        onClick = onCreateNew,
                        border = BorderStroke(1.dp, contentColor),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text(
                            AppStrings.get("sync_banner_create_new"),
                            color = contentColor,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
                Button(
                    onClick = onReconnect,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = actionContainerColor,
                        contentColor = actionContentColor
                    ),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(
                        AppStrings.get("sync_banner_reconnect"),
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }
    }
}
