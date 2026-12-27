package com.bloom.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

private const val MAX_BREATH_SCALE = 1.35f

enum class SymptomRingStage {
    SYMPTOM_WINDOW,
    QUIET_DAYS,
    LEAD_IN_WINDOW
}

data class SymptomRingSegment(
    val stage: SymptomRingStage,
    val startDay: Float,
    val endDay: Float
)

/**
 * Splits a non-bleeding hormonal-IUD symptom cycle into honest, data-only stages:
 * logged average episode duration, quiet recovery days, and (only when learned
 * from real pre-bleed logs) the pre-symptom lead-in window. Never fabricates
 * fertile, ovulation, follicular, or luteal hormone phases.
 */
fun computeSymptomRingSegments(
    totalDays: Int,
    avgEpisodeDurationDays: Int,
    pmsLeadDays: Int
): List<SymptomRingSegment> {
    if (totalDays <= 0 || avgEpisodeDurationDays <= 0) return emptyList()
    val safeTotal = totalDays.toFloat()
    val symptomEnd = avgEpisodeDurationDays.coerceIn(1, totalDays).toFloat()
    val remaining = (totalDays - symptomEnd.toInt()).coerceAtLeast(0)
    val safeLead = if (pmsLeadDays > 0 && remaining >= 2) {
        pmsLeadDays.coerceAtMost(remaining - 1)
    } else {
        0
    }
    val leadStart = safeTotal - safeLead.toFloat()
    return buildList {
        add(SymptomRingSegment(SymptomRingStage.SYMPTOM_WINDOW, 0f, symptomEnd))
        if (leadStart > symptomEnd) {
            add(SymptomRingSegment(SymptomRingStage.QUIET_DAYS, symptomEnd, leadStart))
        }
        if (safeLead > 0) {
            add(SymptomRingSegment(SymptomRingStage.LEAD_IN_WINDOW, leadStart, safeTotal))
        }
    }
}

data class CycleRingLayout(
    val canvasInsetPx: Float,
    val trackRadius: Float,
    val arcTopLeftOffset: Float,
    val arcDiameter: Float
)

/**
 * Computes the inset ring radius so the stroke, phase ticks, day dot, and max
 * breathing glow always fit strictly inside the canvas bounds without cropping.
 */
fun computeCycleRingLayout(
    canvasSizePx: Float,
    strokeWidthPx: Float,
    baseDotRadiusPx: Float,
    maxBreathScale: Float = MAX_BREATH_SCALE
): CycleRingLayout {
    val maxOuterAuraRadius = baseDotRadiusPx * 2.2f * maxBreathScale
    val maxOuterTickExtent = strokeWidthPx * 0.7f
    val densityMargin = strokeWidthPx * 0.2f
    val requiredInset = maxOf(maxOuterAuraRadius, maxOuterTickExtent, strokeWidthPx / 2f) + densityMargin
    val halfCanvas = (canvasSizePx / 2f).coerceAtLeast(1f)
    val safeInset = requiredInset.coerceIn(0f, (halfCanvas - 1f).coerceAtLeast(0f))
    val trackRadius = (halfCanvas - safeInset).coerceAtLeast(1f)
    return CycleRingLayout(
        canvasInsetPx = safeInset,
        trackRadius = trackRadius,
        arcTopLeftOffset = halfCanvas - trackRadius,
        arcDiameter = trackRadius * 2f
    )
}

enum class NonFertileRingStage {
    PERIOD,
    BETWEEN_PERIODS,
    EXPECTED_WINDOW
}

data class NonFertileRingSegment(
    val stage: NonFertileRingStage,
    val startDay: Float,
    val endDay: Float
)

/**
 * Splits a non-fertile cycle (hormonal contraception or high-variance irregular cycles)
 * into three honest, data-only stages without fabricating fertile or ovulation phases.
 */
fun computeNonFertileRingSegments(
    totalDays: Int,
    avgPeriodDays: Int,
    varianceDays: Int
): List<NonFertileRingSegment> {
    val safeTotal = maxOf(21, totalDays)
    val periodEnd = (if (avgPeriodDays > 0) avgPeriodDays else 5).coerceIn(2, minOf(8, safeTotal - 4))
    val windowDays = (if (varianceDays >= 2) varianceDays else 5).coerceIn(4, minOf(10, safeTotal - periodEnd - 2))
    val windowStart = safeTotal - windowDays
    return listOf(
        NonFertileRingSegment(NonFertileRingStage.PERIOD, 0f, periodEnd.toFloat()),
        NonFertileRingSegment(NonFertileRingStage.BETWEEN_PERIODS, periodEnd.toFloat(), windowStart.toFloat()),
        NonFertileRingSegment(NonFertileRingStage.EXPECTED_WINDOW, windowStart.toFloat(), safeTotal.toFloat())
    )
}

/**
 * Resolves the active non-fertile ring stage for [currentDay] so the center
 * label, ring dot color, and legend stay synchronized.
 */
fun resolveNonFertileRingStage(
    segments: List<NonFertileRingSegment>,
    currentDay: Int
): NonFertileRingStage {
    return segments.firstOrNull { currentDay.toFloat() in it.startDay..it.endDay }?.stage
        ?: segments.lastOrNull()?.stage
        ?: NonFertileRingStage.EXPECTED_WINDOW
}

@Composable
fun CyclePhaseVisualizer(
    phase: String,
    currentDay: Int,
    totalDays: Int,
    isSymptomCycleMode: Boolean = false,
    symptomEpisodeDays: Int = 0,
    pmsLeadDays: Int = 0,
    hideFertilePhase: Boolean = false,
    avgPeriodDays: Int = 5,
    varianceDays: Int = 0,
    subtitleOverride: String? = null,
    showProgressArc: Boolean = true,
    animateOnMount: Boolean = true,
    onInitialSweepStarted: () -> Unit = {}
) {
    val targetProgress = if (showProgressArc && totalDays > 0) {
        (currentDay.toFloat() / totalDays.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }

    // Play the sweep only on initial dashboard mount so returning from other tabs renders cleanly.
    var animationStarted by remember { mutableStateOf(!animateOnMount) }
    LaunchedEffect(animateOnMount) {
        if (animateOnMount && !animationStarted) {
            animationStarted = true
            onInitialSweepStarted()
        }
    }
    val animatedProgress by animateFloatAsState(
        targetValue = if (animationStarted) targetProgress else 0f,
        animationSpec = tween(durationMillis = 600, easing = FastOutSlowInEasing),
        label = "CycleProgressSweep"
    )

    // Gentle breathing glow animation on active current-day indicator dot (draw-phase only)
    val infiniteTransition = rememberInfiniteTransition(label = "DotBreathingTransition")
    val breathScale by infiniteTransition.animateFloat(
        initialValue = 0.85f,
        targetValue = MAX_BREATH_SCALE,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "DotBreathScale"
    )
    val breathAlpha by infiniteTransition.animateFloat(
        initialValue = 0.25f,
        targetValue = 0.6f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "DotBreathAlpha"
    )

    // Harmonic 4-phase arc color palette + calm lavender data-only palette for non-bleeding symptom cycles
    val menstrualColor = Color(0xFFD48C95)
    val follicularColor = Color(0xFFE8A598)
    val fertileColor = Color(0xFF88BC8F)
    val lutealColor = Color(0xFFB5838D)
    val expectedWindowColor = Color(0xFF9E6B84)
    val symptomColor = Color(0xFF9B7EBD)
    val symptomWindowColor = Color(0xFF7D5BA6)
    val quietDaysColor = Color(0xFFC8B9DC)
    val leadInWindowColor = Color(0xFFB5839A)

    // WCAG AA (>= 4.5:1) high-contrast text palette for phase subtitle on light backgrounds
    val menstrualTextColor = Color(0xFF8C3B47)
    val follicularTextColor = Color(0xFF8A4A3B)
    val fertileTextColor = Color(0xFF2E6B38)
    val lutealTextColor = Color(0xFF6E3F4B)
    val symptomTextColor = Color(0xFF573B75)

    val safeTotal = if (isSymptomCycleMode) {
        totalDays.coerceAtLeast(1).toFloat()
    } else {
        kotlin.math.max(21, totalDays).toFloat()
    }
    val ovulationDay = kotlin.math.max(7f, safeTotal - 14f)
    val menstrualEnd = kotlin.math.min(5f, safeTotal)
    val fertileStart = kotlin.math.max(menstrualEnd, ovulationDay - 4f)
    val fertileEnd = kotlin.math.min(safeTotal, ovulationDay + 2f)

    data class PhaseSegment(
        val trackColor: Color,
        val activeColor: Color,
        val startDay: Float,
        val endDay: Float,
        val trackAlpha: Float = 0.32f
    )

    val symptomStageSegments = remember(isSymptomCycleMode, showProgressArc, totalDays, symptomEpisodeDays, pmsLeadDays) {
        if (isSymptomCycleMode && showProgressArc && totalDays > 0) {
            computeSymptomRingSegments(totalDays, symptomEpisodeDays, pmsLeadDays)
        } else {
            emptyList()
        }
    }

    val nonFertileStageSegments = remember(isSymptomCycleMode, hideFertilePhase, safeTotal, avgPeriodDays, varianceDays) {
        if (!isSymptomCycleMode && hideFertilePhase) {
            computeNonFertileRingSegments(safeTotal.toInt(), avgPeriodDays, varianceDays)
        } else {
            emptyList()
        }
    }

    val segments = remember(isSymptomCycleMode, hideFertilePhase, symptomStageSegments, nonFertileStageSegments, safeTotal, ovulationDay, menstrualEnd, fertileStart, fertileEnd) {
        if (isSymptomCycleMode) {
            symptomStageSegments.map { seg ->
                when (seg.stage) {
                    SymptomRingStage.SYMPTOM_WINDOW ->
                        PhaseSegment(symptomWindowColor, symptomWindowColor, seg.startDay, seg.endDay, trackAlpha = 0.30f)
                    SymptomRingStage.QUIET_DAYS ->
                        PhaseSegment(quietDaysColor, symptomColor, seg.startDay, seg.endDay, trackAlpha = 0.45f)
                    SymptomRingStage.LEAD_IN_WINDOW ->
                        PhaseSegment(leadInWindowColor, leadInWindowColor, seg.startDay, seg.endDay, trackAlpha = 0.36f)
                }
            }
        } else if (hideFertilePhase) {
            nonFertileStageSegments.map { seg ->
                when (seg.stage) {
                    NonFertileRingStage.PERIOD ->
                        PhaseSegment(menstrualColor, menstrualColor, seg.startDay, seg.endDay, trackAlpha = 0.36f)
                    NonFertileRingStage.BETWEEN_PERIODS ->
                        PhaseSegment(follicularColor, follicularColor, seg.startDay, seg.endDay, trackAlpha = 0.38f)
                    NonFertileRingStage.EXPECTED_WINDOW ->
                        PhaseSegment(expectedWindowColor, expectedWindowColor, seg.startDay, seg.endDay, trackAlpha = 0.44f)
                }
            }
        } else {
            listOf(
                PhaseSegment(menstrualColor, menstrualColor, 0f, menstrualEnd),
                PhaseSegment(follicularColor, follicularColor, menstrualEnd, fertileStart),
                PhaseSegment(fertileColor, fertileColor, fertileStart, fertileEnd),
                PhaseSegment(lutealColor, lutealColor, fertileEnd, safeTotal)
            )
        }
    }
    val boundaryDays = remember(segments) {
        segments.map { it.startDay }.distinct()
    }

    val (activePhaseColor, activePhaseTextColor) = if (isSymptomCycleMode) {
        val currentStage = symptomStageSegments.firstOrNull { currentDay.toFloat() in it.startDay..it.endDay }?.stage
            ?: symptomStageSegments.lastOrNull()?.stage
        val dotColor = when (currentStage) {
            SymptomRingStage.SYMPTOM_WINDOW -> symptomWindowColor
            SymptomRingStage.LEAD_IN_WINDOW -> leadInWindowColor
            else -> symptomColor
        }
        dotColor to symptomTextColor
    } else if (hideFertilePhase) {
        val currentStage = resolveNonFertileRingStage(nonFertileStageSegments, currentDay)
        when (currentStage) {
            NonFertileRingStage.PERIOD -> menstrualColor to menstrualTextColor
            NonFertileRingStage.BETWEEN_PERIODS -> follicularColor to follicularTextColor
            else -> expectedWindowColor to lutealTextColor
        }
    } else {
        when {
            phase.contains("Menstrual", ignoreCase = true) || phase.contains("Period", ignoreCase = true) -> menstrualColor to menstrualTextColor
            phase.contains("Follicular", ignoreCase = true) -> follicularColor to follicularTextColor
            phase.contains("Ovulat", ignoreCase = true) || phase.contains("Fertil", ignoreCase = true) -> fertileColor to fertileTextColor
            phase.contains("Mid-Cycle", ignoreCase = true) || phase.contains("Hormonal", ignoreCase = true) -> lutealColor to lutealTextColor
            phase.contains("Luteal", ignoreCase = true) -> lutealColor to lutealTextColor
            currentDay in 1..menstrualEnd.toInt() -> menstrualColor to menstrualTextColor
            currentDay <= fertileStart.toInt() -> follicularColor to follicularTextColor
            currentDay <= fertileEnd.toInt() -> fertileColor to fertileTextColor
            currentDay > fertileEnd.toInt() && currentDay <= safeTotal -> lutealColor to lutealTextColor
            else -> menstrualColor to menstrualTextColor
        }
    }

    val subtitleText = subtitleOverride ?: if (totalDays > 0) "of $totalDays days" else ""
    val semanticDescription = when {
        isSymptomCycleMode && subtitleText.isNotBlank() -> "$currentDay $subtitleText, $phase"
        totalDays > 0 -> "Day $currentDay of $totalDays days, $phase"
        else -> "Day $currentDay, $phase"
    }
    val dayNumberStyle = when {
        currentDay >= 1000 -> MaterialTheme.typography.headlineLarge
        currentDay >= 100 -> MaterialTheme.typography.displaySmall
        else -> MaterialTheme.typography.displayMedium
    }.copy(fontWeight = FontWeight.Bold)

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .widthIn(max = 256.dp)
            .fillMaxWidth()
            .aspectRatio(1f)
            .clearAndSetSemantics {
                contentDescription = semanticDescription
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val strokeWidth = 8.dp.toPx()
            val baseDotRadius = 5.dp.toPx()
            val layout = computeCycleRingLayout(
                canvasSizePx = size.minDimension,
                strokeWidthPx = strokeWidth,
                baseDotRadiusPx = baseDotRadius,
                maxBreathScale = MAX_BREATH_SCALE
            )
            val trackRadius = layout.trackRadius
            val arcTopLeft = Offset(layout.arcTopLeftOffset, layout.arcTopLeftOffset)
            val arcSize = Size(layout.arcDiameter, layout.arcDiameter)
            val strokeStyle = Stroke(width = strokeWidth, cap = StrokeCap.Butt)

            if (isSymptomCycleMode && (!showProgressArc || totalDays <= 0 || segments.isEmpty())) {
                // Single calm ring when fewer than 3 coherent episodes exist (no invented segments)
                drawCircle(
                    color = symptomColor.copy(alpha = 0.22f),
                    radius = trackRadius,
                    center = center,
                    style = Stroke(width = strokeWidth)
                )
                if (showProgressArc && animatedProgress > 0f) {
                    drawArc(
                        color = symptomColor,
                        startAngle = -90f,
                        sweepAngle = animatedProgress * 360f,
                        useCenter = false,
                        topLeft = arcTopLeft,
                        size = arcSize,
                        style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
                    )
                }
            } else if (totalDays <= 0) {
                drawCircle(
                    color = Color.LightGray.copy(alpha = 0.25f),
                    radius = trackRadius,
                    center = center,
                    style = Stroke(width = strokeWidth)
                )
            } else {
                segments.forEach { seg ->
                    if (seg.endDay > seg.startDay) {
                        val segStartAngle = -90f + (seg.startDay / safeTotal) * 360f
                        val segSweepAngle = ((seg.endDay - seg.startDay) / safeTotal) * 360f
                        drawArc(
                            color = seg.trackColor.copy(alpha = seg.trackAlpha),
                            startAngle = segStartAngle,
                            sweepAngle = segSweepAngle,
                            useCenter = false,
                            topLeft = arcTopLeft,
                            size = arcSize,
                            style = strokeStyle
                        )
                    }
                }

                if (animatedProgress > 0f) {
                    val currentProgressDay = animatedProgress * safeTotal
                    segments.forEach { seg ->
                        if (seg.endDay > seg.startDay && currentProgressDay > seg.startDay) {
                            val segStartAngle = -90f + (seg.startDay / safeTotal) * 360f
                            val activeDays = kotlin.math.min(seg.endDay, currentProgressDay) - seg.startDay
                            val activeSweepAngle = (activeDays / safeTotal) * 360f
                            if (activeSweepAngle > 0f) {
                                drawArc(
                                    color = seg.activeColor,
                                    startAngle = segStartAngle,
                                    sweepAngle = activeSweepAngle,
                                    useCenter = false,
                                    topLeft = arcTopLeft,
                                    size = arcSize,
                                    style = strokeStyle
                                )
                            }
                        }
                    }
                }

                if (boundaryDays.size > 1) {
                    val innerTickRadius = trackRadius - strokeWidth * 0.7f
                    val outerTickRadius = trackRadius + strokeWidth * 0.7f
                    boundaryDays.forEach { boundaryDay ->
                        val boundaryAngleRad = ((-90f + (boundaryDay / safeTotal) * 360f) * kotlin.math.PI / 180.0)
                        val cosA = kotlin.math.cos(boundaryAngleRad).toFloat()
                        val sinA = kotlin.math.sin(boundaryAngleRad).toFloat()
                        val startPt = Offset(center.x + innerTickRadius * cosA, center.y + innerTickRadius * sinA)
                        val endPt = Offset(center.x + outerTickRadius * cosA, center.y + outerTickRadius * sinA)
                        drawLine(
                            color = Color.White.copy(alpha = 0.9f),
                            start = startPt,
                            end = endPt,
                            strokeWidth = 3.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                        drawLine(
                            color = Color(0xFF3E3636).copy(alpha = 0.6f),
                            start = startPt,
                            end = endPt,
                            strokeWidth = 1.5.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                    }
                }
            }

            if (showProgressArc && currentDay > 0 && animatedProgress > 0.005f) {
                val currentAngle = -90f + 360f * animatedProgress
                val angleRad = (currentAngle * kotlin.math.PI / 180.0)
                val dotCenter = Offset(
                    center.x + trackRadius * kotlin.math.cos(angleRad).toFloat(),
                    center.y + trackRadius * kotlin.math.sin(angleRad).toFloat()
                )

                drawCircle(
                    color = activePhaseColor.copy(alpha = breathAlpha * 0.4f),
                    radius = baseDotRadius * 2.2f * breathScale,
                    center = dotCenter
                )
                drawCircle(
                    color = activePhaseColor.copy(alpha = breathAlpha * 0.7f),
                    radius = baseDotRadius * 1.5f * breathScale,
                    center = dotCenter
                )
                drawCircle(
                    color = Color.White,
                    radius = baseDotRadius + 1.5.dp.toPx(),
                    center = dotCenter
                )
                drawCircle(
                    color = activePhaseColor,
                    radius = baseDotRadius,
                    center = dotCenter
                )
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 32.dp)
        ) {
            Text(
                text = currentDay.toString(),
                style = dayNumberStyle,
                color = Color(0xFF3E3636),
                maxLines = 1
            )
            if (subtitleText.isNotBlank()) {
                Text(
                    text = subtitleText,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF5C5C5C),
                    textAlign = TextAlign.Center,
                    maxLines = 2
                )
            }
            Text(
                text = phase,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = activePhaseTextColor,
                textAlign = TextAlign.Center,
                maxLines = 2,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }
}
