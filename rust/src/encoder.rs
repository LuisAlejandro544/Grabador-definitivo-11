//! Motor de codificación hardware (`AMediaCodec`) y multiplexado MP4 (`AMediaMuxer`) en Rust.
//!
//! Lógica contenida aquí:
//! - Configura `AMediaCodec` como codificador de vídeo (`video/avc` H.264 o `video/hevc` H.265
//!   con fallback automático a H.264 si el dispositivo no dispone de encoder HEVC).
//! - Obtiene el `ANativeWindow` de entrada mediante `AMediaCodec_createInputSurface` y crea
//!   el renderizador `GlSurfaceRenderer` (OpenGL ES 3.0 con fallback a 2.0).
//! - Conecta el `SurfaceTexture` de Java mediante `ASurfaceTexture_fromSurfaceTexture` (API 28+)
//!   al contexto OpenGL de Rust, evitando copias en CPU.
//! - Mantiene un `SessionClock` único compartido entre el hilo de vídeo OpenGL y el hilo de audio AAC
//!   para garantizar sincronización precisa sin atrasos progresivos.
//! - Codifica audio AAC (`audio/mp4a-latm`) cuando el usuario habilita micrófono o audio interno
//!   y escribe ambas pistas sincronizadas en un archivo MP4 mediante `AMediaMuxer_new(fd, ...)`.

#![cfg(target_os = "android")]

use std::ffi::{CStr, CString};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

use jni::objects::JObject;
use log::{error, info, warn};
use parking_lot::Mutex;

use crate::audio::{PcmSampleBuffer, android_aaudio, mix_pcm16_saturating};
use crate::bridge::KotlinBridge;
use crate::config::{LiveTelemetry, RecorderError, RecordingConfig, VideoCodec, align_to_16};
use crate::gl_renderer::GlSurfaceRenderer;

const COLOR_FORMAT_SURFACE: i32 = 0x7F00_0789;
const AMEDIACODEC_CONFIGURE_FLAG_ENCODE: u32 = 1;
const AAC_PROFILE_LC: i32 = 2;
const AAC_FRAME_STEREO_SAMPLES: usize = 2048; // 1024 frames * 2 canales

/// Reloj único de sesión compartido entre el renderizador de vídeo y el codificador de audio.
#[derive(Clone)]
pub struct SessionClock {
    paused: Arc<AtomicBool>,
    inner: Arc<Mutex<ClockState>>,
}

struct ClockState {
    start: Instant,
    paused_accum: Duration,
    pause_started: Option<Instant>,
}

impl SessionClock {
    pub fn new(paused: Arc<AtomicBool>) -> Self {
        Self {
            paused,
            inner: Arc::new(Mutex::new(ClockState {
                start: Instant::now(),
                paused_accum: Duration::ZERO,
                pause_started: None,
            })),
        }
    }

    pub fn reset(&self) {
        let mut guard = self.inner.lock();
        guard.start = Instant::now();
        guard.paused_accum = Duration::ZERO;
        guard.pause_started = if self.paused.load(Ordering::Relaxed) {
            Some(guard.start)
        } else {
            None
        };
    }

    pub fn set_paused(&self, is_paused: bool) {
        let mut guard = self.inner.lock();
        self.paused.store(is_paused, Ordering::SeqCst);
        if is_paused {
            if guard.pause_started.is_none() {
                guard.pause_started = Some(Instant::now());
            }
        } else if let Some(ps) = guard.pause_started.take() {
            guard.paused_accum = guard.paused_accum.saturating_add(ps.elapsed());
        }
    }

    pub fn is_paused(&self) -> bool {
        self.paused.load(Ordering::Relaxed)
    }

    pub fn elapsed(&self) -> Duration {
        let guard = self.inner.lock();
        let active_pause = guard
            .pause_started
            .map(|ps| ps.elapsed())
            .unwrap_or(Duration::ZERO);
        guard
            .start
            .elapsed()
            .saturating_sub(guard.paused_accum.saturating_add(active_pause))
    }

    pub fn elapsed_ns(&self) -> i64 {
        self.elapsed().as_nanos() as i64
    }

    pub fn elapsed_us(&self) -> u64 {
        self.elapsed().as_micros() as u64
    }

    pub fn elapsed_ms(&self) -> u64 {
        self.elapsed().as_millis() as u64
    }
}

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
                info!(
                    "AMediaMuxer iniciado (video_track={}, audio_track={})",
                    self.video_track, self.audio_track
                );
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

    fn has_audio_track(&self) -> bool {
        self.audio_track >= 0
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
    pub clock: SessionClock,
    pub mic_buffer: PcmSampleBuffer,
    pub internal_audio_buffer: PcmSampleBuffer,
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
        let clock = SessionClock::new(Arc::clone(&paused));
        // Capacidad máxima ~100 ms a 48 kHz estéreo para evitar cualquier cola atrasada
        let max_samples = ((config.audio_sample_rate.max(8_000) as usize) * 2) / 10;
        let mic_buffer = PcmSampleBuffer::with_max_samples(max_samples);
        let internal_audio_buffer = PcmSampleBuffer::with_max_samples(max_samples);

        let r_clone = Arc::clone(&running);
        let p_clone = Arc::clone(&paused);
        let c_clone = clock.clone();
        let mb_clone = mic_buffer.clone();
        let ib_clone = internal_audio_buffer.clone();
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
                    c_clone,
                    mb_clone,
                    ib_clone,
                );
                unsafe {
                    ndk_sys::ASurfaceTexture_release(st_ptr);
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
            clock,
            mic_buffer,
            internal_audio_buffer,
            worker: Some(worker),
        })
    }

    pub fn set_paused(&self, is_paused: bool) {
        self.clock.set_paused(is_paused);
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
            raw_env as *mut _,
            surface_texture_obj.as_raw() as _,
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
    clock: SessionClock,
    mic_buffer: PcmSampleBuffer,
    internal_buffer: PcmSampleBuffer,
) -> Result<(), RecorderError> {
    // 1. Crear codificador de vídeo hardware (con fallback HEVC -> H.264 y tamaño nativo -> múltiplo de 16)
    let (video_codec, used_codec, actual_width, actual_height) = create_video_encoder(config)?;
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
            actual_width,
            actual_height,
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
    let audio_track_ready = Arc::new(AtomicBool::new(!expect_audio));
    let pipeline_started = Arc::new(AtomicBool::new(false));

    let mut mic_handle = None;
    let mut audio_handle = None;
    if expect_audio {
        if config.audio_mode.uses_microphone() {
            match android_aaudio::spawn_mic_capture(
                config.audio_sample_rate,
                2,
                Arc::clone(&running),
                Arc::clone(&paused),
                mic_buffer.clone(),
            ) {
                Ok(h) => mic_handle = Some(h),
                Err(e) => warn!("No se pudo abrir AAudio micrófono, continuando sin mic: {e}"),
            }
        }

        let muxer_for_audio = Arc::clone(&shared_muxer);
        let r_audio = Arc::clone(&running);
        let c_audio = clock.clone();
        let ready_flag = Arc::clone(&audio_track_ready);
        let started_flag = Arc::clone(&pipeline_started);
        let mb_for_audio = mic_buffer.clone();
        let ib_for_audio = internal_buffer.clone();
        let cfg_clone = config.clone();
        audio_handle = Some(
            std::thread::Builder::new()
                .name("velocerec-aac-audio".into())
                .spawn(move || {
                    if let Err(err) = run_aac_audio_loop(
                        &cfg_clone,
                        &r_audio,
                        &c_audio,
                        &ready_flag,
                        &started_flag,
                        &mb_for_audio,
                        &ib_for_audio,
                        &muxer_for_audio,
                    ) {
                        warn!("Hilo codificador AAC terminó con aviso: {err}");
                    }
                })
                .map_err(|e| RecorderError::AudioError(format!("No se pudo lanzar hilo AAC: {e}")))?,
        );

        // Esperar brevemente (máx ~150 ms) a que el encoder AAC registre su pista en AMediaMuxer
        // para que ni el primer keyframe de vídeo ni el audio inicial queden desfasados.
        let wait_deadline = Instant::now() + Duration::from_millis(150);
        while running.load(Ordering::Relaxed)
            && !audio_track_ready.load(Ordering::Acquire)
            && Instant::now() < wait_deadline
        {
            std::thread::sleep(Duration::from_millis(3));
        }
    }

    // Anclar el reloj compartido en t = 0 justo antes de comenzar la captura sincronizada
    mic_buffer.clear();
    internal_buffer.clear();
    clock.reset();
    pipeline_started.store(true, Ordering::Release);

    // 5. Bucle principal de render OpenGL ES + drenado de vídeo H.264/HEVC
    let frame_interval = Duration::from_nanos(config.frame_interval_ns());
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
        let is_paused = clock.is_paused();

        if is_paused {
            drain_video_encoder(video_codec, &shared_muxer, false);
            std::thread::sleep(Duration::from_millis(25));
        } else {
            let update_res = unsafe { ndk_sys::ASurfaceTexture_updateTexImage(surface_texture) };
            if update_res == 0 {
                unsafe {
                    ndk_sys::ASurfaceTexture_getTransformMatrix(
                        surface_texture,
                        tex_matrix.as_mut_ptr(),
                    );
                }
                let pts_ns = clock.elapsed_ns();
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

            let bytes_written = shared_muxer.lock().bytes_written;
            bridge.emit_telemetry(&LiveTelemetry {
                is_recording: true,
                is_paused,
                elapsed_ms: clock.elapsed_ms(),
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

    drop(renderer);
    unsafe {
        let _ = ndk_sys::ASurfaceTexture_detachFromGLContext(surface_texture);
        let _ = ndk_sys::AMediaCodec_stop(video_codec);
        let _ = ndk_sys::AMediaCodec_delete(video_codec);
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
) -> Result<(*mut ndk_sys::AMediaCodec, VideoCodec, i32, i32), RecorderError> {
    let candidates = match config.codec {
        VideoCodec::Hevc => [VideoCodec::Hevc, VideoCodec::H264].as_slice(),
        VideoCodec::H264 => [VideoCodec::H264].as_slice(),
    };

    let aligned_w = align_to_16(config.width).max(256);
    let aligned_h = align_to_16(config.height).max(256);
    let size_candidates: [(i32, i32); 2] = if aligned_w == config.width && aligned_h == config.height {
        [(config.width, config.height), (config.width, config.height)]
    } else {
        [(config.width, config.height), (aligned_w, aligned_h)]
    };

    for &candidate in candidates {
        let attempts = if size_candidates[0] == size_candidates[1] {
            &size_candidates[..1]
        } else {
            &size_candidates[..]
        };

        for &(try_w, try_h) in attempts {
            let mime = CString::new(candidate.mime_type()).unwrap();
            let codec = unsafe { ndk_sys::AMediaCodec_createEncoderByType(mime.as_ptr()) };
            if codec.is_null() {
                warn!("No se encontró encoder para {}", candidate.mime_type());
                break;
            }

            let fmt = unsafe { ndk_sys::AMediaFormat_new() };
            unsafe {
                ndk_sys::AMediaFormat_setString(fmt, c"mime".as_ptr(), mime.as_ptr());
                ndk_sys::AMediaFormat_setInt32(fmt, c"width".as_ptr(), try_w);
                ndk_sys::AMediaFormat_setInt32(fmt, c"height".as_ptr(), try_h);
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
                    try_w,
                    try_h,
                    config.fps,
                    config.video_bitrate
                );
                return Ok((codec, candidate, try_w, try_h));
            }

            warn!(
                "Falló AMediaCodec_configure para {} ({}x{}): {:?}",
                candidate.mime_type(),
                try_w,
                try_h,
                status
            );
            unsafe { ndk_sys::AMediaCodec_delete(codec) };
        }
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

/// Envía un bloque PCM completo al encoder AAC sin truncar muestras si el búfer de entrada es menor.
fn queue_pcm_to_aac(
    codec: *mut ndk_sys::AMediaCodec,
    running: &AtomicBool,
    shared_muxer: &Arc<Mutex<SharedMuxer>>,
    samples: &[i16],
    base_pts_us: u64,
    sample_rate: u64,
) -> u64 {
    let total_bytes = samples.len() * 2;
    let mut offset_bytes: usize = 0;
    let mut max_pts_used = base_pts_us;

    while offset_bytes < total_bytes && running.load(Ordering::Relaxed) {
        let input_idx = unsafe { ndk_sys::AMediaCodec_dequeueInputBuffer(codec, 10_000) } as isize;
        if input_idx < 0 {
            drain_audio_encoder(codec, shared_muxer, false);
            continue;
        }

        let mut cap: usize = 0;
        let buf = unsafe {
            ndk_sys::AMediaCodec_getInputBuffer(codec, input_idx as usize, &mut cap)
        };
        if buf.is_null() || cap == 0 {
            break;
        }

        // Mantener alineación a múltiplos de 4 bytes (1 frame estéreo = 2 * i16)
        let aligned_cap = (cap & !3).max(4);
        let byte_len = (total_bytes - offset_bytes).min(aligned_cap);
        let src_ptr = unsafe { (samples.as_ptr() as *const u8).add(offset_bytes) };
        unsafe {
            std::ptr::copy_nonoverlapping(src_ptr, buf, byte_len);
        }

        let frames_before = (offset_bytes / 4) as u64;
        let sub_pts_us = base_pts_us + (frames_before * 1_000_000) / sample_rate.max(8_000);
        max_pts_used = sub_pts_us;

        unsafe {
            ndk_sys::AMediaCodec_queueInputBuffer(
                codec,
                input_idx as usize,
                0,
                byte_len,
                sub_pts_us,
                0,
            );
        }
        offset_bytes += byte_len;
        drain_audio_encoder(codec, shared_muxer, false);
    }

    max_pts_used
}

#[allow(clippy::too_many_arguments)]
fn run_aac_audio_loop(
    config: &RecordingConfig,
    running: &AtomicBool,
    clock: &SessionClock,
    audio_track_ready: &AtomicBool,
    pipeline_started: &AtomicBool,
    mic_buffer: &PcmSampleBuffer,
    internal_buffer: &PcmSampleBuffer,
    shared_muxer: &Arc<Mutex<SharedMuxer>>,
) -> Result<(), RecorderError> {
    let codec = unsafe { ndk_sys::AMediaCodec_createEncoderByType(c"audio/mp4a-latm".as_ptr()) };
    if codec.is_null() {
        audio_track_ready.store(true, Ordering::Release);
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
        audio_track_ready.store(true, Ordering::Release);
        return Err(RecorderError::AudioError(format!(
            "AMediaCodec_configure (AAC) falló: {:?}",
            status
        )));
    }

    unsafe { ndk_sys::AMediaCodec_start(codec) };

    let sample_rate = config.audio_sample_rate.max(8_000) as u64;
    let frame_dur_us = (1024u64 * 1_000_000u64) / sample_rate;

    // Empujar exactamente 1 frame silencioso para disparar OUTPUT_FORMAT_CHANGED sin acumular cola
    let warmup_silence = vec![0i16; AAC_FRAME_STEREO_SAMPLES];
    let _ = queue_pcm_to_aac(codec, running, shared_muxer, &warmup_silence, 0, sample_rate);
    let warmup_deadline = Instant::now() + Duration::from_millis(120);
    while running.load(Ordering::Relaxed)
        && !shared_muxer.lock().has_audio_track()
        && Instant::now() < warmup_deadline
    {
        drain_audio_encoder(codec, shared_muxer, false);
        std::thread::sleep(Duration::from_millis(2));
    }
    audio_track_ready.store(true, Ordering::Release);

    // Esperar a que el hilo de vídeo reinicie el SessionClock en t = 0
    while running.load(Ordering::Relaxed) && !pipeline_started.load(Ordering::Acquire) {
        std::thread::sleep(Duration::from_millis(1));
    }

    // Empezamos el siguiente timestamp inmediatamente después del frame de arranque (o en el reloj actual)
    let mut next_pts_us: u64 = frame_dur_us;
    let mut last_queued_pts_us: u64 = 0;

    while running.load(Ordering::Relaxed) {
        if clock.is_paused() {
            drain_audio_encoder(codec, shared_muxer, false);
            std::thread::sleep(Duration::from_millis(15));
            continue;
        }

        let now_us = clock.elapsed_us();

        // No adelantarse al reloj de vídeo para evitar que el audio quede corrido hacia adelante
        if next_pts_us > now_us + frame_dur_us {
            drain_audio_encoder(codec, shared_muxer, false);
            std::thread::sleep(Duration::from_millis(4));
            continue;
        }

        // Recortar latencia vieja acumulada (> ~42 ms) para que el audio nunca quede atrasado
        let max_buffered_samples = AAC_FRAME_STEREO_SAMPLES * 2;
        if mic_buffer.len() > max_buffered_samples {
            mic_buffer.trim_to_recent(max_buffered_samples);
        }
        if internal_buffer.len() > max_buffered_samples {
            internal_buffer.trim_to_recent(max_buffered_samples);
        }

        let need_mic = config.audio_mode.uses_microphone();
        let need_int = config.audio_mode.uses_internal();

        let mic_ready = !need_mic || mic_buffer.len() >= AAC_FRAME_STEREO_SAMPLES;
        let int_ready = !need_int || internal_buffer.len() >= AAC_FRAME_STEREO_SAMPLES;
        let slot_overdue = now_us >= next_pts_us + frame_dur_us + 15_000;

        if !(mic_ready && int_ready) && !slot_overdue {
            drain_audio_encoder(codec, shared_muxer, false);
            std::thread::sleep(Duration::from_millis(3));
            continue;
        }

        // Extraer muestras disponibles para este bloque de 1024 frames estéreo
        let mic_chunk = if need_mic {
            mic_buffer.pop_up_to(AAC_FRAME_STEREO_SAMPLES)
        } else {
            None
        };
        let int_chunk = if need_int {
            internal_buffer.pop_up_to(AAC_FRAME_STEREO_SAMPLES)
        } else {
            None
        };

        let mut frame_pcm = match (mic_chunk, int_chunk) {
            (Some(m), Some(i)) => mix_pcm16_saturating(&m, &i),
            (Some(m), None) => m,
            (None, Some(i)) => i,
            (None, None) => vec![0i16; AAC_FRAME_STEREO_SAMPLES],
        };

        if frame_pcm.len() < AAC_FRAME_STEREO_SAMPLES {
            frame_pcm.resize(AAC_FRAME_STEREO_SAMPLES, 0);
        }

        // Si hubo una pausa o hueco inicial de captura, alinear PTS al reloj real del vídeo
        if now_us > next_pts_us + frame_dur_us * 2 {
            next_pts_us = now_us.saturating_sub(frame_dur_us);
        }
        let send_pts = next_pts_us.max(last_queued_pts_us + 1);

        last_queued_pts_us = queue_pcm_to_aac(
            codec,
            running,
            shared_muxer,
            &frame_pcm,
            send_pts,
            sample_rate,
        );
        next_pts_us = send_pts + frame_dur_us;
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
    let max_iter = if end_of_stream { 60 } else { 16 };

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
