package com.xiaomi15t.dualcam.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * Xiaomi 15T / Leica-inspired dark OLED palette.
 */
object XiaomiCamColors {
    val OledBlack = Color(0xFF000000)
    val SurfaceDark = Color(0xFF101013)
    val GlassPill = Color(0x9916161A)
    val GlassPillStrong = Color(0xCC1B1B20)
    val HairlineBorder = Color(0x33FFFFFF)
    val LeicaRed = Color(0xFFE60012)
    val XiaomiAmber = Color(0xFFFFBA00)
    val PureWhite = Color(0xFFFFFFFF)
    val MutedWhite = Color(0xB3FFFFFF)
    val SubtleWhite = Color(0x66FFFFFF)
    val WarningAmberBg = Color(0xCC2C2100)
    val InfoPillBg = Color(0xCC16181F)
}

private val DarkColorScheme = darkColorScheme(
    primary = XiaomiCamColors.XiaomiAmber,
    onPrimary = Color.Black,
    secondary = XiaomiCamColors.LeicaRed,
    onSecondary = Color.White,
    background = XiaomiCamColors.OledBlack,
    onBackground = XiaomiCamColors.PureWhite,
    surface = XiaomiCamColors.SurfaceDark,
    onSurface = XiaomiCamColors.PureWhite
)

@Composable
fun XiaomiDualCamTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColorScheme,
        content = content
    )
}
