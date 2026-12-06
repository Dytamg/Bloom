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

            val date = LocalDate.parse("2024-05-01")
            tracker.logNewPeriod(date, intensity = 2, notes = "Test notes", painLevel = 3, symptoms = "cramps")

            val start = System.currentTimeMillis()
            while (db.cycleQueries.selectAllEntries().executeAsList().isEmpty()) {
                if (System.currentTimeMillis() - start > 2000) {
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

    private suspend fun awaitCondition(timeoutMs: Long = 3000, condition: () -> Boolean) {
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
            val utcToday = Clock.System.now().toLocalDateTime(TimeZone.UTC).date

            val c1Start = utcToday.minus(70, DateTimeUnit.DAY)
            val c2Start = utcToday.minus(40, DateTimeUnit.DAY)
            val c3Start = utcToday.minus(10, DateTimeUnit.DAY)

            tracker.logNewPeriodRange(c1Start, c1Start.plus(4, DateTimeUnit.DAY), intensity = 3)
            tracker.logNewPeriodRange(c2Start, c2Start.plus(4, DateTimeUnit.DAY), intensity = 3)
            tracker.logNewPeriodRange(c3Start, c3Start.plus(4, DateTimeUnit.DAY), intensity = 4)

            awaitCondition {
                tracker.loggedDates.value.size == 15 && tracker.predictedDates.value.isNotEmpty()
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
            assertEquals(5, expectedPeriodBeforeSymptom.size)
            assertEquals(6, expectedFertileBeforeSymptom.size)
            assertTrue(expectedCycleDayBeforeSymptom >= 1)
            assertEquals(11, expectedCycleDayBeforeSymptom)

            // Symptom-only (intensity == 0) logs must NOT alter bleeding dates or shift predictions
            val symptomDay = utcToday.minus(2, DateTimeUnit.DAY)
            tracker.logNewPeriod(symptomDay, intensity = 0, notes = "Mild bloating", painLevel = 2, symptoms = "cramps,nausea")
            awaitCondition { db.cycleQueries.selectAllEntries().executeAsList().size == 16 }
            delay(50)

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
            val utcToday = Clock.System.now().toLocalDateTime(TimeZone.UTC).date

            val c1Start = utcToday.minus(42, DateTimeUnit.DAY)
            val c2Start = utcToday.minus(12, DateTimeUnit.DAY)
            tracker.logNewPeriodRange(c1Start, c1Start.plus(3, DateTimeUnit.DAY), intensity = 2)
            tracker.logNewPeriodRange(c2Start, c2Start.plus(3, DateTimeUnit.DAY), intensity = 3)
            awaitCondition { tracker.loggedDates.value.size == 8 && tracker.predictedDates.value.isNotEmpty() }

            val initialPredicted = tracker.predictedDates.value
            val extraDay = utcToday.minus(1, DateTimeUnit.DAY)

            // Update entry to non-zero intensity/pain/symptoms -> shifts predictions (new cycle/bleeding date)
            tracker.logNewPeriod(extraDay, intensity = 4, painLevel = 6, symptoms = "headaches")
            awaitCondition {
                tracker.loggedDates.value.contains(extraDay) && tracker.predictedDates.value != initialPredicted
            }
            val updatedRow = db.cycleQueries.selectEntryByDate(extraDay.toString()).executeAsOne()
            assertEquals(4, updatedRow.intensity)
            assertEquals(6, updatedRow.painLevel)
            assertEquals("Headaches", updatedRow.symptoms)

            // Delete that single entry -> predictions immediately restore
            tracker.deleteEntry(updatedRow.id)
            awaitCondition {
                !tracker.loggedDates.value.contains(extraDay) && tracker.predictedDates.value == initialPredicted
            }

            // Delete remaining entries of c2 via deleteEntries -> predictions refresh back to c1-based
            val c2Ids = db.cycleQueries.selectAllEntries().executeAsList()
                .filter { LocalDate.parse(it.date) >= c2Start }
                .map { it.id }
            tracker.deleteEntries(c2Ids)
            awaitCondition { tracker.loggedDates.value.size == 4 }
            assertNotEquals(initialPredicted, tracker.predictedDates.value)

            // Partner read-only mode blocks all mutations
            readOnly = true
            val countBeforeReadOnly = db.cycleQueries.selectAllEntries().executeAsList().size
            val firstId = db.cycleQueries.selectAllEntries().executeAsList().first().id
            tracker.logNewPeriod(utcToday, intensity = 5, notes = "Should be ignored")
            tracker.logNewPeriodRange(utcToday.minus(1, DateTimeUnit.DAY), utcToday, intensity = 3)
            tracker.logSexualRelation(utcToday, "protected")
            tracker.deleteEntry(firstId)
            tracker.deleteEntries(listOf(firstId))
            delay(100)

            assertEquals(countBeforeReadOnly, db.cycleQueries.selectAllEntries().executeAsList().size)
            assertFalse(tracker.loggedDates.value.contains(utcToday))
        }
    }
}
