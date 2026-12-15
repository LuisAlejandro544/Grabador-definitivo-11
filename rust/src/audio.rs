//! Módulo de captura y mezcla de audio nativo en Rust.
//!
//! Lógica contenida aquí:
//! - Captura de micrófono en tiempo real mediante **AAudio** (`ndk-sys` API 28+ / Android 9+)
//!   en un hilo nativo dedicado para no bloquear ni el hilo de render OpenGL ni la UI de Kotlin.
//! - Búfer continuo acotado de muestras PCM 16-bit estéreo (`PcmSampleBuffer`) que evita la
//!   acumulación de colas largas y mantiene el audio sincronizado con el reloj de vídeo.
//! - Normalización automática de canales (mono -> estéreo) y remuestreo lineal cuando el hardware
//!   AAudio abre a una frecuencia distinta de la configurada.
//! - Función pura de mezcla saturante `mix_pcm16_saturating` con pruebas unitarias en host.

use std::collections::VecDeque;
use std::sync::Arc;
use parking_lot::Mutex;

/// Búfer continuo de muestras PCM 16-bit estéreo entrelazadas (L, R, L, R...).
/// Limita la latencia máxima acumulada descartando las muestras más antiguas por pares estéreo.
#[derive(Clone)]
pub struct PcmSampleBuffer {
    inner: Arc<Mutex<VecDeque<i16>>>,
    max_samples: usize,
}

impl PcmSampleBuffer {
    /// Crea un búfer con capacidad máxima acotada (en muestras `i16`, siempre par).
    pub fn with_max_samples(max_samples: usize) -> Self {
        let even_max = (max_samples.max(2048)) & !1;
        Self {
            inner: Arc::new(Mutex::new(VecDeque::with_capacity(even_max))),
            max_samples: even_max,
        }
    }

    /// Inserta muestras PCM estéreo entrelazadas manteniendo el tamaño dentro de `max_samples`.
    pub fn push_samples(&self, samples: &[i16]) {
        let usable_len = samples.len() & !1;
        if usable_len == 0 {
            return;
        }
        let mut guard = self.inner.lock();
        if usable_len >= self.max_samples {
            guard.clear();
            let start = usable_len - self.max_samples;
            guard.extend(&samples[start..usable_len]);
            return;
        }
        let needed = guard.len() + usable_len;
        if needed > self.max_samples {
            let mut drop_count = needed - self.max_samples;
            if drop_count % 2 != 0 {
                drop_count += 1;
            }
            let actual_drop = drop_count.min(guard.len());
            guard.drain(..actual_drop);
        }
        guard.extend(&samples[..usable_len]);
    }

    /// Extrae exactamente `count` muestras si hay suficientes disponibles.
    pub fn pop_exact(&self, count: usize) -> Option<Vec<i16>> {
        let mut guard = self.inner.lock();
        if guard.len() < count {
            return None;
        }
        let out: Vec<i16> = guard.drain(..count).collect();
        Some(out)
    }

    /// Extrae hasta `count` muestras disponibles (múltiplo de 2) o `None` si está vacío.
    pub fn pop_up_to(&self, count: usize) -> Option<Vec<i16>> {
        let even_count = count & !1;
        if even_count == 0 {
            return None;
        }
        let mut guard = self.inner.lock();
        let avail = guard.len() & !1;
        if avail == 0 {
            return None;
        }
        let take = avail.min(even_count);
        let out: Vec<i16> = guard.drain(..take).collect();
        Some(out)
    }

    /// Recorta las muestras más antiguas si el búfer supera `keep_samples` (mantiene el audio reciente).
    pub fn trim_to_recent(&self, keep_samples: usize) {
        let even_keep = keep_samples & !1;
        let mut guard = self.inner.lock();
        if guard.len() > even_keep {
            let mut drop_count = guard.len() - even_keep;
            if drop_count % 2 != 0 {
                drop_count += 1;
            }
            let actual_drop = drop_count.min(guard.len());
            guard.drain(..actual_drop);
        }
    }

    pub fn len(&self) -> usize {
        self.inner.lock().len()
    }

    pub fn is_empty(&self) -> bool {
        self.inner.lock().is_empty()
    }

    pub fn clear(&self) {
        self.inner.lock().clear();
    }
}

impl Default for PcmSampleBuffer {
    fn default() -> Self {
        // ~125 ms a 48 kHz estéreo (48000 * 2 / 8 = 12000 muestras)
        Self::with_max_samples(12_288)
    }
}

/// Convierte PCM de entrada (`src_channels` @ `src_rate`) a estéreo (`2` canales @ `dst_rate`).
pub fn normalize_pcm16_to_stereo_rate(
    input: &[i16],
    src_rate: i32,
    src_channels: i32,
    dst_rate: i32,
) -> Vec<i16> {
    let ch = src_channels.max(1) as usize;
    let src_frames = input.len() / ch;
    if src_frames == 0 {
        return Vec::new();
    }

    // 1. Convertir primero a estéreo entrelazado
    let mut stereo = Vec::with_capacity(src_frames * 2);
    for frame in 0..src_frames {
        let base = frame * ch;
        let left = input[base];
        let right = if ch >= 2 { input[base + 1] } else { left };
        stereo.push(left);
        stereo.push(right);
    }

    // 2. Remuestrear linealmente si la tasa hardware difiere de la tasa del encoder
    let s_rate = src_rate.max(8_000) as usize;
    let d_rate = dst_rate.max(8_000) as usize;
    if s_rate == d_rate || src_frames < 2 {
        return stereo;
    }

    let dst_frames = ((src_frames as u64 * d_rate as u64) / s_rate as u64).max(1) as usize;
    let mut out = Vec::with_capacity(dst_frames * 2);
    let max_src_idx = src_frames - 1;

    for i in 0..dst_frames {
        let pos = (i as f64) * (s_rate as f64) / (d_rate as f64);
        let idx0 = (pos.floor() as usize).min(max_src_idx);
        let idx1 = (idx0 + 1).min(max_src_idx);
        let frac = pos - (idx0 as f64);

        let l0 = stereo[idx0 * 2] as f64;
        let l1 = stereo[idx1 * 2] as f64;
        let r0 = stereo[idx0 * 2 + 1] as f64;
        let r1 = stereo[idx1 * 2 + 1] as f64;

        let l = (l0 + (l1 - l0) * frac).round().clamp(i16::MIN as f64, i16::MAX as f64) as i16;
        let r = (r0 + (r1 - r0) * frac).round().clamp(i16::MIN as f64, i16::MAX as f64) as i16;
        out.push(l);
        out.push(r);
    }

    out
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

    use super::{PcmSampleBuffer, normalize_pcm16_to_stereo_rate};
    use crate::config::RecorderError;

    /// Inicia un hilo nativo que captura audio del micrófono con AAudio y lo deposita en `buffer`.
    pub fn spawn_mic_capture(
        target_sample_rate: i32,
        requested_channels: i32,
        running: Arc<AtomicBool>,
        paused: Arc<AtomicBool>,
        buffer: PcmSampleBuffer,
    ) -> Result<std::thread::JoinHandle<()>, RecorderError> {
        let handle = std::thread::Builder::new()
            .name("velocerec-aaudio-mic".into())
            .spawn(move || {
                if let Err(err) = run_aaudio_loop(
                    target_sample_rate,
                    requested_channels,
                    &running,
                    &paused,
                    &buffer,
                ) {
                    warn!("Captura AAudio finalizada con aviso: {err}");
                }
            })
            .map_err(|e| RecorderError::AudioError(format!("No se pudo lanzar hilo AAudio: {e}")))?;

        Ok(handle)
    }

    fn run_aaudio_loop(
        target_sample_rate: i32,
        requested_channels: i32,
        running: &AtomicBool,
        paused: &AtomicBool,
        buffer: &PcmSampleBuffer,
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
            ndk_sys::AAudioStreamBuilder_setSampleRate(builder, target_sample_rate);
            ndk_sys::AAudioStreamBuilder_setChannelCount(builder, requested_channels);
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

            let actual_rate = ndk_sys::AAudioStream_getSampleRate(stream).max(8_000);
            let actual_channels = ndk_sys::AAudioStream_getChannelCount(stream).max(1);

            let start_res = ndk_sys::AAudioStream_requestStart(stream);
            if start_res != ndk_sys::AAUDIO_OK as i32 {
                ndk_sys::AAudioStream_close(stream);
                return Err(RecorderError::AudioError(format!(
                    "AAudioStream_requestStart falló: {start_res}"
                )));
            }

            info!(
                "AAudio micrófono activo: hw={} Hz / {} ch -> encoder={} Hz / 2 ch",
                actual_rate, actual_channels, target_sample_rate
            );

            let frames_per_read: i32 = 512;
            let sample_count = (frames_per_read * actual_channels) as usize;
            let mut pcm_buf = vec![0i16; sample_count];
            let timeout_ns: i64 = 40_000_000; // 40 ms

            while running.load(Ordering::Relaxed) {
                let read_frames = ndk_sys::AAudioStream_read(
                    stream,
                    pcm_buf.as_mut_ptr() as *mut c_void,
                    frames_per_read,
                    timeout_ns,
                );

                if read_frames > 0 {
                    if !paused.load(Ordering::Relaxed) {
                        let used = (read_frames * actual_channels) as usize;
                        if actual_rate == target_sample_rate && actual_channels == 2 {
                            buffer.push_samples(&pcm_buf[..used]);
                        } else {
                            let normalized = normalize_pcm16_to_stereo_rate(
                                &pcm_buf[..used],
                                actual_rate,
                                actual_channels,
                                target_sample_rate,
                            );
                            buffer.push_samples(&normalized);
                        }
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
    fn sample_buffer_enforces_bounded_stereo_capacity() {
        let buf = PcmSampleBuffer::with_max_samples(2048);
        let chunk: Vec<i16> = (0..3000).map(|i| i as i16).collect();
        buf.push_samples(&chunk);
        assert_eq!(buf.len(), 2048);
        let popped = buf.pop_exact(2048).unwrap();
        assert_eq!(popped[0], 3000 - 2048);
    }

    #[test]
    fn converts_mono_to_stereo_and_resamples() {
        let mono = [1000i16, 2000, 3000, 4000];
        let stereo_same = normalize_pcm16_to_stereo_rate(&mono, 48_000, 1, 48_000);
        assert_eq!(stereo_same, vec![1000, 1000, 2000, 2000, 3000, 3000, 4000, 4000]);

        let stereo_up = normalize_pcm16_to_stereo_rate(&mono, 24_000, 1, 48_000);
        assert_eq!(stereo_up.len(), 16);
        assert_eq!(stereo_up[0], 1000);
        assert_eq!(stereo_up[1], 1000);
    }
}

