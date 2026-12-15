//! Módulo de captura y mezcla de audio nativo en Rust.
//!
//! Lógica contenida aquí:
//! - Captura de micrófono en tiempo real mediante **AAudio** (`ndk-sys` API 28+ / Android 9+)
//!   en un hilo nativo dedicado para no bloquear ni el hilo de render OpenGL ni la UI de Kotlin.
//! - Cola lock-free / sincronizada de bloques PCM 16-bit (mono/estéreo) que permite
//!   mezclar audio interno (enviado desde Kotlin en Android 10+) con el micrófono.
//! - Función pura de mezcla saturante `mix_pcm16_saturating` con pruebas unitarias en host.

use std::collections::VecDeque;
use std::sync::Arc;
use parking_lot::Mutex;

/// Búfer compartido de audio PCM 16-bit listo para alimentar al codificador AAC.
#[derive(Clone)]
pub struct AudioSampleQueue {
    inner: Arc<Mutex<VecDeque<Vec<i16>>>>,
}

impl AudioSampleQueue {
    pub fn new() -> Self {
        Self {
            inner: Arc::new(Mutex::new(VecDeque::with_capacity(64))),
        }
    }

    /// Inserta un bloque PCM manteniendo un límite máximo para evitar crecimiento de memoria.
    pub fn push_chunk(&self, samples: Vec<i16>) {
        if samples.is_empty() {
            return;
        }
        let mut guard = self.inner.lock();
        if guard.len() >= 128 {
            guard.pop_front();
        }
        guard.push_back(samples);
    }

    /// Extrae el siguiente bloque PCM disponible.
    pub fn pop_chunk(&self) -> Option<Vec<i16>> {
        self.inner.lock().pop_front()
    }

    pub fn clear(&self) {
        self.inner.lock().clear();
    }
}

impl Default for AudioSampleQueue {
    fn default() -> Self {
        Self::new()
    }
}

/// Mezcla dos flujos PCM de 16 bits aplicando saturación segura (sin desbordamiento ni clipping abrupto).
pub fn mix_pcm16_saturating(primary: &[i16], secondary: &[i16]) -> Vec<i16> {
    let max_len = primary.len().max(secondary.len());
    let mut out = Vec::with_capacity(max_len);
    for i in 0..max_len {
        let a = primary.get(i).copied().unwrap_or(0) as i32;
        let b = secondary.get(i).copied().unwrap_or(0) as i32;
        let sum = (a + b).clamp(i16::MIN as i32, i16::MAX as i32);
        out.push(sum as i16);
    }
    out
}

/// Lector nativo de micrófono usando la API AAudio del NDK (Android 8.0 / 9.0+).
#[cfg(target_os = "android")]
pub mod android_aaudio {
    use std::ffi::c_void;
    use std::sync::Arc;
    use std::sync::atomic::{AtomicBool, Ordering};
    use log::{error, info, warn};

    use super::AudioSampleQueue;
    use crate::config::RecorderError;

    /// Inicia un hilo nativo que captura audio del micrófono con AAudio y lo deposita en `queue`.
    pub fn spawn_mic_capture(
        sample_rate: i32,
        channels: i32,
        running: Arc<AtomicBool>,
        paused: Arc<AtomicBool>,
        queue: AudioSampleQueue,
    ) -> Result<std::thread::JoinHandle<()>, RecorderError> {
        let handle = std::thread::Builder::new()
            .name("velocerec-aaudio-mic".into())
            .spawn(move || {
                if let Err(err) = run_aaudio_loop(sample_rate, channels, &running, &paused, &queue) {
                    warn!("Captura AAudio finalizada con aviso: {err}");
                }
            })
            .map_err(|e| RecorderError::AudioError(format!("No se pudo lanzar hilo AAudio: {e}")))?;

        Ok(handle)
    }

    fn run_aaudio_loop(
        sample_rate: i32,
        channels: i32,
        running: &AtomicBool,
        paused: &AtomicBool,
        queue: &AudioSampleQueue,
    ) -> Result<(), RecorderError> {
        unsafe {
            let mut builder: *mut ndk_sys::AAudioStreamBuilder = std::ptr::null_mut();
            let res = ndk_sys::AAudio_createStreamBuilder(&mut builder);
            if res != ndk_sys::AAUDIO_OK as i32 || builder.is_null() {
                return Err(RecorderError::AudioError(format!(
                    "AAudio_createStreamBuilder falló: {res}"
                )));
            }

            ndk_sys::AAudioStreamBuilder_setDirection(
                builder,
                ndk_sys::AAUDIO_DIRECTION_INPUT as i32,
            );
            ndk_sys::AAudioStreamBuilder_setSampleRate(builder, sample_rate);
            ndk_sys::AAudioStreamBuilder_setChannelCount(builder, channels);
            ndk_sys::AAudioStreamBuilder_setFormat(
                builder,
                ndk_sys::AAUDIO_FORMAT_PCM_I16 as i32,
            );
            ndk_sys::AAudioStreamBuilder_setSharingMode(
                builder,
                ndk_sys::AAUDIO_SHARING_MODE_SHARED as i32,
            );
            ndk_sys::AAudioStreamBuilder_setPerformanceMode(
                builder,
                ndk_sys::AAUDIO_PERFORMANCE_MODE_LOW_LATENCY as i32,
            );

            let mut stream: *mut ndk_sys::AAudioStream = std::ptr::null_mut();
            let open_res = ndk_sys::AAudioStreamBuilder_openStream(builder, &mut stream);
            ndk_sys::AAudioStreamBuilder_delete(builder);

            if open_res != ndk_sys::AAUDIO_OK as i32 || stream.is_null() {
                return Err(RecorderError::AudioError(format!(
                    "AAudioStreamBuilder_openStream falló: {open_res}"
                )));
            }

            let start_res = ndk_sys::AAudioStream_requestStart(stream);
            if start_res != ndk_sys::AAUDIO_OK as i32 {
                ndk_sys::AAudioStream_close(stream);
                return Err(RecorderError::AudioError(format!(
                    "AAudioStream_requestStart falló: {start_res}"
                )));
            }

            info!("AAudio micrófono activo a {} Hz, {} canales", sample_rate, channels);

            let frames_per_read: i32 = 1024;
            let sample_count = (frames_per_read * channels) as usize;
            let mut pcm_buf = vec![0i16; sample_count];
            let timeout_ns: i64 = 50_000_000; // 50 ms

            while running.load(Ordering::Relaxed) {
                let read_frames = ndk_sys::AAudioStream_read(
                    stream,
                    pcm_buf.as_mut_ptr() as *mut c_void,
                    frames_per_read,
                    timeout_ns,
                );

                if read_frames > 0 {
                    if !paused.load(Ordering::Relaxed) {
                        let used = (read_frames * channels) as usize;
                        queue.push_chunk(pcm_buf[..used].to_vec());
                    }
                } else if read_frames < 0 && read_frames != ndk_sys::AAUDIO_ERROR_TIMEOUT as i32 {
                    error!("AAudioStream_read error: {read_frames}");
                    break;
                }
            }

            let _ = ndk_sys::AAudioStream_requestStop(stream);
            let _ = ndk_sys::AAudioStream_close(stream);
        }

        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mixes_pcm_without_integer_overflow() {
        let a = [30_000i16, -30_000, 1000];
        let b = [10_000i16, -10_000, 500];
        let mixed = mix_pcm16_saturating(&a, &b);
        assert_eq!(mixed, vec![i16::MAX, i16::MIN, 1500]);
    }

    #[test]
    fn audio_queue_enforces_bounded_capacity() {
        let q = AudioSampleQueue::new();
        for i in 0..140 {
            q.push_chunk(vec![i as i16]);
        }
        let first = q.pop_chunk().unwrap();
        assert_eq!(first[0], 12);
    }
}
