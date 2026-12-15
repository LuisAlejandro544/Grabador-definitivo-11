//! Módulo puente JNI (Rust <-> Kotlin) utilizando `jni` 0.22.5.
//!
//! Lógica contenida aquí:
//! - Almacena la instancia de `JavaVM` y la referencia global (`Global<JObject<'static>>`)
//!   al objeto callback de Kotlin (`RustRecorderCallback`).
//! - Permite que **Rust solicite los permisos de grabación a Kotlin**
//!   (`onRustRequestsMediaProjectionPermission`), inicie/detenga el flujo y envíe
//!   telemetría en tiempo real (FPS, versión OpenGL ES 3.0/2.0 activa, bytes escritos).
//! - Todos los hilos nativos se adjuntan con `vm.attach_current_thread(|env| ...)`
//!   siguiendo las reglas de seguridad de memoria y excepciones de `jni` 0.22.

use std::sync::Arc;

use jni::objects::{Global, JObject, JValue};
use jni::{JavaVM, jni_sig, jni_str};
use log::{error, info};
use parking_lot::Mutex;

use crate::config::{ActiveGlVersion, LiveTelemetry, RecorderError};

/// Puente thread-safe para invocar métodos de Kotlin desde cualquier hilo de Rust.
#[derive(Clone)]
pub struct KotlinBridge {
    inner: Arc<BridgeInner>,
}

struct BridgeInner {
    vm: Mutex<Option<JavaVM>>,
    callback: Mutex<Option<Global<JObject<'static>>>>,
}

impl KotlinBridge {
    pub fn new() -> Self {
        Self {
            inner: Arc::new(BridgeInner {
                vm: Mutex::new(None),
                callback: Mutex::new(None),
            }),
        }
    }

    /// Registra la `JavaVM` y la referencia global al callback de Kotlin.
    pub fn register_callback(
        &self,
        vm: JavaVM,
        callback: Global<JObject<'static>>,
    ) {
        *self.inner.vm.lock() = Some(vm);
        *self.inner.callback.lock() = Some(callback);
        info!("KotlinBridge: callback nativo registrado correctamente.");
    }

    /// Libera la referencia global al destruir el motor.
    pub fn clear_callback(&self) {
        *self.inner.callback.lock() = None;
    }

    /// Invocado por Rust para pedirle a Kotlin que solicite el permiso `MediaProjection`
    /// (y micrófono si aplica) al usuario antes de iniciar el pipeline de grabación.
    pub fn request_capture_permission(
        &self,
        width: i32,
        height: i32,
        fps: i32,
        video_bitrate: i32,
        audio_mode: i32,
    ) -> Result<(), RecorderError> {
        let vm = self
            .inner
            .vm
            .lock()
            .clone()
            .ok_or_else(|| RecorderError::JniError("JavaVM no inicializada".into()))?;
        let cb_guard = self.inner.callback.lock();
        let callback = cb_guard
            .as_ref()
            .ok_or_else(|| RecorderError::JniError("Callback de Kotlin no registrado".into()))?;

        vm.attach_current_thread(|env| -> jni::errors::Result<()> {
            env.call_method(
                callback,
                jni_str!("onRustRequestsPermission"),
                jni_sig!("(IIIII)V"),
                &[
                    JValue::Int(width),
                    JValue::Int(height),
                    JValue::Int(fps),
                    JValue::Int(video_bitrate),
                    JValue::Int(audio_mode),
                ],
            )?;
            Ok(())
        })
        .map_err(|e| RecorderError::JniError(e.to_string()))
    }

    /// Notifica a Kotlin qué versión de OpenGL ES se negoció (3.0 o fallback a 2.0).
    pub fn notify_gl_negotiated(&self, version: ActiveGlVersion) {
        let Some(vm) = self.inner.vm.lock().clone() else {
            return;
        };
        let cb_guard = self.inner.callback.lock();
        let Some(callback) = cb_guard.as_ref() else {
            return;
        };

        let res = vm.attach_current_thread(|env| -> jni::errors::Result<()> {
            let label = env.new_string(version.label())?;
            env.call_method(
                callback,
                jni_str!("onGlVersionNegotiated"),
                jni_sig!("(ILjava/lang/String;)V"),
                &[
                    JValue::Int(version.major_version()),
                    JValue::Object(&label),
                ],
            )?;
            Ok(())
        });
        if let Err(err) = res {
            error!("Error notificando versión GL a Kotlin: {err}");
        }
    }

    /// Envía métricas de grabación en vivo (tiempo, FPS, bytes, GL) hacia Kotlin.
    pub fn emit_telemetry(&self, stats: &LiveTelemetry) {
        let Some(vm) = self.inner.vm.lock().clone() else {
            return;
        };
        let cb_guard = self.inner.callback.lock();
        let Some(callback) = cb_guard.as_ref() else {
            return;
        };

        let res = vm.attach_current_thread(|env| -> jni::errors::Result<()> {
            let codec_str = env.new_string(&stats.active_codec)?;
            env.call_method(
                callback,
                jni_str!("onTelemetryUpdate"),
                jni_sig!("(JJJFZLjava/lang/String;I)V"),
                &[
                    JValue::Long(stats.elapsed_ms as i64),
                    JValue::Long(stats.frames_rendered as i64),
                    JValue::Long(stats.bytes_written as i64),
                    JValue::Float(stats.current_fps),
                    JValue::Bool(stats.is_paused),
                    JValue::Object(&codec_str),
                    JValue::Int(stats.active_gl_major),
                ],
            )?;
            Ok(())
        });
        if let Err(err) = res {
            error!("Error enviando telemetría a Kotlin: {err}");
        }
    }

    /// Notifica a Kotlin cuando la grabación finaliza o ocurre un error controlado.
    pub fn notify_recording_stopped(&self, success: bool, message: &str) {
        let Some(vm) = self.inner.vm.lock().clone() else {
            return;
        };
        let cb_guard = self.inner.callback.lock();
        let Some(callback) = cb_guard.as_ref() else {
            return;
        };

        let res = vm.attach_current_thread(|env| -> jni::errors::Result<()> {
            let msg = env.new_string(message)?;
            env.call_method(
                callback,
                jni_str!("onRecordingStopped"),
                jni_sig!("(ZLjava/lang/String;)V"),
                &[JValue::Bool(success), JValue::Object(&msg)],
            )?;
            Ok(())
        });
        if let Err(err) = res {
            error!("Error notificando cierre de grabación: {err}");
        }
    }
}

impl Default for KotlinBridge {
    fn default() -> Self {
        Self::new()
    }
}
