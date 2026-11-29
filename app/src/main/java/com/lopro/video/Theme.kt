package com.lopro.video

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

/** Brand colours, the same gradient as the app icon. */
val BrandViolet = Color(0xFF7C3AED)
val BrandPink = Color(0xFFEC4899)
val BrandGradient = Brush.linearGradient(listOf(BrandViolet, BrandPink))

val EditorBg = Color(0xFF0E0D14)
val PanelBg = Color(0xFF17151F)
val TrackBg = Color(0xFF1F1C2A)
val VideoClipColor = Color(0xFF3B2F63)
val AudioClipColor = Color(0xFF0F5E4F)
val AudioClipSelected = Color(0xFF14B8A6)
val TextDim = Color(0xFFA19DB5)

private val Colors = darkColorScheme(
    primary = Color(0xFFC4B5FD),
    onPrimary = Color(0xFF2E1065),
    primaryContainer = Color(0xFF4C1D95),
    onPrimaryContainer = Color(0xFFEDE9FE),
    secondary = Color(0xFFF9A8D4),
    background = EditorBg,
    onBackground = Color(0xFFF1F0F7),
    surface = PanelBg,
    onSurface = Color(0xFFF1F0F7),
    surfaceVariant = TrackBg,
    onSurfaceVariant = TextDim,
    surfaceContainer = PanelBg,
    surfaceContainerLow = PanelBg,
    surfaceContainerHigh = Color(0xFF221F2E),
    outline = Color(0xFF3A3650),
    error = Color(0xFFF87171)
)

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Colors, content = content)
}
