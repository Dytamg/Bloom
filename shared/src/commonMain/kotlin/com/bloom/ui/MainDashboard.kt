@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.bloom.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bloom.db.BirthControl
import com.bloom.db.Reminder
import com.bloom.sync.PartnerPermissions
import com.bloom.sync.SyncManager
import com.bloom.sync.SyncProviderMode
import com.bloom.tracker.CycleStats
import com.bloom.tracker.CycleTracker
import com.bloom.tracker.DashboardComputation
import com.bloom.tracker.DashboardVisualState
import com.bloom.tracker.SymptomCycleSummary
import com.bloom.utils.AppStrings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun MainDashboard(
    cycleTracker: CycleTracker,
    birthControl: BirthControl?,
    userId: String,
    isPartnerView: Boolean = false,
    syncManager: SyncManager? = null,
    partnerPerms: PartnerPermissions = PartnerPermissions(),
    onSyncComplete: () -> Unit = {},
    allReminders: List<Reminder> = emptyList(),
    dashboardComputation: DashboardComputation = DashboardComputation.INITIAL,
    hasPlayedRingSweep: Boolean = true,
    onInitialSweepStarted: () -> Unit = {},
    onOpenHub: () -> Unit = {},
    onLogClick: () -> Unit,
    onSettingsClick: () -> Unit,
    onPairClick: () -> Unit,
    currentThemeName: String,
    onThemeChange: (String) -> Unit,
    notificationScheduler: com.bloom.notifications.NotificationScheduler? = null,
    isSyncConfigured: Boolean = isPartnerView,
    syncProviderMode: SyncProviderMode = SyncProviderMode.SAF_FILE
) {
    val appColors = LocalAppColors.current
    val periodColor = appColors.primary
    val coroutineScope = rememberCoroutineScope()
    var isRefreshing by remember { mutableStateOf(false) }
    val lastSyncWallclock by (syncManager?.lastSuccessfulSyncWallclock ?: remember { MutableStateFlow(0L) }).collectAsState()

    val visualState = dashboardComputation.visualState
    val avgLength = dashboardComputation.bleedingAnalysis.averageLength
    val varianceDays = dashboardComputation.bleedingAnalysis.varianceDays
    val isIrregular = dashboardComputation.bleedingAnalysis.isIrregular
    val hideFertilePhase = dashboardComputation.suppressesFertility || avgLength > 45 || varianceDays >= 6
    val cycleStats = dashboardComputation.cycleStats
    val symptomSummary = dashboardComputation.symptomSummary
    val canShowSymptoms = !isPartnerView || partnerPerms.shareSymptomsMoods

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(appColors.background)
            .padding(horizontal = 20.dp)
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 24.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text("Bloom", style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold))
                val greeting = if (isPartnerView) "Partner View" else if (userId.isNotEmpty()) "Welcome, ${userId.take(4)}" else "Good morning"
                Text(greeting, style = MaterialTheme.typography.bodyMedium, color = appColors.textSecondary)
                if (isSyncConfigured || lastSyncWallclock > 0L) {
                    Spacer(Modifier.height(2.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Sync,
                            contentDescription = null,
                            tint = appColors.textSecondary,
                            modifier = Modifier.size(12.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = formatSyncStatusLabel(lastSyncWallclock, syncProviderMode),
                            style = MaterialTheme.typography.labelSmall,
                            color = appColors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = {
                        if (!isRefreshing && syncManager != null) {
                            isRefreshing = true
                            coroutineScope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        syncManager.manualRefresh()
                                    }
                                    cycleTracker.refreshCycleState()
                                    onSyncComplete()
                                } finally {
                                    isRefreshing = false
                                }
                            }
                        }
                    },
                    enabled = !isRefreshing && syncManager != null
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Refresh Data",
                        tint = if (isRefreshing || syncManager == null) Color.LightGray else appColors.primaryAccent
                    )
                }

                IconButton(onClick = {
                    val nextTheme = if (currentThemeName == "Default") "Baby Blue" else "Default"
                    onThemeChange(nextTheme)
                }) {
                    Icon(Icons.Default.Palette, contentDescription = "Switch Theme", tint = appColors.primaryAccent)
                }

                IconButton(onClick = onSettingsClick) {
                    Icon(Icons.Default.Settings, contentDescription = "Settings", tint = appColors.textSecondary)
                }
            }
        }

        // Fixed 256.dp slot prevents size jumps and guarantees the ring and glow are never cropped.
        Box(
            modifier = Modifier
                .widthIn(max = 256.dp)
                .fillMaxWidth()
                .aspectRatio(1f),
            contentAlignment = Alignment.Center
        ) {
            AnimatedContent(
                targetState = visualState,
                contentKey = { it.transitionKey },
                transitionSpec = {
                    (fadeIn(tween(160)) togetherWith fadeOut(tween(160)))
                        .using(SizeTransform(clip = false))
                },
                label = "DashboardPhaseTransition",
                contentAlignment = Alignment.Center
            ) { targetVisual ->
                when (targetVisual) {
                    is DashboardVisualState.Loading -> {
                        DashboardStatusCircle {
                            CircularProgressIndicator(color = appColors.primaryAccent)
                        }
                    }
                    is DashboardVisualState.ActiveBleeding -> {
                        val avgPeriodDays = cycleStats.avgPeriodDuration.toIntOrNull() ?: 5
                        val displayPhase = if (hideFertilePhase) {
                            resolveNonFertilePhaseLabel(
                                currentDay = targetVisual.currentDay,
                                totalDays = targetVisual.totalDays,
                                avgPeriodDays = avgPeriodDays,
                                varianceDays = varianceDays
                            )
                        } else {
                            localizePhaseLabel(targetVisual.phase)
                        }
                        CyclePhaseVisualizer(
                            phase = displayPhase,
                            currentDay = targetVisual.currentDay,
                            totalDays = targetVisual.totalDays,
                            hideFertilePhase = hideFertilePhase,
                            avgPeriodDays = avgPeriodDays,
                            varianceDays = varianceDays,
                            animateOnMount = !hasPlayedRingSweep,
                            onInitialSweepStarted = onInitialSweepStarted
                        )
                    }
                    is DashboardVisualState.PositivePregnancy -> {
                        PositivePregnancyCircle(currentDay = targetVisual.currentDay)
                    }
                    is DashboardVisualState.PredictionsPaused -> {
                        DashboardStatusCircle {
                            DashboardStatusCircleContent(
                                title = AppStrings.get("predictions_paused_title"),
                                subtitle = AppStrings.get("predictions_paused_subtitle")
                            )
                        }
                    }
                    is DashboardVisualState.NonBleedingSymptomCycle -> {
                        NonBleedingRingContent(
                            summary = targetVisual.summary,
                            daysSinceLastBleeding = targetVisual.daysSinceLastBleeding,
                            canShowSymptoms = canShowSymptoms,
                            animateOnMount = !hasPlayedRingSweep,
                            onInitialSweepStarted = onInitialSweepStarted
                        )
                    }
                    is DashboardVisualState.CopperIudMissedPeriod -> {
                        CopperIudAlertCircle(daysLate = targetVisual.daysLate)
                    }
                    else -> {
                        DashboardStatusCircle {
                            DashboardFallbackCircleContent(targetKey = targetVisual.transitionKey, isPartnerView = isPartnerView)
                        }
                    }
                }
            }
        }

        val countdownMsg = resolveCountdownMessage(
            visualState = visualState,
            isPartnerView = isPartnerView,
            canShowSymptoms = canShowSymptoms,
            varianceDays = varianceDays
        )

        // Countdown
        Box(
            modifier = Modifier
                .padding(top = 12.dp, bottom = 8.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFFF3F4F6))
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Schedule, contentDescription = null, tint = appColors.primaryAccent, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = countdownMsg,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                    textAlign = TextAlign.Center
                )
            }
        }

        // Secondary no-bleed day counter & Rayleigh confidence badges (non-bleeding hormonal IUD mode)
        val symptomStageLegend = (visualState as? DashboardVisualState.NonBleedingSymptomCycle)
            ?.takeIf { canShowSymptoms && it.summary.episodesTracked > 0 && it.summary.hasPredictedInterval }
            ?.let { state ->
                computeSymptomRingSegments(
                    totalDays = state.summary.estimatedCycleLength,
                    avgEpisodeDurationDays = state.summary.avgEpisodeDuration.toIntOrNull() ?: 0,
                    pmsLeadDays = state.summary.pmsLeadDays
                )
            }
            .orEmpty()
        val daysNoBleedBadge = (visualState as? DashboardVisualState.NonBleedingSymptomCycle)
            ?.daysSinceLastBleeding
            ?.takeIf { canShowSymptoms && symptomSummary.episodesTracked > 0 }
        val unifiedBreakdownText = (visualState as? DashboardVisualState.NonBleedingSymptomCycle)
            ?.takeIf { canShowSymptoms && it.summary.bleedingAnchors > 0 && it.summary.symptomOnlyAnchors > 0 }
            ?.let {
                AppStrings.get("unified_cycle_breakdown")
                    .replace("%1d", it.summary.bleedingAnchors.toString())
                    .replace("%2d", it.summary.symptomOnlyAnchors.toString())
            }
        val confidenceBadgeText = (visualState as? DashboardVisualState.NonBleedingSymptomCycle)
            ?.takeIf { canShowSymptoms && it.summary.anchorEpisodes >= 3 && it.summary.confidence != "None" }
            ?.let { localizedConfidenceBadge(it.summary.confidence) }
        if (symptomStageLegend.size > 1 || daysNoBleedBadge != null || unifiedBreakdownText != null || confidenceBadgeText != null) {
            Column(
                modifier = Modifier.padding(bottom = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (symptomStageLegend.size > 1) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        symptomStageLegend.forEach { seg ->
                            val (dotColor, labelKey) = when (seg.stage) {
                                SymptomRingStage.SYMPTOM_WINDOW -> Color(0xFF7D5BA6) to "symptom_legend_window"
                                SymptomRingStage.QUIET_DAYS -> Color(0xFFC8B9DC) to "symptom_legend_quiet"
                                SymptomRingStage.LEAD_IN_WINDOW -> Color(0xFFB5839A) to "symptom_legend_lead_in"
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(dotColor)
                                )
                                Text(
                                    text = AppStrings.get(labelKey),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF573B75),
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
                if (daysNoBleedBadge != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF9B7EBD).copy(alpha = 0.12f))
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = AppStrings.get("days_since_last_bleed").replace("%d", daysNoBleedBadge.toString()),
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = Color(0xFF573B75),
                            textAlign = TextAlign.Center
                        )
                    }
                }
                if (unifiedBreakdownText != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFFF3F4F6))
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = unifiedBreakdownText,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                            color = Color(0xFF4B5563),
                            textAlign = TextAlign.Center
                        )
                    }
                }
                if (confidenceBadgeText != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFFE8F5E9).takeIf { symptomSummary.confidence == "High" } ?: Color(0xFFF3F4F6))
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = confidenceBadgeText,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                            color = if (symptomSummary.confidence == "High") Color(0xFF2E6B38) else Color(0xFF5C5C5C),
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        } else if (visualState is DashboardVisualState.ActiveBleeding && (hideFertilePhase || isIrregular)) {
            ActiveBleedingBadgesAndLegend(
                showNonFertileLegend = hideFertilePhase,
                showIrregularBadge = isIrregular
            )
        } else if (!isPartnerView && visualState is DashboardVisualState.CopperIudMissedPeriod) {
            TextButton(onClick = onOpenHub, modifier = Modifier.padding(bottom = 8.dp)) {
                Text(
                    text = AppStrings.get("copper_iud_hub_cta"),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = Color(0xFF9A3412),
                    textAlign = TextAlign.Center
                )
            }
        } else if (!isPartnerView && (visualState is DashboardVisualState.AwaitingPeriod || visualState is DashboardVisualState.UnloggedGap)) {
            TextButton(onClick = onOpenHub, modifier = Modifier.padding(bottom = 8.dp)) {
                Text(
                    text = AppStrings.get("iud_hub_hint"),
                    style = MaterialTheme.typography.labelMedium,
                    color = appColors.primaryAccent,
                    textAlign = TextAlign.Center
                )
            }
        } else {
            Spacer(Modifier.height(16.dp))
        }

        // Active Reminders (sourced from AppContent to avoid redundant DB flows on tab switch)
        val reminders = remember(allReminders, isPartnerView, partnerPerms) {
            if (!isPartnerView) {
                allReminders
            } else if (!partnerPerms.shareReminders) {
                emptyList()
            } else {
                allReminders.filter { rm ->
                    if (rm.type.equals("Pregnancy Test", ignoreCase = true)) {
                        partnerPerms.sharePregnancyTests
                    } else {
                        partnerPerms.shareBirthControl
                    }
                }
            }
        }
        if (reminders.isNotEmpty()) {
            Text(
                if (isPartnerView) "Partner Reminders" else "Active Reminders",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
            )
            Spacer(Modifier.height(8.dp))
            reminders.forEach { reminder ->
                Card(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    colors = CardDefaults.cardColors(containerColor = periodColor.copy(alpha = 0.15f)),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Row(modifier = Modifier.padding(16.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.NotificationsActive, contentDescription = null, tint = appColors.primaryAccent)
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(reminder.type, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold), color = Color.DarkGray)
                            val dateStr = when (reminder.frequency) {
                                "Daily" -> ""
                                "Once" -> " on ${reminder.nextDate ?: ""}"
                                else -> " starting ${reminder.nextDate ?: ""}"
                            }
                            Text("${reminder.frequency} at ${reminder.timeOfDay ?: "N/A"}$dateStr", style = MaterialTheme.typography.bodySmall, color = appColors.textSecondary)
                        }
                        if (!isPartnerView) {
                            IconButton(onClick = {
                                cycleTracker.deleteReminder(reminder.id)
                                notificationScheduler?.cancelNotification(
                                    com.bloom.notifications.reminderNotificationId(reminder.type, reminder.frequency)
                                )
                            }) {
                                Icon(Icons.Default.Delete, contentDescription = "Delete Reminder", tint = appColors.textSecondary)
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }

        // Quick Log Button (Only for owner)
        if (!isPartnerView) {
            Button(
                onClick = onLogClick,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = periodColor, contentColor = appColors.onPrimary)
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Log Period / Symptoms", style = MaterialTheme.typography.titleMedium)
            }
        }

        Spacer(Modifier.height(24.dp))

        if (isPartnerView) {
            PartnerStatsGrid(
                cycleStats = cycleStats,
                birthControl = birthControl,
                avgLength = avgLength,
                permissions = partnerPerms,
                useSymptomCycleMode = dashboardComputation.useSymptomCycleMode,
                symptomSummary = symptomSummary
            )
        } else {
            OwnerStatsGrid(
                cycleStats = cycleStats,
                avgLength = avgLength,
                useSymptomCycleMode = dashboardComputation.useSymptomCycleMode,
                symptomSummary = symptomSummary
            )

            Spacer(Modifier.height(24.dp))

            Button(
                onClick = onPairClick,
                modifier = Modifier.fillMaxWidth().height(56.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = appColors.primaryAccent),
                border = BorderStroke(1.dp, appColors.primaryAccent.copy(alpha = 0.65f))
            ) {
                Icon(Icons.Default.Add, contentDescription = null)
                Spacer(Modifier.width(12.dp))
                Text("Pair with Partner", style = MaterialTheme.typography.titleMedium)
            }
        }

        Spacer(Modifier.height(80.dp))
    }
}

@Composable
private fun NonBleedingRingContent(
    summary: SymptomCycleSummary,
    daysSinceLastBleeding: Int?,
    canShowSymptoms: Boolean,
    animateOnMount: Boolean,
    onInitialSweepStarted: () -> Unit
) {
    when {
        canShowSymptoms && summary.episodesTracked > 0 && summary.hasPredictedInterval -> {
            CyclePhaseVisualizer(
                phase = if (summary.isInActiveEpisode) AppStrings.get("symptom_active_label") else AppStrings.get("symptom_cycle_label"),
                currentDay = summary.currentDayOfSymptomCycle,
                totalDays = summary.estimatedCycleLength,
                isSymptomCycleMode = true,
                symptomEpisodeDays = summary.avgEpisodeDuration.toIntOrNull() ?: 0,
                pmsLeadDays = summary.pmsLeadDays,
                showProgressArc = true,
                animateOnMount = animateOnMount,
                onInitialSweepStarted = onInitialSweepStarted
            )
        }
        canShowSymptoms && summary.episodesTracked > 0 -> {
            CyclePhaseVisualizer(
                phase = if (summary.isInActiveEpisode) AppStrings.get("symptom_active_label") else AppStrings.get("iud_no_bleed_label"),
                currentDay = summary.currentDayOfSymptomCycle,
                totalDays = 0,
                isSymptomCycleMode = true,
                subtitleOverride = AppStrings.get("symptom_cycle_subtitle"),
                showProgressArc = false,
                animateOnMount = animateOnMount,
                onInitialSweepStarted = onInitialSweepStarted
            )
        }
        daysSinceLastBleeding != null -> {
            CyclePhaseVisualizer(
                phase = AppStrings.get("iud_no_bleed_label"),
                currentDay = daysSinceLastBleeding,
                totalDays = 0,
                isSymptomCycleMode = true,
                subtitleOverride = AppStrings.get("days_no_bleed_subtitle"),
                showProgressArc = false,
                animateOnMount = animateOnMount,
                onInitialSweepStarted = onInitialSweepStarted
            )
        }
        else -> {
            CyclePhaseVisualizer(
                phase = AppStrings.get("iud_no_bleed_label"),
                currentDay = 0,
                totalDays = 0,
                isSymptomCycleMode = true,
                subtitleOverride = AppStrings.get("symptom_cycle_subtitle"),
                showProgressArc = false,
                animateOnMount = animateOnMount,
                onInitialSweepStarted = onInitialSweepStarted
            )
        }
    }
}

@Composable
private fun PositivePregnancyCircle(currentDay: Int) {
    val numberStyle = when {
        currentDay >= 1000 -> MaterialTheme.typography.headlineLarge
        currentDay >= 100 -> MaterialTheme.typography.displaySmall
        else -> MaterialTheme.typography.displayMedium
    }.copy(fontWeight = FontWeight.Bold)
    Box(
        modifier = Modifier
            .size(224.dp)
            .clip(CircleShape)
            .background(Color(0xFFE8F5E9))
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = Icons.Default.Favorite,
                contentDescription = null,
                tint = Color(0xFF2E6B38),
                modifier = Modifier.size(24.dp)
            )
            Text(
                text = currentDay.toString(),
                style = numberStyle,
                color = Color(0xFF1B5E20),
                maxLines = 1
            )
            Text(
                text = AppStrings.get("pregnancy_paused_title"),
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                color = Color(0xFF2E6B38),
                textAlign = TextAlign.Center
            )
            Text(
                text = AppStrings.get("pregnancy_paused_subtitle"),
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF2E6B38),
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }
}

private fun localizePhaseLabel(phase: String): String = when (phase) {
    "Hormonal Cycle" -> AppStrings.get("phase_hormonal_cycle")
    "Mid-Cycle" -> AppStrings.get("phase_mid_cycle")
    else -> phase
}

@Composable
private fun CopperIudAlertCircle(daysLate: Int) {
    val numberStyle = when {
        daysLate >= 1000 -> MaterialTheme.typography.headlineLarge
        daysLate >= 100 -> MaterialTheme.typography.displaySmall
        else -> MaterialTheme.typography.displayMedium
    }.copy(fontWeight = FontWeight.Bold)
    Box(
        modifier = Modifier
            .size(224.dp)
            .clip(CircleShape)
            .background(Color(0xFFFFF3E0))
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = null,
                tint = Color(0xFF9A3412),
                modifier = Modifier.size(24.dp)
            )
            Text(
                text = daysLate.toString(),
                style = numberStyle,
                color = Color(0xFF7C2D12),
                maxLines = 1
            )
            Text(
                text = AppStrings.get("copper_iud_days_late_subtitle"),
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF7C2D12),
                textAlign = TextAlign.Center
            )
            Text(
                text = AppStrings.get("copper_iud_late_label"),
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = Color(0xFF9A3412),
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }
}

private fun localizedConfidenceBadge(confidence: String): String {
    val label = when (confidence) {
        "High" -> AppStrings.get("confidence_high")
        "Moderate" -> AppStrings.get("confidence_moderate")
        else -> AppStrings.get("confidence_low")
    }
    return AppStrings.get("symptom_confidence_badge").replace("%s", label)
}

@Composable
private fun DashboardStatusCircle(
    content: @Composable () -> Unit
) {
    Box(
        modifier = Modifier
            .size(224.dp)
            .clip(CircleShape)
            .background(Color(0xFFF3F4F6))
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

@Composable
private fun DashboardFallbackCircleContent(targetKey: String, isPartnerView: Boolean) {
    when (targetKey) {
        DashboardVisualState.HiddenByPartner.transitionKey -> {
            Text(
                text = "Phase hidden by partner",
                style = MaterialTheme.typography.titleMedium,
                color = LocalAppColors.current.textSecondary,
                textAlign = TextAlign.Center
            )
        }
        "empty_true", "empty_false" -> {
            Text(
                text = if (isPartnerView) "Waiting for partner data" else "No cycle logs yet",
                style = MaterialTheme.typography.titleMedium,
                color = LocalAppColors.current.textSecondary,
                textAlign = TextAlign.Center
            )
        }
        DashboardVisualState.AwaitingPeriod.transitionKey -> {
            DashboardStatusCircleContent(
                title = AppStrings.get("awaiting_period_title"),
                subtitle = AppStrings.get("awaiting_period_subtitle")
            )
        }
        DashboardVisualState.UnloggedGap.transitionKey -> {
            DashboardStatusCircleContent(
                title = AppStrings.get("phase_unlogged_gap"),
                subtitle = AppStrings.get("unlogged_gap_subtitle")
            )
        }
        else -> {
            Text(
                text = if (isPartnerView) "Predictions not shared" else "Phase hidden",
                style = MaterialTheme.typography.titleMedium,
                color = LocalAppColors.current.textSecondary,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun ActiveBleedingBadgesAndLegend(
    showNonFertileLegend: Boolean,
    showIrregularBadge: Boolean
) {
    Column(
        modifier = Modifier.padding(bottom = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (showNonFertileLegend) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RingLegendDot(color = Color(0xFFD48C95), label = AppStrings.get("ring_legend_period"))
                RingLegendDot(color = Color(0xFFE8A598), label = AppStrings.get("ring_legend_between"))
                RingLegendDot(color = Color(0xFF9E6B84), label = AppStrings.get("ring_legend_expected_window"))
            }
        }
        if (showIrregularBadge) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFFFFF3E0))
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Text(
                    text = AppStrings.get("irregular_cycle_badge"),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = Color(0xFF9A3412),
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun RingLegendDot(color: Color, label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = Color(0xFF4B5563),
            maxLines = 1
        )
    }
}

internal fun resolveNonFertilePhaseLabel(
    currentDay: Int,
    totalDays: Int,
    avgPeriodDays: Int,
    varianceDays: Int
): String {
    val segments = computeNonFertileRingSegments(totalDays, avgPeriodDays, varianceDays)
    return when (resolveNonFertileRingStage(segments, currentDay)) {
        NonFertileRingStage.PERIOD -> AppStrings.get("ring_legend_period")
        NonFertileRingStage.BETWEEN_PERIODS -> AppStrings.get("ring_legend_between")
        NonFertileRingStage.EXPECTED_WINDOW -> AppStrings.get("ring_legend_expected_window")
    }
}

internal fun formatActiveBleedingCountdown(daysUntil: Int, varianceDays: Int): String = when {
    daysUntil < 0 -> "Period late by ${-daysUntil} days"
    varianceDays >= 2 && daysUntil > varianceDays -> {
        val minDays = (daysUntil - varianceDays).coerceAtLeast(1)
        val maxDays = daysUntil + varianceDays
        AppStrings.get("countdown_until_range")
            .replace("%1d", minDays.toString())
            .replace("%2d", maxDays.toString())
    }
    varianceDays >= 2 -> {
        val maxDays = (daysUntil + varianceDays).coerceAtLeast(1)
        AppStrings.get("countdown_until_within")
            .replace("%d", maxDays.toString())
    }
    else -> "$daysUntil days until next cycle"
}

private fun resolveCountdownMessage(
    visualState: DashboardVisualState,
    isPartnerView: Boolean,
    canShowSymptoms: Boolean,
    varianceDays: Int = 0
): String = when (visualState) {
    is DashboardVisualState.HiddenByPartner -> "Predictions hidden by partner"
    is DashboardVisualState.Loading -> "Updating predictions..."
    is DashboardVisualState.PositivePregnancy -> {
        AppStrings.get("pregnancy_paused_countdown").replace("%d", visualState.currentDay.toString())
    }
    is DashboardVisualState.PredictionsPaused -> AppStrings.get("predictions_paused_countdown")
    is DashboardVisualState.UnloggedGap -> AppStrings.get("unlogged_gap_subtitle")
    is DashboardVisualState.ActiveBleeding -> {
        formatActiveBleedingCountdown(visualState.totalDays - visualState.currentDay, varianceDays)
    }
    is DashboardVisualState.NonBleedingSymptomCycle -> resolveSymptomCountdown(
        summary = visualState.summary,
        daysSinceLastBleeding = visualState.daysSinceLastBleeding,
        isPartnerView = isPartnerView,
        canShowSymptoms = canShowSymptoms
    )
    is DashboardVisualState.CopperIudMissedPeriod -> {
        AppStrings.get("copper_iud_missed_countdown").replace("%d", visualState.daysLate.toString())
    }
    is DashboardVisualState.Empty -> if (isPartnerView) "Waiting for partner data" else "Log symptoms to view predictions"
    is DashboardVisualState.AwaitingPeriod -> "Log Flow 1–5 to calculate cycle"
    is DashboardVisualState.NotShared -> "Predictions not shared"
}

private fun resolveSymptomCountdown(
    summary: SymptomCycleSummary,
    daysSinceLastBleeding: Int?,
    isPartnerView: Boolean,
    canShowSymptoms: Boolean
): String {
    if (isPartnerView && !canShowSymptoms) {
        return daysSinceLastBleeding?.let {
            AppStrings.get("days_since_last_bleed").replace("%d", it.toString())
        } ?: AppStrings.get("iud_no_bleed_label")
    }
    val daysUntil = summary.daysUntilNextExpected
    return when {
        daysUntil != null && daysUntil >= 0 -> AppStrings.get("symptom_countdown_until").replace("%d", daysUntil.toString())
        daysUntil != null -> AppStrings.get("symptom_countdown_past").replace("%d", (-daysUntil).toString())
        summary.episodesTracked > 0 -> AppStrings.get("symptom_countdown_since").replace("%d", summary.currentDayOfSymptomCycle.toString())
        else -> AppStrings.get("symptom_countdown_empty")
    }
}

@Composable
fun OwnerStatsGrid(
    cycleStats: CycleStats,
    avgLength: Int,
    useSymptomCycleMode: Boolean = false,
    symptomSummary: SymptomCycleSummary = SymptomCycleSummary.EMPTY
) {
    val appColors = LocalAppColors.current
    val periodColor = appColors.primary
    val fertileColor = appColors.secondary

    Column {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val firstValue = when {
                useSymptomCycleMode -> if (symptomSummary.hasPredictedInterval) "${symptomSummary.estimatedCycleLength}" else "--"
                avgLength == 0 -> "--"
                else -> "$avgLength"
            }
            val firstLabel = if (useSymptomCycleMode) AppStrings.get("stat_avg_symptom_cycle") else "Avg. Cycle Length"
            StatMetricCard(
                modifier = Modifier.weight(1f).aspectRatio(1.2f),
                value = firstValue,
                label = firstLabel,
                iconContent = {
                    Box(modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(periodColor.copy(alpha = 0.1f)), contentAlignment = Alignment.Center) {
                        Icon(Icons.AutoMirrored.Filled.TrendingUp, contentDescription = null, tint = appColors.primaryAccent, modifier = Modifier.size(16.dp))
                    }
                }
            )

            val secondValue = if (useSymptomCycleMode) symptomSummary.avgEpisodeDuration else cycleStats.avgPeriodDuration
            val secondLabel = if (useSymptomCycleMode) AppStrings.get("stat_avg_symptom_days") else "Period Duration"
            StatMetricCard(
                modifier = Modifier.weight(1f).aspectRatio(1.2f),
                value = secondValue,
                label = secondLabel,
                iconContent = {
                    Box(modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(periodColor.copy(alpha = 0.1f)), contentAlignment = Alignment.Center) {
                        Box(modifier = Modifier.size(12.dp).clip(CircleShape).background(periodColor))
                    }
                }
            )
        }

        Spacer(Modifier.height(12.dp))

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val thirdValue = if (useSymptomCycleMode) "${symptomSummary.episodesTracked}" else "${cycleStats.cyclesTracked}"
            val thirdLabel = if (useSymptomCycleMode) AppStrings.get("stat_symptom_cycles") else "Cycles Tracked"
            StatMetricCard(
                modifier = Modifier.weight(1f).aspectRatio(1.2f),
                value = thirdValue,
                label = thirdLabel,
                iconContent = {
                    Box(modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(fertileColor.copy(alpha = 0.1f)), contentAlignment = Alignment.Center) {
                        Box(modifier = Modifier.size(12.dp).clip(CircleShape).background(fertileColor))
                    }
                }
            )

            if (useSymptomCycleMode) {
                StatMetricCard(
                    modifier = Modifier.weight(1f).aspectRatio(1.2f),
                    value = "${symptomSummary.totalSymptomDays}",
                    label = AppStrings.get("stat_pain_cramps_days"),
                    iconContent = {
                        Box(modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFF9B7EBD).copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.Healing, contentDescription = null, tint = Color(0xFF573B75), modifier = Modifier.size(16.dp))
                        }
                    }
                )
            } else {
                Card(
                    modifier = Modifier.weight(1f).aspectRatio(1.2f),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    border = BorderStroke(1.dp, Color.LightGray.copy(alpha = 0.5f))
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Box(modifier = Modifier.defaultMinSize(minWidth = 32.dp, minHeight = 32.dp).clip(RoundedCornerShape(8.dp)).background(fertileColor.copy(alpha = 0.1f)).padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
                                Text(cycleStats.accuracyStatus, style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold), color = appColors.secondaryAccent)
                            }
                            Box(modifier = Modifier.clip(CircleShape).background(fertileColor.copy(alpha = 0.1f)).padding(horizontal = 6.dp, vertical = 2.dp)) {
                                Text(cycleStats.accuracyPercent, style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold), color = appColors.secondaryAccent)
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        Text(
                            text = cycleStats.accuracyStatus,
                            style = if (cycleStats.accuracyStatus.length > 5) MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold) else MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text("Prediction Accuracy", style = MaterialTheme.typography.bodySmall, color = appColors.textSecondary)
                    }
                }
            }
        }
    }
}

@Composable
fun PartnerStatsGrid(
    cycleStats: CycleStats,
    birthControl: BirthControl?,
    avgLength: Int,
    permissions: PartnerPermissions,
    useSymptomCycleMode: Boolean = false,
    symptomSummary: SymptomCycleSummary = SymptomCycleSummary.EMPTY
) {
    val appColors = LocalAppColors.current
    val periodColor = appColors.primary
    val fertileColor = appColors.secondary
    val primaryVariant = appColors.primaryVariant

    Column {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val firstValue = when {
                useSymptomCycleMode -> if (permissions.shareCyclePhase && permissions.shareSymptomsMoods && symptomSummary.hasPredictedInterval) "${symptomSummary.estimatedCycleLength}" else "??"
                permissions.shareCyclePhase -> if (avgLength == 0) "--" else "$avgLength"
                else -> "??"
            }
            val firstLabel = if (useSymptomCycleMode) AppStrings.get("stat_avg_symptom_cycle") else "Avg. Cycle Length"
            StatMetricCard(
                modifier = Modifier.weight(1f).aspectRatio(1.2f),
                value = firstValue,
                label = firstLabel,
                iconContent = {
                    Box(modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(periodColor.copy(alpha = 0.1f)), contentAlignment = Alignment.Center) {
                        Icon(Icons.AutoMirrored.Filled.TrendingUp, contentDescription = null, tint = appColors.primaryAccent, modifier = Modifier.size(16.dp))
                    }
                }
            )

            val secondValue = when {
                useSymptomCycleMode -> if (permissions.shareSymptomsMoods) symptomSummary.avgEpisodeDuration else "??"
                permissions.shareCyclePhase -> cycleStats.avgPeriodDuration
                else -> "??"
            }
            val secondLabel = if (useSymptomCycleMode) AppStrings.get("stat_avg_symptom_days") else "Period Duration"
            StatMetricCard(
                modifier = Modifier.weight(1f).aspectRatio(1.2f),
                value = secondValue,
                label = secondLabel,
                iconContent = {
                    Box(modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(periodColor.copy(alpha = 0.1f)), contentAlignment = Alignment.Center) {
                        Box(modifier = Modifier.size(12.dp).clip(CircleShape).background(periodColor))
                    }
                }
            )
        }

        Spacer(Modifier.height(12.dp))

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val cyclesText = when {
                useSymptomCycleMode -> if (permissions.shareSymptomsMoods) "${symptomSummary.episodesTracked}" else "Not shared"
                permissions.shareCyclePhase -> "${cycleStats.cyclesTracked}"
                else -> "Not shared"
            }
            val thirdLabel = if (useSymptomCycleMode) AppStrings.get("stat_symptom_cycles") else "Cycles Tracked"
            StatMetricCard(
                modifier = Modifier.weight(1f).aspectRatio(1.2f),
                value = cyclesText,
                label = thirdLabel,
                iconContent = {
                    Box(modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(fertileColor.copy(alpha = 0.1f)), contentAlignment = Alignment.Center) {
                        Box(modifier = Modifier.size(12.dp).clip(CircleShape).background(fertileColor))
                    }
                }
            )

            val isBcActive = birthControl != null &&
                birthControl.isActive != false &&
                !birthControl.type.equals("None", ignoreCase = true)
            val bcText = if (permissions.shareBirthControl) {
                if (isBcActive) birthControl!!.type else "None"
            } else {
                "Not shared"
            }
            val bcSubtitle = if (permissions.shareBirthControl && isBcActive && !birthControl?.reminderTime.isNullOrBlank()) {
                "Birth Control · ${birthControl!!.reminderTime}"
            } else {
                "Birth Control"
            }
            Card(
                modifier = Modifier.weight(1f).aspectRatio(1.2f),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                border = BorderStroke(1.dp, Color.LightGray.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Box(modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(primaryVariant.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.HealthAndSafety, contentDescription = null, tint = appColors.primaryAccent, modifier = Modifier.size(16.dp))
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = bcText,
                        style = if (bcText.length > 8) MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold) else MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = bcSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = appColors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun StatMetricCard(
    modifier: Modifier,
    value: String,
    label: String,
    iconContent: @Composable () -> Unit
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        border = BorderStroke(1.dp, Color.LightGray.copy(alpha = 0.5f))
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            iconContent()
            Spacer(Modifier.weight(1f))
            Text(
                text = value,
                style = if (value.length > 5) MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold) else MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = LocalAppColors.current.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun DashboardStatusCircleContent(
    title: String,
    subtitle: String
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = Color(0xFF3E3636),
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = LocalAppColors.current.textSecondary,
            textAlign = TextAlign.Center
        )
    }
}
