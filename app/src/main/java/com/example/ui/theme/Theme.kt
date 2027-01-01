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
    surfaceVariant = IosCardSurface,
    onSurfaceVariant = MidnightTextSecondary,
    surfaceContainerLowest = MidnightBackground,
    surfaceContainerLow = MidnightSurface,
    surfaceContainer = IosCardSurface,
    surfaceContainerHigh = MidnightCardElevated,
    surfaceContainerHighest = IosActionSlate,
    outline = MidnightTextSecondary.copy(alpha = 0.55f),
    outlineVariant = IosRowBorder
)

val DashWiseShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(26.dp)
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
