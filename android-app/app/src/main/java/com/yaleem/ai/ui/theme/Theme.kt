package com.yaleem.ai.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Midnight navy + gold — Yaleem is always dark, the way a night-shift OS should be. */
val MidnightNavy = Color(0xFF0F172A)
val MidnightNavyDeep = Color(0xFF0A1020)
val SurfaceNavy = Color(0xFF1A2438)
val SurfaceNavyHigh = Color(0xFF243149)
val YaleemGold = Color(0xFFF5C518)
val GoldDim = Color(0xFF8A6E17)
val TextPrimary = Color(0xFFE9EEF7)
val TextMuted = Color(0xFF93A2BC)
val GoodGreen = Color(0xFF4ADE80)
val WarnAmber = Color(0xFFFBBF24)

private val YaleemColors = darkColorScheme(
    primary = YaleemGold,
    onPrimary = MidnightNavyDeep,
    primaryContainer = GoldDim,
    onPrimaryContainer = TextPrimary,
    secondary = TextMuted,
    onSecondary = MidnightNavyDeep,
    background = MidnightNavy,
    onBackground = TextPrimary,
    surface = SurfaceNavy,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceNavyHigh,
    onSurfaceVariant = TextMuted,
    outline = Color(0xFF3A4A66),
    error = Color(0xFFF87171),
    onError = MidnightNavyDeep
)

@Composable
fun YaleemTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = YaleemColors,
        typography = YaleemTypography,
        content = content
    )
}
