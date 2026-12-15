package com.velocerec.core.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.velocerec.core.model.RecorderStatus
import com.velocerec.core.model.ThemePreference
import com.velocerec.core.ui.theme.LocalVeloceColors
import kotlin.math.sin

/**
 * Componentes visuales reutilizables y animados de VeloceRec.
 *
 * Lógica contenida aquí:
 * - `StudioCard`: tarjeta elevada con borde definido para evitar minimalismo vacío.
 * - `AnimatedRecordOrb`: botón central táctil con ondas expansivas y transformación suave
 *   entre estado listo (círculo), pausa (ámbar) y grabando (cuadrado redondeado).
 * - `EngineWaveformStrip`: visualizador animado en Canvas que representa actividad de captura.
 * - `ThemeQuickToggle`: botón superior animado para alternar Claro / Oscuro en cualquier pantalla.
 */

@Composable
fun StudioCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val ext = LocalVeloceColors.current
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
                    Modifier
                        .clip(RoundedCornerShape(22.dp))
                        .clickable(onClick = onClick)
                } else {
                    Modifier
                }
            ),
        shape = RoundedCornerShape(22.dp),
        color = ext.elevatedSurface,
        border = BorderStroke(1.dp, ext.cardBorder),
        tonalElevation = 2.dp
    ) {
        content()
    }
}

@Composable
fun ThemeQuickToggle(
    currentTheme: ThemePreference,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val ext = LocalVeloceColors.current
    val isDark = currentTheme == ThemePreference.DARK
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = ext.subtleSurface,
        border = BorderStroke(1.dp, ext.cardBorder)
    ) {
        IconButton(onClick = onToggle) {
            Icon(
                imageVector = if (isDark) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                contentDescription = "Alternar tema claro u oscuro",
                tint = if (isDark) ext.pauseAmber else ext.telemetryCyan
            )
        }
    }
}

@Composable
fun AnimatedRecordOrb(
    status: RecorderStatus,
    countdownValue: Int,
    onPrimaryClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val ext = LocalVeloceColors.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()

    val isRecording = status == RecorderStatus.RECORDING
    val isPaused = status == RecorderStatus.PAUSED
    val isCountdown = status == RecorderStatus.COUNTDOWN

    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "orbPress"
    )

    val infinite = rememberInfiniteTransition(label = "orbPulse")
    val pulse by infinite.animateFloat(
        initialValue = 1f,
        targetValue = 1.28f,
        animationSpec = infiniteRepeatable(
            animation = tween(1250, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulseScale"
    )
    val pulseAlpha by infinite.animateFloat(
        initialValue = 0.45f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = tween(1250, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulseAlpha"
    )

    val innerCorner by animateDpAsState(
        targetValue = if (isRecording || isPaused) 14.dp else 36.dp,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "innerCorner"
    )
    val innerSize by animateDpAsState(
        targetValue = if (isRecording || isPaused) 38.dp else 72.dp,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "innerSize"
    )
    val coreColor by animateColorAsState(
        targetValue = when {
            isPaused -> ext.pauseAmber
            isCountdown -> ext.telemetryCyan
            else -> ext.recordAccent
        },
        animationSpec = tween(300),
        label = "coreColor"
    )

    Box(
        modifier = modifier.size(164.dp),
        contentAlignment = Alignment.Center
    ) {
        if (isRecording || isCountdown) {
            Box(
                modifier = Modifier
                    .size(124.dp)
                    .scale(pulse)
                    .clip(CircleShape)
                    .background(coreColor.copy(alpha = pulseAlpha))
            )
        }

        // Anillo exterior metálico / estudio
        Surface(
            modifier = Modifier
                .size(126.dp)
                .scale(pressScale)
                .clip(CircleShape)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onPrimaryClick
                ),
            shape = CircleShape,
            color = ext.subtleSurface,
            border = BorderStroke(3.dp, coreColor.copy(alpha = 0.85f)),
            shadowElevation = 10.dp
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (isCountdown) {
                    Text(
                        text = countdownValue.toString(),
                        style = MaterialTheme.typography.displaySmall,
                        color = coreColor,
                        fontWeight = FontWeight.ExtraBold
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(innerSize)
                            .clip(RoundedCornerShape(innerCorner))
                            .background(
                                Brush.linearGradient(
                                    colors = listOf(coreColor, coreColor.copy(alpha = 0.78f))
                                )
                            )
                    )
                }
            }
        }
    }
}

@Composable
fun EngineWaveformStrip(
    active: Boolean,
    paused: Boolean,
    modifier: Modifier = Modifier
) {
    val ext = LocalVeloceColors.current
    val infinite = rememberInfiniteTransition(label = "wave")
    val phase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (Math.PI * 2.0).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(1400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "wavePhase"
    )

    val barColor = when {
        paused -> ext.pauseAmber
        active -> ext.telemetryCyan
        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(34.dp)
    ) {
        val bars = 28
        val spacing = size.width / bars
        val barWidth = spacing * 0.48f
        val midY = size.height / 2f

        for (i in 0 until bars) {
            val amplitude = if (active && !paused) {
                0.28f + 0.65f * ((sin(phase + i * 0.55f) + 1f) * 0.5f)
            } else if (paused) {
                0.25f
            } else {
                0.15f + 0.12f * ((sin(i * 0.7f) + 1f) * 0.5f)
            }
            val barH = size.height * amplitude
            val x = i * spacing + (spacing - barWidth) / 2f
            drawRoundRect(
                color = barColor,
                topLeft = Offset(x, midY - barH / 2f),
                size = Size(barWidth, barH),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
            )
        }
    }
}

@Composable
fun TelemetryBadge(
    icon: ImageVector,
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    val ext = LocalVeloceColors.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = ext.subtleSurface,
        border = BorderStroke(1.dp, ext.cardBorder)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(accent.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(18.dp)
                )
            }
            Column {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.width(2.dp))
                Text(
                    text = value,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

fun formatDurationMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val hours = totalSec / 3600L
    val mins = (totalSec % 3600L) / 60L
    val secs = totalSec % 60L
    return if (hours > 0) {
        String.format("%02d:%02d:%02d", hours, mins, secs)
    } else {
        String.format("%02d:%02d", mins, secs)
    }
}

fun formatBytesHuman(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format("%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format("%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format("%.2f GB", gb)
}
