# VeloceRec Studio (Kotlin + Rust + OpenGL ES 3.0 / 2.0)

Grabador de pantalla modular para Android 9.0 (API 28) en adelante, diseñado con **Jetpack Compose** en Kotlin y un motor nativo de captura, renderizado y codificación en **Rust**.

## Arquitectura del proyecto

- **`rust/`** (`velocerec_core`, Rust `1.100.1`, Edition `2024`):
  - `src/lib.rs`: Puente JNI (`jni` `0.22.5`) donde Rust recibe configuración, **solicita el permiso de captura a Kotlin** y gestiona el ciclo de vida.
  - `src/gl_renderer.rs`: Renderizador GPU zero-copy en **OpenGL ES 3.0** (`#version 300 es` + VAO) con **fallback automático a OpenGL ES 2.0** (`#version 100`) mediante `khronos-egl` + `glow`.
  - `src/encoder.rs`: Codificador hardware `AMediaCodec` (`H.264 AVC` / `H.265 HEVC` con fallback) y multiplexado MP4 mediante `AMediaMuxer`.
  - `src/audio.rs`: Captura de micrófono en baja latencia vía `AAudio` y mezclador PCM saturante para audio interno (Android 10+).
  - `src/config.rs`: Validación de resoluciones, bitrate, FPS y tests unitarios (`cargo test`).
- **`android/`** (Gradle `9.6.0`, AGP `9.5.3`, Kotlin `2.5.0`, Compose BOM `2026.12.00`):
  - `:app`: Actividad principal, navegación animada entre pantallas y `ScreenCaptureService`.
  - `:core:model`: Modelos inmutables de dominio.
  - `:core:rustbridge`: Puente JNI y tarea Gradle `cargoNdkBuild` para compilar `armeabi-v7a`, `arm64-v8a`, `x86` y `x86_64`.
  - `:core:data`: Persistencia con DataStore y biblioteca MediaStore compatible desde Android 9.
  - `:core:ui`: Sistema de diseño con temas Oscuro Estudio / Claro Editorial y componentes animados.
  - `:feature:studio`, `:feature:library`, `:feature:settings`: Pantallas dedicadas y popups modales.
- **`.github/workflows/build-apk.yml`**: Workflow automático para ejecutar `cargo check`, `cargo test`, compilar las librerías Rust de 32/64 bits y generar el APK instalable.
