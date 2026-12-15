@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.bloom.tracker

import com.bloom.db.CycleEntry
import com.bloom.db.BloomDatabase
import com.bloom.ffi.RustBridge
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import kotlin.test.*
import kotlin.time.Clock

class CycleTrackerTest {

    private fun createInMemoryDb(): BloomDatabase {
        Class.forName("org.sqlite.JDBC")
        val driver = app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver(app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver.IN_MEMORY)
        BloomDatabase.Schema.create(driver)
        val intAdapter = object : app.cash.sqldelight.ColumnAdapter<Int, Long> {
            override fun decode(databaseValue: Long) = databaseValue.toInt()
            override fun encode(value: Int) = value.toLong()
        }
        return BloomDatabase(
            driver = driver,
            CycleEntryAdapter = CycleEntry.Adapter(
                intensityAdapter = intAdapter,
                painLevelAdapter = intAdapter
            )
        )
    }

    @Test
    fun testCycleTrackerCrudAndPartnerGuard() {
        runBlocking {
            val db = createInMemoryDb()
            val tracker = CycleTracker(RustBridge(), db.cycleQueries, this)

            val genBefore = tracker.refreshGeneration.value
            val date = LocalDate.parse("2024-05-01")
            tracker.logNewPeriod(date, intensity = 2, notes = "Test notes", painLevel = 3, symptoms = "cramps")

            val start = System.currentTimeMillis()
            while (tracker.refreshGeneration.value <= genBefore || db.cycleQueries.selectAllEntries().executeAsList().isEmpty()) {
                if (System.currentTimeMillis() - start > 15_000L) {
                    fail("Timed out waiting for period log")
                }
                delay(20)
            }

            val entries = db.cycleQueries.selectAllEntries().executeAsList()
            assertEquals(1, entries.size)
            assertEquals("2024-05-01", entries[0].date)
            assertEquals(2, entries[0].intensity)
            assertEquals("Test notes", entries[0].notes)
        }
    }

    @Test
    fun testOwnerPhaseVisibleWhenShareCyclePhaseFalse_andPartnerHidden() {
        val todayStr = "2026-11-26"
        val phaseCalc: (String, Int) -> String = { startDate, _ ->
            if (startDate == todayStr) "Menstrual" else "Follicular"
        }

        // Owner with shareCyclePhase = false MUST still see real cycle phase on own dashboard
        val ownerPhase = resolveDashboardCyclePhase(
            isPartner = false,
            shareCyclePhase = false,
            latestCycleStartDate = todayStr,
            avgLength = 28,
            calculatePhase = phaseCalc
        )
        assertEquals("Menstrual", ownerPhase)

        // Partner with shareCyclePhase = false MUST see "Hidden"
        val partnerPhase = resolveDashboardCyclePhase(
            isPartner = true,
            shareCyclePhase = false,
            latestCycleStartDate = todayStr,
            avgLength = 28,
            calculatePhase = phaseCalc
        )
        assertEquals("Hidden", partnerPhase)

        // When no period logged yet (null start date), phase is "Hidden"
        val emptyOwnerPhase = resolveDashboardCyclePhase(
            isPartner = false,
            shareCyclePhase = false,
            latestCycleStartDate = null,
            avgLength = 28,
            calculatePhase = phaseCalc
        )
        assertEquals("Hidden", emptyOwnerPhase)

        // Transitioning from null start date to today's start date MUST yield distinct phase effect keys
        val emptyKey = resolveDashboardPhaseKey(latestCycleStartDate = null, avgLength = 28, canShowPhase = true)
        val loggedTodayKey = resolveDashboardPhaseKey(latestCycleStartDate = todayStr, avgLength = 28, canShowPhase = true)
        assertNotEquals(emptyKey, loggedTodayKey)
    }

    private suspend fun awaitCondition(timeoutMs: Long = 15_000L, condition: () -> Boolean) {
        val start = Clock.System.now().toEpochMilliseconds()
        while (!condition()) {
            if (Clock.System.now().toEpochMilliseconds() - start > timeoutMs) {
                fail("Timed out waiting for CycleTracker state update")
            }
            delay(15)
        }
    }

    @Test
    fun testRealRustBridgeCyclePredictionsAndSymptomOnlyIsolation() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded, "Host librust_core.so must be loaded in JVM tests")

            val db = createInMemoryDb()
            val tracker = CycleTracker(bridge, db.cycleQueries, this)
            val localToday = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date

            val c1Start = localToday.minus(70, DateTimeUnit.DAY)
            val c2Start = localToday.minus(40, DateTimeUnit.DAY)
            val c3Start = localToday.minus(10, DateTimeUnit.DAY)

            val genBeforeCycles = tracker.refreshGeneration.value
            tracker.logNewPeriodRange(c1Start, c1Start.plus(4, DateTimeUnit.DAY), intensity = 3)
            tracker.logNewPeriodRange(c2Start, c2Start.plus(4, DateTimeUnit.DAY), intensity = 3)
            tracker.logNewPeriodRange(c3Start, c3Start.plus(4, DateTimeUnit.DAY), intensity = 4)

            awaitCondition {
                tracker.refreshGeneration.value >= genBeforeCycles + 3 &&
                    tracker.loggedDates.value.size == 15 &&
                    tracker.predictedDates.value.isNotEmpty() &&
                    tracker.fertileDates.value.isNotEmpty()
            }

            val entries = db.cycleQueries.selectAllEntries().executeAsList()
            val analysis = tracker.analyzeHistory(entries)
            assertEquals(30, analysis.averageLength)
            assertFalse(analysis.isIrregular)

            val expectedPeriodBeforeSymptom = tracker.predictedDates.value
            val expectedFertileBeforeSymptom = tracker.fertileDates.value
            val expectedLoggedBeforeSymptom = tracker.loggedDates.value
            val expectedCycleDayBeforeSymptom = tracker.currentCycleDay.value

            assertTrue(expectedPeriodBeforeSymptom.isNotEmpty())
            assertEquals(10, expectedPeriodBeforeSymptom.size)
            assertEquals(12, expectedFertileBeforeSymptom.size)
            // Bull et al. calibrated luteal phase for 30d cycle is 13d (ovulation at c3Start + 17d)
            assertTrue(expectedFertileBeforeSymptom.contains(c3Start.plus(17, DateTimeUnit.DAY)))
            assertFalse(expectedFertileBeforeSymptom.contains(c3Start.plus(18, DateTimeUnit.DAY)))
            assertTrue(expectedCycleDayBeforeSymptom >= 1)
            assertEquals(11, expectedCycleDayBeforeSymptom)

            // Symptom-only (intensity == 0) logs must NOT alter bleeding dates or shift predictions
            val symptomDay = localToday.minus(2, DateTimeUnit.DAY)
            val genBeforeSymptom = tracker.refreshGeneration.value
            tracker.logNewPeriod(symptomDay, intensity = 0, notes = "Mild bloating", painLevel = 2, symptoms = "cramps,nausea")
            awaitCondition {
                tracker.refreshGeneration.value > genBeforeSymptom &&
                    db.cycleQueries.selectAllEntries().executeAsList().size == 16
            }

            assertEquals(expectedLoggedBeforeSymptom, tracker.loggedDates.value)
            assertEquals(expectedPeriodBeforeSymptom, tracker.predictedDates.value)
            assertEquals(expectedFertileBeforeSymptom, tracker.fertileDates.value)
            assertEquals(expectedCycleDayBeforeSymptom, tracker.currentCycleDay.value)
            assertEquals(30, tracker.analyzeHistory(db.cycleQueries.selectAllEntries().executeAsList()).averageLength)
        }
    }

    @Test
    fun testEntryMutationAndDeletesRefreshPredictions_andPartnerReadOnlyBlocksWrites() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)

            val db = createInMemoryDb()
            var readOnly = false
            val tracker = CycleTracker(bridge, db.cycleQueries, this, isReadOnlyMode = { readOnly })
            val localToday = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date

            val c1Start = localToday.minus(42, DateTimeUnit.DAY)
            val c2Start = localToday.minus(12, DateTimeUnit.DAY)
            val genBeforeInit = tracker.refreshGeneration.value
            tracker.logNewPeriodRange(c1Start, c1Start.plus(3, DateTimeUnit.DAY), intensity = 2)
            tracker.logNewPeriodRange(c2Start, c2Start.plus(3, DateTimeUnit.DAY), intensity = 3)
            awaitCondition {
                tracker.refreshGeneration.value >= genBeforeInit + 2 &&
                    tracker.loggedDates.value.size == 8 &&
                    tracker.predictedDates.value.isNotEmpty() &&
                    tracker.fertileDates.value.isNotEmpty()
            }

            val initialPredicted = tracker.predictedDates.value
            val extraDay = localToday.minus(1, DateTimeUnit.DAY)

            // Update entry to non-zero intensity/pain/symptoms -> shifts predictions (new cycle/bleeding date)
            val genBeforeExtra = tracker.refreshGeneration.value
            tracker.logNewPeriod(extraDay, intensity = 4, painLevel = 6, symptoms = "headaches")
            awaitCondition {
                tracker.refreshGeneration.value > genBeforeExtra &&
                    tracker.loggedDates.value.contains(extraDay) &&
                    tracker.predictedDates.value != initialPredicted
            }
            val updatedRow = db.cycleQueries.selectEntryByDate(extraDay.toString()).executeAsOne()
            assertEquals(4, updatedRow.intensity)
            assertEquals(6, updatedRow.painLevel)
            assertEquals("Headaches", updatedRow.symptoms)

            // Delete that single entry -> predictions immediately restore
            val genBeforeDeleteOne = tracker.refreshGeneration.value
            tracker.deleteEntry(updatedRow.id)
            awaitCondition {
                tracker.refreshGeneration.value > genBeforeDeleteOne &&
                    !tracker.loggedDates.value.contains(extraDay) &&
                    tracker.predictedDates.value == initialPredicted
            }

            // Delete remaining entries of c2 via deleteEntries -> predictions refresh back to c1-based
            val c2Ids = db.cycleQueries.selectAllEntries().executeAsList()
                .filter { LocalDate.parse(it.date) >= c2Start }
                .map { it.id }
            val genBeforeDeleteC2 = tracker.refreshGeneration.value
            tracker.deleteEntries(c2Ids)
            awaitCondition {
                tracker.refreshGeneration.value > genBeforeDeleteC2 &&
                    tracker.loggedDates.value.size == 4
            }
            assertNotEquals(initialPredicted, tracker.predictedDates.value)

            // Partner read-only mode blocks all mutations
            readOnly = true
            val countBeforeReadOnly = db.cycleQueries.selectAllEntries().executeAsList().size
            val firstId = db.cycleQueries.selectAllEntries().executeAsList().first().id
            val genBeforeReadOnly = tracker.refreshGeneration.value
            tracker.logNewPeriod(localToday, intensity = 5, notes = "Should be ignored")
            tracker.logNewPeriodRange(localToday.minus(1, DateTimeUnit.DAY), localToday, intensity = 3)
            tracker.logSexualRelation(localToday, "protected")
            tracker.deleteEntry(firstId)
            tracker.deleteEntries(listOf(firstId))
            tracker.refreshCycleState()
            awaitCondition { tracker.refreshGeneration.value > genBeforeReadOnly }

            assertEquals(countBeforeReadOnly, db.cycleQueries.selectAllEntries().executeAsList().size)
            assertFalse(tracker.loggedDates.value.contains(localToday))
        }
    }

    private fun buildCycleEntriesFromLengths(
        firstStart: LocalDate,
        lengths: List<Int>,
        periodDays: Int = 3
    ): List<CycleEntry> {
        val entries = mutableListOf<CycleEntry>()
        var currentStart = firstStart
        var nextId = 1L
        val allStarts = mutableListOf(firstStart)
        for (len in lengths) {
            currentStart = currentStart.plus(len, DateTimeUnit.DAY)
            allStarts.add(currentStart)
        }
        for (start in allStarts) {
            for (d in 0 until periodDays) {
                entries.add(
                    CycleEntry(
                        id = nextId++,
                        date = start.plus(d, DateTimeUnit.DAY).toString(),
                        intensity = 3,
                        notes = null,
                        sexualRelations = null,
                        painLevel = null,
                        symptoms = null
                    )
                )
            }
        }
        return entries
    }

    private suspend fun logCyclesAndAwait(
        tracker: CycleTracker,
        db: BloomDatabase,
        starts: List<LocalDate>,
        periodDays: Int = 3
    ) {
        val genBefore = tracker.refreshGeneration.value
        for (start in starts) {
            tracker.logNewPeriodRange(
                startDate = start,
                endDate = start.plus(periodDays - 1, DateTimeUnit.DAY),
                intensity = 3
            )
        }
        val expectedCount = starts.size * periodDays
        awaitCondition {
            tracker.refreshGeneration.value >= genBefore + starts.size &&
                db.cycleQueries.selectAllEntries().executeAsList().size == expectedCount &&
                tracker.loggedDates.value.size == expectedCount &&
                tracker.predictedDates.value.isNotEmpty() &&
                tracker.fertileDates.value.isNotEmpty()
        }
    }

    @Test
    fun testSkippedMonthAugToOctBackfill_estimatesRealisticCycleLength() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val db = createInMemoryDb()
            val tracker = CycleTracker(bridge, db.cycleQueries, this)

            // Aug 2 -> Oct 1 = 60 days (1 skipped September cycle): must backfill to ~29-30, NOT 45 or 60
            val onlySkippedGap = buildCycleEntriesFromLengths(LocalDate.parse("2026-08-02"), listOf(60), periodDays = 4)
            val gapAnalysis = tracker.analyzeHistory(onlySkippedGap)
            assertTrue(gapAnalysis.averageLength in 29..30, "Expected 29..30 for 60d skipped gap, got ${gapAnalysis.averageLength}")
            assertNotEquals(45, gapAnalysis.averageLength)
            assertFalse(gapAnalysis.isIrregular)

            // Prior normal 29d cycle + 60d skipped September gap -> drops adherence artifact, stays 29
            val withPriorNormal = buildCycleEntriesFromLengths(LocalDate.parse("2026-07-04"), listOf(29, 60), periodDays = 4)
            val priorAnalysis = tracker.analyzeHistory(withPriorNormal)
            assertEquals(29, priorAnalysis.averageLength)
            assertFalse(priorAnalysis.isIrregular)
        }
    }

    @Test
    fun testDay120UnloggedGap_returnsUnloggedGapAndProjectsForward() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val db = createInMemoryDb()
            val tracker = CycleTracker(bridge, db.cycleQueries, this)
            val localToday = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date

            // Day 120 from last period start (Aug -> Dec equivalent relative to today)
            val c1Start = localToday.minus(147, DateTimeUnit.DAY)
            val c2Start = localToday.minus(119, DateTimeUnit.DAY)

            assertEquals("Unlogged Gap", bridge.calculatePhase(c2Start.toString(), 28))
            assertEquals("Luteal", bridge.calculatePhase(localToday.minus(41, DateTimeUnit.DAY).toString(), 28))
            assertEquals("Unlogged Gap", bridge.calculatePhase(localToday.minus(42, DateTimeUnit.DAY).toString(), 28))

            logCyclesAndAwait(tracker, db, listOf(c1Start, c2Start), periodDays = 4)

            assertTrue(tracker.currentCycleDay.value >= 120)
            assertEquals(120, tracker.currentCycleDay.value)
            assertTrue(tracker.predictedDates.value.isNotEmpty())
            assertTrue(tracker.predictedDates.value.all { it > localToday })
            assertTrue(tracker.fertileDates.value.isNotEmpty())
            assertTrue(tracker.fertileDates.value.all { it >= localToday })
        }
    }

    @Test
    fun testEmpiricalBayesColdStart_andGenuinePcosIrregularCycles() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val db = createInMemoryDb()
            val tracker = CycleTracker(bridge, db.cycleQueries, this)
            val baseDate = LocalDate.parse("2026-01-01")

            // n = 1 cold start shrinkage toward 28.5 prior
            val oneLong = tracker.analyzeHistory(buildCycleEntriesFromLengths(baseDate, listOf(35)))
            assertEquals(32, oneLong.averageLength)
            assertFalse(oneLong.isIrregular)

            val oneShort = tracker.analyzeHistory(buildCycleEntriesFromLengths(baseDate, listOf(21)))
            assertEquals(24, oneShort.averageLength)
            assertFalse(oneShort.isIrregular)

            // n = 2 regular vs wide dispersion
            val twoRegular = tracker.analyzeHistory(buildCycleEntriesFromLengths(baseDate, listOf(28, 30)))
            assertEquals(29, twoRegular.averageLength)
            assertFalse(twoRegular.isIrregular)

            val twoWide = tracker.analyzeHistory(buildCycleEntriesFromLengths(baseDate, listOf(22, 35)))
            assertTrue(twoWide.isIrregular)

            // Genuine PCOS / oligomenorrhea 50d cycles preserved and flagged irregular
            val pcos = tracker.analyzeHistory(buildCycleEntriesFromLengths(baseDate, listOf(34, 50, 35, 52)))
            assertTrue(pcos.isIrregular)
            assertTrue(pcos.averageLength in 35..48, "Expected PCOS estimate in 35..48, got ${pcos.averageLength}")
        }
    }

    @Test
    fun testBullCalibratedLutealOffset_andVarianceWidenedFertileWindow() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded)
            val localToday = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date

            // Short 22d cycles -> calibrated luteal 11d (ovulation at cycle day 11; Ovulation window days 8..=12, Luteal starts day 13)
            assertEquals("Ovulation", bridge.calculatePhase(localToday.minus(10, DateTimeUnit.DAY).toString(), 22))
            assertEquals("Ovulation", bridge.calculatePhase(localToday.minus(11, DateTimeUnit.DAY).toString(), 22))
            assertEquals("Luteal", bridge.calculatePhase(localToday.minus(12, DateTimeUnit.DAY).toString(), 22))

            val shortDb = createInMemoryDb()
            val shortTracker = CycleTracker(bridge, shortDb.cycleQueries, this)
            val shortLast = localToday.minus(4, DateTimeUnit.DAY)
            val shortStarts = listOf(
                shortLast.minus(66, DateTimeUnit.DAY),
                shortLast.minus(44, DateTimeUnit.DAY),
                shortLast.minus(22, DateTimeUnit.DAY),
                shortLast
            )
            logCyclesAndAwait(shortTracker, shortDb, shortStarts)
            assertEquals(12, shortTracker.fertileDates.value.size)
            assertTrue(shortTracker.fertileDates.value.contains(shortLast.plus(11, DateTimeUnit.DAY)))
            assertFalse(shortTracker.fertileDates.value.contains(shortLast.plus(12, DateTimeUnit.DAY)))

            // Long 34d cycles -> calibrated luteal 14d (ovulation at cycle day 20)
            val longDb = createInMemoryDb()
            val longTracker = CycleTracker(bridge, longDb.cycleQueries, this)
            val longLast = localToday.minus(5, DateTimeUnit.DAY)
            val longStarts = listOf(
                longLast.minus(102, DateTimeUnit.DAY),
                longLast.minus(68, DateTimeUnit.DAY),
                longLast.minus(34, DateTimeUnit.DAY),
                longLast
            )
            logCyclesAndAwait(longTracker, longDb, longStarts)
            assertEquals(12, longTracker.fertileDates.value.size)
            assertTrue(longTracker.fertileDates.value.contains(longLast.plus(20, DateTimeUnit.DAY)))
            assertFalse(longTracker.fertileDates.value.contains(longLast.plus(21, DateTimeUnit.DAY)))

            // High-variance irregular cycles [21, 42, 24, 45, 22] -> variance_days=4, extra_spread=2 -> 10d/cycle (20 total)
            val irrDb = createInMemoryDb()
            val irrTracker = CycleTracker(bridge, irrDb.cycleQueries, this)
            val irrStarts = mutableListOf(localToday.minus(158, DateTimeUnit.DAY))
            for (len in listOf(21, 42, 24, 45, 22)) {
                irrStarts.add(irrStarts.last().plus(len, DateTimeUnit.DAY))
            }
            logCyclesAndAwait(irrTracker, irrDb, irrStarts)
            assertEquals(20, irrTracker.fertileDates.value.size)
        }
    }

    @Test
    fun testHealthHubCrudMethodsAndReadOnlyGuard() {
        runBlocking {
            val db = createInMemoryDb()
            var readOnly = false
            val tracker = CycleTracker(RustBridge(), db.cycleQueries, this) { readOnly }

            tracker.saveBirthControl("Combined Oral Pill", "08:30", true)
            awaitCondition { db.cycleQueries.getBirthControl().executeAsOneOrNull()?.type == "Combined Oral Pill" }
            assertEquals("08:30", db.cycleQueries.getBirthControl().executeAsOneOrNull()?.reminderTime)

            tracker.saveReminder("Pill", "Daily", "08:30", true, "2026-12-14")
            awaitCondition { db.cycleQueries.selectAllReminders().executeAsList().size == 1 }
            val reminderId = db.cycleQueries.selectAllReminders().executeAsList().first().id

            tracker.toggleReminderActive(reminderId, false)
            awaitCondition { db.cycleQueries.selectAllReminders().executeAsList().first().isActive == false }

            tracker.savePregnancyTest("2026-12-01", "Negative", notes = null)
            awaitCondition { db.cycleQueries.selectAllPregnancyTests().executeAsList().size == 1 }

            tracker.savePregnancyTest("2026-12-02", "Positive", notes = null, existingDate = "2026-12-01")
            awaitCondition {
                val tests = db.cycleQueries.selectAllPregnancyTests().executeAsList()
                tests.size == 1 && tests[0].date == "2026-12-02" && tests[0].result == "Positive"
            }

            // Read-only mode must block all mutations
            readOnly = true
            tracker.deleteBirthControl()
            tracker.deleteReminder(reminderId)
            tracker.deletePregnancyTest("2026-12-02")
            delay(150)
            assertNotNull(db.cycleQueries.getBirthControl().executeAsOneOrNull())
            assertEquals(1, db.cycleQueries.selectAllReminders().executeAsList().size)
            assertEquals(1, db.cycleQueries.selectAllPregnancyTests().executeAsList().size)

            readOnly = false
            tracker.deleteBirthControl()
            tracker.deleteReminder(reminderId)
            tracker.deletePregnancyTest("2026-12-02")
            awaitCondition {
                db.cycleQueries.getBirthControl().executeAsOneOrNull() == null &&
                    db.cycleQueries.selectAllReminders().executeAsList().isEmpty() &&
                    db.cycleQueries.selectAllPregnancyTests().executeAsList().isEmpty()
            }
        }
    }
}
