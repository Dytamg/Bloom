@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.bloom.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import kotlin.time.Clock
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import com.bloom.db.CycleEntry
import com.bloom.ffi.RustBridge
import com.bloom.tracker.CycleTracker
import com.bloom.sync.PartnerPermissions
import com.bloom.sync.SyncManager
import com.bloom.sync.SyncProviderMode
import com.bloom.utils.AppStrings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun MainDashboard(
    rustBridge: RustBridge, 
    cycleTracker: CycleTracker,
    entries: List<CycleEntry>,
    birthControl: com.bloom.db.BirthControl?,
    userId: String,
    isPartnerView: Boolean = false,
    syncManager: SyncManager? = null,
    partnerPerms: PartnerPermissions? = null,
    onSyncComplete: () -> Unit = {},
    queries: com.bloom.db.CycleQueries,
    onLogClick: () -> Unit,
    onSettingsClick: () -> Unit,
    onPairClick: () -> Unit,
    currentThemeName: String,
    onThemeChange: (String) -> Unit,
    notificationScheduler: com.bloom.notifications.NotificationScheduler? = null,
    isSyncConfigured: Boolean = isPartnerView,
    syncProviderMode: SyncProviderMode = SyncProviderMode.SAF_FILE
) {
    val analysis by produceState(
        initialValue = com.bloom.tracker.CycleAnalysis(28, false),
        key1 = entries
    ) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            cycleTracker.analyzeHistory(entries)
        }
    }
    
    val avgLength = analysis.averageLength
    
    val sortedBleedingDates = remember(entries) {
        entries.filter { (it.intensity ?: 0) > 0 }
            .mapNotNull { runCatching { kotlinx.datetime.LocalDate.parse(it.date) }.getOrNull() }
            .sorted()
    }
    val latestCycleStartDate = remember(sortedBleedingDates) {
        if (sortedBleedingDates.isEmpty()) null else {
            val starts = mutableListOf<kotlinx.datetime.LocalDate>()
            starts.add(sortedBleedingDates[0])
            for (i in 1 until sortedBleedingDates.size) {
                if (sortedBleedingDates[i].toEpochDays() - sortedBleedingDates[i - 1].toEpochDays() > 7L) {
                    starts.add(sortedBleedingDates[i])
                }
            }
            starts.lastOrNull()?.toString()
        }
    }
    val lastEntryDate = latestCycleStartDate
    val currentDay by cycleTracker.currentCycleDay.collectAsState()
    val effectivePartnerPerms = if (isPartnerView) {
        partnerPerms ?: rustBridge.getPartnerPermissions()
    } else {
        PartnerPermissions()
    }
    val canShowPhase = !isPartnerView || effectivePartnerPerms.shareCyclePhase
    val phaseKey = com.bloom.tracker.resolveDashboardPhaseKey(
        latestCycleStartDate = latestCycleStartDate,
        avgLength = avgLength,
        canShowPhase = canShowPhase
    )

    val currentPhase by produceState(
        initialValue = if (!canShowPhase || latestCycleStartDate == null) "Hidden" else "Loading",
        key1 = phaseKey
    ) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            com.bloom.tracker.resolveDashboardCyclePhase(
                isPartner = isPartnerView,
                shareCyclePhase = effectivePartnerPerms.shareCyclePhase,
                latestCycleStartDate = latestCycleStartDate,
                avgLength = avgLength,
                calculatePhase = { startDate, length -> rustBridge.calculatePhase(startDate, length) }
            )
        }
    }

    val appColors = LocalAppColors.current
    val periodColor = appColors.primary
    val fertileColor = appColors.secondary
    val coroutineScope = rememberCoroutineScope()
    var isRefreshing by remember { mutableStateOf(false) }
    val lastSyncWallclock by (syncManager?.lastSuccessfulSyncWallclock ?: remember { MutableStateFlow(0L) }).collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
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
                Text(greeting, style = MaterialTheme.typography.bodyMedium, color = Color.Gray)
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
                // Refresh button (Always rendered)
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
                        tint = if (isRefreshing || syncManager == null) Color.LightGray else periodColor
                    )
                }

                // Theme Switcher
                IconButton(onClick = {
                    val nextTheme = if (currentThemeName == "Default") "Baby Blue" else "Default"
                    onThemeChange(nextTheme)
                }) {
                    Icon(Icons.Default.Palette, contentDescription = "Switch Theme", tint = periodColor)
                }
                
                IconButton(onClick = onSettingsClick) {
                    Icon(Icons.Default.Settings, contentDescription = "Settings", tint = Color.Gray)
                }
            }
        }

        val canSeeCyclePhase = !isPartnerView || effectivePartnerPerms.shareCyclePhase
        val isAwaitingPeriod = canSeeCyclePhase && latestCycleStartDate == null && entries.isNotEmpty()
        val phaseDisplayKey = when {
            !canSeeCyclePhase -> "hidden_by_partner"
            currentPhase == "Loading" -> "loading"
            currentPhase == "Unlogged Gap" -> "unlogged_gap"
            currentPhase != "Invalid Date" && currentPhase != "Hidden" -> {
                "active_${currentPhase}_${if (lastEntryDate == null) 0 else currentDay}_$avgLength"
            }
            entries.isEmpty() -> "empty_$isPartnerView"
            isAwaitingPeriod -> "awaiting_period"
            else -> "not_shared_$isPartnerView"
        }

        // Cycle Visualizer
        AnimatedContent(
            targetState = phaseDisplayKey,
            transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(180)) },
            label = "DashboardPhaseTransition",
            contentAlignment = Alignment.Center
        ) { targetPhaseKey ->
            when {
                targetPhaseKey == "loading" -> {
                    Box(
                        modifier = Modifier.size(240.dp).clip(CircleShape).background(Color(0xFFF3F4F6)).padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(color = periodColor)
                    }
                }
                targetPhaseKey.startsWith("active_") -> {
                    CyclePhaseVisualizer(
                        phase = currentPhase,
                        currentDay = if (lastEntryDate == null) 0 else currentDay,
                        totalDays = avgLength
                    )
                }
                else -> {
                    Box(
                        modifier = Modifier.size(240.dp).clip(CircleShape).background(Color(0xFFF3F4F6)).padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        when (targetPhaseKey) {
                            "hidden_by_partner" -> {
                                Text(
                                    text = "Phase hidden by partner",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = Color.Gray,
                                    textAlign = TextAlign.Center
                                )
                            }
                            "empty_true", "empty_false" -> {
                                Text(
                                    text = if (isPartnerView) "Waiting for partner data" else "No cycle logs yet",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = Color.Gray,
                                    textAlign = TextAlign.Center
                                )
                            }
                            "awaiting_period" -> {
                                DashboardStatusCircleContent(
                                    title = AppStrings.get("awaiting_period_title"),
                                    subtitle = AppStrings.get("awaiting_period_subtitle")
                                )
                            }
                            "unlogged_gap" -> {
                                DashboardStatusCircleContent(
                                    title = AppStrings.get("phase_unlogged_gap"),
                                    subtitle = AppStrings.get("unlogged_gap_subtitle")
                                )
                            }
                            else -> {
                                Text(
                                    text = if (isPartnerView) "Predictions not shared" else "Phase hidden",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = Color.Gray,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                }
            }
        }
        
        val countdownMsg = when {
            canSeeCyclePhase && currentPhase == "Loading" -> "Updating predictions..."
            canSeeCyclePhase && currentPhase == "Unlogged Gap" -> AppStrings.get("unlogged_gap_subtitle")
            canSeeCyclePhase && currentPhase != "Hidden" -> {
                val daysUntil = avgLength - currentDay
                if (daysUntil >= 0) "$daysUntil days until next cycle" else "Period late by ${-daysUntil} days"
            }
            !canSeeCyclePhase -> "Predictions hidden by partner"
            entries.isEmpty() -> if (isPartnerView) "Waiting for partner data" else "Log symptoms to view predictions"
            isAwaitingPeriod -> "Log Flow 1–5 to calculate cycle"
            else -> "Predictions not shared"
        }

        // Countdown
        Box(modifier = Modifier.padding(top = 16.dp, bottom = 24.dp).clip(RoundedCornerShape(16.dp)).background(Color(0xFFF3F4F6)).padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Schedule, contentDescription = null, tint = periodColor, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                AnimatedContent(
                    targetState = countdownMsg,
                    transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(180)) },
                    label = "DashboardCountdownTransition"
                ) { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                        textAlign = TextAlign.Center
                    )
                }
            }
        }

        // Active Reminders
        val allReminders by remember(queries) {
            queries.selectAllReminders().asFlow().mapToList(Dispatchers.IO)
        }.collectAsState(initial = emptyList())
        val reminders = remember(allReminders, isPartnerView, effectivePartnerPerms) {
            if (!isPartnerView) {
                allReminders
            } else if (!effectivePartnerPerms.shareReminders) {
                emptyList()
            } else {
                allReminders.filter { rm ->
                    if (rm.type.equals("Pregnancy Test", ignoreCase = true)) {
                        effectivePartnerPerms.sharePregnancyTests
                    } else {
                        effectivePartnerPerms.shareBirthControl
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
                        Icon(Icons.Default.NotificationsActive, contentDescription = null, tint = periodColor)
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(reminder.type, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold), color = Color.DarkGray)
                            val dateStr = when (reminder.frequency) {
                                "Daily" -> ""
                                "Once" -> " on ${reminder.nextDate ?: ""}"
                                else -> " starting ${reminder.nextDate ?: ""}"
                            }
                            Text("${reminder.frequency} at ${reminder.timeOfDay ?: "N/A"}$dateStr", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                        }
                        if (!isPartnerView) {
                            IconButton(onClick = {
                                cycleTracker.deleteReminder(reminder.id)
                                notificationScheduler?.cancelNotification(
                                    com.bloom.notifications.reminderNotificationId(reminder.type, reminder.frequency)
                                )
                            }) {
                                Icon(Icons.Default.Delete, contentDescription = "Delete Reminder", tint = Color.Gray)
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
                colors = ButtonDefaults.buttonColors(containerColor = periodColor)
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("+ Log Period / Symptoms", style = MaterialTheme.typography.titleMedium)
            }
        }

        Spacer(Modifier.height(24.dp))

        if (isPartnerView) {
            PartnerStatsGrid(entries, birthControl, avgLength, effectivePartnerPerms)
        } else {
            OwnerStatsGrid(entries, avgLength)
            
            Spacer(Modifier.height(24.dp))
            
            // Pair with Partner Button
            Button(
                onClick = onPairClick,
                modifier = Modifier.fillMaxWidth().height(56.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = periodColor),
                border = BorderStroke(1.dp, periodColor.copy(alpha = 0.3f))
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
fun OwnerStatsGrid(entries: List<CycleEntry>, avgLength: Int) {
    val appColors = LocalAppColors.current
    val periodColor = appColors.primary
    val fertileColor = appColors.secondary

    val sortedPeriodDates = androidx.compose.runtime.remember(entries) {
        entries.filter { (it.intensity ?: 0) > 0 }.mapNotNull { runCatching { kotlinx.datetime.LocalDate.parse(it.date) }.getOrNull() }.sorted()
    }
    val cycleStarts = androidx.compose.runtime.remember(sortedPeriodDates) {
        if (sortedPeriodDates.isEmpty()) emptyList() else {
            val starts = mutableListOf<kotlinx.datetime.LocalDate>()
            starts.add(sortedPeriodDates[0])
            for (i in 1 until sortedPeriodDates.size) {
                if (sortedPeriodDates[i].toEpochDays() - sortedPeriodDates[i-1].toEpochDays() > 7L) {
                    starts.add(sortedPeriodDates[i])
                }
            }
            starts
        }
    }
    val cyclesTracked = cycleStarts.size
    val avgPeriodDuration = androidx.compose.runtime.remember(sortedPeriodDates) {
        if (sortedPeriodDates.isEmpty()) "--" else {
            val durations = mutableListOf<Int>()
            var currentDuration = 1
            for (i in 1 until sortedPeriodDates.size) {
                val gap = sortedPeriodDates[i].toEpochDays() - sortedPeriodDates[i-1].toEpochDays()
                if (gap in 1L..3L) {
                    currentDuration += gap.toInt()
                } else if (gap > 7L) {
                    durations.add(currentDuration)
                    currentDuration = 1
                }
            }
            durations.add(currentDuration)
            if (durations.isEmpty()) "--" else (durations.sum() / durations.size).toString()
        }
    }

    val cycleLengths = androidx.compose.runtime.remember(cycleStarts) {
        if (cycleStarts.size < 2) emptyList() else {
            val lengths = mutableListOf<Long>()
            for (i in 1 until cycleStarts.size) {
                val diff = cycleStarts[i].toEpochDays() - cycleStarts[i - 1].toEpochDays()
                if (diff in 15..90) {
                    lengths.add(diff)
                }
            }
            lengths
        }
    }
    val (accuracyStatus, accuracyPercent) = androidx.compose.runtime.remember(cycleLengths, entries) {
        when {
            cycleLengths.isEmpty() -> {
                if (entries.isNotEmpty()) "Learning" to "70%" else "Pending" to "--%"
            }
            cycleLengths.size == 1 -> {
                val len = cycleLengths.first()
                if (len in 24..35) "Good" to "85%" else "Moderate" to "75%"
            }
            else -> {
                val avg = cycleLengths.average()
                val meanDev = cycleLengths.map { kotlin.math.abs(it - avg) }.average()
                when {
                    meanDev <= 1.5 -> "High" to "98%"
                    meanDev <= 3.0 -> "Good" to "90%"
                    meanDev <= 5.0 -> "Moderate" to "80%"
                    else -> "Low" to "65%"
                }
            }
        }
    }

    Column {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            // Stat 1: Avg. Cycle Length
            Card(
                modifier = Modifier.weight(1f).aspectRatio(1.2f),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                border = BorderStroke(1.dp, Color.LightGray.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Box(modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(periodColor.copy(alpha=0.1f)), contentAlignment = Alignment.Center) {
                        Icon(Icons.AutoMirrored.Filled.TrendingUp, contentDescription = null, tint = periodColor, modifier = Modifier.size(16.dp))
                    }
                    Spacer(Modifier.weight(1f))
                    Text(if (avgLength == 0) "--" else "$avgLength", style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold))
                    Text("Avg. Cycle Length", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                }
            }
            
            // Stat 2: Period Duration
            Card(
                modifier = Modifier.weight(1f).aspectRatio(1.2f),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                border = BorderStroke(1.dp, Color.LightGray.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Box(modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(periodColor.copy(alpha=0.1f)), contentAlignment = Alignment.Center) {
                        Box(modifier = Modifier.size(12.dp).clip(CircleShape).background(periodColor))
                    }
                    Spacer(Modifier.weight(1f))
                    Text(avgPeriodDuration, style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold))
                    Text("Period Duration", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                }
            }
        }
        
        Spacer(Modifier.height(12.dp))
        
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            // Stat 3: Cycles Tracked
            Card(
                modifier = Modifier.weight(1f).aspectRatio(1.2f),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                border = BorderStroke(1.dp, Color.LightGray.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Box(modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(fertileColor.copy(alpha=0.1f)), contentAlignment = Alignment.Center) {
                        Box(modifier = Modifier.size(12.dp).clip(CircleShape).background(fertileColor))
                    }
                    Spacer(Modifier.weight(1f))
                    Text("$cyclesTracked", style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold))
                    Text("Cycles Tracked", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                }
            }
            
            // Stat 4: Prediction Accuracy
            Card(
                modifier = Modifier.weight(1f).aspectRatio(1.2f),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                border = BorderStroke(1.dp, Color.LightGray.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Box(modifier = Modifier.defaultMinSize(minWidth = 32.dp, minHeight = 32.dp).clip(RoundedCornerShape(8.dp)).background(fertileColor.copy(alpha = 0.1f)).padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
                            Text(accuracyStatus, style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold), color = fertileColor)
                        }
                        // Pill Badge
                        Box(modifier = Modifier.clip(CircleShape).background(fertileColor.copy(alpha = 0.1f)).padding(horizontal = 6.dp, vertical = 2.dp)) {
                            Text(accuracyPercent, style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold), color = fertileColor)
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = accuracyStatus,
                        style = if (accuracyStatus.length > 5) MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold) else MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text("Prediction Accuracy", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                }
            }
        }
    }
}

@Composable
fun PartnerStatsGrid(entries: List<CycleEntry>, birthControl: com.bloom.db.BirthControl?, avgLength: Int, permissions: com.bloom.sync.PartnerPermissions) {
    val appColors = LocalAppColors.current
    val periodColor = appColors.primary
    val fertileColor = appColors.secondary
    val primaryVariant = appColors.primaryVariant

    val sortedPeriodDates = androidx.compose.runtime.remember(entries) {
        entries.filter { (it.intensity ?: 0) > 0 }.mapNotNull { runCatching { kotlinx.datetime.LocalDate.parse(it.date) }.getOrNull() }.sorted()
    }
    val cycleStarts = androidx.compose.runtime.remember(sortedPeriodDates) {
        if (sortedPeriodDates.isEmpty()) emptyList() else {
            val starts = mutableListOf<kotlinx.datetime.LocalDate>()
            starts.add(sortedPeriodDates[0])
            for (i in 1 until sortedPeriodDates.size) {
                if (sortedPeriodDates[i].toEpochDays() - sortedPeriodDates[i-1].toEpochDays() > 7L) {
                    starts.add(sortedPeriodDates[i])
                }
            }
            starts
        }
    }
    val cyclesTracked = cycleStarts.size
    val avgPeriodDuration = androidx.compose.runtime.remember(sortedPeriodDates) {
        if (sortedPeriodDates.isEmpty()) "--" else {
            val durations = mutableListOf<Int>()
            var currentDuration = 1
            for (i in 1 until sortedPeriodDates.size) {
                val gap = sortedPeriodDates[i].toEpochDays() - sortedPeriodDates[i-1].toEpochDays()
                if (gap in 1L..3L) {
                    currentDuration += gap.toInt()
                } else if (gap > 7L) {
                    durations.add(currentDuration)
                    currentDuration = 1
                }
            }
            durations.add(currentDuration)
            if (durations.isEmpty()) "--" else (durations.sum() / durations.size).toString()
        }
    }

    Column {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            // Stat 1: Avg. Cycle Length
            Card(
                modifier = Modifier.weight(1f).aspectRatio(1.2f),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                border = BorderStroke(1.dp, Color.LightGray.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Box(modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(periodColor.copy(alpha=0.1f)), contentAlignment = Alignment.Center) {
                        Icon(Icons.AutoMirrored.Filled.TrendingUp, contentDescription = null, tint = periodColor, modifier = Modifier.size(16.dp))
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        if (permissions.shareCyclePhase) (if (avgLength == 0) "--" else "$avgLength") else "??",
                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold)
                    )
                    Text("Avg. Cycle Length", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                }
            }
            
            // Stat 2: Period Duration
            Card(
                modifier = Modifier.weight(1f).aspectRatio(1.2f),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                border = BorderStroke(1.dp, Color.LightGray.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Box(modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(periodColor.copy(alpha=0.1f)), contentAlignment = Alignment.Center) {
                        Box(modifier = Modifier.size(12.dp).clip(CircleShape).background(periodColor))
                    }
                    Spacer(Modifier.weight(1f))
                    Text(if (permissions.shareCyclePhase) (if (avgPeriodDuration == "--") "--" else avgPeriodDuration) else "??", style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold))
                    Text("Period Duration", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                }
            }
        }
        
        Spacer(Modifier.height(12.dp))
        
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            // Stat 3: Cycles Tracked (Previously incorrectly named Flow Intensity)
            Card(
                modifier = Modifier.weight(1f).aspectRatio(1.2f),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                border = BorderStroke(1.dp, Color.LightGray.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Box(modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(fertileColor.copy(alpha=0.1f)), contentAlignment = Alignment.Center) {
                        Box(modifier = Modifier.size(12.dp).clip(CircleShape).background(fertileColor))
                    }
                    Spacer(Modifier.weight(1f))
                    val cyclesText = if (permissions.shareCyclePhase) "$cyclesTracked" else "Not shared"
                    Text(
                        text = cyclesText,
                        style = if (cyclesText.length > 5) MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold) else MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text("Cycles Tracked", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                }
            }
            
            // Stat 4: Birth Control
            Card(
                modifier = Modifier.weight(1f).aspectRatio(1.2f),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                border = BorderStroke(1.dp, Color.LightGray.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Box(modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(primaryVariant.copy(alpha=0.1f)), contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.HealthAndSafety, contentDescription = null, tint = primaryVariant, modifier = Modifier.size(16.dp))
                    }
                    Spacer(Modifier.weight(1f))
                    val isBcActive = birthControl != null &&
                        birthControl.isActive != false &&
                        !birthControl.type.equals("None", ignoreCase = true)
                    val bcText = if (permissions.shareBirthControl) {
                        if (isBcActive) birthControl!!.type else "None"
                    } else {
                        "Not shared"
                    }
                    Text(
                        text = bcText,
                        style = if (bcText.length > 8) MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold) else MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val bcSubtitle = if (permissions.shareBirthControl && isBcActive && !birthControl?.reminderTime.isNullOrBlank()) {
                        "Birth Control · ${birthControl!!.reminderTime}"
                    } else {
                        "Birth Control"
                    }
                    Text(
                        text = bcSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.Gray,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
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
            color = Color.Gray,
            textAlign = TextAlign.Center
        )
    }
}
