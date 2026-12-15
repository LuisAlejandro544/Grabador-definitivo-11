package com.velocerec.core.rustbridge

import android.graphics.SurfaceTexture
import com.velocerec.core.model.RecorderConfig
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Puente JNI oficial entre Kotlin y el núcleo de grabación en Rust (`libvelocerec_core.so`).
 *
 * Lógica contenida aquí:
 * - Carga la librería nativa `velocerec_core` compilada por `cargo-ndk`.
 * - Implementa la interfaz de callbacks `RustRecorderCallback` que Rust invoca mediante JNI:
 *   1. `onRustRequestsPermission`: Rust valida los parámetros y pide a Kotlin solicitar el permiso
 *      de captura de pantalla (`MediaProjection`) al usuario.
 *   2. `onGlVersionNegotiated`: informa si se activó OpenGL ES 3.0 o el fallback OpenGL ES 2.0.
 *   3. `onTelemetryUpdate`: transmite FPS, tiempo, bytes y estado de pausa a los `StateFlow` de Kotlin.
 *   4. `onRecordingStopped`: notifica cuando el archivo MP4 quedó finalizado en disco.
 */
interface RustRecorderCallback {
    fun onRustRequestsPermission(
        width: Int,
        height: Int,
        fps: Int,
        videoBitrate: Int,
        audioMode: Int
    )

    fun onGlVersionNegotiated(majorVersion: Int, label: String)

    fun onTelemetryUpdate(
        elapsedMs: Long,
        framesRendered: Long,
        bytesWritten: Long,
        currentFps: Float,
        isPaused: Boolean,
        activeCodec: String,
        activeGlMajor: Int
    )

    fun onRecordingStopped(success: Boolean, message: String)
}

data class PermissionRequestEvent(
    val width: Int,
    val height: Int,
    val fps: Int,
    val videoBitrate: Int,
    val audioMode: Int
)

data class NativeTelemetrySnapshot(
    val elapsedMs: Long = 0L,
    val framesRendered: Long = 0L,
    val bytesWritten: Long = 0L,
    val currentFps: Float = 0f,
    val isPaused: Boolean = false,
    val activeCodec: String = "H.264 AVC",
    val activeGlMajor: Int = 3,
    val activeGlLabel: String = "OpenGL ES 3.0"
)

data class RecordingStopEvent(
    val success: Boolean,
    val message: String
)

object RustNativeBridge : RustRecorderCallback {

    init {
        System.loadLibrary("velocerec_core")
    }

    private var initialized = false

    private val _permissionRequests = MutableSharedFlow<PermissionRequestEvent>(extraBufferCapacity = 4)
    val permissionRequests: SharedFlow<PermissionRequestEvent> = _permissionRequests.asSharedFlow()

    private val _telemetry = MutableStateFlow(NativeTelemetrySnapshot())
    val telemetry: StateFlow<NativeTelemetrySnapshot> = _telemetry.asStateFlow()

    private val _stopEvents = MutableSharedFlow<RecordingStopEvent>(extraBufferCapacity = 4)
    val stopEvents: SharedFlow<RecordingStopEvent> = _stopEvents.asSharedFlow()

    @Synchronized
    fun ensureInitialized() {
        if (!initialized) {
            nativeInitEngine(this)
            initialized = true
        }
    }

    /**
     * Solicita a Rust validar la configuración y disparar la petición de permiso hacia Kotlin.
     */
    fun requestStartFromRust(
        config: RecorderConfig,
        captureWidth: Int,
        captureHeight: Int
    ): Boolean {
        ensureInitialized()
        return nativeRequestStart(
            width = captureWidth,
            height = captureHeight,
            fps = config.fps,
            videoBitrate = config.videoBitrateMbps * 1_000_000,
            audioBitrate = config.audioBitrateKbps * 1_000,
            sampleRate = config.audioSampleRate,
            codecCode = config.codec.code,
            audioMode = config.audioSource.code,
            preferGlEs3 = config.preferGlEs3,
            forceGles2 = config.forceGlEs2Fallback
        )
    }

    /**
     * Entrega el FileDescriptor MP4 y el SurfaceTexture al motor nativo de Rust para comenzar a grabar.
     */
    fun startNativePipeline(
        fd: Int,
        surfaceTexture: SurfaceTexture,
        config: RecorderConfig,
        captureWidth: Int,
        captureHeight: Int
    ): Boolean {
        ensureInitialized()
        return nativeBeginPipeline(
            fd = fd,
            surfaceTexture = surfaceTexture,
            width = captureWidth,
            height = captureHeight,
            fps = config.fps,
            videoBitrate = config.videoBitrateMbps * 1_000_000,
            audioBitrate = config.audioBitrateKbps * 1_000,
            sampleRate = config.audioSampleRate,
            codecCode = config.codec.code,
            audioMode = config.audioSource.code,
            preferGlEs3 = config.preferGlEs3,
            forceGles2 = config.forceGlEs2Fallback
        )
    }

    fun pushInternalAudioPcm(samples: ShortArray, length: Int) {
        nativePushInternalAudio(samples, length)
    }

    fun setPaused(paused: Boolean) {
        nativeSetPaused(paused)
    }

    fun stopRecording() {
        nativeStopRecording()
    }

    fun destroyEngine() {
        if (initialized) {
            nativeDestroyEngine()
            initialized = false
        }
    }

    // --- Callbacks invocados directamente por Rust vía JNI ---

    override fun onRustRequestsPermission(
        width: Int,
        height: Int,
        fps: Int,
        videoBitrate: Int,
        audioMode: Int
    ) {
        _permissionRequests.tryEmit(
            PermissionRequestEvent(width, height, fps, videoBitrate, audioMode)
        )
    }

    override fun onGlVersionNegotiated(majorVersion: Int, label: String) {
        _telemetry.value = _telemetry.value.copy(
            activeGlMajor = majorVersion,
            activeGlLabel = label
        )
    }

    override fun onTelemetryUpdate(
        elapsedMs: Long,
        framesRendered: Long,
        bytesWritten: Long,
        currentFps: Float,
        isPaused: Boolean,
        activeCodec: String,
        activeGlMajor: Int
    ) {
        _telemetry.value = _telemetry.value.copy(
            elapsedMs = elapsedMs,
            framesRendered = framesRendered,
            bytesWritten = bytesWritten,
            currentFps = currentFps,
            isPaused = isPaused,
            activeCodec = activeCodec,
            activeGlMajor = activeGlMajor
        )
    }

    override fun onRecordingStopped(success: Boolean, message: String) {
        _stopEvents.tryEmit(RecordingStopEvent(success, message))
    }

    // --- Declaraciones externas JNI implementadas en /rust/src/lib.rs ---

    private external fun nativeInitEngine(callback: RustRecorderCallback)

    private external fun nativeRequestStart(
        width: Int,
        height: Int,
        fps: Int,
        videoBitrate: Int,
        audioBitrate: Int,
        sampleRate: Int,
        codecCode: Int,
        audioMode: Int,
        preferGlEs3: Boolean,
        forceGles2: Boolean
    ): Boolean

    private external fun nativeBeginPipeline(
        fd: Int,
        surfaceTexture: SurfaceTexture,
        width: Int,
        height: Int,
        fps: Int,
        videoBitrate: Int,
        audioBitrate: Int,
        sampleRate: Int,
        codecCode: Int,
        audioMode: Int,
        preferGlEs3: Boolean,
        forceGles2: Boolean
    ): Boolean

    private external fun nativePushInternalAudio(samples: ShortArray, length: Int)
    private external fun nativeSetPaused(paused: Boolean)
    private external fun nativeStopRecording()
    private external fun nativeDestroyEngine()
}
