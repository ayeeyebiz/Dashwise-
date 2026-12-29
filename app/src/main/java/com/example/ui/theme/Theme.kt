package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val MidnightColorScheme = darkColorScheme(
    primary = DashGreen,
    onPrimary = MidnightBackground,
    primaryContainer = DashGreenContainer,
    onPrimaryContainer = DashGreen,
    secondary = DashCyan,
    onSecondary = MidnightBackground,
    secondaryContainer = DashCyanContainer,
    onSecondaryContainer = DashCyan,
    tertiary = DashYellow,
    onTertiary = MidnightBackground,
    tertiaryContainer = DashYellowContainer,
    onTertiaryContainer = DashYellow,
    error = DashRed,
    onError = MidnightBackground,
    errorContainer = DashRedContainer,
    onErrorContainer = DashRed,
    background = MidnightBackground,
    onBackground = MidnightTextPrimary,
    surface = MidnightSurface,
    onSurface = MidnightTextPrimary,
    surfaceVariant = MidnightCard,
    onSurfaceVariant = MidnightTextSecondary,
    surfaceContainerLowest = MidnightBackground,
    surfaceContainerLow = MidnightSurface,
    surfaceContainer = MidnightCard,
    surfaceContainerHigh = MidnightCardElevated,
    surfaceContainerHighest = MidnightCardElevated,
    outline = MidnightTextMuted,
    outlineVariant = MidnightOutline
)

val DashWiseShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun DashWiseTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = MidnightColorScheme,
        typography = DashWiseTypography,
        shapes = DashWiseShapes,
        content = content
    )
}
