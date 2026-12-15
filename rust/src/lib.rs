//! Punto de entrada principal del crate nativo `velocerec_core` (Rust 1.100.1).
//!
//! Lógica contenida aquí:
//! - Inicializa `android_logger` para depuración en Logcat bajo la etiqueta `VeloceRecRust`.
//! - Expone funciones JNI (`jni` 0.22.5 con `EnvUnowned` y `.with_env()`) llamadas por Kotlin:
//!   * `nativeInitEngine`: registra el callback de Kotlin para que Rust controle el flujo.
//!   * `nativeRequestStart`: valida parámetros en Rust y solicita el permiso a Kotlin vía JNI.
//!   * `nativeBeginPipeline`: inicia el renderizador OpenGL ES 3.0/2.0, AAudio y AMediaCodec/AMediaMuxer.
//!   * `nativePushInternalAudio`: recibe PCM 16-bit de audio interno (Android 10+) hacia el mezclador.
//!   * `nativeSetPaused` / `nativeStopRecording` / `nativeDestroyEngine`.

pub mod audio;
pub mod bridge;
pub mod config;

#[cfg(target_os = "android")]
pub mod encoder;
#[cfg(target_os = "android")]
pub mod gl_renderer;

use std::sync::OnceLock;

use jni::EnvUnowned;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JObject, JShortArray};
use jni::strings::JNIString;
use jni::sys::{jboolean, jint};
use log::info;
use parking_lot::Mutex;

use crate::bridge::KotlinBridge;
use crate::config::RecordingConfig;

struct EngineState {
    bridge: KotlinBridge,
    #[cfg(target_os = "android")]
    session: Option<encoder::ActiveSession>,
}

static ENGINE: OnceLock<Mutex<EngineState>> = OnceLock::new();

fn engine() -> &'static Mutex<EngineState> {
    ENGINE.get_or_init(|| {
        Mutex::new(EngineState {
            bridge: KotlinBridge::new(),
            #[cfg(target_os = "android")]
            session: None,
        })
    })
}

#[cfg(target_os = "android")]
fn init_logging() {
    use std::sync::Once;
    static ONCE: Once = Once::new();
    ONCE.call_once(|| {
        android_logger::init_once(
            android_logger::Config::default()
                .with_max_level(log::LevelFilter::Info)
                .with_tag("VeloceRecRust"),
        );
    });
}

#[cfg(not(target_os = "android"))]
fn init_logging() {}

/// Registra el objeto callback de Kotlin para que Rust pueda pedir permisos y emitir telemetría.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velocerec_core_rustbridge_RustNativeBridge_nativeInitEngine<
    'caller,
>(
    mut unowned_env: EnvUnowned<'caller>,
    _thiz: JObject<'caller>,
    callback: JObject<'caller>,
) {
    init_logging();
    unowned_env
        .with_env(|env| -> jni::errors::Result<()> {
            let vm = env.get_java_vm()?;
            let global_cb = env.new_global_ref(&callback)?;
            engine().lock().bridge.register_callback(vm, global_cb);
            info!("Motor VeloceRec Rust inicializado.");
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>();
}

/// Rust valida la configuración y le solicita a Kotlin permiso `MediaProjection` + audio.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_velocerec_core_rustbridge_RustNativeBridge_nativeRequestStart<
    'caller,
>(
    mut unowned_env: EnvUnowned<'caller>,
    _thiz: JObject<'caller>,
    width: jint,
    height: jint,
    fps: jint,
    video_bitrate: jint,
    audio_bitrate: jint,
    sample_rate: jint,
    codec_code: jint,
    audio_mode: jint,
    prefer_gles3: jboolean,
    force_gles2: jboolean,
) -> jboolean {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jboolean> {
            let cfg = RecordingConfig::validated(
                width,
                height,
                fps,
                video_bitrate,
                audio_bitrate,
                sample_rate,
                codec_code,
                audio_mode,
                prefer_gles3,
                force_gles2,
            );

            match cfg {
                Ok(valid) => {
                    let bridge = engine().lock().bridge.clone();
                    if let Err(err) = bridge.request_capture_permission(
                        valid.width,
                        valid.height,
                        valid.fps,
                        valid.video_bitrate,
                        valid.audio_mode as i32,
                    ) {
                        let msg = JNIString::new(err.to_string());
                        env.throw_new(
                            jni::jni_str!("java/lang/IllegalStateException"),
                            &msg,
                        )?;
                        return Ok(false);
                    }
                    Ok(true)
                }
                Err(err) => {
                    let msg = JNIString::new(err.to_string());
                    env.throw_new(
                        jni::jni_str!("java/lang/IllegalArgumentException"),
                        &msg,
                    )?;
                    Ok(false)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// Una vez que Kotlin obtuvo el permiso y el FileDescriptor MP4, Rust toma el control total
/// y arranca el renderizador OpenGL ES 3.0/2.0 + codificador + muxer.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_velocerec_core_rustbridge_RustNativeBridge_nativeBeginPipeline<
    'caller,
>(
    mut unowned_env: EnvUnowned<'caller>,
    _thiz: JObject<'caller>,
    fd: jint,
    surface_texture: JObject<'caller>,
    width: jint,
    height: jint,
    fps: jint,
    video_bitrate: jint,
    audio_bitrate: jint,
    sample_rate: jint,
    codec_code: jint,
    audio_mode: jint,
    prefer_gles3: jboolean,
    force_gles2: jboolean,
) -> jboolean {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jboolean> {
            let valid = match RecordingConfig::validated(
                width,
                height,
                fps,
                video_bitrate,
                audio_bitrate,
                sample_rate,
                codec_code,
                audio_mode,
                prefer_gles3,
                force_gles2,
            ) {
                Ok(c) => c,
                Err(e) => {
                    let msg = JNIString::new(e.to_string());
                    env.throw_new(
                        jni::jni_str!("java/lang/IllegalArgumentException"),
                        &msg,
                    )?;
                    return Ok(false);
                }
            };

            #[cfg(target_os = "android")]
            {
                let mut guard = engine().lock();
                if guard.session.is_some() {
                    return Ok(false);
                }
                let raw_env = env.get_raw();
                let st_ptr = unsafe { encoder::extract_asurface_texture(raw_env, &surface_texture) };
                let bridge = guard.bridge.clone();
                match encoder::ActiveSession::start(fd, st_ptr, valid, bridge) {
                    Ok(session) => {
                        guard.session = Some(session);
                        Ok(true)
                    }
                    Err(err) => {
                        let msg = JNIString::new(err.to_string());
                        env.throw_new(
                            jni::jni_str!("java/lang/IllegalStateException"),
                            &msg,
                        )?;
                        Ok(false)
                    }
                }
            }

            #[cfg(not(target_os = "android"))]
            {
                let _ = (fd, surface_texture, valid);
                Ok(true)
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// Recibe muestras PCM 16-bit de audio interno capturado por Android 10+ hacia el mezclador en Rust.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velocerec_core_rustbridge_RustNativeBridge_nativePushInternalAudio<
    'caller,
>(
    mut unowned_env: EnvUnowned<'caller>,
    _thiz: JObject<'caller>,
    samples: JShortArray<'caller>,
    length: jint,
) {
    unowned_env
        .with_env(|env| -> jni::errors::Result<()> {
            if length <= 0 {
                return Ok(());
            }
            let len = length as usize;
            let mut buf = vec![0i16; len];
            samples.get_region(env, 0, &mut buf)?;

            #[cfg(target_os = "android")]
            {
                let guard = engine().lock();
                if let Some(ref session) = guard.session {
                    session.internal_audio_queue.push_chunk(buf);
                }
            }
            #[cfg(not(target_os = "android"))]
            {
                let _ = buf;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>();
}

/// Pausa o reanuda el procesamiento de frames y audio en Rust.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velocerec_core_rustbridge_RustNativeBridge_nativeSetPaused<
    'caller,
>(
    _unowned_env: EnvUnowned<'caller>,
    _thiz: JObject<'caller>,
    paused: jboolean,
) {
    #[cfg(target_os = "android")]
    {
        let guard = engine().lock();
        if let Some(ref session) = guard.session {
            session
                .paused
                .store(paused, std::sync::atomic::Ordering::SeqCst);
        }
    }
    #[cfg(not(target_os = "android"))]
    let _ = paused;
}

/// Detiene la grabación, cierra el MP4 y libera OpenGL ES + AMediaCodec de forma ordenada.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velocerec_core_rustbridge_RustNativeBridge_nativeStopRecording<
    'caller,
>(
    _unowned_env: EnvUnowned<'caller>,
    _thiz: JObject<'caller>,
) {
    #[cfg(target_os = "android")]
    {
        let session = engine().lock().session.take();
        if let Some(active) = session {
            active.stop_and_wait();
        }
    }
}

/// Libera referencias JNI globales al destruir la app.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_velocerec_core_rustbridge_RustNativeBridge_nativeDestroyEngine<
    'caller,
>(
    _unowned_env: EnvUnowned<'caller>,
    _thiz: JObject<'caller>,
) {
    #[cfg(target_os = "android")]
    {
        let session = engine().lock().session.take();
        if let Some(active) = session {
            active.stop_and_wait();
        }
    }
    engine().lock().bridge.clear_callback();
}
