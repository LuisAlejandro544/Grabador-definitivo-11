package com.velocerec.feature.settings

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.velocerec.core.model.AudioSourceOption
import com.velocerec.core.model.RecorderConfig
import com.velocerec.core.model.ResolutionPreset
import com.velocerec.core.model.ThemePreference
import com.velocerec.core.model.VideoCodecOption
import com.velocerec.core.ui.components.StudioCard
import com.velocerec.core.ui.components.ThemeQuickToggle
import com.velocerec.core.ui.theme.LocalVeloceColors

/**
 * Pantalla Ajustes del Motor (:feature:settings).
 *
 * Lógica contenida aquí:
 * - Organiza las opciones técnicas en secciones modulares:
 *   1. Vídeo y Codificación (Resolución, FPS, Bitrate, Códec H.264/HEVC).
 *   2. Audio Nativo AAudio (Fuente, Sample Rate, Bitrate AAC).
 *   3. Pipeline Gráfico OpenGL ES (Priorizar ES 3.0 y prueba de fallback a ES 2.0).
 *   4. Interfaz y Apariencia (Cuenta regresiva, burbuja flotante y tema Oscuro/Claro/Sistema).
 */

private enum class SettingsPopup {
    NONE, RESOLUTION, FPS, CODEC, AUDIO_SOURCE, AUDIO_BITRATE, SAMPLE_RATE, COUNTDOWN, THEME
}

@Composable
fun SettingsScreen(
    config: RecorderConfig,
    isRecordingActive: Boolean,
    screenSize: Pair<Int, Int> = 1080 to 2400,
    onUpdateConfig: ((RecorderConfig) -> RecorderConfig) -> Unit,
    onToggleTheme: () -> Unit,
    modifier: Modifier = Modifier
) {
    val ext = LocalVeloceColors.current
    var popup by remember { mutableStateOf(SettingsPopup.NONE) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Motor y Calidad",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = if (isRecordingActive) {
                        "Bloqueado durante grabación activa"
                    } else {
                        "Configuración del encoder Rust & OpenGL ES"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isRecordingActive) ext.pauseAmber else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            ThemeQuickToggle(
                currentTheme = config.theme,
                onToggle = onToggleTheme
            )
        }

        // Sección 1: Vídeo
        SectionTitle(icon = Icons.Rounded.Videocam, title = "Vídeo y Codificación Hardware")
        StudioCard {
            Column(modifier = Modifier.padding(vertical = 6.dp)) {
                val (resolvedW, resolvedH) = config.resolution.resolveForScreen(
                    screenSize.first,
                    screenSize.second
                )
                SettingChoiceRow(
                    title = "Resolución de captura",
                    value = "${config.resolution.label} (${resolvedW}x${resolvedH})",
                    enabled = !isRecordingActive,
                    onClick = { popup = SettingsPopup.RESOLUTION }
                )
                HorizontalDivider(color = ext.cardBorder)
                SettingChoiceRow(
                    title = "Cuadros por segundo",
                    value = "${config.fps} FPS",
                    enabled = !isRecordingActive,
                    onClick = { popup = SettingsPopup.FPS }
                )
                HorizontalDivider(color = ext.cardBorder)
                SettingChoiceRow(
                    title = "Códec de vídeo",
                    value = config.codec.displayName,
                    enabled = !isRecordingActive,
                    onClick = { popup = SettingsPopup.CODEC }
                )
                HorizontalDivider(color = ext.cardBorder)
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Bitrate de vídeo", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "${config.videoBitrateMbps} Mbps",
                            style = MaterialTheme.typography.titleMedium,
                            color = ext.telemetryCyan
                        )
                    }
                    Slider(
                        value = config.videoBitrateMbps.toFloat(),
                        onValueChange = { v ->
                            onUpdateConfig { it.copy(videoBitrateMbps = v.toInt()) }
                        },
                        enabled = !isRecordingActive,
                        valueRange = 2f..40f,
                        steps = 37
                    )
                }
            }
        }

        // Sección 2: Audio
        SectionTitle(icon = Icons.Rounded.Mic, title = "Audio Nativo (AAudio + AAC)")
        StudioCard {
            Column(modifier = Modifier.padding(vertical = 6.dp)) {
                SettingChoiceRow(
                    title = "Fuente de audio",
                    value = config.audioSource.displayName,
                    enabled = !isRecordingActive,
                    onClick = { popup = SettingsPopup.AUDIO_SOURCE }
                )
                HorizontalDivider(color = ext.cardBorder)
                SettingChoiceRow(
                    title = "Bitrate AAC",
                    value = "${config.audioBitrateKbps} kbps",
                    enabled = !isRecordingActive,
                    onClick = { popup = SettingsPopup.AUDIO_BITRATE }
                )
                HorizontalDivider(color = ext.cardBorder)
                SettingChoiceRow(
                    title = "Frecuencia de muestreo",
                    value = "${config.audioSampleRate / 1000.0} kHz",
                    enabled = !isRecordingActive,
                    onClick = { popup = SettingsPopup.SAMPLE_RATE }
                )
            }
        }

        // Sección 3: OpenGL ES 3.0 con fallback a 2.0
        SectionTitle(icon = Icons.Rounded.Layers, title = "Renderizador OpenGL ES en Rust")
        StudioCard {
            Column(modifier = Modifier.padding(vertical = 6.dp)) {
                SettingSwitchRow(
                    title = "Priorizar OpenGL ES 3.0",
                    subtitle = "Usa shaders GLSL 300 es y VAO; si falla en el dispositivo cae a ES 2.0 automáticamente.",
                    checked = config.preferGlEs3,
                    enabled = !isRecordingActive,
                    onCheckedChange = { checked ->
                        onUpdateConfig {
                            it.copy(
                                preferGlEs3 = checked,
                                forceGlEs2Fallback = if (!checked) it.forceGlEs2Fallback else false
                            )
                        }
                    }
                )
                HorizontalDivider(color = ext.cardBorder)
                SettingSwitchRow(
                    title = "Forzar modo Fallback OpenGL ES 2.0",
                    subtitle = "Útil para validar compatibilidad GLSL 100 en teléfonos antiguos.",
                    checked = config.forceGlEs2Fallback,
                    enabled = !isRecordingActive,
                    onCheckedChange = { checked ->
                        onUpdateConfig { it.copy(forceGlEs2Fallback = checked) }
                    }
                )
            }
        }

        // Sección 4: Comportamiento y Apariencia
        SectionTitle(icon = Icons.Rounded.Palette, title = "Controles y Apariencia")
        StudioCard {
            Column(modifier = Modifier.padding(vertical = 6.dp)) {
                SettingChoiceRow(
                    title = "Cuenta regresiva inicial",
                    value = if (config.countdownSeconds == 0) "Sin espera" else "${config.countdownSeconds} segundos",
                    enabled = !isRecordingActive,
                    onClick = { popup = SettingsPopup.COUNTDOWN }
                )
                HorizontalDivider(color = ext.cardBorder)
                SettingSwitchRow(
                    title = "Controles flotantes en pantalla",
                    subtitle = "Muestra una burbuja compacta de Pausa/Stop al grabar otras apps.",
                    checked = config.showFloatingControls,
                    enabled = true,
                    onCheckedChange = { checked ->
                        onUpdateConfig { it.copy(showFloatingControls = checked) }
                    }
                )
                HorizontalDivider(color = ext.cardBorder)
                SettingChoiceRow(
                    title = "Tema visual",
                    value = config.theme.displayName,
                    enabled = true,
                    onClick = { popup = SettingsPopup.THEME }
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
    }

    // Popups de selección limpia
    when (popup) {
        SettingsPopup.RESOLUTION -> OptionListDialog(
            title = "Resolución de vídeo",
            options = ResolutionPreset.entries,
            selected = config.resolution,
            labelOf = { preset ->
                val (pw, ph) = preset.resolveForScreen(screenSize.first, screenSize.second)
                "${preset.label} (${pw}x${ph})"
            },
            onSelect = { chosen ->
                onUpdateConfig { it.copy(resolution = chosen) }
                popup = SettingsPopup.NONE
            },
            onDismiss = { popup = SettingsPopup.NONE }
        )

        SettingsPopup.FPS -> OptionListDialog(
            title = "Tasa de cuadros (FPS)",
            options = listOf(24, 30, 60, 90, 120),
            selected = config.fps,
            labelOf = { "$it FPS" },
            onSelect = { chosen ->
                onUpdateConfig { it.copy(fps = chosen) }
                popup = SettingsPopup.NONE
            },
            onDismiss = { popup = SettingsPopup.NONE }
        )

        SettingsPopup.CODEC -> OptionListDialog(
            title = "Códec hardware",
            options = VideoCodecOption.entries,
            selected = config.codec,
            labelOf = { it.displayName },
            onSelect = { chosen ->
                onUpdateConfig { it.copy(codec = chosen) }
                popup = SettingsPopup.NONE
            },
            onDismiss = { popup = SettingsPopup.NONE }
        )

        SettingsPopup.AUDIO_SOURCE -> {
            val supportsInternal = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            AlertDialog(
                onDismissRequest = { popup = SettingsPopup.NONE },
                title = { Text("Fuente de audio") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        AudioSourceOption.entries.forEach { option ->
                            val isSupported = supportsInternal ||
                                (option != AudioSourceOption.INTERNAL && option != AudioSourceOption.BOTH)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(enabled = isSupported) {
                                        onUpdateConfig { it.copy(audioSource = option) }
                                        popup = SettingsPopup.NONE
                                    }
                                    .padding(vertical = 8.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = option == config.audioSource,
                                    enabled = isSupported,
                                    onClick = {
                                        if (isSupported) {
                                            onUpdateConfig { it.copy(audioSource = option) }
                                            popup = SettingsPopup.NONE
                                        }
                                    }
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column {
                                    Text(
                                        text = option.displayName,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = if (isSupported) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                        }
                                    )
                                    Text(
                                        text = if (isSupported) {
                                            option.description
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
                    TextButton(onClick = { popup = SettingsPopup.NONE }) {
                        Text("Cerrar")
                    }
                }
            )
        }

        SettingsPopup.AUDIO_BITRATE -> OptionListDialog(
            title = "Calidad de audio AAC",
            options = listOf(96, 128, 192, 256, 320),
            selected = config.audioBitrateKbps,
            labelOf = { "$it kbps" },
            onSelect = { chosen ->
                onUpdateConfig { it.copy(audioBitrateKbps = chosen) }
                popup = SettingsPopup.NONE
            },
            onDismiss = { popup = SettingsPopup.NONE }
        )

        SettingsPopup.SAMPLE_RATE -> OptionListDialog(
            title = "Frecuencia de muestreo",
            options = listOf(44_100, 48_000),
            selected = config.audioSampleRate,
            labelOf = { "${it / 1000.0} kHz" },
            onSelect = { chosen ->
                onUpdateConfig { it.copy(audioSampleRate = chosen) }
                popup = SettingsPopup.NONE
            },
            onDismiss = { popup = SettingsPopup.NONE }
        )

        SettingsPopup.COUNTDOWN -> OptionListDialog(
            title = "Cuenta regresiva",
            options = listOf(0, 3, 5, 10),
            selected = config.countdownSeconds,
            labelOf = { if (it == 0) "Inmediato (0 s)" else "$it segundos" },
            onSelect = { chosen ->
                onUpdateConfig { it.copy(countdownSeconds = chosen) }
                popup = SettingsPopup.NONE
            },
            onDismiss = { popup = SettingsPopup.NONE }
        )

        SettingsPopup.THEME -> OptionListDialog(
            title = "Tema de la aplicación",
            options = ThemePreference.entries,
            selected = config.theme,
            labelOf = { it.displayName },
            onSelect = { chosen ->
                onUpdateConfig { it.copy(theme = chosen) }
                popup = SettingsPopup.NONE
            },
            onDismiss = { popup = SettingsPopup.NONE }
        )

        SettingsPopup.NONE -> Unit
    }
}

@Composable
private fun SectionTitle(icon: ImageVector, title: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.secondary
        )
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground
        )
    }
}

@Composable
private fun SettingChoiceRow(
    title: String,
    value: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled
        )
    }
}

@Composable
private fun <T> OptionListDialog(
    title: String,
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                options.forEach { option ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onSelect(option) }
                            .padding(vertical = 8.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = option == selected,
                            onClick = { onSelect(option) }
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(labelOf(option), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Cerrar")
            }
        }
    )
}
