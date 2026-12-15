# README_AI — Guía Rápida de Orientación para IAs

Si eres un modelo o agente de programación retomando **VeloceRec Studio**, lee este resumen antes de tocar código:

1. **Qué es este proyecto**: Un grabador de pantalla móvil avanzado en **Kotlin (Compose) + Rust (NDK + OpenGL ES)** que busca replicar capacidades de un grabador de PC (renderizado GPU zero-copy, control de bitrate/FPS/códec, mezcla de audio nativa, telemetría en vivo) **respetando las limitaciones reales de Android 9+ (`minSdk = 28`)** como `MediaProjection`, Scoped Storage, restricciones de `AudioPlaybackCapture` en API < 29 y fragmentación de GPUs.
2. **Dónde está cada cosa**:
   - Motor nativo en Rust: `/rust/src/` (`lib.rs`, `bridge.rs`, `gl_renderer.rs`, `encoder.rs`, `audio.rs`, `config.rs`).
   - App Android modular: `/android/` (`app`, `core/*`, `feature/*`).
   - Integración Gradle -> Rust: `/android/core/rustbridge/build.gradle.kts` (ejecuta `cargo ndk --platform 28 build` para `armeabi-v7a` y `arm64-v8a` con `compileSdk 37.2`).
   - Pipeline de compilación en la nube: `/.github/workflows/build-apk.yml`.
   - Cascarón web mínimo del entorno: `/src/App.tsx` (debe seguir siendo solo `Hello World`).
3. **Trampas comunes ya resueltas (no reintroducir)**:
   - En `jni 0.22.5`, `jboolean` es `bool` (no `u8`), `throw_new` usa `JNIString` / `jni_str!`, y `JShortArray` usa `.get_region(env, ...)`.
   - En `cargo-ndk 4.1.2`, la API de Android es `--platform 28` (no `-p 28`).
   - En `ndk-sys 0.6.0`, usa `ndk_sys::media_status_t::AMEDIA_OK` y `ndk_sys::OutputFormat::AMEDIAMUXER_OUTPUT_FORMAT_MPEG_4`, y convierte punteros JNI con `as *mut _` / `as _` (los alias de `jni_sys` en `ndk_sys` son privados).
   - En `AGP 9.5.3`, Kotlin viene integrado: no agregues el plugin `org.jetbrains.kotlin.android`.
   - En `Cargo.toml`, mantén las dependencias exclusivas de Android bajo `[target.'cfg(target_os = "android")'.dependencies]` sin dependencias sin uso ni metadata `+build` en la versión.
4. **Checklist tras cada edición**:
   - Si editaste archivos web, ejecuta `compile_applet` y `lint_applet`.
   - Si editaste Rust/Android, revisa que `AI_CONTEXT.md`, `STRUCTURE.md` y `.github/workflows/build-apk.yml` sigan alineados antes de que el usuario compile en GitHub Actions desde su teléfono.
