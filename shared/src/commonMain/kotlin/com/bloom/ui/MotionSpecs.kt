package com.bloom.ui

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.ui.unit.IntOffset

private const val ENTER_DURATION_MS = 220
private const val EXIT_DURATION_MS = 180

private fun screenDepth(screen: Screen): Int = when (screen) {
    is Screen.PartnerPermissions, is Screen.PartnerSettings -> 1
    is Screen.Home, is Screen.Calendar, is Screen.Hub, is Screen.ShareSyncCode -> 0
}

private fun screenOrder(screen: Screen): Int = when (screen) {
    is Screen.Home -> 0
    is Screen.Calendar -> 1
    is Screen.Hub -> 2
    is Screen.ShareSyncCode, is Screen.PartnerPermissions, is Screen.PartnerSettings -> 3
}

/**
 * Hierarchical and directional screen transition for [Screen] destinations.
 * Sub-menus push/pop along the horizontal axis while peer tabs slide directionally.
 */
fun bloomScreenTransition(initial: Screen, target: Screen): ContentTransform {
    val slideSpec = tween<IntOffset>(durationMillis = ENTER_DURATION_MS, easing = FastOutSlowInEasing)
    val exitSlideSpec = tween<IntOffset>(durationMillis = EXIT_DURATION_MS, easing = FastOutSlowInEasing)
    val fadeInSpec = tween<Float>(durationMillis = ENTER_DURATION_MS, easing = FastOutSlowInEasing)
    val fadeOutSpec = tween<Float>(durationMillis = EXIT_DURATION_MS, easing = FastOutSlowInEasing)

    val initialDepth = screenDepth(initial)
    val targetDepth = screenDepth(target)

    return when {
        targetDepth > initialDepth -> {
            (slideInHorizontally(slideSpec) { it / 4 } + fadeIn(fadeInSpec))
                .togetherWith(slideOutHorizontally(exitSlideSpec) { -it / 8 } + fadeOut(fadeOutSpec))
        }
        targetDepth < initialDepth -> {
            (slideInHorizontally(slideSpec) { -it / 8 } + fadeIn(fadeInSpec))
                .togetherWith(slideOutHorizontally(exitSlideSpec) { it / 4 } + fadeOut(fadeOutSpec))
        }
        else -> {
            val direction = screenOrder(target).compareTo(screenOrder(initial))
            when {
                direction > 0 -> {
                    (slideInHorizontally(slideSpec) { it / 8 } + fadeIn(fadeInSpec))
                        .togetherWith(slideOutHorizontally(exitSlideSpec) { -it / 8 } + fadeOut(fadeOutSpec))
                }
                direction < 0 -> {
                    (slideInHorizontally(slideSpec) { -it / 8 } + fadeIn(fadeInSpec))
                        .togetherWith(slideOutHorizontally(exitSlideSpec) { it / 8 } + fadeOut(fadeOutSpec))
                }
                else -> fadeIn(fadeInSpec).togetherWith(fadeOut(fadeOutSpec))
            }
        }
    }
}

/**
 * Directional horizontal slide transition for multi-step flows and tabs.
 */
fun bloomStepTransition(initialOrder: Int, targetOrder: Int): ContentTransform {
    val slideSpec = tween<IntOffset>(durationMillis = ENTER_DURATION_MS, easing = FastOutSlowInEasing)
    val exitSlideSpec = tween<IntOffset>(durationMillis = EXIT_DURATION_MS, easing = FastOutSlowInEasing)
    val fadeInSpec = tween<Float>(durationMillis = ENTER_DURATION_MS, easing = FastOutSlowInEasing)
    val fadeOutSpec = tween<Float>(durationMillis = EXIT_DURATION_MS, easing = FastOutSlowInEasing)

    return when {
        targetOrder > initialOrder -> {
            (slideInHorizontally(slideSpec) { it / 5 } + fadeIn(fadeInSpec))
                .togetherWith(slideOutHorizontally(exitSlideSpec) { -it / 5 } + fadeOut(fadeOutSpec))
        }
        targetOrder < initialOrder -> {
            (slideInHorizontally(slideSpec) { -it / 5 } + fadeIn(fadeInSpec))
                .togetherWith(slideOutHorizontally(exitSlideSpec) { it / 5 } + fadeOut(fadeOutSpec))
        }
        else -> fadeIn(fadeInSpec).togetherWith(fadeOut(fadeOutSpec))
    }
}

/**
 * Subtle scale + crossfade transition for session state transitions (Onboarding / Locked / Unlocked).
 */
fun bloomSessionTransition(): ContentTransform {
    val enterFade = fadeIn(tween(durationMillis = ENTER_DURATION_MS, easing = FastOutSlowInEasing))
    val enterScale = scaleIn(
        initialScale = 0.97f,
        animationSpec = tween(durationMillis = ENTER_DURATION_MS, easing = FastOutSlowInEasing)
    )
    val exitFade = fadeOut(tween(durationMillis = EXIT_DURATION_MS, easing = FastOutSlowInEasing))
    return (enterFade + enterScale).togetherWith(exitFade)
}

/**
 * Sheet-style vertical slide + fade enter transition for modal overlays.
 */
fun bloomOverlayEnter(): EnterTransition {
    val spec = tween<IntOffset>(durationMillis = ENTER_DURATION_MS, easing = FastOutSlowInEasing)
    val fadeSpec = tween<Float>(durationMillis = ENTER_DURATION_MS, easing = FastOutSlowInEasing)
    return slideInVertically(spec) { it / 5 } + fadeIn(fadeSpec)
}

/**
 * Sheet-style vertical slide + fade exit transition for modal overlays.
 */
fun bloomOverlayExit(): ExitTransition {
    val spec = tween<IntOffset>(durationMillis = EXIT_DURATION_MS, easing = FastOutSlowInEasing)
    val fadeSpec = tween<Float>(durationMillis = EXIT_DURATION_MS, easing = FastOutSlowInEasing)
    return slideOutVertically(spec) { it / 5 } + fadeOut(fadeSpec)
}
