@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.bloom.tracker

import com.bloom.db.BirthControl
import com.bloom.db.BloomDatabase
import com.bloom.db.CycleEntry
import com.bloom.ffi.RustBridge
import com.bloom.ui.computeCycleRingLayout
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CycleMetricsTest {

    private fun entry(
        id: Long,
        date: String,
        intensity: Int? = 0,
        notes: String? = null,
        sexualRelations: String? = null,
        painLevel: Int? = null,
        symptoms: String? = null
    ) = CycleEntry(
        id = id,
        date = date,
        intensity = intensity,
        notes = notes,
        sexualRelations = sexualRelations,
        painLevel = painLevel,
        symptoms = symptoms
    )

    private fun bc(type: String, isActive: Boolean? = true) = BirthControl(
        id = 1L,
        type = type,
        reminderTime = null,
        isActive = isActive
    )

    @Test
    fun testIsAmenorrheicBirthControlMatchesOnlyHormonalAndExcludesCopperIud() {
        assertTrue(isAmenorrheicBirthControl(bc("Hormonal IUD (Mirena/Liletta)")))
        assertTrue(isAmenorrheicBirthControl(bc("Hormonal IUD (Kyleena)")))
        assertTrue(isAmenorrheicBirthControl(bc("Hormonal IUD (Skyla)")))
        assertTrue(isAmenorrheicBirthControl(bc("DIU hormonal")))
        assertTrue(isAmenorrheicBirthControl(bc("LNG-IUS")))
        assertTrue(isAmenorrheicBirthControl(bc("Arm Implant")))
        assertTrue(isAmenorrheicBirthControl(bc("Contraceptive Injection")))

        // Clinical safety: Copper / non-hormonal / unspecified IUD must NEVER enter benign no-bleed mode
        assertFalse(isAmenorrheicBirthControl(bc("Copper IUD")))
        assertFalse(isAmenorrheicBirthControl(bc("DIU de cobre")))
        assertFalse(isAmenorrheicBirthControl(bc("ParaGard")))
        assertFalse(isAmenorrheicBirthControl(bc("Non-Hormonal IUD")))
        assertFalse(isAmenorrheicBirthControl(bc("IUD")))
        assertFalse(isAmenorrheicBirthControl(bc("DIU")))

        assertTrue(isCopperIudMethod(bc("Copper IUD")))
        assertTrue(isCopperIudMethod(bc("DIU de cobre")))
        assertTrue(isCopperIudMethod(bc("ParaGard")))
        assertTrue(isCopperIudMethod(bc("Non-Hormonal IUD")))
        assertFalse(isCopperIudMethod(bc("Copper IUD", isActive = false)))
        assertFalse(isCopperIudMethod(bc("Hormonal IUD (Mirena/Liletta)")))
        assertFalse(isCopperIudMethod(bc("Barrier Methods")))
        assertFalse(isCopperIudMethod(null))

        assertFalse(isAmenorrheicBirthControl(null))
        assertFalse(isAmenorrheicBirthControl(bc("Hormonal IUD (Mirena/Liletta)", isActive = false)))
        assertFalse(isAmenorrheicBirthControl(bc("Combined Oral Pill")))
        assertFalse(isAmenorrheicBirthControl(bc("Barrier Methods")))
        assertFalse(isAmenorrheicBirthControl(bc("None")))
    }

    @Test
    fun testComputeCycleStatsGroupsBleedingCyclesAndCalculatesDaysSinceLastBleed() {
        val entries = listOf(
            entry(1, "2026-01-01", intensity = 3),
            entry(2, "2026-01-02", intensity = 4),
            entry(3, "2026-01-03", intensity = 2),
            entry(4, "2026-01-30", intensity = 3),
            entry(5, "2026-01-31", intensity = 4),
            entry(6, "2026-02-01", intensity = 2),
            entry(7, "2026-02-28", intensity = 3),
            entry(8, "2026-03-01", intensity = 3),
            entry(9, "2026-03-02", intensity = 1),
            entry(10, "2026-03-20", intensity = 0, painLevel = 5, symptoms = "Cramps")
        )
        val today = LocalDate.parse("2026-03-10")
        val stats = computeCycleStats(entries, today)

        assertEquals(3, stats.cyclesTracked)
        assertEquals("2026-02-28", stats.latestCycleStartDate)
        assertEquals(LocalDate.parse("2026-03-02"), stats.latestBleedingDate)
        assertEquals("3", stats.avgPeriodDuration)
        assertEquals(11, stats.currentBleedingDay)
        assertEquals(8, stats.daysSinceLastBleeding)
        assertEquals("High", stats.accuracyStatus)
        assertEquals("98%", stats.accuracyPercent)
    }

    @Test
    fun testComputeCycleStatsHandlesEmptyAndFutureDatesSafely() {
        val empty = computeCycleStats(emptyList(), LocalDate.parse("2026-05-01"))
        assertEquals(0, empty.cyclesTracked)
        assertNull(empty.latestCycleStartDate)
        assertNull(empty.latestBleedingDate)
        assertNull(empty.daysSinceLastBleeding)
        assertEquals(0, empty.currentBleedingDay)
        assertEquals("--", empty.avgPeriodDuration)
        assertEquals("Pending", empty.accuracyStatus)
        assertEquals("--%", empty.accuracyPercent)

        val future = computeCycleStats(
            entries = listOf(entry(1, "2026-05-10", intensity = 2)),
            today = LocalDate.parse("2026-05-01")
        )
        assertEquals(0, future.daysSinceLastBleeding)
        assertEquals(1, future.currentBleedingDay)
    }

    @Test
    fun testShouldUseSymptomCycleModeOnlyWhenNoRecentBleedingAndEligible() {
        val today = LocalDate.parse("2026-06-15")
        val iud = bc("Hormonal IUD (Mirena/Liletta)")

        val noBleeding = computeCycleStats(emptyList(), today)
        assertTrue(shouldUseSymptomCycleMode(iud, noBleeding, 28, isPartnerView = false, shareCyclePhase = true))
        assertFalse(shouldUseSymptomCycleMode(bc("Combined Oral Pill"), noBleeding, 28, isPartnerView = false, shareCyclePhase = true))
        assertFalse(shouldUseSymptomCycleMode(iud, noBleeding, 28, isPartnerView = true, shareCyclePhase = false))

        // Active bleeding (day 10 of 28d cycle) must stay in standard bleeding mode even with IUD
        val recentBleeding = computeCycleStats(listOf(entry(1, "2026-06-06", intensity = 2)), today)
        assertFalse(shouldUseSymptomCycleMode(iud, recentBleeding, 28, isPartnerView = false, shareCyclePhase = true))

        // Boundary: day 42 (28 + 14) is still Luteal in Rust; day 43 is Unlogged Gap -> switches to symptom mode
        val day42 = computeCycleStats(listOf(entry(1, "2026-05-05", intensity = 2)), today)
        assertEquals(42, day42.currentBleedingDay)
        assertFalse(shouldUseSymptomCycleMode(iud, day42, 28, isPartnerView = false, shareCyclePhase = true))

        val day43 = computeCycleStats(listOf(entry(1, "2026-05-04", intensity = 2)), today)
        assertEquals(43, day43.currentBleedingDay)
        assertTrue(shouldUseSymptomCycleMode(iud, day43, 28, isPartnerView = false, shareCyclePhase = true))

        // Early auto-trigger: on day 25+ (avgLength - 3), a high-specificity symptom episode
        // switches out of "Period late" without waiting until day 43.
        val day24 = computeCycleStats(listOf(entry(1, "2026-05-23", intensity = 2)), today)
        assertEquals(24, day24.currentBleedingDay)
        assertFalse(
            shouldUseSymptomCycleMode(
                iud, day24, 28, isPartnerView = false, shareCyclePhase = true, hasRecentSymptomTrigger = true
            )
        )
        val day26 = computeCycleStats(listOf(entry(1, "2026-05-21", intensity = 2)), today)
        assertEquals(26, day26.currentBleedingDay)
        assertTrue(
            shouldUseSymptomCycleMode(
                iud, day26, 28, isPartnerView = false, shareCyclePhase = true, hasRecentSymptomTrigger = true
            )
        )
        // Without a symptom trigger, day 26..42 stays in bleeding mode
        assertFalse(
            shouldUseSymptomCycleMode(
                iud, day26, 28, isPartnerView = false, shareCyclePhase = true, hasRecentSymptomTrigger = false
            )
        )
        // Copper IUD NEVER enters symptom mode even with a symptom trigger
        assertFalse(
            shouldUseSymptomCycleMode(
                bc("Copper IUD"), day26, 28, isPartnerView = false, shareCyclePhase = true, hasRecentSymptomTrigger = true
            )
        )
    }

    @Test
    fun testComputeSymptomCycleSummaryClustersPostBleedPainAndSymptomsOnly() {
        val entries = listOf(
            // Pre-IUD bleeding and pre-bleed PMS cramps must be excluded from post-bleed symptom cycles
            entry(1, "2026-01-03", intensity = 0, painLevel = 4, symptoms = "Cramps"),
            entry(2, "2026-01-05", intensity = 3),
            // Intimacy-only and note-only entries must NOT create pain episodes
            entry(3, "2026-01-20", intensity = 0, sexualRelations = "Protected"),
            entry(4, "2026-01-25", intensity = 0, notes = "Felt tired"),
            // Episode 1: Feb 10-12 (3 days)
            entry(5, "2026-02-10", intensity = 0, painLevel = 5, symptoms = "Cramps,Back Pain"),
            entry(6, "2026-02-12", intensity = 0, painLevel = 3, symptoms = "Cramps"),
            // Episode 2: Mar 10-11 (2 days) -> 28d interval
            entry(7, "2026-03-10", intensity = 0, painLevel = 4, symptoms = "Cramps"),
            entry(8, "2026-03-11", intensity = 0, painLevel = 2),
            // Episode 3: Apr 08-09 (2 days) -> 29d interval
            entry(9, "2026-04-08", intensity = 0, painLevel = 6, symptoms = "Cramps,Headaches"),
            entry(10, "2026-04-09", intensity = 0, symptoms = "Headaches")
        )
        val latestBleed = LocalDate.parse("2026-01-05")
        val today = LocalDate.parse("2026-04-15")
        val summary = computeSymptomCycleSummary(
            entries = entries,
            latestBleedingDate = latestBleed,
            today = today,
            symptomAnalysis = CycleAnalysis(averageLength = 29, isIrregular = false),
            includeSymptoms = true
        )

        assertEquals(3, summary.episodesTracked)
        assertEquals("2", summary.avgEpisodeDuration)
        assertEquals(6, summary.totalSymptomDays)
        assertEquals(8, summary.currentDayOfSymptomCycle)
        assertEquals(29, summary.estimatedCycleLength)
        assertTrue(summary.hasPredictedInterval)
        assertEquals(21, summary.daysUntilNextExpected)
        assertFalse(summary.isInActiveEpisode)

        // Partner without shareSymptomsMoods must receive empty summary (no leak)
        val redacted = computeSymptomCycleSummary(
            entries = entries,
            latestBleedingDate = latestBleed,
            today = today,
            symptomAnalysis = CycleAnalysis(averageLength = 29, isIrregular = false),
            includeSymptoms = false
        )
        assertEquals(0, redacted.episodesTracked)
        assertEquals(0, redacted.totalSymptomDays)
        assertEquals("--", redacted.avgEpisodeDuration)
        assertFalse(redacted.hasPredictedInterval)
    }

    @Test
    fun testComputeSymptomCycleSummarySingleEpisodeDoesNotFakePrediction() {
        val entries = listOf(
            entry(1, "2026-04-10", intensity = 0, painLevel = 4, symptoms = "Cramps")
        )
        val summary = computeSymptomCycleSummary(
            entries = entries,
            latestBleedingDate = null,
            today = LocalDate.parse("2026-04-10"),
            symptomAnalysis = CycleAnalysis(28, false),
            includeSymptoms = true
        )
        assertEquals(1, summary.episodesTracked)
        assertEquals("1", summary.avgEpisodeDuration)
        assertEquals(1, summary.totalSymptomDays)
        assertEquals(1, summary.currentDayOfSymptomCycle)
        assertFalse(summary.hasPredictedInterval)
        assertNull(summary.daysUntilNextExpected)
        assertTrue(summary.isInActiveEpisode)
    }

    @Test
    fun testResolveDashboardVisualStatePrioritizesPrivacyAndSymptomMode() {
        val emptyStats = computeCycleStats(emptyList(), LocalDate.parse("2026-05-01"))
        val emptySymptoms = SymptomCycleSummary.EMPTY

        assertEquals(
            DashboardVisualState.HiddenByPartner,
            resolveDashboardVisualState(
                isPartnerView = true,
                shareCyclePhase = false,
                isLoading = false,
                hasEntries = true,
                currentPhase = "Menstrual",
                bleedingCycleStats = emptyStats,
                bleedingAvgLength = 28,
                useSymptomCycleMode = true,
                symptomSummary = emptySymptoms
            )
        )

        val symptomState = resolveDashboardVisualState(
            isPartnerView = false,
            shareCyclePhase = true,
            isLoading = false,
            hasEntries = false,
            currentPhase = "Hidden",
            bleedingCycleStats = emptyStats,
            bleedingAvgLength = 28,
            useSymptomCycleMode = true,
            symptomSummary = emptySymptoms
        )
        assertTrue(symptomState is DashboardVisualState.NonBleedingSymptomCycle)
        assertEquals("non_bleeding", symptomState.transitionKey)

        val awaitingState = resolveDashboardVisualState(
            isPartnerView = false,
            shareCyclePhase = true,
            isLoading = false,
            hasEntries = true,
            currentPhase = "Hidden",
            bleedingCycleStats = emptyStats,
            bleedingAvgLength = 28,
            useSymptomCycleMode = false,
            symptomSummary = emptySymptoms
        )
        assertEquals(DashboardVisualState.AwaitingPeriod, awaitingState)

        val activeBleeding = computeCycleStats(
            listOf(entry(1, "2026-04-28", intensity = 3)),
            LocalDate.parse("2026-05-01")
        )
        val activeState = resolveDashboardVisualState(
            isPartnerView = false,
            shareCyclePhase = true,
            isLoading = false,
            hasEntries = true,
            currentPhase = "Menstrual",
            bleedingCycleStats = activeBleeding,
            bleedingAvgLength = 28,
            useSymptomCycleMode = false,
            symptomSummary = emptySymptoms
        )
        assertEquals(
            DashboardVisualState.ActiveBleeding("Menstrual", 4, 28),
            activeState
        )
        assertEquals("active_bleeding", activeState.transitionKey)

        // Copper IUD overdue by >= 8 days (day 36 of 28d cycle) must surface pregnancy-test check alert
        val overdueCopper = computeCycleStats(
            listOf(entry(1, "2026-03-27", intensity = 3)),
            LocalDate.parse("2026-05-01")
        )
        assertEquals(36, overdueCopper.currentBleedingDay)
        val copperAlert = resolveDashboardVisualState(
            isPartnerView = false,
            shareCyclePhase = true,
            isLoading = false,
            hasEntries = true,
            currentPhase = "Luteal",
            bleedingCycleStats = overdueCopper,
            bleedingAvgLength = 28,
            useSymptomCycleMode = false,
            symptomSummary = emptySymptoms,
            isCopperIud = true
        )
        assertEquals(
            DashboardVisualState.CopperIudMissedPeriod(
                daysLate = 8,
                daysSinceLastBleeding = 35
            ),
            copperAlert
        )
        assertEquals("copper_iud_missed", copperAlert.transitionKey)
    }

    @Test
    fun testComputeCycleRingLayoutNeverCropsStrokeTicksDotOrAura() {
        for (canvasPx in listOf(224f, 256f, 512f, 768f)) {
            val scale = canvasPx / 256f
            val strokePx = 8f * scale
            val baseDotPx = 5f * scale
            val maxBreathScale = 1.35f
            val layout = computeCycleRingLayout(
                canvasSizePx = canvasPx,
                strokeWidthPx = strokePx,
                baseDotRadiusPx = baseDotPx,
                maxBreathScale = maxBreathScale
            )
            val halfCanvas = canvasPx / 2f
            val maxOuterAuraRadius = baseDotPx * 2.2f * maxBreathScale
            val maxOuterTickRadius = layout.trackRadius + strokePx * 0.7f
            val maxStrokeOuterRadius = layout.trackRadius + strokePx / 2f

            assertTrue(
                layout.trackRadius + maxOuterAuraRadius <= halfCanvas,
                "Outer glow exceeds canvas bounds for size=$canvasPx: ${layout.trackRadius + maxOuterAuraRadius} > $halfCanvas"
            )
            assertTrue(
                maxOuterTickRadius <= halfCanvas,
                "Tick marks exceed canvas bounds for size=$canvasPx"
            )
            assertTrue(
                maxStrokeOuterRadius <= halfCanvas,
                "Ring stroke exceeds canvas bounds for size=$canvasPx"
            )
            assertTrue(layout.trackRadius > 0f)
        }
    }

    @Test
    fun testAnalyzeSymptomCycleUsesRustCircularRayleighEngine() {
        val bridge = RustBridge()
        assertTrue(RustBridge.isLoaded, "Host librust_core.so must be loaded in JVM tests")

        val entries = listOf(
            // Pre-bleed PMS teaches pmsLeadDays=2 and merges with bleeding without double-counting
            entry(1, "2026-01-03", intensity = 0, painLevel = 4, symptoms = "Cramps"),
            entry(2, "2026-01-05", intensity = 3),
            // Stray mid-cycle headache must NOT break cramp cycle period detection
            entry(3, "2026-02-15", intensity = 0, painLevel = 0, symptoms = "Headaches"),
            // 3 coherent cramp episodes (~28-29d apart)
            entry(4, "2026-02-01", intensity = 0, painLevel = 5, symptoms = "Cramps"),
            entry(5, "2026-02-02", intensity = 0, painLevel = 3, symptoms = "Back Pain"),
            entry(6, "2026-03-01", intensity = 0, painLevel = 5, symptoms = "Cramps"),
            entry(7, "2026-03-30", intensity = 0, painLevel = 6, symptoms = "Cramps,Breast Pain")
        )

        val result = bridge.analyzeSymptomCycle(
            history = entries,
            latestBleedingDate = "2026-01-05",
            priorCycleLength = 28
        )
        assertTrue(result.hasPredictedInterval)
        assertTrue(result.estimatedLengthDays in 28..29, "Expected 28..29, got ${result.estimatedLengthDays}")
        assertEquals("High", result.confidence)
        assertTrue(result.episodesTracked >= 3)
        assertEquals(4, result.anchorEpisodes)
        assertEquals(1, result.bleedingAnchors)
        assertEquals(3, result.symptomOnlyAnchors)
        assertEquals(2, result.pmsLeadDays)
        assertTrue(result.hasRecentSymptomTrigger)
        assertEquals(6, result.totalSymptomDays)
    }

    @Test
    fun testAnalyzeSymptomCycleIntermittentIudUnifiesBleedingAndSymptomMonths() {
        val bridge = RustBridge()
        assertTrue(RustBridge.isLoaded, "Host librust_core.so must be loaded in JVM tests")

        val entries = listOf(
            entry(1, "2026-01-03", intensity = 0, painLevel = 4, symptoms = "Cramps"),
            entry(2, "2026-01-05", intensity = 3),
            entry(3, "2026-02-01", intensity = 0, painLevel = 5, symptoms = "Cramps"),
            entry(4, "2026-03-02", intensity = 3),
            entry(5, "2026-04-01", intensity = 0, painLevel = 5, symptoms = "Cramps"),
            entry(6, "2026-05-01", intensity = 0, painLevel = 5, symptoms = "Cramps"),
            entry(7, "2026-06-01", intensity = 3),
            entry(8, "2026-07-01", intensity = 0, painLevel = 5, symptoms = "Cramps")
        )
        val result = bridge.analyzeSymptomCycle(
            history = entries,
            latestBleedingDate = "2026-06-01",
            priorCycleLength = 29
        )
        assertEquals(3, result.bleedingAnchors)
        assertEquals(4, result.symptomOnlyAnchors)
        assertEquals(7, result.anchorEpisodes)
        assertEquals(2, result.pmsLeadDays)
        assertTrue(result.hasRecentSymptomTrigger)
        assertTrue(result.hasPredictedInterval)
        assertTrue(result.estimatedLengthDays in 29..30, "Expected 29..30, got ${result.estimatedLengthDays}")
        assertEquals("High", result.confidence)
    }

    @Test
    fun testAnalyzeSymptomHistoryUsesRealRustEngineAndIgnoresPreBleedEntries() {
        runBlocking {
            val bridge = RustBridge()
            assertTrue(RustBridge.isLoaded, "Host librust_core.so must be loaded in JVM tests")
            Class.forName("org.sqlite.JDBC")
            val driver = app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver(
                app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver.IN_MEMORY
            )
            BloomDatabase.Schema.create(driver)
            val intAdapter = object : app.cash.sqldelight.ColumnAdapter<Int, Long> {
                override fun decode(databaseValue: Long) = databaseValue.toInt()
                override fun encode(value: Int) = value.toLong()
            }
            val db = BloomDatabase(
                driver = driver,
                CycleEntryAdapter = CycleEntry.Adapter(
                    intensityAdapter = intAdapter,
                    painLevelAdapter = intAdapter
                )
            )
            val tracker = CycleTracker(bridge, db.cycleQueries, this)

            val entries = listOf(
                // Pre-bleed PMS cramps and bleeding date must be excluded
                entry(1, "2026-01-03", intensity = 0, painLevel = 4, symptoms = "Cramps"),
                entry(2, "2026-01-05", intensity = 3),
                // Intimacy-only entry must be excluded
                entry(3, "2026-01-20", intensity = 0, sexualRelations = "Protected"),
                // 3 post-bleed symptom episodes ~30 days apart
                entry(4, "2026-02-01", intensity = 0, painLevel = 5, symptoms = "Cramps"),
                entry(5, "2026-02-02", intensity = 0, painLevel = 3, symptoms = "Back Pain"),
                entry(6, "2026-03-03", intensity = 0, painLevel = 4, symptoms = "Cramps"),
                entry(7, "2026-04-02", intensity = 0, painLevel = 6, symptoms = "Cramps,Headaches")
            )

            val latestBleed = LocalDate.parse("2026-01-05")
            val analysis = tracker.analyzeSymptomHistory(entries, latestBleed)
            assertEquals(30, analysis.averageLength)
            assertFalse(analysis.isIrregular)

            val summary = computeSymptomCycleSummary(
                entries = entries,
                latestBleedingDate = latestBleed,
                today = LocalDate.parse("2026-04-10"),
                symptomAnalysis = analysis,
                includeSymptoms = true
            )
            assertEquals(3, summary.episodesTracked)
            assertEquals(30, summary.estimatedCycleLength)
            assertEquals(9, summary.currentDayOfSymptomCycle)
            assertEquals(21, summary.daysUntilNextExpected)
        }
    }

    @Test
    fun testComputeDashboardSnapshotRunsSingleRustCallAndHandlesSpottingAndPrivacy() {
        val bridge = RustBridge()
        assertTrue(RustBridge.isLoaded, "Host librust_core.so must be loaded in JVM tests")
        val entries = listOf(
            entry(1, "2026-01-01", intensity = 3),
            entry(2, "2026-01-31", intensity = 3),
            // Isolated mid-cycle spotting must NOT block early symptom-cycle trigger
            entry(3, "2026-02-15", intensity = 1),
            entry(4, "2026-03-01", intensity = 0, painLevel = 5, symptoms = "Cramps")
        )
        val ownerSnap = computeDashboardSnapshot(
            entries = entries,
            birthControl = bc("Hormonal IUD (Mirena)"),
            isPartnerView = false,
            partnerPerms = com.bloom.sync.PartnerPermissions(),
            today = LocalDate.parse("2026-03-01"),
            rustBridge = bridge
        )
        assertTrue(ownerSnap.useSymptomCycleMode)
        assertTrue(ownerSnap.visualState is DashboardVisualState.NonBleedingSymptomCycle)
        assertTrue(ownerSnap.symptomSummary.hasRecentSymptomTrigger)

        val partnerNoSymptoms = computeDashboardSnapshot(
            entries = entries,
            birthControl = bc("Hormonal IUD (Mirena)"),
            isPartnerView = true,
            partnerPerms = com.bloom.sync.PartnerPermissions(shareCyclePhase = true, shareSymptomsMoods = false),
            today = LocalDate.parse("2026-03-01"),
            rustBridge = bridge
        )
        assertFalse(partnerNoSymptoms.useSymptomCycleMode)
        assertEquals(0, partnerNoSymptoms.symptomSummary.episodesTracked)
    }

    @Test
    fun testComputeSymptomRingSegmentsOnlyUsesLoggedDataAndLearnedLead() {
        val noDuration = com.bloom.ui.computeSymptomRingSegments(totalDays = 28, avgEpisodeDurationDays = 0, pmsLeadDays = 2)
        assertTrue(noDuration.isEmpty())

        val twoStages = com.bloom.ui.computeSymptomRingSegments(totalDays = 28, avgEpisodeDurationDays = 3, pmsLeadDays = 0)
        assertEquals(2, twoStages.size)
        assertEquals(com.bloom.ui.SymptomRingStage.SYMPTOM_WINDOW, twoStages[0].stage)
        assertEquals(0f, twoStages[0].startDay)
        assertEquals(3f, twoStages[0].endDay)
        assertEquals(com.bloom.ui.SymptomRingStage.QUIET_DAYS, twoStages[1].stage)
        assertEquals(3f, twoStages[1].startDay)
        assertEquals(28f, twoStages[1].endDay)

        val threeStages = com.bloom.ui.computeSymptomRingSegments(totalDays = 28, avgEpisodeDurationDays = 2, pmsLeadDays = 3)
        assertEquals(3, threeStages.size)
        assertEquals(com.bloom.ui.SymptomRingStage.SYMPTOM_WINDOW, threeStages[0].stage)
        assertEquals(2f, threeStages[0].endDay)
        assertEquals(com.bloom.ui.SymptomRingStage.QUIET_DAYS, threeStages[1].stage)
        assertEquals(25f, threeStages[1].endDay)
        assertEquals(com.bloom.ui.SymptomRingStage.LEAD_IN_WINDOW, threeStages[2].stage)
        assertEquals(25f, threeStages[2].startDay)
        assertEquals(28f, threeStages[2].endDay)

        // When remaining days are too short, lead-in is clamped so segments never overlap or collapse
        val tight = com.bloom.ui.computeSymptomRingSegments(totalDays = 5, avgEpisodeDurationDays = 3, pmsLeadDays = 4)
        assertEquals(3, tight.size)
        assertEquals(3f, tight[0].endDay)
        assertEquals(4f, tight[1].endDay)
        assertEquals(4f, tight[2].startDay)
        assertEquals(5f, tight[2].endDay)
    }

    @Test
    fun testEdgeCases_chcSuppressesFertile_positivePregnancyPauses_pauseMode_andPcos75() {
        val bridge = RustBridge()
        assertTrue(RustBridge.isLoaded)
        val regularEntries = listOf(
            entry(1, "2026-01-01", intensity = 3),
            entry(2, "2026-01-29", intensity = 3),
            entry(3, "2026-02-26", intensity = 3)
        )

        // 1. Combined Oral Pill hides fertile window and remaps Ovulation -> Hormonal Cycle
        val pillSnap = computeDashboardSnapshot(
            entries = regularEntries,
            birthControl = bc("Combined Oral Pill"),
            isPartnerView = false,
            partnerPerms = com.bloom.sync.PartnerPermissions(),
            today = LocalDate.parse("2026-03-11"),
            rustBridge = bridge
        )
        assertTrue(pillSnap.suppressesFertility)
        assertFalse(pillSnap.isPausedMode)
        assertEquals("Hormonal Cycle", pillSnap.currentPhase)
        assertTrue(pillSnap.visualState is DashboardVisualState.ActiveBleeding)
        assertEquals("Hormonal Cycle", (pillSnap.visualState as DashboardVisualState.ActiveBleeding).phase)

        val pillPredJson = bridge.calculateNextCycleContextualJson(
            """{"historyJson":"[{\"date\":\"2026-01-01\",\"intensity\":3},{\"date\":\"2026-01-29\",\"intensity\":3},{\"date\":\"2026-02-26\",\"intensity\":3}]","suppressFertility":true,"pauseAll":false}"""
        )
        assertTrue(pillPredJson.contains("\"fertileWindow\":[]"), "Expected empty fertileWindow on CHC pill: $pillPredJson")
        assertTrue(!pillPredJson.contains("\"expectedPeriodDays\":[]"), "Expected period dates kept on CHC pill: $pillPredJson")

        // 2. Positive pregnancy test overrides Copper IUD missed alert (Owner), hidden when Partner lacks sharePregnancyTests
        val copperEntries = listOf(
            entry(1, "2026-01-01", intensity = 3),
            entry(2, "2026-01-29", intensity = 3)
        )
        val positiveTests = listOf(com.bloom.db.PregnancyTest(1L, "2026-03-05", "Positive"))
        val pregnantOwner = computeDashboardSnapshot(
            entries = copperEntries,
            birthControl = bc("Copper IUD"),
            isPartnerView = false,
            partnerPerms = com.bloom.sync.PartnerPermissions(),
            today = LocalDate.parse("2026-03-19"),
            rustBridge = bridge,
            pregnancyTests = positiveTests
        )
        assertTrue(pregnantOwner.hasActivePositivePregnancy)
        assertEquals(DashboardVisualState.PositivePregnancy(15), pregnantOwner.visualState)

        val partnerNoTestPerm = computeDashboardSnapshot(
            entries = copperEntries,
            birthControl = bc("Copper IUD"),
            isPartnerView = true,
            partnerPerms = com.bloom.sync.PartnerPermissions(shareCyclePhase = true, sharePregnancyTests = false),
            today = LocalDate.parse("2026-03-19"),
            rustBridge = bridge,
            pregnancyTests = positiveTests
        )
        assertFalse(partnerNoTestPerm.hasActivePositivePregnancy)
        assertTrue(partnerNoTestPerm.visualState is DashboardVisualState.CopperIudMissedPeriod)

        // 3. Pause Predictions (Postpartum / Amenorrhea)
        val pausedSnap = computeDashboardSnapshot(
            entries = regularEntries,
            birthControl = bc("Pause Predictions (Postpartum / Amenorrhea)"),
            isPartnerView = false,
            partnerPerms = com.bloom.sync.PartnerPermissions(),
            today = LocalDate.parse("2026-03-19"),
            rustBridge = bridge
        )
        assertTrue(pausedSnap.isPausedMode)
        assertTrue(pausedSnap.suppressesFertility)
        assertEquals(DashboardVisualState.PredictionsPaused, pausedSnap.visualState)

        // 4. Repeated 75-day PCOS cycles are not truncated to 60 and propagate variance/irregularity
        val pcosEntries = listOf(
            entry(1, "2025-01-01", intensity = 3),
            entry(2, "2025-03-17", intensity = 3),
            entry(3, "2025-05-31", intensity = 3),
            entry(4, "2025-08-14", intensity = 3)
        )
        val pcosSnap = computeDashboardSnapshot(
            entries = pcosEntries,
            birthControl = null,
            isPartnerView = false,
            partnerPerms = com.bloom.sync.PartnerPermissions(),
            today = LocalDate.parse("2025-08-20"),
            rustBridge = bridge
        )
        assertTrue(pcosSnap.bleedingAnalysis.averageLength in 70..80, "Expected 70..80, got ${pcosSnap.bleedingAnalysis.averageLength}")
        assertTrue(pcosSnap.bleedingAnalysis.isIrregular)
        assertEquals(0, pcosSnap.bleedingAnalysis.varianceDays)
    }

    @Test
    fun testComputeNonFertileRingSegmentsCoversFullCycleWithoutFertilePhase() {
        val irregular = com.bloom.ui.computeNonFertileRingSegments(totalDays = 44, avgPeriodDays = 4, varianceDays = 7)
        assertEquals(3, irregular.size)
        assertEquals(com.bloom.ui.NonFertileRingStage.PERIOD, irregular[0].stage)
        assertEquals(0f, irregular[0].startDay)
        assertEquals(4f, irregular[0].endDay)
        assertEquals(com.bloom.ui.NonFertileRingStage.BETWEEN_PERIODS, irregular[1].stage)
        assertEquals(4f, irregular[1].startDay)
        assertEquals(37f, irregular[1].endDay)
        assertEquals(com.bloom.ui.NonFertileRingStage.EXPECTED_WINDOW, irregular[2].stage)
        assertEquals(37f, irregular[2].startDay)
        assertEquals(44f, irregular[2].endDay)

        val defaults = com.bloom.ui.computeNonFertileRingSegments(totalDays = 28, avgPeriodDays = 0, varianceDays = 0)
        assertEquals(3, defaults.size)
        assertEquals(0f, defaults[0].startDay)
        assertEquals(5f, defaults[0].endDay)
        assertEquals(23f, defaults[1].endDay)
        assertEquals(23f, defaults[2].startDay)
        assertEquals(28f, defaults[2].endDay)
    }

    @Test
    fun testFormatActiveBleedingCountdownProducesFriendlyRanges() {
        assertEquals(
            "Next cycle in 32–46 days",
            com.bloom.ui.formatActiveBleedingCountdown(daysUntil = 39, varianceDays = 7)
        )
        assertEquals(
            "Next cycle in 6–14 days",
            com.bloom.ui.formatActiveBleedingCountdown(daysUntil = 10, varianceDays = 4)
        )
        assertEquals(
            "Next cycle expected within 11 days",
            com.bloom.ui.formatActiveBleedingCountdown(daysUntil = 4, varianceDays = 7)
        )
        assertEquals(
            "14 days until next cycle",
            com.bloom.ui.formatActiveBleedingCountdown(daysUntil = 14, varianceDays = 0)
        )
        assertEquals(
            "Period late by 3 days",
            com.bloom.ui.formatActiveBleedingCountdown(daysUntil = -3, varianceDays = 7)
        )
    }

    @Test
    fun testResolveNonFertilePhaseLabelMatchesActiveSegment() {
        assertEquals(
            "Period",
            com.bloom.ui.resolveNonFertilePhaseLabel(
                currentDay = 3,
                totalDays = 33,
                avgPeriodDays = 5,
                varianceDays = 7
            )
        )
        assertEquals(
            "Non-bleeding",
            com.bloom.ui.resolveNonFertilePhaseLabel(
                currentDay = 14,
                totalDays = 33,
                avgPeriodDays = 5,
                varianceDays = 7
            )
        )
        assertEquals(
            "Expected window",
            com.bloom.ui.resolveNonFertilePhaseLabel(
                currentDay = 29,
                totalDays = 33,
                avgPeriodDays = 5,
                varianceDays = 7
            )
        )
        assertEquals(
            "Expected window",
            com.bloom.ui.resolveNonFertilePhaseLabel(
                currentDay = 36,
                totalDays = 33,
                avgPeriodDays = 5,
                varianceDays = 7
            )
        )
    }
}
