package com.gwix.r30.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val scheme = darkColorScheme(
    primary = GwixBlue,
    onPrimary = Color(0xFF001827),
    primaryContainer = Color(0xFF123D5A),
    onPrimaryContainer = Color(0xFFD8F1FF),
    secondary = GwixBlueBright,
    onSecondary = Color(0xFF002033),
    secondaryContainer = Color(0xFF18364D),
    onSecondaryContainer = Color(0xFFD9F1FF),
    tertiary = Color(0xFF8CCBFF),
    background = GwixDark,
    surface = Panel,
    surfaceVariant = PanelElevated,
    onSurface = Color(0xFFEAF4FF),
    onSurfaceVariant = Color(0xFFB2C5D8),
    outline = Color(0xFF49647D),
    outlineVariant = Color(0xFF293D52)
)

@Composable
fun GwixTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, typography = GwixTypography, content = content)
}
