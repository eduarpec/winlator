/*
 * SaggaOS — Retro-Terminal CRT Theme Tokens (Jetpack Compose)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object SaggaColors {
    val Background = Color(0xFF0A0C0E)
    val Surface = Color(0xFF11161B)
    val SurfaceElevated = Color(0xFF171E25)
    val Border = Color(0xFF23303B)
    val PhosphorGreen = Color(0xFF00FF9C)
    val PhosphorAmber = Color(0xFFFFB000)
    val CrimsonError = Color(0xFFFF4D6D)
    val TextPrimary = Color(0xFFE6F1F5)
    val TextMuted = Color(0xFF8397A3)
}

private val SaggaDarkScheme = darkColorScheme(
    primary = SaggaColors.PhosphorGreen,
    secondary = SaggaColors.PhosphorAmber,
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
        colorScheme = SaggaDarkScheme,
        content = content
    )
}
