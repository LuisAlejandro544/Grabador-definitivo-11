# Contexto Técnico para IA (`AI_CONTEXT.md`)

## 1. Propósito del Sistema
**VeloceRec Studio** busca ofrecer una arquitectura de grabación móvil de nivel cercano a un grabador de PC (pipeline desacoplado en GPU, codificación hardware dedicada, mezcla de audio multicanal y telemetría en vivo), operando estrictamente dentro de las capacidades y restricciones oficiales de **Android 9.0 (API 28) hasta Android 16 (API 36)**.

## 2. Contrato de Flujo Kotlin <-> Rust (Invariante Crítico)
1. El usuario pulsa **Grabar** en `:feature:studio`.
2. `RecorderViewModel` llama inmediatamente a `RustNativeBridge.requestStartFromRust(config)`.
3. **Rust (`lib.rs` -> `bridge.rs`)** valida la configuración y llama a `KotlinBridge::request_capture_permission` vía JNI, invocando `onRustRequestsPermission(...)` en Kotlin.
4. Kotlin (`MainActivity`) solicita permisos en tiempo de ejecución (`RECORD_AUDIO` si no es Mudo, `POST_NOTIFICATIONS`, `WRITE_EXTERNAL_STORAGE` en API 28) y lanza el diálogo del sistema `MediaProjectionManager.createScreenCaptureIntent()`.
5. Solo si el usuario concede el permiso, `RecorderViewModel` ejecuta la cuenta regresiva configurada y luego arranca `ScreenCaptureService`, que crea el `SurfaceTexture(false)`, abre el descriptor MP4 (`OutputTarget`), crea el `VirtualDisplay` y llama a `RustNativeBridge.startNativePipeline(fd, surfaceTexture, config)`.
6. **Rust (`encoder.rs` + `gl_renderer.rs` + `audio.rs`)** toma el control completo en hilos nativos con un `SessionClock` único:
   - Obtiene `ANativeWindow*` de `AMediaCodec_createInputSurface`.
   - Carga `libEGL.so` y `libGLESv2.so` dinámicamente; intenta **OpenGL ES 3.0** (`EGL_CONTEXT_CLIENT_VERSION = 3`, `#version 300 es`, VAO) y cae automáticamente a **OpenGL ES 2.0** (`EGL_CONTEXT_CLIENT_VERSION = 2`, `#version 100`) si falla o si se solicita fallback.
   - Adjunta `ASurfaceTexture` al contexto EGL de Rust (`ASurfaceTexture_attachToGLContext`) para renderizar zero-copy.
   - Inicia `AAudio` (micrófono con ajuste automático de tasa/canales) y/o ingiere PCM de audio interno enviado desde Kotlin (`API 29+`) en búferes acotados `PcmSampleBuffer`, codifica AAC sincronizado con `SessionClock` y multiplexa todo a MP4 con `AMediaMuxer`.

## 3. Versiones Exactas y Peculiaridades de API
- **Rust `1.100.1` (`edition = "2024"`)**:
  - `cargo::unused_dependencies` está activo por defecto: las dependencias exclusivas de Android (`glow`, `khronos-egl`, `libloading`, `ndk-sys`, `android_logger`) deben permanecer bajo `[target.'cfg(target_os = "android")'.dependencies]` sin metadata semver extra (`ndk-sys = "0.6.0"`).
- **`ndk-sys 0.6.0`**:
  - Las constantes de enums nombrados viven bajo su tipo (`ndk_sys::media_status_t::AMEDIA_OK`, `ndk_sys::OutputFormat::AMEDIAMUXER_OUTPUT_FORMAT_MPEG_4`).
  - Los alias `ndk_sys::JNIEnv` y `ndk_sys::jobject` son privados dentro del crate; usar `as *mut _` / `as _` al pasar punteros desde `jni 0.22.5`.
- **`jni 0.22.5`**:
  - Usa `EnvUnowned<'caller>` + `unowned_env.with_env(|env| ...).resolve::<ThrowRuntimeExAndDefault>()`.
  - `jboolean` es `bool` en Rust (no `u8`).
  - `env.throw_new` exige `AsRef<JNIStr>` (`jni_str!(...)` o `JNIString::new(...)`), no `JString`.
  - Los arrays primitivos usan métodos propios (`samples.get_region(env, 0, &mut buf)`).
- **`cargo-ndk 4.1.2`**:
  - El nivel de API Android se pasa con `--platform 28` (o `-P 28`), **nunca** `-p 28` (`-p` pertenece a `--package` de Cargo).
- **Android Gradle Plugin `9.5.3` + Gradle `9.9.4` + Kotlin `2.5.0`**:
  - AGP 9.x trae Kotlin integrado: **no** aplicar `org.jetbrains.kotlin.android` en módulos Android.
  - En `/android/build.gradle.kts` se declara `alias(libs.plugins.kotlin.jvm) apply false` para alinear el compilador Kotlin integrado a `2.5.0` junto a `org.jetbrains.kotlin.plugin.compose`.
  - Compose BOM `2026.12.00` requiere `compileSdk { version = release(37) { minorApiLevel = 2 } }` en todos los módulos (`platforms;android-37.2`).
  - Solo se empaquetan ABIs móviles ARM (`armeabi-v7a` y `arm64-v8a`); no incluir `x86` ni `x86_64`.

## 4. Limitaciones de Android a Recordar Antes de Añadir Funciones
- **API 28 (Android 9)**: Soporta `ASurfaceTexture`, `AAudio` y `AMediaCodec_createInputSurface`, pero **no** soporta `AudioPlaybackCaptureConfiguration` ni `MediaStore.IS_PENDING`. Cualquier funcionalidad nueva de API 29+ debe protegerse con `Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q`.
- **Restricciones de entorno**: El entorno web del sandbox solo ejecuta Vite (`src/App.tsx` debe seguir siendo un `Hello World` mínimo) y no contiene `cargo` ni `gradle`; la compilación Android/Rust se valida en `.github/workflows/build-apk.yml`.
