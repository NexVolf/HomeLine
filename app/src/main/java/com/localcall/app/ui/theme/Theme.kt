package com.localcall.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * Ultra-minimal pure-light Apple-style color tokens:
 * - Pure white #FFFFFF canvas
 * - Secondary surface #F2F2F7
 * - Black / grey text & outlined icons
 * - One semantic call accent: Green (#28CD41) for call/accept, Red (#FF3B30) for end/decline/missed
 */
object LocalCallColors {
    val Background = Color(0xFFFFFFFF)
    val SecondarySurface = Color(0xFFF2F2F7)
    val Surface = Color(0xFFFFFFFF)
    val SurfaceMuted = Color(0xFFE5E5EA)
    val SearchField = Color(0xFFF2F2F7)

    val TextPrimary = Color(0xFF000000)
    val TextSecondary = Color(0xFF6E6E73)
    val TextTertiary = Color(0xFF8E8E93)
    val Hairline = Color(0xFFE5E5EA)

    val Charcoal = Color(0xFF1C1C1E)
    val Green = Color(0xFF28CD41)
    val GreenSoft = Color(0xFFF2F2F7)
    val Red = Color(0xFFFF3B30)
    val RedSoft = Color(0xFFF2F2F7)
    val OfflineDot = Color(0xFFC7C7CC)
}

private val LightColorScheme = lightColorScheme(
    primary = LocalCallColors.TextPrimary,
    onPrimary = Color.White,
    primaryContainer = LocalCallColors.SecondarySurface,
    onPrimaryContainer = LocalCallColors.TextPrimary,
    secondary = LocalCallColors.Green,
    onSecondary = Color.White,
    secondaryContainer = LocalCallColors.SecondarySurface,
    onSecondaryContainer = LocalCallColors.TextPrimary,
    tertiary = LocalCallColors.TextSecondary,
    onTertiary = Color.White,
    background = LocalCallColors.Background,
    onBackground = LocalCallColors.TextPrimary,
    surface = LocalCallColors.Surface,
    onSurface = LocalCallColors.TextPrimary,
    surfaceVariant = LocalCallColors.SecondarySurface,
    onSurfaceVariant = LocalCallColors.TextSecondary,
    surfaceTint = Color.Transparent,
    outline = LocalCallColors.Hairline,
    outlineVariant = LocalCallColors.Hairline,
    error = LocalCallColors.Red,
    onError = Color.White
)

private val LocalCallTypography = Typography(
    headlineLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Bold,
        fontSize = 34.sp,
        lineHeight = 40.sp,
        letterSpacing = (-0.4).sp
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Bold,
        fontSize = 26.sp,
        lineHeight = 32.sp,
        letterSpacing = (-0.2).sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp
    )
)

@Composable
fun LocalCallTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = LightColorScheme,
        typography = LocalCallTypography,
        content = content
    )
}
