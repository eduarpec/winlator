/*
 * SaggaOS — Antigravity / AI Studio Inspired Minimalist Theme
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object SaggaColors {
    val Background = Color(0xFF0B0D10)
    val Surface = Color(0xFF12161B)
    val SurfaceElevated = Color(0xFF171D24)
    val UserBubble = Color(0xFF1A2330)
    val Border = Color(0xFF222A34)
    val BorderSubtle = Color(0xFF1B222B)

    val Accent = Color(0xFF4DA3FF)
    val AccentTeal = Color(0xFF2DD4BF)
    val AccentAmber = Color(0xFFF5B74F)
    val CrimsonError = Color(0xFFF0657D)

    val TextPrimary = Color(0xFFE8EEF5)
    val TextSecondary = Color(0xFF9AA7B8)
    val TextMuted = Color(0xFF6B7888)

    // Compatibility aliases for Linux shell & kernel logs screens
    val PhosphorGreen = AccentTeal
    val PhosphorAmber = AccentAmber
}

private val SaggaStudioScheme = darkColorScheme(
    primary = SaggaColors.Accent,
    secondary = SaggaColors.AccentTeal,
    error = SaggaColors.CrimsonError,
    background = SaggaColors.Background,
    surface = SaggaColors.Surface,
    surfaceVariant = SaggaColors.SurfaceElevated,
    onPrimary = SaggaColors.Background,
    onSecondary = SaggaColors.Background,
    onError = Color.White,
    onBackground = SaggaColors.TextPrimary,
    onSurface = SaggaColors.TextPrimary,
    outline = SaggaColors.Border
)

@Composable
fun SaggaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = SaggaStudioScheme,
        content = content
    )
}
