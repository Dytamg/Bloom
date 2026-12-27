@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.bloom.tracker

import com.bloom.db.CycleEntry
import com.bloom.ffi.RustBridge
import com.bloom.db.CycleQueries
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import com.bloom.utils.AppJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.daysUntil
import kotlinx.datetime.toLocalDateTime
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.plus

@Serializable
data class CyclePredictionResult(
    val expectedPeriodDays: Set<String> = emptySet(),
    val fertileWindow: Set<String> = emptySet(),
    val currentDayOfCycle: Int = 1,
    val estimatedLength: Int = 28,
    val varianceDays: Int = 0,
    val isIrregular: Boolean = false
)

@Serializable
private data class PredictionEntryWire(
    val date: String,
    val intensity: Int,
    val notes: String? = null
)

@Serializable
private data class ContextualPredictionRequestWire(
    val historyJson: String,
    val suppressFertility: Boolean = false,
    val pauseAll: Boolean = false
)

@Serializable
data class CyclePrediction(
    val estimated_length_days: Int = 28,
    val variance_days: Int = 0,
    val is_irregular: Boolean = false
)

@Serializable
data class SanitizedEntryInput(
    val intensity: Int = 0,
    val notes: String? = null,
    val sexualRelations: String? = null,
    val painLevel: Int? = null,
    val symptoms: String? = null
)

data class CycleAnalysis(
    val averageLength: Int,
    val isIrregular: Boolean,
    val varianceDays: Int = 0
)

data class DashboardPhaseKey(
    val latestCycleStartDate: String?,
    val avgLength: Int,
    val canShowPhase: Boolean
)

fun resolveDashboardPhaseKey(
    latestCycleStartDate: String?,
    avgLength: Int,
    canShowPhase: Boolean
): DashboardPhaseKey = DashboardPhaseKey(latestCycleStartDate, avgLength, canShowPhase)

fun resolveDashboardCyclePhase(
    isPartner: Boolean,
    shareCyclePhase: Boolean,
    latestCycleStartDate: String?,
    avgLength: Int,
    calculatePhase: (String, Int) -> String
): String {
    if (isPartner && !shareCyclePhase) return "Hidden"
    if (latestCycleStartDate.isNullOrBlank()) return "Hidden"
    return calculatePhase(latestCycleStartDate, avgLength)
}

class CycleTracker(
    private val rustBridge: RustBridge,
    private val cycleQueries: CycleQueries,
    private val coroutineScope: CoroutineScope,
    var isReadOnlyMode: () -> Boolean = { false }
) {
    private val trackerMutex = Mutex()
    private val refreshMutex = Mutex()

    private val _loggedDates = MutableStateFlow<Set<LocalDate>>(emptySet())
    val loggedDates: StateFlow<Set<LocalDate>> = _loggedDates.asStateFlow()

    private val _predictedDates = MutableStateFlow<Set<LocalDate>>(emptySet())
    val predictedDates: StateFlow<Set<LocalDate>> = _predictedDates.asStateFlow()

    private val _fertileDates = MutableStateFlow<Set<LocalDate>>(emptySet())
    val fertileDates: StateFlow<Set<LocalDate>> = _fertileDates.asStateFlow()
    
    private val _currentCycleDay = MutableStateFlow<Int>(1)
    val currentCycleDay: StateFlow<Int> = _currentCycleDay.asStateFlow()

    private val _refreshGeneration = MutableStateFlow(0L)
    val refreshGeneration: StateFlow<Long> = _refreshGeneration.asStateFlow()

    fun logNewPeriod(
        date: LocalDate, 
        intensity: Int, 
        notes: String? = null, 
        sexualRelations: String? = null, 
        painLevel: Int? = null, 
        symptoms: String? = null
    ) {
        if (isReadOnlyMode()) return
        coroutineScope.launch(Dispatchers.Default) {
            trackerMutex.withLock {
                if (isReadOnlyMode()) return@withLock
                val dateStr = date.toString()
                val existing = cycleQueries.selectEntryByDate(dateStr).executeAsOneOrNull()
                val cleaned = rustBridge.sanitizeEntryInput(
                    intensity = intensity,
                    notes = notes?.takeIf { it.isNotEmpty() },
                    sexualRelations = sexualRelations,
                    painLevel = painLevel ?: existing?.painLevel,
                    symptoms = symptoms?.takeIf { it.isNotEmpty() }
                )
                val finalNotes = if (notes != null) cleaned.notes else existing?.notes
                val finalSymptoms = if (symptoms != null) cleaned.symptoms else existing?.symptoms
                val finalSexual = cleaned.sexualRelations ?: existing?.sexualRelations
                cycleQueries.insertEntry(dateStr, cleaned.intensity, finalNotes, finalSexual, cleaned.painLevel, finalSymptoms)
                refreshCycleStateInternal()
            }
        }
    }

    fun logSexualRelation(date: LocalDate, relation: String?) {
        if (isReadOnlyMode()) return
        coroutineScope.launch(Dispatchers.Default) {
            trackerMutex.withLock {
                if (isReadOnlyMode()) return@withLock
                val dateStr = date.toString()
                val existing = cycleQueries.selectEntryByDate(dateStr).executeAsOneOrNull()
                val cleanRelation = rustBridge.sanitizeEntryInput(
                    intensity = existing?.intensity ?: 0,
                    notes = null,
                    sexualRelations = relation,
                    painLevel = null,
                    symptoms = null
                ).sexualRelations
                if (existing != null) {
                    cycleQueries.insertEntry(dateStr, existing.intensity, existing.notes, cleanRelation, existing.painLevel, existing.symptoms)
                } else {
                    cycleQueries.insertEntry(dateStr, 0, null, cleanRelation, null, null)
                }
                refreshCycleStateInternal()
            }
        }
    }

    private fun resolveNotesAndRelations(
        isFirstDay: Boolean,
        sanitizedNotes: String?,
        sexualRelations: String?,
        existing: CycleEntry?
    ): Pair<String?, String?> {
        val finalNotes = if (isFirstDay) sanitizedNotes else existing?.notes
        val finalRelations = existing?.sexualRelations ?: sexualRelations?.take(50)
        return Pair(finalNotes, finalRelations)
    }

    private fun resolvePainAndSymptoms(
        validPain: Int?,
        symptoms: String?,
        cleanSymptoms: String?,
        existing: CycleEntry?
    ): Pair<Int?, String?> {
        val finalPainLevel = validPain ?: existing?.painLevel
        val finalSymptoms = if (symptoms != null) {
            if (symptoms.isEmpty()) null else cleanSymptoms
        } else {
            existing?.symptoms
        }
        return Pair(finalPainLevel, finalSymptoms)
    }

    private fun resolvePeriodDayValues(
        currentDate: LocalDate,
        isFirstDay: Boolean,
        sanitizedNotes: String?,
        sexualRelations: String?,
        validPain: Int?,
        symptoms: String?,
        cleanSymptoms: String?
    ): Quad<String?, String?, Int?, String?> {
        val dateStr = currentDate.toString()
        val existing = cycleQueries.selectEntryByDate(dateStr).executeAsOneOrNull()
        val nr = resolveNotesAndRelations(isFirstDay, sanitizedNotes, sexualRelations, existing)
        val ps = resolvePainAndSymptoms(validPain, symptoms, cleanSymptoms, existing)
        return Quad(nr.first, nr.second, ps.first, ps.second)
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun processPeriodDayRange(
        startDate: LocalDate,
        endDate: LocalDate,
        validIntensity: Int,
        sanitizedNotes: String?,
        sexualRelations: String?,
        validPain: Int?,
        symptoms: String?,
        cleanSymptoms: String?
    ) {
        var currentDate = startDate
        var isFirstDay = true
        while (currentDate <= endDate) {
            val dateStr = currentDate.toString()
            val (fNotes, fRelations, fPain, fSymptoms) = resolvePeriodDayValues(
                currentDate, isFirstDay, sanitizedNotes, sexualRelations, validPain, symptoms, cleanSymptoms
            )
            cycleQueries.insertEntry(dateStr, validIntensity, fNotes, fRelations, fPain, fSymptoms)
            currentDate = currentDate.plus(1, kotlinx.datetime.DateTimeUnit.DAY)
            isFirstDay = false
        }
    }

    fun logNewPeriodRange(
        startDate: LocalDate, 
        endDate: LocalDate, 
        intensity: Int, 
        notes: String? = null, 
        sexualRelations: String? = null,
        painLevel: Int? = null,
        symptoms: String? = null
    ) {
        if (isReadOnlyMode()) return
        coroutineScope.launch(Dispatchers.Default) {
            trackerMutex.withLock {
                if (isReadOnlyMode()) return@withLock
                val cleaned = rustBridge.sanitizeEntryInput(
                    intensity = intensity,
                    notes = notes,
                    sexualRelations = sexualRelations,
                    painLevel = painLevel,
                    symptoms = symptoms
                )
                cycleQueries.transaction {
                    processPeriodDayRange(
                        startDate,
                        endDate,
                        cleaned.intensity,
                        cleaned.notes,
                        cleaned.sexualRelations,
                        cleaned.painLevel,
                        symptoms,
                        cleaned.symptoms
                    )
                }
                refreshCycleStateInternal()
            }
        }
    }

    private fun launchWrite(refreshAfter: Boolean = false, block: () -> Unit) {
        if (isReadOnlyMode()) return
        coroutineScope.launch(Dispatchers.IO) {
            trackerMutex.withLock {
                if (!isReadOnlyMode()) {
                    block()
                    if (refreshAfter) {
                        refreshCycleStateInternal()
                    }
                }
            }
        }
    }

    /** Persists birth control method, reminder time, and active state on IO. */
    fun saveBirthControl(type: String, reminderTime: String?, isActive: Boolean) =
        launchWrite(refreshAfter = true) {
            cycleQueries.setBirthControlWithReminder(type, reminderTime, isActive)
        }

    /** Deletes the stored birth control record on IO. */
    fun deleteBirthControl() = launchWrite(refreshAfter = true) {
        cycleQueries.deleteBirthControl()
    }

    /** Saves a reminder entry on IO. */
    fun saveReminder(
        type: String,
        frequency: String,
        time: String,
        isActive: Boolean,
        nextDate: String? = null
    ) = launchWrite {
        cycleQueries.insertReminder(type, frequency, time, nextDate, isActive)
    }

    /** Updates whether an existing reminder is active on IO. */
    fun toggleReminderActive(id: Long, isActive: Boolean) = launchWrite {
        cycleQueries.updateReminderActive(isActive, id)
    }

    /** Deletes a reminder by ID on IO. */
    fun deleteReminder(id: Long) = launchWrite {
        cycleQueries.deleteReminder(id)
    }

    /** Transactionally saves or replaces a pregnancy test entry on IO. */
    fun savePregnancyTest(
        date: String,
        result: String,
        notes: String? = null,
        existingDate: String? = null
    ) = launchWrite(refreshAfter = true) {
        cycleQueries.transaction {
            if (existingDate != null && existingDate != date) {
                cycleQueries.deletePregnancyTestByDate(existingDate)
            }
            cycleQueries.insertPregnancyTest(date, result)
        }
    }

    /** Deletes a pregnancy test entry by date on IO. */
    fun deletePregnancyTest(date: String) = launchWrite(refreshAfter = true) {
        cycleQueries.deletePregnancyTestByDate(date)
    }

    fun deleteEntry(id: Long) {
        if (isReadOnlyMode()) return
        coroutineScope.launch(Dispatchers.Default) {
            trackerMutex.withLock {
                if (isReadOnlyMode()) return@withLock
                cycleQueries.deleteEntry(id)
                refreshCycleStateInternal()
            }
        }
    }

    fun deleteEntries(ids: List<Long>) {
        if (ids.isEmpty() || isReadOnlyMode()) return
        coroutineScope.launch(Dispatchers.Default) {
            trackerMutex.withLock {
                if (isReadOnlyMode()) return@withLock
                cycleQueries.transaction {
                    ids.forEach { id ->
                        cycleQueries.deleteEntry(id)
                    }
                }
                refreshCycleStateInternal()
            }
        }
    }

    fun refreshCycleState() {
        coroutineScope.launch(Dispatchers.Default) {
            trackerMutex.withLock {
                refreshCycleStateInternal()
            }
        }
    }

    private fun parseLocalDateOrNull(rawDate: String, stripTime: Boolean): LocalDate? {
        return try {
            val cleanDate = if (stripTime) rawDate.substringBefore("T") else rawDate
            LocalDate.parse(cleanDate)
        } catch (_: Exception) {
            null
        }
    }

    private fun hasActivePositivePregnancyTest(
        tests: List<com.bloom.db.PregnancyTest>,
        history: List<CycleEntry>,
        today: LocalDate,
        allowed: Boolean
    ): Boolean {
        if (!allowed || tests.isEmpty()) return false
        val latest = tests
            .mapNotNull { t -> parseLocalDateOrNull(t.date, stripTime = false)?.let { it to t.result } }
            .filter { (d, _) -> d <= today }
            .maxByOrNull { (d, _) -> d }
            ?: return false
        val normalized = latest.second.trim().lowercase()
        if (!normalized.startsWith("positive") && !normalized.startsWith("positivo")) return false
        val ageDays = latest.first.daysUntil(today)
        if (ageDays !in 0..280) return false
        val primaryDates = history.filter { (it.intensity ?: 0) >= 2 }
            .mapNotNull { parseLocalDateOrNull(it.date, stripTime = false) }
        val allPositiveDates = history.filter { (it.intensity ?: 0) > 0 }
            .mapNotNull { parseLocalDateOrNull(it.date, stripTime = false) }
        val effectiveBleeds = if (primaryDates.isEmpty()) {
            allPositiveDates
        } else {
            allPositiveDates.filter { d ->
                primaryDates.any { p -> kotlin.math.abs(p.daysUntil(d)) <= 7 }
            }
        }
        return effectiveBleeds.none { it > latest.first }
    }

    private fun fetchContextualPredictions(history: List<CycleEntry>): CyclePredictionResult {
        val isPartner = isReadOnlyMode()
        val perms = rustBridge.getPartnerPermissions()
        val allowBc = !isPartner || perms.shareBirthControl
        val allowTests = !isPartner || perms.sharePregnancyTests
        val birthControl = if (allowBc) cycleQueries.getBirthControl().executeAsOneOrNull() else null
        val tests = if (allowTests) cycleQueries.selectAllPregnancyTests().executeAsList() else emptyList()
        val bcClass = classifyBirthControl(birthControl, rustBridge)
        val today = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date
        val pauseAll = bcClass.isPausedMode || hasActivePositivePregnancyTest(tests, history, today, allowTests)
        val historyJson = AppJson.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(PredictionEntryWire.serializer()),
            history.map { PredictionEntryWire(it.date, it.intensity ?: 0, it.notes) }
        )
        val reqJson = AppJson.encodeToString(
            ContextualPredictionRequestWire.serializer(),
            ContextualPredictionRequestWire(
                historyJson = historyJson,
                suppressFertility = bcClass.suppressesFertility,
                pauseAll = pauseAll
            )
        )
        val resultJson = rustBridge.calculateNextCycleContextualJson(reqJson)
        return runCatching {
            AppJson.decodeFromString(CyclePredictionResult.serializer(), resultJson)
        }.getOrDefault(CyclePredictionResult())
    }

    private suspend fun refreshCycleStateInternal() {
        refreshMutex.withLock {
            val history = cycleQueries.selectAllEntries().executeAsList()
            val predictions = fetchContextualPredictions(history)

            _loggedDates.value = history
                .filter { (it.intensity ?: 0) > 0 }
                .mapNotNull { parseLocalDateOrNull(it.date, stripTime = false) }
                .toSet()
            _predictedDates.value = predictions.expectedPeriodDays
                .mapNotNull { parseLocalDateOrNull(it, stripTime = true) }
                .toSet()
            _fertileDates.value = predictions.fertileWindow
                .mapNotNull { parseLocalDateOrNull(it, stripTime = true) }
                .toSet()
            _currentCycleDay.value = predictions.currentDayOfCycle
            _refreshGeneration.value += 1
        }
    }

    private fun analyzeDateStrings(dates: List<String>): CycleAnalysis {
        if (dates.isEmpty()) {
            return CycleAnalysis(28, false)
        }

        val datesCsv = dates.sortedDescending().joinToString(",")
        val result = rustBridge.analyzeCycleHistory(datesCsv)

        return try {
            val prediction = AppJson.decodeFromString<CyclePrediction>(result)
            CycleAnalysis(prediction.estimated_length_days, prediction.is_irregular, prediction.variance_days)
        } catch (_: Exception) {
            CycleAnalysis(28, false)
        }
    }

    fun analyzeHistory(entries: List<CycleEntry>): CycleAnalysis =
        analyzeDateStrings(entries.filter { (it.intensity ?: 0) > 0 }.map { it.date })

    fun analyzeSymptomHistory(
        entries: List<CycleEntry>,
        latestBleedingDate: LocalDate?
    ): CycleAnalysis = analyzeDateStrings(
        extractPostBleedSymptomDates(entries, latestBleedingDate).map { it.toString() }
    )

    fun analyzeSymptomCycle(
        entries: List<CycleEntry>,
        latestBleedingDate: LocalDate?,
        priorCycleLength: Int
    ): SymptomCycleAnalysisResult = rustBridge.analyzeSymptomCycle(
        history = entries,
        latestBleedingDate = latestBleedingDate?.toString(),
        priorCycleLength = priorCycleLength
    )
}
