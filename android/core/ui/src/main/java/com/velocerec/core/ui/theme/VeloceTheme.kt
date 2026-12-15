package com.velocerec.core.ui.theme

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.velocerec.core.model.ThemePreference

/**
 * Sistema de diseño y paletas Oscuro Estudio / Claro Editorial de VeloceRec.
 *
 * Lógica contenida aquí:
 * - Define colores semánticos ricos (carmín de grabación, cian de telemetría OpenGL,
 *   ámbar de pausa y esmeralda de estado activo) con alto contraste en ambos temas.
 * - Anima suavemente la transición de colores cuando el usuario alterna entre Claro y Oscuro.
 */

@Immutable
data class VeloceExtendedColors(
    val recordAccent: Color,
    val telemetryCyan: Color,
    val glActiveEmerald: Color,
    val pauseAmber: Color,
    val cardBorder: Color,
    val elevatedSurface: Color,
    val subtleSurface: Color
)

private val DarkExtended = VeloceExtendedColors(
    recordAccent = Color(0xFFFF4D5A),
    telemetryCyan = Color(0xFF22D3EE),
    glActiveEmerald = Color(0xFF10B981),
    pauseAmber = Color(0xFFF59E0B),
    cardBorder = Color(0xFF262F45),
    elevatedSurface = Color(0xFF151B2B),
    subtleSurface = Color(0xFF1C2336)
)

private val LightExtended = VeloceExtendedColors(
    recordAccent = Color(0xFFE11D48),
    telemetryCyan = Color(0xFF0284C7),
    glActiveEmerald = Color(0xFF059669),
    pauseAmber = Color(0xFFD97706),
    cardBorder = Color(0xFFDCE3EE),
    elevatedSurface = Color(0xFFFFFFFF),
    subtleSurface = Color(0xFFEEF2F8)
)

val LocalVeloceColors = staticCompositionLocalOf { DarkExtended }

private val DarkPalette = darkColorScheme(
    primary = Color(0xFFFF4D5A),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF4B131C),
    onPrimaryContainer = Color(0xFFFFD9DC),
    secondary = Color(0xFF22D3EE),
    onSecondary = Color(0xFF032329),
    secondaryContainer = Color(0xFF113542),
    onSecondaryContainer = Color(0xFFCFFAFE),
    tertiary = Color(0xFF10B981),
    onTertiary = Color(0xFF022C22),
    background = Color(0xFF0B0E16),
    onBackground = Color(0xFFF3F6FC),
    surface = Color(0xFF121724),
    onSurface = Color(0xFFF3F6FC),
    surfaceVariant = Color(0xFF1B2234),
    onSurfaceVariant = Color(0xFF9BA7C0),
    outline = Color(0xFF2D3852),
    error = Color(0xFFFB7185),
    onError = Color(0xFF3F0612)
)

private val LightPalette = lightColorScheme(
    primary = Color(0xFFE11D48),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFE4E8),
    onPrimaryContainer = Color(0xFF6B0B21),
    secondary = Color(0xFF0284C7),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE0F2FE),
    onSecondaryContainer = Color(0xFF073B59),
    tertiary = Color(0xFF059669),
    onTertiary = Color(0xFFFFFFFF),
    background = Color(0xFFF4F6FA),
    onBackground = Color(0xFF0F172A),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFE9EEF7),
    onSurfaceVariant = Color(0xFF475569),
    outline = Color(0xFFCBD5E1),
    error = Color(0xFFDC2626),
    onError = Color(0xFFFFFFFF)
)

private val VeloceTypography = Typography(
    displaySmall = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 34.sp,
        lineHeight = 40.sp,
        letterSpacing = (-0.5).sp
    ),
    headlineMedium = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 30.sp
    ),
    titleLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 19.sp,
        lineHeight = 26.sp
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.4.sp
    )
)

@Composable
fun VeloceTheme(
    themePreference: ThemePreference,
    content: @Composable () -> Unit
) {
    val isDark = when (themePreference) {
        ThemePreference.DARK -> true
        ThemePreference.LIGHT -> false
        ThemePreference.SYSTEM -> isSystemInDarkTheme()
    }

    val targetScheme = if (isDark) DarkPalette else LightPalette
    val targetExt = if (isDark) DarkExtended else LightExtended

    val animatedScheme = animateColorScheme(targetScheme)
    val animatedExt = VeloceExtendedColors(
        recordAccent = animateColorAsState(targetExt.recordAccent, tween(320), label = "rec").value,
        telemetryCyan = animateColorAsState(targetExt.telemetryCyan, tween(320), label = "cyan").value,
        glActiveEmerald = animateColorAsState(targetExt.glActiveEmerald, tween(320), label = "gl").value,
        pauseAmber = animateColorAsState(targetExt.pauseAmber, tween(320), label = "amber").value,
        cardBorder = animateColorAsState(targetExt.cardBorder, tween(320), label = "border").value,
        elevatedSurface = animateColorAsState(targetExt.elevatedSurface, tween(320), label = "elev").value,
        subtleSurface = animateColorAsState(targetExt.subtleSurface, tween(320), label = "sub").value
    )

    CompositionLocalProvider(LocalVeloceColors provides animatedExt) {
        MaterialTheme(
            colorScheme = animatedScheme,
            typography = VeloceTypography,
            content = content
        )
    }
}

@Composable
private fun animateColorScheme(target: ColorScheme): ColorScheme {
    val spec = tween<Color>(durationMillis = 320)
    return target.copy(
        primary = animateColorAsState(target.primary, spec, label = "primary").value,
        background = animateColorAsState(target.background, spec, label = "bg").value,
        surface = animateColorAsState(target.surface, spec, label = "surface").value,
        surfaceVariant = animateColorAsState(target.surfaceVariant, spec, label = "sv").value,
        onBackground = animateColorAsState(target.onBackground, spec, label = "onBg").value,
        onSurface = animateColorAsState(target.onSurface, spec, label = "onSurf").value
    )
}
