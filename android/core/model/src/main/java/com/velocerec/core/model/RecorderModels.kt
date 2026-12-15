package com.velocerec.core.model

/**
 * Modelos de dominio inmutables de VeloceRec.
 *
 * Lógica contenida aquí:
 * - Resoluciones de captura soportadas (480p, 720p, 1080p, Nativa).
 * - Códecs hardware (H.264 AVC y H.265 HEVC), fuentes de audio y presets de calidad.
 * - Estado de la sesión de grabación y telemetría recibida en tiempo real desde Rust.
 * - Metadatos de archivos MP4 guardados en la galería local (MediaStore).
 */

enum class ResolutionPreset(
    val label: String,
    val shortLabel: String,
    val width: Int,
    val height: Int
) {
    SD_480P("480p Ligero", "480p", 480, 854),
    HD_720P("720p HD Fluido", "720p", 720, 1280),
    FHD_1080P("1080p Full HD", "1080p", 1080, 1920),
    QHD_1440P("1440p Ultra", "2K", 1440, 2560)
}

enum class VideoCodecOption(val code: Int, val displayName: String, val badge: String) {
    H264(0, "H.264 (AVC Universal)", "H.264"),
    HEVC(1, "H.265 (HEVC Alta Compresión)", "HEVC")
}

enum class AudioSourceOption(
    val code: Int,
    val displayName: String,
    val description: String
) {
    MUTED(0, "Sin audio", "Solo vídeo de pantalla sin pistas de sonido"),
    MICROPHONE(1, "Micrófono (AAudio)", "Captura de voz directa desde Rust AAudio"),
    INTERNAL(2, "Audio Interno (Android 10+)", "Sonido del sistema y juegos sin ruido externo"),
    BOTH(3, "Interno + Micrófono", "Mezcla simultánea en el mezclador nativo de Rust")
}

enum class ThemePreference(val displayName: String) {
    SYSTEM("Automático del sistema"),
    DARK("Oscuro Estudio"),
    LIGHT("Claro Editorial")
}

enum class RecorderStatus {
    IDLE,
    COUNTDOWN,
    AWAITING_PERMISSION,
    RECORDING,
    PAUSED,
    FINALIZING
}

data class RecorderConfig(
    val resolution: ResolutionPreset = ResolutionPreset.FHD_1080P,
    val fps: Int = 60,
    val videoBitrateMbps: Int = 12,
    val audioBitrateKbps: Int = 192,
    val audioSampleRate: Int = 48_000,
    val codec: VideoCodecOption = VideoCodecOption.H264,
    val audioSource: AudioSourceOption = AudioSourceOption.MICROPHONE,
    val countdownSeconds: Int = 3,
    val preferGlEs3: Boolean = true,
    val forceGlEs2Fallback: Boolean = false,
    val showFloatingControls: Boolean = true,
    val theme: ThemePreference = ThemePreference.DARK
)

data class EngineTelemetry(
    val status: RecorderStatus = RecorderStatus.IDLE,
    val elapsedMs: Long = 0L,
    val framesRendered: Long = 0L,
    val bytesWritten: Long = 0L,
    val currentFps: Float = 0f,
    val activeGlLabel: String = "OpenGL ES 3.0 (Listo)",
    val activeGlMajor: Int = 3,
    val activeCodecLabel: String = "H.264 AVC",
    val lastError: String? = null
)

data class RecordingItem(
    val id: Long,
    val displayName: String,
    val contentUri: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val dateAddedSec: Long
)
