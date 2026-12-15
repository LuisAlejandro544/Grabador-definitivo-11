# VeloceRec Studio — Grabador de Pantalla de Nivel PC en Móvil (Kotlin + Rust)

**VeloceRec Studio** es un grabador de pantalla móvil deliberadamente **complejo y de ingeniería avanzada**, diseñado con la meta de acercarse a la arquitectura y capacidades de un grabador profesional de escritorio/PC (como OBS o ShadowPlay en pipeline nativo), **respetando de forma realista las limitaciones técnicas y de seguridad de Android** desde **Android 9.0 (API 28)** en adelante.

## Visión y Alcance Técnico

En lugar de ser un grabador básico que delega todo a `MediaRecorder` en Java/Kotlin, VeloceRec separa la interfaz de la ingeniería multimedia:

- **Control nativo en Rust (`1.100.1`, Edition `2024`)**: Rust gobierna el ciclo de captura, valida parámetros, **solicita los permisos a Kotlin vía JNI (`jni 0.22.5`)**, administra hilos en tiempo real y orquesta GPU + codificación + multiplexado.
- **Renderizado GPU Zero-Copy (`OpenGL ES 3.0` con fallback automático a `OpenGL ES 2.0`)**: Recibe los fotogramas de `VirtualDisplay` a través de `ASurfaceTexture` (`API 28+`) y los dibuja sobre la superficie `ANativeWindow` de `AMediaCodec`, negociando contexto ES 3.0 (`GLSL 300 es` + VAO) y cayendo a ES 2.0 (`GLSL 100`) en GPUs antiguas.
- **Codificación y Multiplexado Hardware (`AMediaCodec` + `AMediaMuxer`)**: Codifica vídeo `H.264 (AVC)` o `H.265 (HEVC)` y audio `AAC-LC` escribiendo directamente al descriptor MP4.
- **Audio Nativo (`AAudio` + Mezclador PCM)**: Captura micrófono a baja latencia desde Rust (`AAudio`) y en Android 10+ (`API 29+`) permite mezclar audio interno del sistema mediante `AudioPlaybackCaptureConfiguration`.
- **Interfaz Modular Jetpack Compose (`Kotlin 2.5.0`, `AGP 9.5.3`)**: Múltiples pantallas dedicadas (`Estudio`, `Biblioteca`, `Motor y Calidad`), popups de ajuste rápido, animaciones fluidas y cambio de tema Oscuro / Claro.

## Limitaciones Reales de Android Frente a PC (Diseño Consciente)

| Capacidad estilo PC | Realidad en Android | Cómo lo resuelve VeloceRec |
| :--- | :--- | :--- |
| Captura directa de framebuffer / escritorio | Prohibido sin root; exige `MediaProjection` y consentimiento explícito cada sesión | Rust solicita el permiso a Kotlin por JNI y recibe un `SurfaceTexture` conectado al `VirtualDisplay`. |
| Mezcla ilimitada de dispositivos de audio | Audio interno solo existe desde Android 10 (`API 29+`) y algunas apps bloquean `ALLOW_CAPTURE_BY_NONE` | `minSdk` se mantiene en **Android 9 (API 28)** usando `AAudio` para micrófono y habilitando audio interno de forma condicional en `API 29+`. |
| Acceso libre al sistema de archivos | Scoped Storage obligatorio desde Android 10+ | `RecordingsRepository` usa `MediaStore` (`IS_PENDING`) en API 29+ y almacenamiento legado + `MediaScannerConnection` en API 28. |
| Procesos en segundo plano ilimitados | Android 14+ exige `foregroundServiceType` y `MediaProjection.Callback` | `ScreenCaptureService` declara `mediaProjection\|microphone`, notificación persistente y callbacks oficiales. |
| GPU homogénea | Amplia fragmentación de drivers móviles (32 y 64 bits) | Carga dinámica de `libEGL.so`, negociación ES 3.0 -> ES 2.0 y compilación nativa para `arm64-v8a` y `armeabi-v7a` (solo móviles ARM, sin arquitecturas de PC). |

## Compilación y Descarga del APK

El repositorio incluye un workflow automatizado en `.github/workflows/build-apk.yml` que:
1. Verifica el código Rust en host (`cargo check`, `cargo test --lib`).
2. Verifica el motor OpenGL ES y NDK en arquitecturas ARM móviles (`cargo ndk -t arm64-v8a -t armeabi-v7a --platform 28 check`).
3. Ejecuta `gradle assembleDebug` en `android/`, compilando automáticamente los `.so` nativos mediante la tarea `cargoNdkBuild` y publicando el APK instalable como artefacto.

*(Nota del entorno: la raíz web `/src/App.tsx` mantiene únicamente un `Hello World` mínimo para compatibilidad con el entorno de desarrollo web).*
