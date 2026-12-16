package com.hamseda.walkie.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.hamseda.walkie.R
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * HamSeda visual language: Telegram-inspired neutral surfaces, clear text
 * contrast, a restrained blue action color, and a warm alert accent.
 * The layout is independently implemented for HamSeda in Jetpack Compose.
 */
object HamSedaColors {
    // Light
    val IvoryBackground = Color(0xFFF4F4F5)
    val PaperSurface = Color(0xFFFFFFFF)
    val NavyInk = Color(0xFF212121)
    val NavySoft = Color(0xFF707579)
    val BluePrimary = Color(0xFF3390EC)
    val BlueDeep = Color(0xFF2481CC)
    val BlueSoft = Color(0xFFE7F2FC)
    val WarmAlert = Color(0xFFE8833A)
    val ErrorRed = Color(0xFFB3261E)
    val SuccessGreen = Color(0xFF4FAE67)
    val DividerLight = Color(0xFFE6E8EB)

    // Dark
    val NightBackground = Color(0xFF17212B)
    val NightSurface = Color(0xFF212D3B)
    val NightInk = Color(0xFFF5F5F5)
    val NightSoft = Color(0xFF9BA7B2)
    val BlueBright = Color(0xFF70B7F5)
    val BlueNight = Color(0xFF2B5278)
}

/**
 * Faithful Telegram palette, reverse-engineered from the official Android
 * source (DrKLO/Telegram, master @ Oct 2026). Color tokens come from
 * `ThemeColors.createDefaultColors()` (light base defaults) and
 * `night.attheme` (dark); geometry from `MessageDrawable`
 * (bubbleRadius=17dp, nearRad=6dp, 8dp tail zone) and `ChatMessageCell`
 * (text 16sp, in-bubble time 12sp, date header 14sp).
 *
 * Notes on choices:
 * - Out-bubble is the iconic light green 0xFFEFFFDE (base default), not the
 *   "Blue" theme variant's light blue — the green is the recognized Telegram.
 * - Read ticks are blue 0xFF1B9BE6 (from the Blue theme's check color): the
 *   base theme uses the same green for sent and read, but the shipped app's
 *   familiar sent→delivered→read progression is green→green→blue.
 * - Date pills are white 14sp text on a dark translucent pill (the service
 *   background is wallpaper-derived in Telegram; this matches its look).
 */
object TelegramColors {
    // ---- light ----
    val ChatBackgroundLight = Color(0xFFF1F4F6)
    val InBubbleLight = Color(0xFFFFFFFF)          // incoming message surface
    val OutBubbleLight = Color(0xFFE4F2E9)         // outgoing message surface
    val MessageTextLight = Color(0xFF212121)
    val InTimeTextLight = Color(0xFF8A959E)
    val OutTimeTextLight = Color(0xFF628C70)
    val TickSentLight = Color(0xFF628C70)
    val TickReadLight = Color(0xFF3390EC)
    val DatePillBgLight = Color(0xCC17212B)
    val DatePillTextLight = Color(0xFFFFFFFF)
    val InputBarLight = Color(0xFFFFFFFF)
    val InputTextLight = Color(0xFF212121)
    val InputHintLight = Color(0xFF858A8F)
    val SendButton = Color(0xFF3390EC)
    val UnreadBadgeLight = Color(0xFF3390EC)
    val DialogNameLight = Color(0xFF212121)
    val DialogMessageLight = Color(0xFF707579)
    val DialogDateLight = Color(0xFF8A959E)
    val HeaderTitleLight = Color(0xFF212121)
    val HeaderSubtitleLight = Color(0xFF707579)
    val OnlineBlueLight = Color(0xFF3390EC)
    val DividerLight = Color(0xFFE6E8EB)

    // ---- dark ----
    val ChatBackgroundDark = Color(0xFF0E1621)
    val InBubbleDark = Color(0xFF212D3B)
    val OutBubbleDark = Color(0xFF2B5278)
    val MessageTextDark = Color(0xFFF5F5F5)
    val InTimeTextDark = Color(0xFF8493A2)
    val OutTimeTextDark = Color(0xFFB4D8F4)
    val TickSentDark = Color(0xFFA9C5D8)
    val TickReadDark = Color(0xFF70B7F5)
    val DatePillBgDark = Color(0x96373737)
    val DatePillTextDark = Color(0xFFFFFFFF)
    val InputBarDark = Color(0xFF212D3B)
    val InputTextDark = Color(0xFFF5F5F5)
    val InputHintDark = Color(0xFF8493A2)
    val UnreadBadgeDark = Color(0xFF3390EC)
    val DialogNameDark = Color(0xFFF5F5F5)
    val DialogMessageDark = Color(0xFF9BA7B2)
    val DialogDateDark = Color(0xFF8493A2)
    val HeaderTitleDark = Color(0xFFF5F5F5)
    val HeaderSubtitleDark = Color(0xFF9BA7B2)
    val OnlineBlueDark = Color(0xFF70B7F5)
    val DividerDark = Color(0xFF293847)

    // ---- bubble geometry (MessageDrawable; SharedConfig.bubbleRadius=17) ----
    /** Default bubble corner radius. */
    val BubbleRadius = 17.dp
    /** Radius of corners adjacent to a grouped message. */
    val BubbleNearRadius = 6.dp
    /** Horizontal zone reserved for the tail on the outer edge. */
    val BubbleTailZone = 8.dp
}

private val HamSedaFontFamily = FontFamily(
    Font(R.font.vazirmatn_regular, FontWeight.Normal),
    Font(R.font.vazirmatn_bold, FontWeight.Bold),
)

private val DefaultTypography = Typography()
private val HamSedaTypography = DefaultTypography.copy(
    displayLarge = DefaultTypography.displayLarge.copy(fontFamily = HamSedaFontFamily),
    displayMedium = DefaultTypography.displayMedium.copy(fontFamily = HamSedaFontFamily),
    displaySmall = DefaultTypography.displaySmall.copy(fontFamily = HamSedaFontFamily),
    headlineLarge = DefaultTypography.headlineLarge.copy(fontFamily = HamSedaFontFamily),
    headlineMedium = DefaultTypography.headlineMedium.copy(fontFamily = HamSedaFontFamily),
    headlineSmall = DefaultTypography.headlineSmall.copy(fontFamily = HamSedaFontFamily),
    titleLarge = DefaultTypography.titleLarge.copy(fontFamily = HamSedaFontFamily),
    titleMedium = DefaultTypography.titleMedium.copy(fontFamily = HamSedaFontFamily),
    titleSmall = DefaultTypography.titleSmall.copy(fontFamily = HamSedaFontFamily),
    bodyLarge = DefaultTypography.bodyLarge.copy(fontFamily = HamSedaFontFamily),
    bodyMedium = DefaultTypography.bodyMedium.copy(fontFamily = HamSedaFontFamily),
    bodySmall = DefaultTypography.bodySmall.copy(fontFamily = HamSedaFontFamily),
    labelLarge = DefaultTypography.labelLarge.copy(fontFamily = HamSedaFontFamily),
    labelMedium = DefaultTypography.labelMedium.copy(fontFamily = HamSedaFontFamily),
    labelSmall = DefaultTypography.labelSmall.copy(fontFamily = HamSedaFontFamily),
)

private val LightScheme = lightColorScheme(
    primary = HamSedaColors.BluePrimary,
    onPrimary = Color.White,
    primaryContainer = HamSedaColors.BlueSoft,
    onPrimaryContainer = HamSedaColors.BlueDeep,
    secondary = HamSedaColors.NavySoft,
    background = HamSedaColors.IvoryBackground,
    onBackground = HamSedaColors.NavyInk,
    surface = HamSedaColors.PaperSurface,
    onSurface = HamSedaColors.NavyInk,
    surfaceVariant = Color(0xFFF0F2F4),
    onSurfaceVariant = HamSedaColors.NavySoft,
    tertiary = HamSedaColors.WarmAlert,
    error = HamSedaColors.ErrorRed,
    outline = HamSedaColors.DividerLight,
)

private val DarkScheme = darkColorScheme(
    primary = HamSedaColors.BlueBright,
    onPrimary = Color(0xFF10263B),
    primaryContainer = HamSedaColors.BlueNight,
    onPrimaryContainer = HamSedaColors.BlueBright,
    secondary = HamSedaColors.NightSoft,
    background = HamSedaColors.NightBackground,
    onBackground = HamSedaColors.NightInk,
    surface = HamSedaColors.NightSurface,
    onSurface = HamSedaColors.NightInk,
    surfaceVariant = Color(0xFF293847),
    onSurfaceVariant = HamSedaColors.NightSoft,
    tertiary = HamSedaColors.WarmAlert,
    error = Color(0xFFFFB4AB),
    outline = Color(0xFF354759),
)

@Composable
fun HamSedaTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkScheme else LightScheme,
        typography = HamSedaTypography,
        content = content,
    )
}
