# Roadmap de VeloceRec Studio

El objetivo a largo plazo de **VeloceRec Studio** es acercar la experiencia, flexibilidad de pipeline y control técnico de un grabador de PC (como OBS Studio) a un teléfono Android, sin ocultar ni romper las restricciones reales del sistema operativo móvil.

## Fase 1 — Núcleo Nativo y Arquitectura Modular (Completada)
- [x] Puente JNI moderno (`jni 0.22.5`) donde Rust controla el ciclo de vida y solicita permisos a Kotlin.
- [x] Renderizador GPU en Rust con **OpenGL ES 3.0** (`GLSL 300 es` + VAO) y **fallback automático a OpenGL ES 2.0** (`GLSL 100`).
- [x] Codificador hardware `AMediaCodec` (`H.264 AVC` / `H.265 HEVC`) + multiplexador `AMediaMuxer` (`MP4`).
- [x] Captura nativa de micrófono con `AAudio` + mezclador PCM saturante para audio interno (`Android 10+`).
- [x] App Android modular (`:app`, `:core:*`, `:feature:*`) con Kotlin `2.5.0`, AGP `9.5.3`, Compose Material 3, navegación multi-pantalla y tema Oscuro/Claro.
- [x] Soporte multi-arquitectura móvil ARM de 32 y 64 bits (`armeabi-v7a`, `arm64-v8a`, excluyendo arquitecturas de PC) y CI en GitHub Actions.

## Fase 2 — Composición Visual Estilo PC sobre OpenGL ES (Próxima)
- [ ] **Overlays en GPU (Shaders ES 3.0/2.0)**: Inyección de marca de agua, cámara frontal PiP (Picture-in-Picture) o superposición de FPS reales directamente en el shader fragment sin copias a CPU.
- [ ] **Corrección de color y nitidez**: Filtros opcionales de contraste, escalado bicúbico en ES 3.0 y limitación dinámica de frame-rate cuando la pantalla está estática para ahorrar batería.
- [ ] **Controles flotantes reales (`SYSTEM_ALERT_WINDOW`)**: Burbuja arrastrable fuera de la app con acceso rápido a Pausa, Stop y marcador de momentos destacados.

## Fase 3 — Capacidades Avanzadas y Resiliencia (Futuro)
- [ ] **Búfer circular de repetición instantánea (Replay Buffer estilo PC)**: Mantener en RAM los últimos 15–30 segundos de frames codificados (GOP/keyframes) para guardar jugadas pasadas bajo demanda.
- [ ] **Segmentación segura ante caídas (fMP4 / Fragmented MP4)**: Evitar corrupción de archivos si el sistema cierra el proceso por batería o memoria.
- [ ] **Perfiles de juego y monitoreo térmico**: Ajuste adaptativo de bitrate/FPS según temperatura del SoC (`PowerManager.ThermalStatusListener` en API 29+).
- [ ] **Editor de recorte rápido**: Recorte sin re-codificación (remuxing en Rust) desde la pantalla Biblioteca.

## Limitaciones de Android que condicionan el Roadmap
1. **Sin acceso root no existe captura de audio de apps que prohíben `AudioPlaybackCapture`** (protección DRM o `ALLOW_CAPTURE_BY_NONE`).
2. **Android 9 (API 28)** mantiene compatibilidad con `ASurfaceTexture`, `AAudio` y `AMediaCodec_createInputSurface`, pero carece de captura de audio interno del sistema (disponible desde API 29).
3. **Presión térmica y de memoria en móviles**: A diferencia de un PC con refrigeración activa, grabar a `1440p @ 60-120 FPS` depende estrictamente de la capacidad del encoder hardware del SoC y del límite térmico del fabricante.
