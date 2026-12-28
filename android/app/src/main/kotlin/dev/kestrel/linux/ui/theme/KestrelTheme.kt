package dev.kestrel.linux.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * Kestrel ("红隼") Precision Carbon Design System.
 * Deliberately rejects generic template dark-blue/cyan palettes in favor of an
 * OLED Carbon Obsidian + Kestrel Signal Vermilion + Brushed Titanium hardware-instrument aesthetic.
 */
object KestrelColors {
    val Carbon = Color(0xFF07080A)
    val Plate = Color(0xFF101216)
    val PlateElevated = Color(0xFF161920)
    val PlateInset = Color(0xFF0C0E12)
    val Hairline = Color(0x18FFFFFF)
    val HairlineStrong = Color(0x28FFFFFF)

    // Signature Kestrel Falcon Ember Accent
    val Vermilion = Color(0xFFFF5A36)
    val VermilionDim = Color(0x26FF5A36)

    // Technical Signal Accents
    val Mint = Color(0xFF2EE59D)
    val MintDim = Color(0x222EE59D)
    val Amber = Color(0xFFF5A524)
    val AmberDim = Color(0x22F5A524)
    val Crimson = Color(0xFFFF3B5C)
    val CrimsonDim = Color(0x22FF3B5C)

    // Typography Ink Hierarchy
    val Titanium = Color(0xFFF3F5F8)
    val Steel = Color(0xFF8C95A4)
    val Muted = Color(0xFF565E6C)
}

private val KestrelColorScheme = darkColorScheme(
    primary = KestrelColors.Vermilion,
    onPrimary = Color(0xFF0A0605),
    secondary = KestrelColors.Mint,
    onSecondary = Color(0xFF04120C),
    tertiary = KestrelColors.Amber,
    background = KestrelColors.Carbon,
    onBackground = KestrelColors.Titanium,
    surface = KestrelColors.Plate,
    onSurface = KestrelColors.Titanium,
    surfaceVariant = KestrelColors.PlateElevated,
    onSurfaceVariant = KestrelColors.Steel,
    outline = KestrelColors.Hairline,
    error = KestrelColors.Crimson,
)

private val KestrelTypography = Typography(
    headlineMedium = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 26.sp,
        lineHeight = 32.sp,
        letterSpacing = (-0.6).sp,
        color = KestrelColors.Titanium,
    ),
    headlineSmall = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 21.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.4).sp,
        color = KestrelColors.Titanium,
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.5.sp,
        lineHeight = 20.sp,
        letterSpacing = (-0.1).sp,
        color = KestrelColors.Titanium,
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 13.5.sp,
        lineHeight = 19.sp,
        color = KestrelColors.Steel,
    ),
    bodySmall = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        color = KestrelColors.Steel,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 10.5.sp,
        letterSpacing = 0.8.sp,
        color = KestrelColors.Steel,
    ),
)

@Composable
fun KestrelTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = KestrelColorScheme,
        typography = KestrelTypography,
        content = content,
    )
}
