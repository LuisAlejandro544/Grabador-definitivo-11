package com.velocerec.studio

import android.app.Application
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.velocerec.core.data.RecorderSettingsRepository
import com.velocerec.core.data.RecordingsRepository
import com.velocerec.core.model.EngineTelemetry
import com.velocerec.core.model.RecorderConfig
import com.velocerec.core.model.RecorderStatus
import com.velocerec.core.model.RecordingItem
import com.velocerec.core.model.ThemePreference
import com.velocerec.core.rustbridge.PermissionRequestEvent
import com.velocerec.core.rustbridge.RustNativeBridge
import com.velocerec.studio.service.ScreenCaptureService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * ViewModel central de la aplicación (`RecorderViewModel`).
 *
 * Lógica contenida aquí:
 * - Conecta la UI Compose con el puente JNI de Rust (`RustNativeBridge`),
 *   el repositorio DataStore de ajustes y el repositorio MediaStore de grabaciones.
 * - Ejecuta la cuenta regresiva en corrutina y luego invoca `RustNativeBridge.requestStartFromRust`
 *   para que **Rust solicite el permiso** a Kotlin mediante `permissionRequests`.
 * - Mantiene la telemetría en vivo, lista de grabaciones y alternador rápido de tema Claro/Oscuro.
 */
class RecorderViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepo = RecorderSettingsRepository(application)
    private val recordingsRepo = RecordingsRepository(application)

    val config: StateFlow<RecorderConfig> = settingsRepo.configFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = RecorderConfig()
    )

    private val _telemetry = MutableStateFlow(EngineTelemetry())
    val telemetry: StateFlow<EngineTelemetry> = _telemetry.asStateFlow()

    private val _countdownValue = MutableStateFlow(0)
    val countdownValue: StateFlow<Int> = _countdownValue.asStateFlow()

    private val _recordings = MutableStateFlow<List<RecordingItem>>(emptyList())
    val recordings: StateFlow<List<RecordingItem>> = _recordings.asStateFlow()

    private val _rustPermissionRequests = MutableSharedFlow<PermissionRequestEvent>(extraBufferCapacity = 4)
    val rustPermissionRequests: SharedFlow<PermissionRequestEvent> = _rustPermissionRequests.asSharedFlow()

    private var countdownJob: Job? = null

    init {
        RustNativeBridge.ensureInitialized()
        refreshRecordings()

        viewModelScope.launch {
            RustNativeBridge.permissionRequests.collect { event ->
                _telemetry.value = _telemetry.value.copy(
                    status = RecorderStatus.AWAITING_PERMISSION,
                    lastError = null
                )
                _rustPermissionRequests.emit(event)
            }
        }

        viewModelScope.launch {
            RustNativeBridge.telemetry.collect { snap ->
                val current = _telemetry.value
                val nextStatus = when {
                    current.status == RecorderStatus.COUNTDOWN ||
                        current.status == RecorderStatus.AWAITING_PERMISSION ||
                        current.status == RecorderStatus.FINALIZING -> current.status
                    snap.elapsedMs > 0L && snap.isPaused -> RecorderStatus.PAUSED
                    snap.elapsedMs > 0L -> RecorderStatus.RECORDING
                    else -> current.status
                }
                _telemetry.value = current.copy(
                    status = nextStatus,
                    elapsedMs = snap.elapsedMs,
                    framesRendered = snap.framesRendered,
                    bytesWritten = snap.bytesWritten,
                    currentFps = snap.currentFps,
                    activeGlMajor = snap.activeGlMajor,
                    activeGlLabel = snap.activeGlLabel,
                    activeCodecLabel = snap.activeCodec
                )
            }
        }

        viewModelScope.launch {
            RustNativeBridge.stopEvents.collect { stop ->
                _telemetry.value = _telemetry.value.copy(
                    status = RecorderStatus.IDLE,
                    elapsedMs = 0L,
                    framesRendered = 0L,
                    currentFps = 0f,
                    lastError = if (stop.success) null else stop.message
                )
                refreshRecordings()
            }
        }
    }

    fun onPrimaryRecordButtonClick() {
        val status = _telemetry.value.status
        when (status) {
            RecorderStatus.IDLE -> startCountdownAndAskRust()
            RecorderStatus.COUNTDOWN -> cancelCountdown()
            RecorderStatus.RECORDING, RecorderStatus.PAUSED -> stopActiveRecording()
            RecorderStatus.AWAITING_PERMISSION, RecorderStatus.FINALIZING -> Unit
        }
    }

    private fun startCountdownAndAskRust() {
        countdownJob?.cancel()
        val cfg = config.value
        countdownJob = viewModelScope.launch {
            if (cfg.countdownSeconds > 0) {
                _telemetry.value = _telemetry.value.copy(
                    status = RecorderStatus.COUNTDOWN,
                    lastError = null
                )
                for (sec in cfg.countdownSeconds downTo 1) {
                    _countdownValue.value = sec
                    delay(1_000L)
                }
            }
            _countdownValue.value = 0
            _telemetry.value = _telemetry.value.copy(status = RecorderStatus.AWAITING_PERMISSION)

            // Rust valida la configuración y dispara onRustRequestsPermission hacia Kotlin
            val accepted = runCatching {
                RustNativeBridge.requestStartFromRust(cfg)
            }.getOrElse { err ->
                _telemetry.value = _telemetry.value.copy(
                    status = RecorderStatus.IDLE,
                    lastError = err.message ?: "Error solicitando inicio a Rust"
                )
                false
            }
            if (!accepted && _telemetry.value.status == RecorderStatus.AWAITING_PERMISSION) {
                _telemetry.value = _telemetry.value.copy(status = RecorderStatus.IDLE)
            }
        }
    }

    private fun cancelCountdown() {
        countdownJob?.cancel()
        _countdownValue.value = 0
        _telemetry.value = _telemetry.value.copy(status = RecorderStatus.IDLE)
    }

    fun onPermissionDeniedByUser() {
        _telemetry.value = _telemetry.value.copy(
            status = RecorderStatus.IDLE,
            lastError = "Permiso de captura cancelado por el usuario"
        )
    }

    fun markRecordingActive() {
        _telemetry.value = _telemetry.value.copy(
            status = RecorderStatus.RECORDING,
            lastError = null
        )
    }

    fun togglePauseResume() {
        val ctx = getApplication<Application>()
        val isCurrentlyPaused = _telemetry.value.status == RecorderStatus.PAUSED
        val intent = Intent(ctx, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_TOGGLE_PAUSE
        }
        ctx.startService(intent)
        _telemetry.value = _telemetry.value.copy(
            status = if (isCurrentlyPaused) RecorderStatus.RECORDING else RecorderStatus.PAUSED
        )
    }

    fun stopActiveRecording() {
        _telemetry.value = _telemetry.value.copy(status = RecorderStatus.FINALIZING)
        val ctx = getApplication<Application>()
        val intent = Intent(ctx, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_STOP
        }
        ctx.startService(intent)
    }

    fun updateConfig(transform: (RecorderConfig) -> RecorderConfig) {
        viewModelScope.launch(Dispatchers.IO) {
            settingsRepo.updateConfig(transform)
        }
    }

    fun toggleDarkLightTheme() {
        updateConfig { current ->
            val next = if (current.theme == ThemePreference.DARK) {
                ThemePreference.LIGHT
            } else {
                ThemePreference.DARK
            }
            current.copy(theme = next)
        }
    }

    fun refreshRecordings() {
        viewModelScope.launch {
            _recordings.value = recordingsRepo.loadRecordings()
        }
    }

    fun deleteRecording(item: RecordingItem) {
        viewModelScope.launch {
            if (recordingsRepo.deleteRecording(item)) {
                refreshRecordings()
            }
        }
    }
}
