package com.bloom.tracker

import com.bloom.db.BirthControl
import com.bloom.db.CycleEntry
import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable
import kotlin.math.abs

private const val CLUSTER_GAP_DAYS = 7L
private const val UNLOGGED_GAP_EXTRA_DAYS = 14
private const val COPPER_IUD_MISSED_PERIOD_DAYS = 7
private const val MIN_VALID_CYCLE_DAYS = 15L
private const val MAX_VALID_CYCLE_DAYS = 90L

private val HORMONAL_AMENORRHEIC_METHOD_TOKENS = listOf(
    "hormonal iud",
    "diu hormonal",
    "lng-ius",
    "mirena",
    "liletta",
    "kyleena",
    "skyla",
    "jaydess",
    "implant",
    "implante",
    "nexplanon",
    "injection",
    "inyecci",
    "depo"
)

@Serializable
data class SymptomCycleAnalysisResult(
    val episodesTracked: Int = 0,
    val anchorEpisodes: Int = 0,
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
    val anchorEpisodes: Int = episodesTracked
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
            anchorEpisodes = 0
        )

        fun fromRustAnalysis(
            result: SymptomCycleAnalysisResult,
            includeSymptoms: Boolean
        ): SymptomCycleSummary {
            if (!includeSymptoms || result.totalSymptomDays == 0) return EMPTY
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
                anchorEpisodes = result.anchorEpisodes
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
    val visualState: DashboardVisualState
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

private fun parseIsoDateOrNull(raw: String): LocalDate? =
    runCatching { LocalDate.parse(raw) }.getOrNull()

private fun daysBetween(start: LocalDate, end: LocalDate): Long =
    end.toEpochDays() - start.toEpochDays()

private fun hasTrackedSymptomsOrPain(entry: CycleEntry): Boolean =
    (entry.painLevel ?: 0) > 0 || !entry.symptoms.isNullOrBlank()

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

private fun computeValidCycleLengths(cycleStarts: List<LocalDate>): List<Long> {
    if (cycleStarts.size < 2) return emptyList()
    return cycleStarts.zipWithNext { prev, next -> daysBetween(prev, next) }
        .filter { it in MIN_VALID_CYCLE_DAYS..MAX_VALID_CYCLE_DAYS }
}

private fun computeAccuracyFromLengths(cycleLengths: List<Long>, hasEntries: Boolean): Pair<String, String> {
    if (cycleLengths.isEmpty()) {
        return if (hasEntries) "Learning" to "70%" else "Pending" to "--%"
    }
    if (cycleLengths.size == 1) {
        return if (cycleLengths.first() in 24L..35L) "Good" to "85%" else "Moderate" to "75%"
    }
    val avg = cycleLengths.average()
    val meanDev = cycleLengths.map { abs(it - avg) }.average()
    return when {
        meanDev <= 1.5 -> "High" to "98%"
        meanDev <= 3.0 -> "Good" to "90%"
        meanDev <= 5.0 -> "Moderate" to "80%"
        else -> "Low" to "65%"
    }
}

private fun activeNormalizedMethod(birthControl: BirthControl?): String? {
    if (birthControl == null || birthControl.isActive == false) return null
    val normalized = birthControl.type.trim().lowercase()
    return normalized.takeIf { it.isNotEmpty() && it != "none" }
}

/**
 * Returns true for active copper / non-hormonal IUDs (DIU de cobre, ParaGard).
 * Missed periods on copper IUDs require pregnancy/ectopic evaluation, never no-bleed mode.
 */
fun isCopperIudMethod(birthControl: BirthControl?): Boolean {
    val normalized = activeNormalizedMethod(birthControl) ?: return false
    val hasIud = normalized.contains("iud") || normalized.contains("diu") || normalized.contains("paragard")
    val isCopper = normalized.contains("copper") || normalized.contains("cobre") ||
        normalized.contains("paragard") || normalized.contains("non-hormonal") ||
        normalized.contains("no hormonal")
    return hasIud && isCopper
}

/**
 * Returns true only for confirmed active hormonal IUD/LNG-IUS or long-acting progestin
 * methods where amenorrhea is clinically expected. Explicitly excludes copper, non-hormonal,
 * and unspecified IUD/DIU strings (fails closed).
 */
fun isAmenorrheicBirthControl(birthControl: BirthControl?): Boolean {
    if (isCopperIudMethod(birthControl)) return false
    val normalized = activeNormalizedMethod(birthControl) ?: return false
    return HORMONAL_AMENORRHEIC_METHOD_TOKENS.any { token -> normalized.contains(token) }
}

/** Computes bleeding-cycle summary statistics once for dashboard and stats grids. */
fun computeCycleStats(entries: List<CycleEntry>, today: LocalDate): CycleStats {
    val sortedDates = entries
        .filter { (it.intensity ?: 0) > 0 }
        .mapNotNull { parseIsoDateOrNull(it.date) }
        .distinct()
        .sorted()
    val cycleStarts = computeClusterStarts(sortedDates)
    val latestStart = cycleStarts.lastOrNull()
    val latestBleed = sortedDates.lastOrNull()
    val (accuracyStatus, accuracyPercent) = computeAccuracyFromLengths(
        cycleLengths = computeValidCycleLengths(cycleStarts),
        hasEntries = entries.isNotEmpty()
    )
    return CycleStats(
        sortedBleedingDates = sortedDates,
        cycleStarts = cycleStarts,
        latestCycleStartDate = latestStart?.toString(),
        latestBleedingDate = latestBleed,
        cyclesTracked = cycleStarts.size,
        avgPeriodDuration = computeAverageDurationDays(sortedDates),
        accuracyStatus = accuracyStatus,
        accuracyPercent = accuracyPercent,
        currentBleedingDay = latestStart?.let { (daysBetween(it, today) + 1L).coerceAtLeast(1L).toInt() } ?: 0,
        daysSinceLastBleeding = latestBleed?.let { daysBetween(it, today).coerceAtLeast(0L).toInt() }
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
    shareCyclePhase: Boolean
): Boolean {
    if (isPartnerView && !shareCyclePhase) return false
    if (!isAmenorrheicBirthControl(birthControl)) return false
    if (cycleStats.latestCycleStartDate == null) return true
    val safeLen = bleedingAvgLength.coerceIn(15, 90)
    return cycleStats.currentBleedingDay > safeLen + UNLOGGED_GAP_EXTRA_DAYS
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
