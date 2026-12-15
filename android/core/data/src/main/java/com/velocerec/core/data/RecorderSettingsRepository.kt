package com.velocerec.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.velocerec.core.model.AudioSourceOption
import com.velocerec.core.model.RecorderConfig
import com.velocerec.core.model.ResolutionPreset
import com.velocerec.core.model.ThemePreference
import com.velocerec.core.model.VideoCodecOption
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Repositorio reactivo de ajustes del grabador respaldado por Jetpack DataStore.
 *
 * Lógica contenida aquí:
 * - Persiste resolución, FPS, bitrate de vídeo/audio, tasa de muestreo, códec (H.264/HEVC),
 *   fuente de audio, cuenta regresiva, preferencia OpenGL ES 3.0 / fallback 2.0 y tema Claro/Oscuro.
 * - Todas las operaciones de lectura/escritura son asíncronas mediante Coroutines y Flow
 *   para no bloquear jamás el hilo principal (UI thread).
 */

private val Context.recorderDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "velocerec_settings"
)

class RecorderSettingsRepository(private val context: Context) {

    private object Keys {
        val RESOLUTION = stringPreferencesKey("resolution")
        val FPS = intPreferencesKey("fps")
        val VIDEO_BITRATE_MBPS = intPreferencesKey("video_bitrate_mbps")
        val AUDIO_BITRATE_KBPS = intPreferencesKey("audio_bitrate_kbps")
        val SAMPLE_RATE = intPreferencesKey("sample_rate")
        val CODEC = stringPreferencesKey("codec")
        val AUDIO_SOURCE = stringPreferencesKey("audio_source")
        val COUNTDOWN_SEC = intPreferencesKey("countdown_sec")
        val PREFER_GLES3 = booleanPreferencesKey("prefer_gles3")
        val FORCE_GLES2 = booleanPreferencesKey("force_gles2")
        val FLOATING_CONTROLS = booleanPreferencesKey("floating_controls")
        val THEME = stringPreferencesKey("theme")
    }

    val configFlow: Flow<RecorderConfig> = context.recorderDataStore.data.map { prefs ->
        RecorderConfig(
            resolution = prefs[Keys.RESOLUTION]
                ?.let { runCatching { ResolutionPreset.valueOf(it) }.getOrNull() }
                ?: ResolutionPreset.FHD_1080P,
            fps = prefs[Keys.FPS] ?: 60,
            videoBitrateMbps = prefs[Keys.VIDEO_BITRATE_MBPS] ?: 12,
            audioBitrateKbps = prefs[Keys.AUDIO_BITRATE_KBPS] ?: 192,
            audioSampleRate = prefs[Keys.SAMPLE_RATE] ?: 48_000,
            codec = prefs[Keys.CODEC]
                ?.let { runCatching { VideoCodecOption.valueOf(it) }.getOrNull() }
                ?: VideoCodecOption.H264,
            audioSource = prefs[Keys.AUDIO_SOURCE]
                ?.let { runCatching { AudioSourceOption.valueOf(it) }.getOrNull() }
                ?: AudioSourceOption.MICROPHONE,
            countdownSeconds = prefs[Keys.COUNTDOWN_SEC] ?: 3,
            preferGlEs3 = prefs[Keys.PREFER_GLES3] ?: true,
            forceGlEs2Fallback = prefs[Keys.FORCE_GLES2] ?: false,
            showFloatingControls = prefs[Keys.FLOATING_CONTROLS] ?: true,
            theme = prefs[Keys.THEME]
                ?.let { runCatching { ThemePreference.valueOf(it) }.getOrNull() }
                ?: ThemePreference.DARK
        )
    }

    suspend fun updateConfig(transform: (RecorderConfig) -> RecorderConfig) {
        context.recorderDataStore.edit { prefs ->
            val current = RecorderConfig(
                resolution = prefs[Keys.RESOLUTION]
                    ?.let { runCatching { ResolutionPreset.valueOf(it) }.getOrNull() }
                    ?: ResolutionPreset.FHD_1080P,
                fps = prefs[Keys.FPS] ?: 60,
                videoBitrateMbps = prefs[Keys.VIDEO_BITRATE_MBPS] ?: 12,
                audioBitrateKbps = prefs[Keys.AUDIO_BITRATE_KBPS] ?: 192,
                audioSampleRate = prefs[Keys.SAMPLE_RATE] ?: 48_000,
                codec = prefs[Keys.CODEC]
                    ?.let { runCatching { VideoCodecOption.valueOf(it) }.getOrNull() }
                    ?: VideoCodecOption.H264,
                audioSource = prefs[Keys.AUDIO_SOURCE]
                    ?.let { runCatching { AudioSourceOption.valueOf(it) }.getOrNull() }
                    ?: AudioSourceOption.MICROPHONE,
                countdownSeconds = prefs[Keys.COUNTDOWN_SEC] ?: 3,
                preferGlEs3 = prefs[Keys.PREFER_GLES3] ?: true,
                forceGlEs2Fallback = prefs[Keys.FORCE_GLES2] ?: false,
                showFloatingControls = prefs[Keys.FLOATING_CONTROLS] ?: true,
                theme = prefs[Keys.THEME]
                    ?.let { runCatching { ThemePreference.valueOf(it) }.getOrNull() }
                    ?: ThemePreference.DARK
            )
            val next = transform(current)
            prefs[Keys.RESOLUTION] = next.resolution.name
            prefs[Keys.FPS] = next.fps
            prefs[Keys.VIDEO_BITRATE_MBPS] = next.videoBitrateMbps
            prefs[Keys.AUDIO_BITRATE_KBPS] = next.audioBitrateKbps
            prefs[Keys.SAMPLE_RATE] = next.audioSampleRate
            prefs[Keys.CODEC] = next.codec.name
            prefs[Keys.AUDIO_SOURCE] = next.audioSource.name
            prefs[Keys.COUNTDOWN_SEC] = next.countdownSeconds
            prefs[Keys.PREFER_GLES3] = next.preferGlEs3
            prefs[Keys.FORCE_GLES2] = next.forceGlEs2Fallback
            prefs[Keys.FLOATING_CONTROLS] = next.showFloatingControls
            prefs[Keys.THEME] = next.theme.name
        }
    }
}
