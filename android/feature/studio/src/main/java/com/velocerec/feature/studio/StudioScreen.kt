package com.velocerec.feature.studio

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.velocerec.core.model.AudioSourceOption
import com.velocerec.core.model.EngineTelemetry
import com.velocerec.core.model.RecorderConfig
import com.velocerec.core.model.RecorderStatus
import com.velocerec.core.model.ResolutionPreset
import com.velocerec.core.ui.components.AnimatedRecordOrb
import com.velocerec.core.ui.components.EngineWaveformStrip
import com.velocerec.core.ui.components.StudioCard
import com.velocerec.core.ui.components.TelemetryBadge
import com.velocerec.core.ui.components.ThemeQuickToggle
import com.velocerec.core.ui.components.formatBytesHuman
import com.velocerec.core.ui.components.formatDurationMs
import com.velocerec.core.ui.theme.LocalVeloceColors

/**
 * Pantalla Estudio (:feature:studio).
 *
 * Lógica contenida aquí:
 * - Consola principal de grabación con temporizador en vivo, visualizador de onda,
 *   botón orbital animado y controles de pausa/reanudación.
 * - Tarjetas interactivas que abren popups modales (Resolución, FPS, Bitrate y Audio)
 *   para ajustar parámetros al instante sin sobrecargar una sola pantalla.
 * - Accesos directos claros hacia Biblioteca y Ajustes del Motor.
 */

private enum class QuickPopupType {
    NONE, RESOLUTION, FPS, AUDIO, BITRATE
}

@Composable
fun StudioScreen(
    config: RecorderConfig,
    telemetry: EngineTelemetry,
    countdownValue: Int,
    recordingsCount: Int,
    screenSize: Pair<Int, Int> = 1080 to 2400,
    onPrimaryRecordClick: () -> Unit,
    onPauseResumeClick: () -> Unit,
    onUpdateConfig: ((RecorderConfig) -> RecorderConfig) -> Unit,
    onToggleTheme: () -> Unit,
    onNavigateLibrary: () -> Unit,
    onNavigateSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val ext = LocalVeloceColors.current
    var activePopup by remember { mutableStateOf(QuickPopupType.NONE) }

    val isRecording = telemetry.status == RecorderStatus.RECORDING
    val isPaused = telemetry.status == RecorderStatus.PAUSED
    val isActiveSession = isRecording || isPaused

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Cabecera superior con marca, estado OpenGL y alternador Oscuro/Claro
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "VeloceRec Studio",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "Motor Rust + ${telemetry.activeGlLabel}",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (telemetry.activeGlMajor == 3) ext.glActiveEmerald else ext.pauseAmber
                )
            }
            ThemeQuickToggle(
                currentTheme = config.theme,
                onToggle = onToggleTheme
            )
        }

        // Consola principal de captura
        StudioCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = when {
                        isRecording -> ext.recordAccent.copy(alpha = 0.16f)
                        isPaused -> ext.pauseAmber.copy(alpha = 0.18f)
                        else -> ext.subtleSurface
                    }
                ) {
                    Text(
                        text = when (telemetry.status) {
                            RecorderStatus.IDLE -> "LISTO PARA CAPTURAR"
                            RecorderStatus.COUNTDOWN -> "INICIANDO EN $countdownValue..."
                            RecorderStatus.AWAITING_PERMISSION -> "RUST SOLICITANDO PERMISO..."
                            RecorderStatus.RECORDING -> "GRABANDO PANTALLA EN VIVO"
                            RecorderStatus.PAUSED -> "GRABACIÓN EN PAUSA"
                            RecorderStatus.FINALIZING -> "FINALIZANDO MP4..."
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = when {
                            isRecording -> ext.recordAccent
                            isPaused -> ext.pauseAmber
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text(
                    text = formatDurationMs(telemetry.elapsedMs),
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.ExtraBold
                )

                Spacer(modifier = Modifier.height(14.dp))

                EngineWaveformStrip(
                    active = isRecording,
                    paused = isPaused
                )

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    AnimatedRecordOrb(
                        status = telemetry.status,
                        countdownValue = countdownValue,
                        onPrimaryClick = onPrimaryRecordClick
                    )

                    AnimatedVisibility(
                        visible = isActiveSession,
                        enter = fadeIn() + scaleIn(),
                        exit = fadeOut() + scaleOut()
                    ) {
                        Row {
                            Spacer(modifier = Modifier.width(12.dp))
                            FilledTonalButton(
                                onClick = onPauseResumeClick,
                                shape = RoundedCornerShape(18.dp),
                                modifier = Modifier.height(54.dp)
                            ) {
                                Icon(
                                    imageVector = if (isPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                    contentDescription = if (isPaused) "Reanudar" else "Pausar"
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(if (isPaused) "Reanudar" else "Pausar")
                            }
                        }
                    }
                }

                if (telemetry.lastError != null) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = telemetry.lastError ?: "",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }

        // Telemetría en tiempo real desde Rust
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            TelemetryBadge(
                icon = Icons.Rounded.Speed,
                label = "FPS",
                value = if (isActiveSession) String.format("%.1f", telemetry.currentFps) else "${config.fps}",
                accent = ext.telemetryCyan,
                modifier = Modifier.weight(1f)
            )
            TelemetryBadge(
                icon = Icons.Rounded.Layers,
                label = "OpenGL",
                value = if (telemetry.activeGlMajor == 3) "ES 3.0" else "ES 2.0",
                accent = ext.glActiveEmerald,
                modifier = Modifier.weight(1f)
            )
            TelemetryBadge(
                icon = Icons.Rounded.Memory,
                label = "Archivo",
                value = formatBytesHuman(telemetry.bytesWritten),
                accent = ext.pauseAmber,
                modifier = Modifier.weight(1f)
            )
        }

        // Tarjetas de ajuste rápido (abren popups individuales)
        Text(
            text = "Ajustes rápidos de captura",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val (resolvedW, resolvedH) = config.resolution.resolveForScreen(
                screenSize.first,
                screenSize.second
            )
            QuickTileCard(
                icon = Icons.Rounded.AspectRatio,
                title = "Resolución",
                value = config.resolution.shortLabel,
                subtitle = "${resolvedW}x${resolvedH}",
                accent = ext.telemetryCyan,
                enabled = !isActiveSession,
                onClick = { activePopup = QuickPopupType.RESOLUTION },
                modifier = Modifier.weight(1f)
            )
            QuickTileCard(
                icon = Icons.Rounded.Speed,
                title = "Fluidez",
                value = "${config.fps} FPS",
                subtitle = config.codec.badge,
                accent = ext.glActiveEmerald,
                enabled = !isActiveSession,
                onClick = { activePopup = QuickPopupType.FPS },
                modifier = Modifier.weight(1f)
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            QuickTileCard(
                icon = Icons.Rounded.Mic,
                title = "Audio",
                value = when (config.audioSource) {
                    AudioSourceOption.MUTED -> "Mudo"
                    AudioSourceOption.MICROPHONE -> "Micrófono"
                    AudioSourceOption.INTERNAL -> "Interno"
                    AudioSourceOption.BOTH -> "Mixto"
                },
                subtitle = "${config.audioBitrateKbps} kbps",
                accent = ext.recordAccent,
                enabled = !isActiveSession,
                onClick = { activePopup = QuickPopupType.AUDIO },
                modifier = Modifier.weight(1f)
            )
            QuickTileCard(
                icon = Icons.Rounded.GraphicEq,
                title = "Bitrate",
                value = "${config.videoBitrateMbps} Mbps",
                subtitle = if (config.preferGlEs3 && !config.forceGlEs2Fallback) "GLES 3.0" else "GLES 2.0",
                accent = ext.pauseAmber,
                enabled = !isActiveSession,
                onClick = { activePopup = QuickPopupType.BITRATE },
                modifier = Modifier.weight(1f)
            )
        }

        // Botones explícitos de navegación a otras pantallas
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            FilledTonalButton(
                onClick = onNavigateLibrary,
                modifier = Modifier
                    .weight(1f)
                    .height(52.dp),
                shape = RoundedCornerShape(16.dp)
            ) {
                Icon(Icons.Rounded.VideoLibrary, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Videos ($recordingsCount)")
            }

            Button(
                onClick = onNavigateSettings,
                modifier = Modifier
                    .weight(1f)
                    .height(52.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.secondary,
                    contentColor = MaterialTheme.colorScheme.onSecondary
                )
            ) {
                Icon(Icons.Rounded.Tune, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Motor y Calidad")
            }
        }
    }

    // Popups modales para ajustes rápidos
    when (activePopup) {
        QuickPopupType.RESOLUTION -> {
            AlertDialog(
                onDismissRequest = { activePopup = QuickPopupType.NONE },
                title = { Text("Elegir resolución") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        ResolutionPreset.entries.forEach { preset ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable {
                                        onUpdateConfig { it.copy(resolution = preset) }
                                        activePopup = QuickPopupType.NONE
                                    }
                                    .padding(vertical = 8.dp, horizontal = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = config.resolution == preset,
                                    onClick = {
                                        onUpdateConfig { it.copy(resolution = preset) }
                                        activePopup = QuickPopupType.NONE
                                    }
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column {
                                    val (pw, ph) = preset.resolveForScreen(
                                        screenSize.first,
                                        screenSize.second
                                    )
                                    Text(preset.label, style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        "$pw x $ph",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { activePopup = QuickPopupType.NONE }) {
                        Text("Cerrar")
                    }
                }
            )
        }

        QuickPopupType.FPS -> {
            val fpsOptions = listOf(24, 30, 60, 90, 120)
            AlertDialog(
                onDismissRequest = { activePopup = QuickPopupType.NONE },
                title = { Text("Cuadros por segundo (FPS)") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        fpsOptions.forEach { fps ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable {
                                        onUpdateConfig { it.copy(fps = fps) }
                                        activePopup = QuickPopupType.NONE
                                    }
                                    .padding(vertical = 8.dp, horizontal = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = config.fps == fps,
                                    onClick = {
                                        onUpdateConfig { it.copy(fps = fps) }
                                        activePopup = QuickPopupType.NONE
                                    }
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("$fps FPS", style = MaterialTheme.typography.titleMedium)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { activePopup = QuickPopupType.NONE }) {
                        Text("Cerrar")
                    }
                }
            )
        }

        QuickPopupType.AUDIO -> {
            val supportsInternal = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            AlertDialog(
                onDismissRequest = { activePopup = QuickPopupType.NONE },
                title = { Text("Fuente de audio") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        AudioSourceOption.entries.forEach { src ->
                            val isSupported = supportsInternal ||
                                (src != AudioSourceOption.INTERNAL && src != AudioSourceOption.BOTH)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(enabled = isSupported) {
                                        onUpdateConfig { it.copy(audioSource = src) }
                                        activePopup = QuickPopupType.NONE
                                    }
                                    .padding(vertical = 8.dp, horizontal = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = config.audioSource == src,
                                    enabled = isSupported,
                                    onClick = {
                                        if (isSupported) {
                                            onUpdateConfig { it.copy(audioSource = src) }
                                            activePopup = QuickPopupType.NONE
                                        }
                                    }
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column {
                                    Text(
                                        text = src.displayName,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = if (isSupported) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                        }
                                    )
                                    Text(
                                        text = if (isSupported) {
                                            src.description
                                        } else {
                                            "Requiere Android 10 (API 29) o superior"
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { activePopup = QuickPopupType.NONE }) {
                        Text("Cerrar")
                    }
                }
            )
        }

        QuickPopupType.BITRATE -> {
            var tempBitrate by remember(config.videoBitrateMbps) {
                mutableIntStateOf(config.videoBitrateMbps)
            }
            AlertDialog(
                onDismissRequest = { activePopup = QuickPopupType.NONE },
                title = { Text("Bitrate de vídeo: $tempBitrate Mbps") },
                text = {
                    Column {
                        Text(
                            "Mayor bitrate ofrece nitidez superior en juegos y animaciones rápidas.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Slider(
                            value = tempBitrate.toFloat(),
                            onValueChange = { tempBitrate = it.toInt() },
                            valueRange = 2f..40f,
                            steps = 37
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            onUpdateConfig { it.copy(videoBitrateMbps = tempBitrate) }
                            activePopup = QuickPopupType.NONE
                        }
                    ) {
                        Text("Aplicar")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { activePopup = QuickPopupType.NONE }) {
                        Text("Cancelar")
                    }
                }
            )
        }

        QuickPopupType.NONE -> Unit
    }
}

@Composable
private fun QuickTileCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    value: String,
    subtitle: String,
    accent: androidx.compose.ui.graphics.Color,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    StudioCard(
        modifier = modifier,
        onClick = if (enabled) onClick else null
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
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
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
