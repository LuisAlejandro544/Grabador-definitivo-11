//! Motor de codificación hardware (`AMediaCodec`) y multiplexado MP4 (`AMediaMuxer`) en Rust.
//!
//! Lógica contenida aquí:
//! - Configura `AMediaCodec` como codificador de vídeo (`video/avc` H.264 o `video/hevc` H.265
//!   con fallback automático a H.264 si el dispositivo no dispone de encoder HEVC).
//! - Obtiene el `ANativeWindow` de entrada mediante `AMediaCodec_createInputSurface` y crea
//!   el renderizador `GlSurfaceRenderer` (OpenGL ES 3.0 con fallback a 2.0).
//! - Conecta el `SurfaceTexture` de Java mediante `ASurfaceTexture_fromSurfaceTexture` (API 28+)
//!   al contexto OpenGL de Rust, evitando copias en CPU.
//! - Codifica audio AAC (`audio/mp4a-latm`) cuando el usuario habilita micrófono o audio interno
//!   y escribe ambas pistas sincronizadas en un archivo MP4 mediante `AMediaMuxer_new(fd, ...)`.
//! - Emite telemetría en vivo hacia Kotlin y soporta Pausa/Reanudación sin cortes de timestamp.

#![cfg(target_os = "android")]

use std::ffi::{CStr, CString};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

use jni::objects::JObject;
use log::{error, info, warn};
use parking_lot::Mutex;

use crate::audio::{AudioSampleQueue, android_aaudio, mix_pcm16_saturating};
use crate::bridge::KotlinBridge;
use crate::config::{LiveTelemetry, RecorderError, RecordingConfig, VideoCodec};
use crate::gl_renderer::GlSurfaceRenderer;

const COLOR_FORMAT_SURFACE: i32 = 0x7F00_0789;
const AMEDIACODEC_CONFIGURE_FLAG_ENCODE: u32 = 1;
const AAC_PROFILE_LC: i32 = 2;

/// Estado compartido del multiplexor MP4 protegido para escritura segura desde hilos de vídeo y audio.
struct SharedMuxer {
    muxer: *mut ndk_sys::AMediaMuxer,
    started: bool,
    video_track: isize,
    audio_track: isize,
    expect_audio: bool,
    bytes_written: u64,
}

unsafe impl Send for SharedMuxer {}

impl SharedMuxer {
    fn new(fd: i32, expect_audio: bool) -> Result<Self, RecorderError> {
        let muxer = unsafe {
            ndk_sys::AMediaMuxer_new(
                fd,
                ndk_sys::OutputFormat::AMEDIAMUXER_OUTPUT_FORMAT_MPEG_4,
            )
        };
        if muxer.is_null() {
            return Err(RecorderError::MuxerError(
                "AMediaMuxer_new retornó puntero nulo".into(),
            ));
        }
        Ok(Self {
            muxer,
            started: false,
            video_track: -1,
            audio_track: -1,
            expect_audio,
            bytes_written: 0,
        })
    }

    fn try_start(&mut self) {
        if self.started {
            return;
        }
        let video_ready = self.video_track >= 0;
        let audio_ready = !self.expect_audio || self.audio_track >= 0;
        if video_ready && audio_ready {
            let status = unsafe { ndk_sys::AMediaMuxer_start(self.muxer) };
            if status == ndk_sys::media_status_t::AMEDIA_OK {
                self.started = true;
                info!("AMediaMuxer iniciado (video_track={}, audio_track={})", self.video_track, self.audio_track);
            } else {
                error!("Error iniciando AMediaMuxer: {:?}", status);
            }
        }
    }

    fn set_video_format(&mut self, fmt: *mut ndk_sys::AMediaFormat) {
        if self.video_track < 0 && !fmt.is_null() {
            self.video_track = unsafe { ndk_sys::AMediaMuxer_addTrack(self.muxer, fmt) } as isize;
            self.try_start();
        }
    }

    fn set_audio_format(&mut self, fmt: *mut ndk_sys::AMediaFormat) {
        if self.audio_track < 0 && !fmt.is_null() {
            self.audio_track = unsafe { ndk_sys::AMediaMuxer_addTrack(self.muxer, fmt) } as isize;
            self.try_start();
        }
    }

    fn write_sample(
        &mut self,
        is_video: bool,
        data: *const u8,
        info: &ndk_sys::AMediaCodecBufferInfo,
    ) {
        if !self.started || data.is_null() || info.size <= 0 {
            return;
        }
        let track = if is_video {
            self.video_track
        } else {
            self.audio_track
        };
        if track < 0 {
            return;
        }
        let status = unsafe {
            ndk_sys::AMediaMuxer_writeSampleData(
                self.muxer,
                track as usize,
                data,
                info as *const ndk_sys::AMediaCodecBufferInfo,
            )
        };
        if status == ndk_sys::media_status_t::AMEDIA_OK {
            self.bytes_written = self.bytes_written.saturating_add(info.size as u64);
        }
    }

    fn finish(self) {
        unsafe {
            if self.started {
                let _ = ndk_sys::AMediaMuxer_stop(self.muxer);
            }
            let _ = ndk_sys::AMediaMuxer_delete(self.muxer);
        }
    }
}

/// Controlador de sesión activa de grabación.
pub struct ActiveSession {
    pub running: Arc<AtomicBool>,
    pub paused: Arc<AtomicBool>,
    pub mic_queue: AudioSampleQueue,
    pub internal_audio_queue: AudioSampleQueue,
    worker: Option<std::thread::JoinHandle<()>>,
}

impl ActiveSession {
    /// Inicia el hilo de grabación completo en Rust (OpenGL ES 3.0/2.0 + AMediaCodec + AMediaMuxer + AAudio).
    pub fn start(
        fd: i32,
        surface_texture_raw: *mut ndk_sys::ASurfaceTexture,
        config: RecordingConfig,
        bridge: KotlinBridge,
    ) -> Result<Self, RecorderError> {
        if surface_texture_raw.is_null() {
            return Err(RecorderError::GraphicsInit(
                "ASurfaceTexture obtenido desde Kotlin es nulo".into(),
            ));
        }

        let running = Arc::new(AtomicBool::new(true));
        let paused = Arc::new(AtomicBool::new(false));
        let mic_queue = AudioSampleQueue::new();
        let internal_audio_queue = AudioSampleQueue::new();

        let r_clone = Arc::clone(&running);
        let p_clone = Arc::clone(&paused);
        let mq_clone = mic_queue.clone();
        let iq_clone = internal_audio_queue.clone();
        let st_addr = surface_texture_raw as usize;

        let worker = std::thread::Builder::new()
            .name("velocerec-gl-encoder".into())
            .spawn(move || {
                let st_ptr = st_addr as *mut ndk_sys::ASurfaceTexture;
                let result = run_recording_pipeline(
                    fd,
                    st_ptr,
                    &config,
                    &bridge,
                    r_clone,
                    p_clone,
                    mq_clone,
                    iq_clone,
                );
                unsafe {
                    ndk_sys::ASurfaceTexture_release(st_ptr);
                    // Cerrar descriptor de archivo si muxer no lo cerró o al finalizar
                    libc_close_fd(fd);
                }
                match result {
                    Ok(()) => {
                        bridge.notify_recording_stopped(true, "Grabación guardada correctamente");
                    }
                    Err(err) => {
                        error!("Pipeline de grabación terminó con error: {err}");
                        bridge.notify_recording_stopped(false, &err.to_string());
                    }
                }
            })
            .map_err(|e| RecorderError::CodecError(format!("No se pudo iniciar hilo encoder: {e}")))?;

        Ok(Self {
            running,
            paused,
            mic_queue,
            internal_audio_queue,
            worker: Some(worker),
        })
    }

    pub fn stop_and_wait(mut self) {
        self.running.store(false, Ordering::SeqCst);
        if let Some(handle) = self.worker.take() {
            let _ = handle.join();
        }
    }
}

/// Convierte un objeto Java `SurfaceTexture` en `ASurfaceTexture*` usando la API NDK 28+.
pub unsafe fn extract_asurface_texture(
    raw_env: *mut jni::sys::JNIEnv,
    surface_texture_obj: &JObject<'_>,
) -> *mut ndk_sys::ASurfaceTexture {
    unsafe {
        ndk_sys::ASurfaceTexture_fromSurfaceTexture(
            raw_env as *mut ndk_sys::JNIEnv,
            surface_texture_obj.as_raw() as ndk_sys::jobject,
        )
    }
}

#[allow(clippy::too_many_arguments)]
fn run_recording_pipeline(
    fd: i32,
    surface_texture: *mut ndk_sys::ASurfaceTexture,
    config: &RecordingConfig,
    bridge: &KotlinBridge,
    running: Arc<AtomicBool>,
    paused: Arc<AtomicBool>,
    mic_queue: AudioSampleQueue,
    internal_queue: AudioSampleQueue,
) -> Result<(), RecorderError> {
    // 1. Crear codificador de vídeo hardware (con fallback HEVC -> H.264)
    let (video_codec, used_codec) = create_video_encoder(config)?;
    let mut input_window: *mut ndk_sys::ANativeWindow = std::ptr::null_mut();
    let win_status = unsafe { ndk_sys::AMediaCodec_createInputSurface(video_codec, &mut input_window) };
    if win_status != ndk_sys::media_status_t::AMEDIA_OK || input_window.is_null() {
        unsafe { ndk_sys::AMediaCodec_delete(video_codec) };
        return Err(RecorderError::CodecError(format!(
            "AMediaCodec_createInputSurface falló: {:?}",
            win_status
        )));
    }

    // 2. Inicializar OpenGL ES 3.0 con fallback automático a 2.0 sobre input_window
    let renderer = unsafe {
        GlSurfaceRenderer::new(
            input_window,
            config.width,
            config.height,
            config.prefer_gles3,
            config.force_gles2_fallback,
        )?
    };
    bridge.notify_gl_negotiated(renderer.active_version);

    // Adjuntar ASurfaceTexture al contexto EGL actual de Rust
    let attach_status = unsafe {
        ndk_sys::ASurfaceTexture_attachToGLContext(surface_texture, renderer.external_texture_id())
    };
    if attach_status != 0 {
        unsafe {
            ndk_sys::ANativeWindow_release(input_window);
            ndk_sys::AMediaCodec_delete(video_codec);
        }
        return Err(RecorderError::GraphicsInit(format!(
            "ASurfaceTexture_attachToGLContext falló: {attach_status}"
        )));
    }

    // 3. Arrancar AMediaCodec de vídeo
    let start_status = unsafe { ndk_sys::AMediaCodec_start(video_codec) };
    if start_status != ndk_sys::media_status_t::AMEDIA_OK {
        unsafe {
            let _ = ndk_sys::ASurfaceTexture_detachFromGLContext(surface_texture);
            ndk_sys::ANativeWindow_release(input_window);
            ndk_sys::AMediaCodec_delete(video_codec);
        }
        return Err(RecorderError::CodecError(format!(
            "AMediaCodec_start (video) falló: {:?}",
            start_status
        )));
    }

    // 4. Crear Muxer MP4 y lanzar pipeline de audio si fue habilitado
    let expect_audio = config.audio_mode.is_enabled();
    let shared_muxer = Arc::new(Mutex::new(SharedMuxer::new(fd, expect_audio)?));

    let mut mic_handle = None;
    let mut audio_handle = None;
    if expect_audio {
        if config.audio_mode.uses_microphone() {
            match android_aaudio::spawn_mic_capture(
                config.audio_sample_rate,
                2,
                Arc::clone(&running),
                Arc::clone(&paused),
                mic_queue.clone(),
            ) {
                Ok(h) => mic_handle = Some(h),
                Err(e) => warn!("No se pudo abrir AAudio micrófono, continuando sin mic: {e}"),
            }
        }

        let muxer_for_audio = Arc::clone(&shared_muxer);
        let r_audio = Arc::clone(&running);
        let p_audio = Arc::clone(&paused);
        let cfg_clone = config.clone();
        audio_handle = Some(
            std::thread::Builder::new()
                .name("velocerec-aac-audio".into())
                .spawn(move || {
                    if let Err(err) = run_aac_audio_loop(
                        &cfg_clone,
                        &r_audio,
                        &p_audio,
                        &mic_queue,
                        &internal_queue,
                        &muxer_for_audio,
                    ) {
                        warn!("Hilo codificador AAC terminó con aviso: {err}");
                    }
                })
                .map_err(|e| RecorderError::AudioError(format!("No se pudo lanzar hilo AAC: {e}")))?,
        );
    }

    // 5. Bucle principal de render OpenGL ES + drenado de vídeo H.264/HEVC
    let frame_interval = Duration::from_nanos(config.frame_interval_ns());
    let start_instant = Instant::now();
    let mut paused_accum = Duration::ZERO;
    let mut pause_started: Option<Instant> = None;
    let mut last_telemetry_emit = Instant::now();
    let mut frames_rendered: u64 = 0;
    let mut frames_since_tick: u64 = 0;
    let mut tex_matrix = [0.0f32; 16];
    let codec_label = match used_codec {
        VideoCodec::H264 => "H.264 AVC",
        VideoCodec::Hevc => "H.265 HEVC",
    }
    .to_string();

    while running.load(Ordering::Relaxed) {
        let tick_start = Instant::now();
        let is_paused = paused.load(Ordering::Relaxed);

        if is_paused {
            if pause_started.is_none() {
                pause_started = Some(Instant::now());
            }
            drain_video_encoder(video_codec, &shared_muxer, false);
            std::thread::sleep(Duration::from_millis(30));
        } else {
            if let Some(ps) = pause_started.take() {
                paused_accum += ps.elapsed();
            }

            let update_res = unsafe { ndk_sys::ASurfaceTexture_updateTexImage(surface_texture) };
            if update_res == 0 {
                unsafe {
                    ndk_sys::ASurfaceTexture_getTransformMatrix(
                        surface_texture,
                        tex_matrix.as_mut_ptr(),
                    );
                }
                let elapsed = start_instant.elapsed().saturating_sub(paused_accum);
                let pts_ns = elapsed.as_nanos() as i64;
                if let Err(err) = renderer.draw_frame(&tex_matrix, pts_ns) {
                    warn!("Error dibujando frame OpenGL: {err}");
                } else {
                    frames_rendered += 1;
                    frames_since_tick += 1;
                }
            }

            drain_video_encoder(video_codec, &shared_muxer, false);

            let spent = tick_start.elapsed();
            if spent < frame_interval {
                std::thread::sleep(frame_interval - spent);
            }
        }

        if last_telemetry_emit.elapsed() >= Duration::from_millis(250) {
            let dt = last_telemetry_emit.elapsed().as_secs_f32().max(0.001);
            let current_fps = (frames_since_tick as f32) / dt;
            frames_since_tick = 0;
            last_telemetry_emit = Instant::now();

            let active_elapsed = start_instant
                .elapsed()
                .saturating_sub(paused_accum)
                .saturating_sub(pause_started.map(|p| p.elapsed()).unwrap_or_default());

            let bytes_written = shared_muxer.lock().bytes_written;
            bridge.emit_telemetry(&LiveTelemetry {
                is_recording: true,
                is_paused,
                elapsed_ms: active_elapsed.as_millis() as u64,
                frames_rendered,
                bytes_written,
                current_fps,
                active_gl_major: renderer.active_version.major_version(),
                active_codec: codec_label.clone(),
            });
        }
    }

    // 6. Cierre ordenado (EOS -> Flush -> Release)
    info!("Deteniendo pipeline de vídeo y drenando End-of-Stream...");
    unsafe {
        let _ = ndk_sys::AMediaCodec_signalEndOfInputStream(video_codec);
    }
    drain_video_encoder(video_codec, &shared_muxer, true);

    if let Some(h) = mic_handle {
        let _ = h.join();
    }
    if let Some(h) = audio_handle {
        let _ = h.join();
    }

    unsafe {
        let _ = ndk_sys::ASurfaceTexture_detachFromGLContext(surface_texture);
        let _ = ndk_sys::AMediaCodec_stop(video_codec);
        let _ = ndk_sys::AMediaCodec_delete(video_codec);
        // Liberar ANativeWindow después de destruir el EGLSurface asociado en `renderer`
        drop(renderer);
        ndk_sys::ANativeWindow_release(input_window);
    }

    if let Ok(muxer_mutex) = Arc::try_unwrap(shared_muxer) {
        muxer_mutex.into_inner().finish();
    } else {
        warn!("No se pudo obtener ownership exclusivo del AMediaMuxer al finalizar");
    }

    Ok(())
}

fn create_video_encoder(
    config: &RecordingConfig,
) -> Result<(*mut ndk_sys::AMediaCodec, VideoCodec), RecorderError> {
    let candidates = match config.codec {
        VideoCodec::Hevc => [VideoCodec::Hevc, VideoCodec::H264].as_slice(),
        VideoCodec::H264 => [VideoCodec::H264].as_slice(),
    };

    for &candidate in candidates {
        let mime = CString::new(candidate.mime_type()).unwrap();
        let codec = unsafe { ndk_sys::AMediaCodec_createEncoderByType(mime.as_ptr()) };
        if codec.is_null() {
            warn!("No se encontró encoder para {}", candidate.mime_type());
            continue;
        }

        let fmt = unsafe { ndk_sys::AMediaFormat_new() };
        unsafe {
            ndk_sys::AMediaFormat_setString(fmt, c"mime".as_ptr(), mime.as_ptr());
            ndk_sys::AMediaFormat_setInt32(fmt, c"width".as_ptr(), config.width);
            ndk_sys::AMediaFormat_setInt32(fmt, c"height".as_ptr(), config.height);
            ndk_sys::AMediaFormat_setInt32(fmt, c"bitrate".as_ptr(), config.video_bitrate);
            ndk_sys::AMediaFormat_setInt32(fmt, c"frame-rate".as_ptr(), config.fps);
            ndk_sys::AMediaFormat_setInt32(fmt, c"i-frame-interval".as_ptr(), 1);
            ndk_sys::AMediaFormat_setInt32(fmt, c"color-format".as_ptr(), COLOR_FORMAT_SURFACE);
        }

        let status = unsafe {
            ndk_sys::AMediaCodec_configure(
                codec,
                fmt,
                std::ptr::null_mut(),
                std::ptr::null_mut(),
                AMEDIACODEC_CONFIGURE_FLAG_ENCODE,
            )
        };
        unsafe { ndk_sys::AMediaFormat_delete(fmt) };

        if status == ndk_sys::media_status_t::AMEDIA_OK {
            info!(
                "Encoder configurado: {} ({}x{} @ {}fps, {} bps)",
                candidate.mime_type(),
                config.width,
                config.height,
                config.fps,
                config.video_bitrate
            );
            return Ok((codec, candidate));
        }

        warn!("Falló AMediaCodec_configure para {}: {:?}", candidate.mime_type(), status);
        unsafe { ndk_sys::AMediaCodec_delete(codec) };
    }

    Err(RecorderError::CodecError(
        "Ningún encoder hardware de vídeo aceptó la configuración".into(),
    ))
}

fn drain_video_encoder(
    codec: *mut ndk_sys::AMediaCodec,
    shared_muxer: &Arc<Mutex<SharedMuxer>>,
    end_of_stream: bool,
) {
    let timeout_us = if end_of_stream { 10_000 } else { 0 };
    let max_iterations = if end_of_stream { 120 } else { 8 };

    for _ in 0..max_iterations {
        let mut info = ndk_sys::AMediaCodecBufferInfo {
            offset: 0,
            size: 0,
            presentationTimeUs: 0,
            flags: 0,
        };
        let status = unsafe { ndk_sys::AMediaCodec_dequeueOutputBuffer(codec, &mut info, timeout_us) }
            as isize;

        if status == ndk_sys::AMEDIACODEC_INFO_TRY_AGAIN_LATER as isize {
            if !end_of_stream {
                break;
            }
            continue;
        } else if status == ndk_sys::AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED as isize {
            let fmt = unsafe { ndk_sys::AMediaCodec_getOutputFormat(codec) };
            shared_muxer.lock().set_video_format(fmt);
            unsafe { ndk_sys::AMediaFormat_delete(fmt) };
        } else if status >= 0 {
            let mut buf_size: usize = 0;
            let data = unsafe {
                ndk_sys::AMediaCodec_getOutputBuffer(codec, status as usize, &mut buf_size)
            };
            let is_codec_config =
                (info.flags & ndk_sys::AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG as u32) != 0;
            if !is_codec_config && info.size > 0 {
                shared_muxer.lock().write_sample(true, data, &info);
            }
            let eos_reached =
                (info.flags & ndk_sys::AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM as u32) != 0;
            unsafe {
                let _ = ndk_sys::AMediaCodec_releaseOutputBuffer(codec, status as usize, false);
            }
            if eos_reached {
                break;
            }
        }
    }
}

fn run_aac_audio_loop(
    config: &RecordingConfig,
    running: &AtomicBool,
    paused: &AtomicBool,
    mic_queue: &AudioSampleQueue,
    internal_queue: &AudioSampleQueue,
    shared_muxer: &Arc<Mutex<SharedMuxer>>,
) -> Result<(), RecorderError> {
    let codec = unsafe { ndk_sys::AMediaCodec_createEncoderByType(c"audio/mp4a-latm".as_ptr()) };
    if codec.is_null() {
        return Err(RecorderError::AudioError(
            "No se pudo crear encoder AAC".into(),
        ));
    }

    let fmt = unsafe { ndk_sys::AMediaFormat_new() };
    unsafe {
        ndk_sys::AMediaFormat_setString(fmt, c"mime".as_ptr(), c"audio/mp4a-latm".as_ptr());
        ndk_sys::AMediaFormat_setInt32(fmt, c"sample-rate".as_ptr(), config.audio_sample_rate);
        ndk_sys::AMediaFormat_setInt32(fmt, c"channel-count".as_ptr(), 2);
        ndk_sys::AMediaFormat_setInt32(fmt, c"bitrate".as_ptr(), config.audio_bitrate);
        ndk_sys::AMediaFormat_setInt32(fmt, c"aac-profile".as_ptr(), AAC_PROFILE_LC);
    }

    let status = unsafe {
        ndk_sys::AMediaCodec_configure(
            codec,
            fmt,
            std::ptr::null_mut(),
            std::ptr::null_mut(),
            AMEDIACODEC_CONFIGURE_FLAG_ENCODE,
        )
    };
    unsafe { ndk_sys::AMediaFormat_delete(fmt) };

    if status != ndk_sys::media_status_t::AMEDIA_OK {
        unsafe { ndk_sys::AMediaCodec_delete(codec) };
        return Err(RecorderError::AudioError(format!(
            "AMediaCodec_configure (AAC) falló: {:?}",
            status
        )));
    }

    unsafe { ndk_sys::AMediaCodec_start(codec) };

    let mut total_frames_encoded: u64 = 0;

    while running.load(Ordering::Relaxed) {
        if paused.load(Ordering::Relaxed) {
            std::thread::sleep(Duration::from_millis(20));
            continue;
        }

        let mic_chunk = if config.audio_mode.uses_microphone() {
            mic_queue.pop_chunk()
        } else {
            None
        };
        let int_chunk = if config.audio_mode.uses_internal() {
            internal_queue.pop_chunk()
        } else {
            None
        };

        let mixed = match (mic_chunk, int_chunk) {
            (Some(m), Some(i)) => mix_pcm16_saturating(&m, &i),
            (Some(m), None) => m,
            (None, Some(i)) => i,
            (None, None) => {
                // Alimentar silencio breve solo si aún no se agrega la pista al muxer
                if shared_muxer.lock().audio_track < 0 {
                    vec![0i16; 2048]
                } else {
                    std::thread::sleep(Duration::from_millis(8));
                    drain_audio_encoder(codec, shared_muxer, false);
                    continue;
                }
            }
        };

        let input_idx = unsafe { ndk_sys::AMediaCodec_dequeueInputBuffer(codec, 10_000) } as isize;
        if input_idx >= 0 {
            let mut cap: usize = 0;
            let buf = unsafe {
                ndk_sys::AMediaCodec_getInputBuffer(codec, input_idx as usize, &mut cap)
            };
            if !buf.is_null() && cap > 0 {
                let byte_len = (mixed.len() * 2).min(cap);
                unsafe {
                    std::ptr::copy_nonoverlapping(mixed.as_ptr() as *const u8, buf, byte_len);
                }
                let pts_us = (total_frames_encoded * 1_000_000)
                    / (config.audio_sample_rate.max(1) as u64);
                let frames_in_chunk = (byte_len / 4) as u64;
                total_frames_encoded += frames_in_chunk;
                unsafe {
                    ndk_sys::AMediaCodec_queueInputBuffer(
                        codec,
                        input_idx as usize,
                        0,
                        byte_len,
                        pts_us,
                        0,
                    );
                }
            }
        }

        drain_audio_encoder(codec, shared_muxer, false);
    }

    // Señalizar EOS al encoder AAC
    let eos_idx = unsafe { ndk_sys::AMediaCodec_dequeueInputBuffer(codec, 10_000) } as isize;
    if eos_idx >= 0 {
        unsafe {
            ndk_sys::AMediaCodec_queueInputBuffer(
                codec,
                eos_idx as usize,
                0,
                0,
                0,
                ndk_sys::AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM as u32,
            );
        }
    }
    drain_audio_encoder(codec, shared_muxer, true);

    unsafe {
        let _ = ndk_sys::AMediaCodec_stop(codec);
        let _ = ndk_sys::AMediaCodec_delete(codec);
    }

    Ok(())
}

fn drain_audio_encoder(
    codec: *mut ndk_sys::AMediaCodec,
    shared_muxer: &Arc<Mutex<SharedMuxer>>,
    end_of_stream: bool,
) {
    let timeout_us = if end_of_stream { 10_000 } else { 0 };
    let max_iter = if end_of_stream { 60 } else { 8 };

    for _ in 0..max_iter {
        let mut info = ndk_sys::AMediaCodecBufferInfo {
            offset: 0,
            size: 0,
            presentationTimeUs: 0,
            flags: 0,
        };
        let status = unsafe { ndk_sys::AMediaCodec_dequeueOutputBuffer(codec, &mut info, timeout_us) }
            as isize;

        if status == ndk_sys::AMEDIACODEC_INFO_TRY_AGAIN_LATER as isize {
            if !end_of_stream {
                break;
            }
        } else if status == ndk_sys::AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED as isize {
            let fmt = unsafe { ndk_sys::AMediaCodec_getOutputFormat(codec) };
            shared_muxer.lock().set_audio_format(fmt);
            unsafe { ndk_sys::AMediaFormat_delete(fmt) };
        } else if status >= 0 {
            let mut buf_size: usize = 0;
            let data = unsafe {
                ndk_sys::AMediaCodec_getOutputBuffer(codec, status as usize, &mut buf_size)
            };
            let is_codec_config =
                (info.flags & ndk_sys::AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG as u32) != 0;
            if !is_codec_config && info.size > 0 {
                shared_muxer.lock().write_sample(false, data, &info);
            }
            let eos = (info.flags & ndk_sys::AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM as u32) != 0;
            unsafe {
                let _ = ndk_sys::AMediaCodec_releaseOutputBuffer(codec, status as usize, false);
            }
            if eos {
                break;
            }
        }
    }
}

unsafe fn libc_close_fd(fd: i32) {
    unsafe extern "C" {
        fn close(fd: i32) -> i32;
    }
    if fd >= 0 {
        let _ = unsafe { close(fd) };
    }
}

/// Convierte un CStr estático sin pánicos (utilidad auxiliar).
#[allow(dead_code)]
fn _cstr_check(s: &'static CStr) -> &'static str {
    s.to_str().unwrap_or("")
}
