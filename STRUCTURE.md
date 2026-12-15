# Estructura del Proyecto (`STRUCTURE.md`)

Este repositorio combina un núcleo nativo en **Rust** (`rust/`), una aplicación Android modular en **Kotlin + Jetpack Compose** (`android/`), un workflow de compilación continua (`.github/workflows/`) y un cascarón web mínimo (`src/`) requerido por el entorno de desarrollo.

```text
.
├── .github/
│   └── workflows/
│       └── build-apk.yml              # CI: verifica Rust (host + ABIs ARM Android) y compila el APK
│
├── rust/                              # Motor nativo de grabación (Rust 1.100.1, Edition 2024)
│   ├── rust-toolchain.toml            # Fija Rust 1.100.1 y los targets móviles ARM (32/64 bits)
│   ├── Cargo.toml                     # Dependencias mínimas MIT/Apache-2.0
│   ├── build.rs                       # Enlaza librerías NDK (-landroid, -lmediandk, -laaudio, -lEGL, -lGLESv2)
│   └── src/
│       ├── lib.rs                     # Exportaciones JNI (jni 0.22.5) y estado global del motor
│       ├── bridge.rs                  # Despachador de callbacks hacia Kotlin (permisos, GL, telemetría)
│       ├── config.rs                  # Validación de resolución/FPS/bitrate, orden de fallback GL + tests
│       ├── gl_renderer.rs             # Renderizador EGL + OpenGL ES 3.0 con fallback automático a ES 2.0
│       ├── encoder.rs                 # Codificador hardware AMediaCodec (H.264/HEVC + AAC) y AMediaMuxer MP4
│       └── audio.rs                   # Captura AAudio de micrófono + cola/mezclador PCM 16-bit + tests
│
├── android/                           # Aplicación Android modular (Gradle 9.9.4, AGP 9.5.3, Kotlin 2.5.0)
│   ├── gradle/
│   │   ├── libs.versions.toml         # Catálogo central de versiones 2026
│   │   └── wrapper/gradle-wrapper.properties
│   ├── gradlew / gradle.properties / settings.gradle.kts / build.gradle.kts
│   │
│   ├── core/
│   │   ├── model/                     # Modelos de dominio inmutables (RecorderConfig, Telemetry, RecordingItem)
│   │   ├── rustbridge/                # RustNativeBridge.kt + tarea Gradle cargoNdkBuild (32 y 64 bits)
│   │   ├── data/                      # RecorderSettingsRepository (DataStore) y RecordingsRepository (MediaStore)
│   │   └── ui/                        # VeloceTheme (Oscuro/Claro) y componentes animados en Compose
│   │
│   ├── feature/
│   │   ├── studio/                    # Pantalla Estudio (consola de grabación, telemetría y popups rápidos)
│   │   ├── library/                   # Pantalla Biblioteca (listado MP4, reproducir, compartir, eliminar)
│   │   └── settings/                  # Pantalla Motor y Calidad (bitrate, FPS, códec, audio, OpenGL ES, tema)
│   │
│   └── app/                           # Módulo ejecutable :app
│       ├── build.gradle.kts           # minSdk 28 (Android 9), compileSdk 37.2, targetSdk 36, ARM 32/64 bits
│       └── src/main/
│           ├── AndroidManifest.xml    # Permisos y ForegroundService (mediaProjection|microphone)
│           └── java/com/velocerec/studio/
│               ├── MainActivity.kt              # Permisos, escucha de peticiones de Rust y navegación
│               ├── RecorderViewModel.kt         # Coordinación reactiva con Coroutines y StateFlow
│               └── service/ScreenCaptureService.kt # VirtualDisplay, SurfaceTexture y AudioPlaybackCapture
│
├── src/ / index.html / package.json   # Entorno web mínimo ("Hello World")
├── README.md                          # Documentación principal del proyecto
├── ROADMAP.md                         # Hoja de ruta técnica hacia capacidades nivel PC
├── STRUCTURE.md                       # Este mapa de estructura
├── AI_CONTEXT.md                      # Contexto arquitectónico para asistentes de IA
├── AGENTS.md                          # Reglas operativas para agentes que editen el repositorio
└── README_AI.md                       # Guía rápida de entrada para IAs y automatización
```
