package com.gwix.r30.ui.theme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable

private val scheme = darkColorScheme(
    primary = GwixBlue,
    background = GwixDark,
    surface = Panel,
    onPrimary = androidx.compose.ui.graphics.Color(0xFF09283A)
)

@Composable
fun GwixTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, typography = GwixTypography, content = content)
}
