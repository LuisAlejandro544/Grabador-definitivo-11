# Reglas para Agentes y Colaboradores (`AGENTS.md`)

Este proyecto está diseñado como un grabador móvil de alta complejidad (aspirando a funciones de nivel PC dentro de las restricciones de Android). Todo agente o desarrollador debe cumplir estas reglas estrictas:

## 1. Arquitectura y Modularidad
- **No colapsar módulos**: Mantener separados `:app`, `:core:model`, `:core:rustbridge`, `:core:data`, `:core:ui`, `:feature:studio`, `:feature:library` y `:feature:settings`.
- **No mover la lógica de grabación a Kotlin**: La captura de frames GL, codificación `AMediaCodec`, multiplexado `AMediaMuxer` y captura de micrófono `AAudio` pertenecen a **Rust (`rust/src/`)**. No reemplazarlas por `MediaRecorder` en Kotlin.
- **Documentación dentro del código**: Cada archivo `.rs` y `.kt` debe conservar un comentario de cabecera explicando qué lógica y responsabilidad contiene.

## 2. Reglas de Rust y NDK
- **Soporte obligatorio ARM de 32 y 64 bits (sin arquitecturas de PC)**: Usar `usize`/`isize` para `size_t`/`ssize_t` en FFI (`ndk_sys`). No asumir punteros de 64 bits. Compilar siempre para `armeabi-v7a` y `arm64-v8a` (excluir `x86` y `x86_64`).
- **OpenGL ES 3.0 con fallback a 2.0**: Cualquier mejora gráfica en `gl_renderer.rs` debe mantener dos rutas de shaders (`#version 300 es` con VAO y `#version 100` sin VAO) para no romper GPUs ES 2.0.
- **Licencias**: No introducir dependencias con licencias copyleft (GPL/AGPL/LGPL) ni licencias que obliguen a abrir el código del proyecto.
- **Cargo y CI**: Al no existir toolchain Android/Rust en el sandbox web, usar `cargo check`, `cargo test --lib`, `cargo ndk --platform 28 check` y `cargo clean` en `.github/workflows/build-apk.yml`.

## 3. Reglas de Android / UI / Web
- **`minSdk = 28` (Android 9)**: Respetar compatibilidad con API 28 en permisos (`WRITE_EXTERNAL_STORAGE` con `maxSdkVersion="28"`), `MediaStore` y captura de audio (`AudioPlaybackCapture` protegido para API 29+).
- **Hilos y Coroutines**: Nunca ejecutar operaciones de disco, MediaStore o JNI bloqueante en el hilo principal (`Dispatchers.Main`). Usar `Dispatchers.IO` o hilos dedicados de Rust.
- **Diseño UI**: No reducir la app a minimalismo extremo ni juntar todo en una pantalla única. Mantener pantallas separadas, botones de navegación visibles, animaciones fluidas, tema Oscuro/Claro y popups para ajustes puntuales.
- **Entorno Web**: Mantener `src/App.tsx` como un `Hello World` mínimo para que `npm run build` y `tsc --noEmit` sigan pasando sin interferencias.
- **Marcas registradas**: Evitar nombres comerciales protegidos en paquetes, archivos o recursos.
