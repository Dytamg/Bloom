package com.bloom.tracker

import com.bloom.db.BirthControl
import com.bloom.db.CycleEntry
import com.bloom.db.PregnancyTest
import com.bloom.ffi.RustBridge
import com.bloom.sync.PartnerPermissions
import com.bloom.utils.AppJson
import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable

private const val CLUSTER_GAP_DAYS = 7L
private const val UNLOGGED_GAP_EXTRA_DAYS = 14
private const val SYMPTOM_EARLY_TRIGGER_LEAD_DAYS = 3
private const val COPPER_IUD_MISSED_PERIOD_DAYS = 7

private val metricsBridge by lazy { RustBridge() }

@Serializable
data class SymptomCycleAnalysisResult(
    val episodesTracked: Int = 0,
    val anchorEpisodes: Int = 0,
    val bleedingAnchors: Int = 0,
    val symptomOnlyAnchors: Int = 0,
    val pmsLeadDays: Int = 0,
    val hasRecentSymptomTrigger: Boolean = false,
    val totalSymptomDays: Int = 0,
    val avgEpisodeDurationDays: Int = 0,
    val currentDayOfSymptomCycle: Int = 0,
    val estimatedLengthDays: Int = 28,
    val hasPredictedInterval: Boolean = false,
    val isInActiveEpisode: Boolean = false,
    val daysUntilNextExpected: Int? = null,
    val rayleighR: Double = 0.0,
    val rayleighZ: Double = 0.0,
    val pValue: Double = 1.0,
    val confidence: String = "None"
)

data class CycleStats(
    val sortedBleedingDates: List<LocalDate>,
    val cycleStarts: List<LocalDate>,
    val latestCycleStartDate: String?,
    val latestBleedingDate: LocalDate?,
    val cyclesTracked: Int,
    val avgPeriodDuration: String,
    val accuracyStatus: String,
    val accuracyPercent: String,
    val currentBleedingDay: Int,
    val daysSinceLastBleeding: Int?
) {
    companion object {
        val EMPTY = CycleStats(
            sortedBleedingDates = emptyList(),
            cycleStarts = emptyList(),
            latestCycleStartDate = null,
            latestBleedingDate = null,
            cyclesTracked = 0,
            avgPeriodDuration = "--",
            accuracyStatus = "Pending",
            accuracyPercent = "--%",
            currentBleedingDay = 0,
            daysSinceLastBleeding = null
        )
    }
}

data class SymptomCycleSummary(
    val episodeStarts: List<LocalDate>,
    val episodesTracked: Int,
    val avgEpisodeDuration: String,
    val totalSymptomDays: Int,
    val currentDayOfSymptomCycle: Int,
    val estimatedCycleLength: Int,
    val hasPredictedInterval: Boolean,
    val isInActiveEpisode: Boolean,
    val daysUntilNextExpected: Int?,
    val confidence: String = "None",
    val anchorEpisodes: Int = episodesTracked,
    val bleedingAnchors: Int = 0,
    val symptomOnlyAnchors: Int = 0,
    val pmsLeadDays: Int = 0,
    val hasRecentSymptomTrigger: Boolean = false
) {
    companion object {
        val EMPTY = SymptomCycleSummary(
            episodeStarts = emptyList(),
            episodesTracked = 0,
            avgEpisodeDuration = "--",
            totalSymptomDays = 0,
            currentDayOfSymptomCycle = 0,
            estimatedCycleLength = 28,
            hasPredictedInterval = false,
            isInActiveEpisode = false,
            daysUntilNextExpected = null,
            confidence = "None",
            anchorEpisodes = 0,
            bleedingAnchors = 0,
            symptomOnlyAnchors = 0,
            pmsLeadDays = 0,
            hasRecentSymptomTrigger = false
        )

        fun fromRustAnalysis(
            result: SymptomCycleAnalysisResult,
            includeSymptoms: Boolean
        ): SymptomCycleSummary {
            if (!includeSymptoms || (result.totalSymptomDays == 0 && result.symptomOnlyAnchors == 0)) {
                return EMPTY
            }
            return SymptomCycleSummary(
                episodeStarts = emptyList(),
                episodesTracked = result.episodesTracked,
                avgEpisodeDuration = if (result.avgEpisodeDurationDays > 0) result.avgEpisodeDurationDays.toString() else "--",
                totalSymptomDays = result.totalSymptomDays,
                currentDayOfSymptomCycle = result.currentDayOfSymptomCycle,
                estimatedCycleLength = result.estimatedLengthDays,
                hasPredictedInterval = result.hasPredictedInterval,
                isInActiveEpisode = result.isInActiveEpisode,
                daysUntilNextExpected = result.daysUntilNextExpected,
                confidence = result.confidence,
                anchorEpisodes = result.anchorEpisodes,
                bleedingAnchors = result.bleedingAnchors,
                symptomOnlyAnchors = result.symptomOnlyAnchors,
                pmsLeadDays = result.pmsLeadDays,
                hasRecentSymptomTrigger = result.hasRecentSymptomTrigger
            )
        }
    }
}

sealed class DashboardVisualState(val transitionKey: String) {
    data object HiddenByPartner : DashboardVisualState("hidden_by_partner")
    data object Loading : DashboardVisualState("loading")
    data class ActiveBleeding(
        val phase: String,
        val currentDay: Int,
        val totalDays: Int
    ) : DashboardVisualState("active_bleeding")

    data class NonBleedingSymptomCycle(
        val summary: SymptomCycleSummary,
        val daysSinceLastBleeding: Int?
    ) : DashboardVisualState("non_bleeding")

    data class CopperIudMissedPeriod(
        val daysLate: Int,
        val daysSinceLastBleeding: Int?
    ) : DashboardVisualState("copper_iud_missed")

    data class PositivePregnancy(val currentDay: Int) : DashboardVisualState("positive_pregnancy")
    data object PredictionsPaused : DashboardVisualState("predictions_paused")

    data class Empty(val isPartnerView: Boolean) : DashboardVisualState("empty_$isPartnerView")
    data object AwaitingPeriod : DashboardVisualState("awaiting_period")
    data object UnloggedGap : DashboardVisualState("unlogged_gap")
    data class NotShared(val isPartnerView: Boolean) : DashboardVisualState("not_shared_$isPartnerView")
}

data class DashboardComputation(
    val isLoading: Boolean,
    val bleedingAnalysis: CycleAnalysis,
    val cycleStats: CycleStats,
    val currentPhase: String,
    val useSymptomCycleMode: Boolean,
    val symptomSummary: SymptomCycleSummary,
    val visualState: DashboardVisualState,
    val suppressesFertility: Boolean = false,
    val isPausedMode: Boolean = false,
    val hasActivePositivePregnancy: Boolean = false
) {
    companion object {
        val INITIAL = DashboardComputation(
            isLoading = true,
            bleedingAnalysis = CycleAnalysis(28, false),
            cycleStats = CycleStats.EMPTY,
            currentPhase = "Loading",
            useSymptomCycleMode = false,
            symptomSummary = SymptomCycleSummary.EMPTY,
            visualState = DashboardVisualState.Loading
        )
    }
}

@Serializable
private data class BirthControlInputWire(val type: String? = null, val isActive: Boolean? = null)

@Serializable
internal data class BirthControlClassificationWire(
    val isCopperIud: Boolean = false,
    val isAmenorrheic: Boolean = false,
    val suppressesFertility: Boolean = false,
    val isPausedMode: Boolean = false
)

@Serializable
private data class PregnancyTestWire(
    val date: String,
    val result: String
)

@Serializable
private data class DashboardEntryWire(
    val date: String,
    val intensity: Int = 0,
    val notes: String? = null,
    val painLevel: Int? = null,
    val symptoms: String? = null
)

@Serializable
private data class ComputeStatsRequestWire(val entries: List<DashboardEntryWire>, val today: String)

@Serializable
private data class CycleStatsWire(
    val sortedBleedingDates: List<String> = emptyList(),
    val cycleStarts: List<String> = emptyList(),
    val latestCycleStartDate: String? = null,
    val latestBleedingDate: String? = null,
    val cyclesTracked: Int = 0,
    val avgPeriodDuration: String = "--",
    val accuracyStatus: String = "Pending",
    val accuracyPercent: String = "--%",
    val currentBleedingDay: Int = 0,
    val daysSinceLastBleeding: Int? = null
)

@Serializable
private data class VisualStateWire(
    val kind: String = "empty",
    val phase: String? = null,
    val currentDay: Int? = null,
    val totalDays: Int? = null,
    val daysLate: Int? = null,
    val daysSinceLastBleeding: Int? = null,
    val isPartnerView: Boolean = false
)

@Serializable
private data class DashboardSnapshotRequestWire(
    val entries: List<DashboardEntryWire>,
    val birthControl: BirthControlInputWire? = null,
    val pregnancyTests: List<PregnancyTestWire> = emptyList(),
    val isPartnerView: Boolean = false,
    val permissions: PartnerPermissions = PartnerPermissions(),
    val today: String
)

@Serializable
private data class DashboardSnapshotResponseWire(
    val averageLength: Int = 28,
    val varianceDays: Int = 0,
    val isIrregular: Boolean = false,
    val cycleStats: CycleStatsWire = CycleStatsWire(),
    val currentPhase: String = "Hidden",
    val useSymptomCycleMode: Boolean = false,
    val symptomAnalysis: SymptomCycleAnalysisResult = SymptomCycleAnalysisResult(),
    val isCopperIud: Boolean = false,
    val isAmenorrheic: Boolean = false,
    val suppressesFertility: Boolean = false,
    val isPausedMode: Boolean = false,
    val hasActivePositivePregnancy: Boolean = false,
    val visualState: VisualStateWire = VisualStateWire()
)

private fun parseIsoDateOrNull(raw: String): LocalDate? =
    runCatching { LocalDate.parse(raw) }.getOrNull()

private fun daysBetween(start: LocalDate, end: LocalDate): Long =
    end.toEpochDays() - start.toEpochDays()

private fun hasTrackedSymptomsOrPain(entry: CycleEntry): Boolean =
    (entry.painLevel ?: 0) > 0 || !entry.symptoms.isNullOrBlank()

private fun CycleStatsWire.toCycleStats(): CycleStats = CycleStats(
    sortedBleedingDates = sortedBleedingDates.mapNotNull(::parseIsoDateOrNull),
    cycleStarts = cycleStarts.mapNotNull(::parseIsoDateOrNull),
    latestCycleStartDate = latestCycleStartDate,
    latestBleedingDate = latestBleedingDate?.let(::parseIsoDateOrNull),
    cyclesTracked = cyclesTracked,
    avgPeriodDuration = avgPeriodDuration,
    accuracyStatus = accuracyStatus,
    accuracyPercent = accuracyPercent,
    currentBleedingDay = currentBleedingDay,
    daysSinceLastBleeding = daysSinceLastBleeding
)

private fun CycleEntry.toDashboardWire(): DashboardEntryWire = DashboardEntryWire(
    date = date,
    intensity = intensity ?: 0,
    notes = notes,
    painLevel = painLevel,
    symptoms = symptoms
)

private fun VisualStateWire.toVisualState(symptomSummary: SymptomCycleSummary): DashboardVisualState =
    when (kind) {
        "hidden_by_partner" -> DashboardVisualState.HiddenByPartner
        "loading" -> DashboardVisualState.Loading
        "active_bleeding" -> DashboardVisualState.ActiveBleeding(
            phase = phase.orEmpty(),
            currentDay = currentDay ?: 1,
            totalDays = totalDays ?: 28
        )
        "non_bleeding" -> DashboardVisualState.NonBleedingSymptomCycle(
            summary = symptomSummary,
            daysSinceLastBleeding = daysSinceLastBleeding
        )
        "copper_iud_missed" -> DashboardVisualState.CopperIudMissedPeriod(
            daysLate = daysLate ?: 0,
            daysSinceLastBleeding = daysSinceLastBleeding
        )
        "positive_pregnancy" -> DashboardVisualState.PositivePregnancy(currentDay = currentDay ?: 1)
        "predictions_paused" -> DashboardVisualState.PredictionsPaused
        "awaiting_period" -> DashboardVisualState.AwaitingPeriod
        "unlogged_gap" -> DashboardVisualState.UnloggedGap
        "not_shared" -> DashboardVisualState.NotShared(isPartnerView)
        else -> DashboardVisualState.Empty(isPartnerView)
    }

internal fun classifyBirthControl(
    birthControl: BirthControl?,
    rustBridge: RustBridge = metricsBridge
): BirthControlClassificationWire {
    if (birthControl == null) return BirthControlClassificationWire()
    val input = AppJson.encodeToString(
        BirthControlInputWire.serializer(),
        BirthControlInputWire(birthControl.type, birthControl.isActive)
    )
    val raw = rustBridge.classifyBirthControlJson(input)
    if (raw.isEmpty()) return BirthControlClassificationWire()
    return runCatching {
        AppJson.decodeFromString(BirthControlClassificationWire.serializer(), raw)
    }.getOrDefault(BirthControlClassificationWire())
}

/**
 * Returns true for active copper / non-hormonal IUDs (delegated to Rust single source of truth).
 */
fun isCopperIudMethod(birthControl: BirthControl?): Boolean =
    classifyBirthControl(birthControl).isCopperIud

/**
 * Returns true only for confirmed active hormonal IUD/LNG-IUS or long-acting progestin
 * methods where amenorrhea is clinically expected (delegated to Rust single source of truth).
 */
fun isAmenorrheicBirthControl(birthControl: BirthControl?): Boolean =
    classifyBirthControl(birthControl).isAmenorrheic

/** Returns true for hormonal contraceptives or paused modes where fertile windows must be hidden. */
fun suppressesFertilityWindow(birthControl: BirthControl?): Boolean =
    classifyBirthControl(birthControl).suppressesFertility

/** Returns true when the user selected a non-cycle Pause Predictions mode. */
fun isPausedPredictionsMode(birthControl: BirthControl?): Boolean =
    classifyBirthControl(birthControl).isPausedMode

/** Computes bleeding-cycle summary statistics via the Rust core. */
fun computeCycleStats(entries: List<CycleEntry>, today: LocalDate): CycleStats {
    val req = AppJson.encodeToString(
        ComputeStatsRequestWire.serializer(),
        ComputeStatsRequestWire(entries = entries.map { it.toDashboardWire() }, today = today.toString())
    )
    val raw = metricsBridge.computeCycleStatsJson(req)
    if (raw.isEmpty()) return CycleStats.EMPTY
    return runCatching {
        AppJson.decodeFromString(CycleStatsWire.serializer(), raw).toCycleStats()
    }.getOrDefault(CycleStats.EMPTY)
}

/** Computes the complete dashboard state in a single coarse-grained Rust JNI call. */
fun computeDashboardSnapshot(
    entries: List<CycleEntry>,
    birthControl: BirthControl?,
    isPartnerView: Boolean,
    partnerPerms: PartnerPermissions,
    today: LocalDate,
    rustBridge: RustBridge = metricsBridge,
    pregnancyTests: List<PregnancyTest> = emptyList()
): DashboardComputation {
    val req = AppJson.encodeToString(
        DashboardSnapshotRequestWire.serializer(),
        DashboardSnapshotRequestWire(
            entries = entries.map { it.toDashboardWire() },
            birthControl = birthControl?.let { BirthControlInputWire(it.type, it.isActive) },
            pregnancyTests = pregnancyTests.map { PregnancyTestWire(it.date, it.result) },
            isPartnerView = isPartnerView,
            permissions = partnerPerms,
            today = today.toString()
        )
    )
    val raw = rustBridge.computeDashboardSnapshotJson(req)
    if (raw.isEmpty()) {
        return DashboardComputation.INITIAL.copy(isLoading = false, visualState = DashboardVisualState.Empty(isPartnerView))
    }
    val snap = runCatching {
        AppJson.decodeFromString(DashboardSnapshotResponseWire.serializer(), raw)
    }.getOrNull() ?: return DashboardComputation.INITIAL.copy(isLoading = false, visualState = DashboardVisualState.Empty(isPartnerView))
    val includeSymptoms = !isPartnerView || partnerPerms.shareSymptomsMoods
    val symptomSummary = if (snap.useSymptomCycleMode && includeSymptoms) {
        SymptomCycleSummary.fromRustAnalysis(snap.symptomAnalysis, includeSymptoms = true)
    } else {
        SymptomCycleSummary.EMPTY
    }
    return DashboardComputation(
        isLoading = false,
        bleedingAnalysis = CycleAnalysis(snap.averageLength, snap.isIrregular, snap.varianceDays),
        cycleStats = snap.cycleStats.toCycleStats(),
        currentPhase = snap.currentPhase,
        useSymptomCycleMode = snap.useSymptomCycleMode,
        symptomSummary = symptomSummary,
        visualState = snap.visualState.toVisualState(symptomSummary),
        suppressesFertility = snap.suppressesFertility,
        isPausedMode = snap.isPausedMode,
        hasActivePositivePregnancy = snap.hasActivePositivePregnancy
    )
}

/**
 * Returns sorted unique dates for zero-flow pain/symptom entries occurring after the
 * most recent bleeding date (or all such dates when no bleeding has been recorded).
 */
fun extractPostBleedSymptomDates(
    entries: List<CycleEntry>,
    latestBleedingDate: LocalDate?
): List<LocalDate> = entries
    .filter { (it.intensity ?: 0) == 0 && hasTrackedSymptomsOrPain(it) }
    .mapNotNull { parseIsoDateOrNull(it.date) }
    .filter { latestBleedingDate == null || it > latestBleedingDate }
    .distinct()
    .sorted()

/**
 * Determines whether the dashboard should use the non-bleeding IUD/DIU symptom cycle
 * counter instead of bleeding-based cycle predictions or an "Unlogged Gap" warning.
 */
fun shouldUseSymptomCycleMode(
    birthControl: BirthControl?,
    cycleStats: CycleStats,
    bleedingAvgLength: Int,
    isPartnerView: Boolean,
    shareCyclePhase: Boolean,
    hasRecentSymptomTrigger: Boolean = false
): Boolean {
    if (isPartnerView && !shareCyclePhase) return false
    if (!isAmenorrheicBirthControl(birthControl)) return false
    if (cycleStats.latestCycleStartDate == null) return true
    val safeLen = bleedingAvgLength.coerceIn(15, 90)
    if (cycleStats.currentBleedingDay > safeLen + UNLOGGED_GAP_EXTRA_DAYS) return true
    return hasRecentSymptomTrigger && cycleStats.currentBleedingDay >= safeLen - SYMPTOM_EARLY_TRIGGER_LEAD_DAYS
}

private fun computeClusterStarts(sortedUniqueDates: List<LocalDate>): List<LocalDate> {
    if (sortedUniqueDates.isEmpty()) return emptyList()
    val starts = mutableListOf(sortedUniqueDates[0])
    for (i in 1 until sortedUniqueDates.size) {
        if (daysBetween(sortedUniqueDates[i - 1], sortedUniqueDates[i]) > CLUSTER_GAP_DAYS) {
            starts.add(sortedUniqueDates[i])
        }
    }
    return starts
}

private fun computeAverageDurationDays(sortedUniqueDates: List<LocalDate>): String {
    if (sortedUniqueDates.isEmpty()) return "--"
    val durations = mutableListOf<Int>()
    var currentDuration = 1
    for (i in 1 until sortedUniqueDates.size) {
        val gap = daysBetween(sortedUniqueDates[i - 1], sortedUniqueDates[i])
        if (gap in 1L..CLUSTER_GAP_DAYS) {
            currentDuration += gap.toInt()
        } else {
            durations.add(currentDuration)
            currentDuration = 1
        }
    }
    durations.add(currentDuration)
    return (durations.sum() / durations.size).toString()
}

/** Builds non-bleeding symptom-cycle episode counts and cycle-day metrics. */
fun computeSymptomCycleSummary(
    entries: List<CycleEntry>,
    latestBleedingDate: LocalDate?,
    today: LocalDate,
    symptomAnalysis: CycleAnalysis,
    includeSymptoms: Boolean
): SymptomCycleSummary {
    if (!includeSymptoms) return SymptomCycleSummary.EMPTY
    val symptomDates = extractPostBleedSymptomDates(entries, latestBleedingDate)
    if (symptomDates.isEmpty()) return SymptomCycleSummary.EMPTY

    val episodeStarts = computeClusterStarts(symptomDates)
    val latestEpisodeStart = episodeStarts.last()
    val lastSymptomDate = symptomDates.last()
    val currentDay = (daysBetween(latestEpisodeStart, today) + 1L).coerceAtLeast(1L).toInt()
    val daysSinceLastSymptom = daysBetween(lastSymptomDate, today)
    val hasPredictedInterval = episodeStarts.size >= 2
    val estimatedLength = symptomAnalysis.averageLength.coerceIn(15, 90)
    return SymptomCycleSummary(
        episodeStarts = episodeStarts,
        episodesTracked = episodeStarts.size,
        avgEpisodeDuration = computeAverageDurationDays(symptomDates),
        totalSymptomDays = symptomDates.size,
        currentDayOfSymptomCycle = currentDay,
        estimatedCycleLength = estimatedLength,
        hasPredictedInterval = hasPredictedInterval,
        isInActiveEpisode = daysSinceLastSymptom in 0L..1L,
        daysUntilNextExpected = if (hasPredictedInterval) estimatedLength - currentDay else null
    )
}

private fun resolveNonActiveVisualState(
    hasEntries: Boolean,
    latestCycleStartDate: String?,
    isPartnerView: Boolean
): DashboardVisualState = when {
    !hasEntries -> DashboardVisualState.Empty(isPartnerView)
    latestCycleStartDate == null -> DashboardVisualState.AwaitingPeriod
    else -> DashboardVisualState.NotShared(isPartnerView)
}

private fun resolveCopperIudAlert(
    isCopperIud: Boolean,
    bleedingCycleStats: CycleStats,
    bleedingAvgLength: Int
): DashboardVisualState.CopperIudMissedPeriod? {
    if (!isCopperIud || bleedingCycleStats.latestCycleStartDate == null) return null
    val daysLate = bleedingCycleStats.currentBleedingDay - bleedingAvgLength.coerceIn(15, 90)
    if (daysLate < COPPER_IUD_MISSED_PERIOD_DAYS) return null
    return DashboardVisualState.CopperIudMissedPeriod(
        daysLate = daysLate,
        daysSinceLastBleeding = bleedingCycleStats.daysSinceLastBleeding
    )
}

private fun isActiveBleedingPhase(phase: String): Boolean =
    phase != "Invalid Date" && phase != "Hidden" && phase != "Unknown"

/** Maps privacy flags, loading state, bleeding phase, and symptom-cycle state into one UI state. */
fun resolveDashboardVisualState(
    isPartnerView: Boolean,
    shareCyclePhase: Boolean,
    isLoading: Boolean,
    hasEntries: Boolean,
    currentPhase: String,
    bleedingCycleStats: CycleStats,
    bleedingAvgLength: Int,
    useSymptomCycleMode: Boolean,
    symptomSummary: SymptomCycleSummary,
    isCopperIud: Boolean = false
): DashboardVisualState {
    if (isPartnerView && !shareCyclePhase) return DashboardVisualState.HiddenByPartner
    if (isLoading) return DashboardVisualState.Loading
    if (useSymptomCycleMode) {
        return DashboardVisualState.NonBleedingSymptomCycle(
            summary = symptomSummary,
            daysSinceLastBleeding = bleedingCycleStats.daysSinceLastBleeding
        )
    }
    resolveCopperIudAlert(isCopperIud, bleedingCycleStats, bleedingAvgLength)?.let { return it }
    if (currentPhase == "Unlogged Gap") return DashboardVisualState.UnloggedGap
    if (isActiveBleedingPhase(currentPhase)) {
        return DashboardVisualState.ActiveBleeding(
            phase = currentPhase,
            currentDay = bleedingCycleStats.currentBleedingDay,
            totalDays = bleedingAvgLength
        )
    }
    return resolveNonActiveVisualState(hasEntries, bleedingCycleStats.latestCycleStartDate, isPartnerView)
}
