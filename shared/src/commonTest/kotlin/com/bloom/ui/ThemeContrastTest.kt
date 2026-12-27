package com.bloom.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertTrue

class ThemeContrastTest {

    private fun contrastRatio(foreground: Color, background: Color): Float {
        val opaqueBg = if (background.alpha < 1f) background.compositeOver(Color.White) else background
        val opaqueFg = if (foreground.alpha < 1f) foreground.compositeOver(opaqueBg) else foreground
        val l1 = opaqueFg.luminance()
        val l2 = opaqueBg.luminance()
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05f) / (darker + 0.05f)
    }

    private fun assertWcagAaText(theme: AppColors, label: String, fg: Color, bg: Color) {
        val ratio = contrastRatio(fg, bg)
        assertTrue(
            ratio >= 4.5f,
            "${theme.name}: $label contrast ratio $ratio is below WCAG 2.1 AA minimum 4.5:1"
        )
    }

    private fun verifyTheme(theme: AppColors) {
        val selectedChipBg = theme.primary.copy(alpha = 0.28f).compositeOver(theme.background)
        val cardTintBg = theme.primary.copy(alpha = 0.15f).compositeOver(theme.surface)
        val subtleCardTintBg = theme.primary.copy(alpha = 0.05f).compositeOver(theme.surface)
        val badgeBg = theme.secondary.copy(alpha = 0.10f).compositeOver(theme.surface)
        val navIndicatorBg = theme.secondary.copy(alpha = 0.22f).compositeOver(theme.surface)

        assertWcagAaText(theme, "onPrimary on primary", theme.onPrimary, theme.primary)
        assertWcagAaText(theme, "onSecondary on secondary", theme.onSecondary, theme.secondary)

        assertWcagAaText(theme, "primaryAccent on surface", theme.primaryAccent, theme.surface)
        assertWcagAaText(theme, "primaryAccent on background", theme.primaryAccent, theme.background)
        assertWcagAaText(theme, "primaryAccent on selected chip", theme.primaryAccent, selectedChipBg)
        assertWcagAaText(theme, "primaryAccent on primary@15% surface", theme.primaryAccent, cardTintBg)
        assertWcagAaText(theme, "primaryAccent on primary@5% surface", theme.primaryAccent, subtleCardTintBg)

        assertWcagAaText(theme, "secondaryAccent on surface", theme.secondaryAccent, theme.surface)
        assertWcagAaText(theme, "secondaryAccent on background", theme.secondaryAccent, theme.background)
        assertWcagAaText(theme, "secondaryAccent on secondary@10% surface", theme.secondaryAccent, badgeBg)
        assertWcagAaText(theme, "secondaryAccent on secondary@22% nav indicator", theme.secondaryAccent, navIndicatorBg)

        assertWcagAaText(theme, "textPrimary on surface", theme.textPrimary, theme.surface)
        assertWcagAaText(theme, "textPrimary on background", theme.textPrimary, theme.background)
        assertWcagAaText(theme, "textSecondary on surface", theme.textSecondary, theme.surface)
        assertWcagAaText(theme, "textSecondary on background", theme.textSecondary, theme.background)
        assertWcagAaText(theme, "todayHighlight on surface", theme.todayHighlight, theme.surface)
        assertWcagAaText(theme, "todayHighlight on background", theme.todayHighlight, theme.background)
    }

    @Test
    fun babyBlueThemeMeetsWcagAaContrast() {
        verifyTheme(BabyBlueThemeColors)
    }

    @Test
    fun defaultThemeMeetsWcagAaContrast() {
        verifyTheme(DefaultThemeColors)
    }
}
