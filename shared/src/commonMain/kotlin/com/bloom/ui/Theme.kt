package com.bloom.ui

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

data class AppColors(
    val primary: Color,
    val primaryVariant: Color,
    val primaryAccent: Color,
    val onPrimary: Color,
    val secondary: Color,
    val secondaryVariant: Color,
    val secondaryAccent: Color,
    val onSecondary: Color,
    val background: Color,
    val surface: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val todayHighlight: Color,
    val name: String
)

val DefaultThemeColors = AppColors(
    primary = Color(0xFFD48C95), // Pink
    primaryVariant = Color(0xFFF18A8E), // Lighter Pink
    primaryAccent = Color(0xFF94434F), // Deep dusty rose (>= 4.5:1 on light surfaces & tinted chips)
    onPrimary = Color(0xFF1A1A1A), // High contrast (>= 4.5:1) on pastel pink
    secondary = Color(0xFF88BC8F), // Sage Green
    secondaryVariant = Color(0xFFD6EFD8), // Lighter Green
    secondaryAccent = Color(0xFF2C6335), // Deep warm sage (>= 4.5:1 on light surfaces)
    onSecondary = Color(0xFF1A1A1A),
    background = Color(0xFFFAF8F7),
    surface = Color.White,
    textPrimary = Color.Black,
    textSecondary = Color(0xFF5C5C5C),
    todayHighlight = Color(0xFF6D4C41),
    name = "Default"
)

val BabyBlueThemeColors = AppColors(
    primary = Color(0xFFAEC6CF), // Pastel Blue
    primaryVariant = Color(0xFFCDE0E7), // Lighter Pastel Blue
    primaryAccent = Color(0xFF2E6073), // Deep calm slate-blue (>= 4.5:1 on light surfaces & tinted chips)
    onPrimary = Color(0xFF1A1A1A), // High contrast (~9.8:1) on pastel blue
    secondary = Color(0xFF9FB5A8), // Cool Sage Green
    secondaryVariant = Color(0xFFD6E3D8), // Lighter Cool Sage
    secondaryAccent = Color(0xFF2F5E46), // Deep cool sage (>= 4.5:1 on light surfaces)
    onSecondary = Color(0xFF1A1A1A),
    background = Color(0xFFF6F9FB), // Soft Cool White
    surface = Color.White,
    textPrimary = Color.Black,
    textSecondary = Color(0xFF5C5C5C),
    todayHighlight = Color(0xFF546E7A), // Slate Blue
    name = "Baby Blue"
)

val LocalAppColors = staticCompositionLocalOf<AppColors> {
    error("No AppColors provided")
}
