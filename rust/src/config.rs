//! Módulo de configuración, validación de parámetros y métricas del grabador.
//!
//! Lógica contenida aquí:
//! - Estructuras inmutables de configuración de vídeo, audio y perfil OpenGL ES.
//! - Validación y alineación de resoluciones (múltiplos de 16 requeridos por encoders H.264/HEVC).
//! - Normalización de tasas de bits (bitrate) y cuadros por segundo (FPS).
//! - Tests unitarios ejecutables en host con `cargo test`.

use thiserror::Error;

/// Errores estructurados del motor nativo de grabación.
#[derive(Debug, Error)]
pub enum RecorderError {
    #[error("Configuración inválida: {0}")]
    InvalidConfig(String),
    #[error("Fallo al inicializar EGL/OpenGL ES: {0}")]
    GraphicsInit(String),
    #[error("Fallo en el codificador hardware AMediaCodec: {0}")]
    CodecError(String),
    #[error("Fallo en el multiplexor MP4 AMediaMuxer: {0}")]
    MuxerError(String),
    #[error("Fallo en captura de audio AAudio: {0}")]
    AudioError(String),
    #[error("Error de puente JNI con Kotlin: {0}")]
    JniError(String),
    #[error("El motor ya está grabando actualmente")]
    AlreadyRecording,
}

/// Códec de vídeo soportado por el codificador hardware.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VideoCodec {
    H264,
    Hevc,
}

impl VideoCodec {
    pub fn from_code(code: i32) -> Self {
        match code {
            1 => Self::Hevc,
            _ => Self::H264,
        }
    }

    pub fn mime_type(self) -> &'static str {
        match self {
            Self::H264 => "video/avc",
            Self::Hevc => "video/hevc",
        }
    }
}

/// Fuente de audio seleccionada por el usuario.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AudioSourceMode {
    Muted = 0,
    Microphone = 1,
    Internal = 2,
    MicrophoneAndInternal = 3,
}

impl AudioSourceMode {
    pub fn from_code(code: i32) -> Self {
        match code {
            1 => Self::Microphone,
            2 => Self::Internal,
            3 => Self::MicrophoneAndInternal,
            _ => Self::Muted,
        }
    }

    pub fn uses_microphone(self) -> bool {
        matches!(self, Self::Microphone | Self::MicrophoneAndInternal)
    }

    pub fn uses_internal(self) -> bool {
        matches!(self, Self::Internal | Self::MicrophoneAndInternal)
    }

    pub fn is_enabled(self) -> bool {
        self != Self::Muted
    }
}

/// Versión de OpenGL ES activa tras la negociación EGL con el dispositivo.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ActiveGlVersion {
    Es30,
    Es20Fallback,
}

impl ActiveGlVersion {
    pub fn label(self) -> &'static str {
        match self {
            Self::Es30 => "OpenGL ES 3.0",
            Self::Es20Fallback => "OpenGL ES 2.0 (Fallback)",
        }
    }

    pub fn major_version(self) -> i32 {
        match self {
            Self::Es30 => 3,
            Self::Es20Fallback => 2,
        }
    }
}

/// Configuración completa validada para iniciar una sesión de grabación.
#[derive(Debug, Clone)]
pub struct RecordingConfig {
    pub width: i32,
    pub height: i32,
    pub fps: i32,
    pub video_bitrate: i32,
    pub audio_bitrate: i32,
    pub audio_sample_rate: i32,
    pub codec: VideoCodec,
    pub audio_mode: AudioSourceMode,
    pub prefer_gles3: bool,
    pub force_gles2_fallback: bool,
}

impl RecordingConfig {
    /// Construye y valida la configuración, alineando dimensiones a múltiplos pares (`align_to_2`)
    /// para conservar exactamente la resolución nativa de pantalla sin bandas negras.
    #[allow(clippy::too_many_arguments)]
    pub fn validated(
        raw_width: i32,
        raw_height: i32,
        raw_fps: i32,
        raw_video_bitrate: i32,
        raw_audio_bitrate: i32,
        raw_sample_rate: i32,
        codec_code: i32,
        audio_code: i32,
        prefer_gles3: bool,
        force_gles2_fallback: bool,
    ) -> Result<Self, RecorderError> {
        if raw_width < 240 || raw_height < 240 || raw_width > 4096 || raw_height > 4096 {
            return Err(RecorderError::InvalidConfig(format!(
                "Resolución fuera de rango seguro: {}x{}",
                raw_width, raw_height
            )));
        }

        let width = align_to_2(raw_width).max(256);
        let height = align_to_2(raw_height).max(256);
        let fps = raw_fps.clamp(15, 120);
        let video_bitrate = raw_video_bitrate.clamp(1_000_000, 60_000_000);
        let audio_bitrate = raw_audio_bitrate.clamp(64_000, 320_000);
        let audio_sample_rate = match raw_sample_rate {
            44_100 | 48_000 => raw_sample_rate,
            _ => 48_000,
        };

        Ok(Self {
            width,
            height,
            fps,
            video_bitrate,
            audio_bitrate,
            audio_sample_rate,
            codec: VideoCodec::from_code(codec_code),
            audio_mode: AudioSourceMode::from_code(audio_code),
            prefer_gles3,
            force_gles2_fallback,
        })
    }

    /// Calcula el intervalo ideal entre cuadros en nanosegundos para control de FPS.
    pub fn frame_interval_ns(&self) -> u64 {
        1_000_000_000u64 / (self.fps.max(1) as u64)
    }
}

/// Métricas en tiempo real exportadas hacia Kotlin para la UI de estudio.
#[derive(Debug, Clone, Default)]
pub struct LiveTelemetry {
    pub is_recording: bool,
    pub is_paused: bool,
    pub elapsed_ms: u64,
    pub frames_rendered: u64,
    pub bytes_written: u64,
    pub current_fps: f32,
    pub active_gl_major: i32,
    pub active_codec: String,
}

/// Alinea una dimensión al múltiplo par más cercano hacia abajo (requisito YUV/H.264/HEVC).
pub fn align_to_2(value: i32) -> i32 {
    (value / 2) * 2
}

/// Alinea una dimensión al múltiplo de 16 más cercano hacia abajo (fallback legacy).
pub fn align_to_16(value: i32) -> i32 {
    (value / 16) * 16
}

/// Decide la secuencia de intentos EGL según la preferencia del usuario.
/// Si `prefer_gles3` es verdadero y no se fuerza fallback, intenta ES 3.0 y cae a ES 2.0.
pub fn egl_attempt_order(prefer_gles3: bool, force_gles2_fallback: bool) -> &'static [i32] {
    if !prefer_gles3 || force_gles2_fallback {
        &[2]
    } else {
        &[3, 2]
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn preserves_native_even_dimensions_and_supports_align16_fallback() {
        assert_eq!(align_to_2(1080), 1080);
        assert_eq!(align_to_2(2400), 2400);
        assert_eq!(align_to_2(1081), 1080);
        assert_eq!(align_to_16(1080), 1072);
        assert_eq!(align_to_16(1920), 1920);
    }

    #[test]
    fn validates_and_preserves_native_aspect_resolution() {
        let cfg = RecordingConfig::validated(
            1080,
            2400,
            60,
            12_000_000,
            192_000,
            48_000,
            0,
            3,
            true,
            false,
        )
        .expect("la configuración válida debe aceptarse");

        assert_eq!(cfg.width, 1080);
        assert_eq!(cfg.height, 2400);
        assert_eq!(cfg.fps, 60);
        assert_eq!(cfg.codec, VideoCodec::H264);
        assert!(cfg.audio_mode.uses_microphone());
        assert!(cfg.audio_mode.uses_internal());
    }

    #[test]
    fn rejects_absurd_resolution() {
        let err = RecordingConfig::validated(100, 100, 30, 4_000_000, 128_000, 48_000, 0, 0, true, false)
            .unwrap_err();
        assert!(err.to_string().contains("Resolución fuera de rango"));
    }

    #[test]
    fn verifies_gles3_to_gles2_fallback_order() {
        assert_eq!(egl_attempt_order(true, false), &[3, 2]);
        assert_eq!(egl_attempt_order(true, true), &[2]);
        assert_eq!(egl_attempt_order(false, false), &[2]);
    }
}
