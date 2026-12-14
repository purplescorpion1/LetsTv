package com.letstv.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

private val DarkColors = darkColorScheme(
    primary = TvBlue,
    onPrimary = TvOnSurface,
    primaryContainer = TvBlueDim,
    onPrimaryContainer = TvOnSurface,
    secondary = TvCyan,
    onSecondary = TvBackground,
    secondaryContainer = TvSurfaceHigh,
    onSecondaryContainer = TvOnSurface,
    tertiary = TvGreen,
    onTertiary = TvBackground,
    background = TvBackground,
    onBackground = TvOnSurface,
    surface = TvSurface,
    onSurface = TvOnSurface,
    surfaceVariant = TvSurfaceHigh,
    onSurfaceVariant = TvOnSurfaceVariant,
    surfaceContainer = TvSurface,
    surfaceContainerHigh = TvSurfaceHigh,
    surfaceContainerHighest = TvSurfaceHighest,
    outline = TvOutline,
    outlineVariant = TvSurfaceHighest,
    error = TvLive,
    onError = TvOnSurface,
)

private val TvTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 30.sp,
        letterSpacing = (-0.4).sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        letterSpacing = (-0.3).sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 21.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.5.sp,
        lineHeight = 19.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        letterSpacing = 0.2.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.5.sp,
        letterSpacing = 0.3.sp,
    ),
)

@Composable
fun LetsTvTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColors,
        typography = TvTypography,
        content = content,
    )
}
