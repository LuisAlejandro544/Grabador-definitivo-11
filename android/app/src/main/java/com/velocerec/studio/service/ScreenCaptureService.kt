package com.velocerec.studio.service

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Surface
import androidx.core.app.NotificationCompat
import com.velocerec.core.data.DisplayResolutionResolver
import com.velocerec.core.data.OutputTarget
import com.velocerec.core.data.RecorderSettingsRepository
import com.velocerec.core.data.RecordingsRepository
import com.velocerec.core.model.AudioSourceOption
import com.velocerec.core.model.RecorderConfig
import com.velocerec.core.rustbridge.RustNativeBridge
import com.velocerec.studio.MainActivity
import com.velocerec.studio.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Servicio en primer plano (`ScreenCaptureService`) compatible desde Android 9 (API 28).
 *
 * Lógica contenida aquí:
 * - Recibe el `MediaProjection` autorizado por el usuario tras la petición de Rust.
 * - Crea un `SurfaceTexture(false)` desconectado de contextos GL y su `Surface` asociada
 *   para que el `VirtualDisplay` entregue los frames de pantalla directo a Rust.
 * - Abre el descriptor de archivo MP4 en `Dispatchers.IO` (`OutputTarget`) y arranca
 *   `RustNativeBridge.startNativePipeline(fd, surfaceTexture, config)`.
 * - En Android 10+ (API 29+), si el usuario eligió Audio Interno, captura PCM mediante
 *   `AudioPlaybackCaptureConfiguration` en un hilo de corrutina y lo envía a Rust.
 * - Gestiona notificación persistente con botones interactivos de Pausa, Reanudar y Detener.
 */
class ScreenCaptureService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var surfaceTexture: SurfaceTexture? = null
    private var captureSurface: Surface? = null
    private var outputTarget: OutputTarget? = null

    private var internalAudioJob: Job? = null
    private var isPaused = false

    private val recordingsRepo by lazy { RecordingsRepository(applicationContext) }
    private val settingsRepo by lazy { RecorderSettingsRepository(applicationContext) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
                }

                if (resultCode == Activity.RESULT_OK && data != null) {
                    val includeMicType = intent.getBooleanExtra(EXTRA_INCLUDE_MIC_TYPE, false)
                    startAsForeground(includeMicType = includeMicType)
                    serviceScope.launch {
                        val rawConfig = settingsRepo.configFlow.first()
                        val effectiveConfig = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                            when (rawConfig.audioSource) {
                                AudioSourceOption.INTERNAL -> rawConfig.copy(audioSource = AudioSourceOption.MUTED)
                                AudioSourceOption.BOTH -> rawConfig.copy(audioSource = AudioSourceOption.MICROPHONE)
                                else -> rawConfig
                            }
                        } else {
                            rawConfig
                        }
                        beginCaptureSession(resultCode, data, effectiveConfig)
                    }
                } else {
                    stopSelf()
                }
            }

            ACTION_TOGGLE_PAUSE -> {
                isPaused = !isPaused
                RustNativeBridge.setPaused(isPaused)
                updateNotification()
            }

            ACTION_STOP -> {
                serviceScope.launch {
                    stopCaptureSession()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startAsForeground(includeMicType: Boolean) {
        ensureNotificationChannel()
        val notification = buildNotification(paused = false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && includeMicType) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private suspend fun beginCaptureSession(
        resultCode: Int,
        data: Intent,
        config: RecorderConfig
    ) = withContext(Dispatchers.IO) {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mgr.getMediaProjection(resultCode, data) ?: run {
            withContext(Dispatchers.Main) { stopSelf() }
            return@withContext
        }

        projection.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    serviceScope.launch { stopCaptureSession() }
                }
            },
            Handler(Looper.getMainLooper())
        )
        mediaProjection = projection

        val target = recordingsRepo.createOutputTarget()
        outputTarget = target
        val detachedFd = target.pfd.detachFd()

        // Calcular resolución nativa exacta según relación de aspecto y orientación actual de pantalla
        val (captureW, captureH) = DisplayResolutionResolver.resolveCaptureSize(
            this@ScreenCaptureService,
            config.resolution
        )

        // SurfaceTexture(false) nace sin contexto EGL ligado; Rust lo adjunta a OpenGL ES 3.0/2.0
        val st = SurfaceTexture(false).apply {
            setDefaultBufferSize(captureW, captureH)
        }
        val surface = Surface(st)
        surfaceTexture = st
        captureSurface = surface

        val densityDpi = resources.displayMetrics.densityDpi
        virtualDisplay = projection.createVirtualDisplay(
            "VeloceRecDisplay",
            captureW,
            captureH,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            Handler(Looper.getMainLooper())
        )

        // Iniciar captura de audio interno justo antes/en paralelo al arranque del pipeline Rust
        // para reducir latencia inicial y mantener sincronía desde el primer frame.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            (config.audioSource == AudioSourceOption.INTERNAL ||
                config.audioSource == AudioSourceOption.BOTH)
        ) {
            launchInternalAudioCapture(projection, config.audioSampleRate)
        }

        val started = RustNativeBridge.startNativePipeline(
            fd = detachedFd,
            surfaceTexture = st,
            config = config,
            captureWidth = captureW,
            captureHeight = captureH
        )

        if (!started) {
            withContext(Dispatchers.Main) { stopCaptureSession() }
            return@withContext
        }
    }

    @SuppressLint("MissingPermission")
    private fun launchInternalAudioCapture(projection: MediaProjection, sampleRate: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return

        internalAudioJob = serviceScope.launch(Dispatchers.IO) {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(2048)

            val recorder = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                return@launch
            }

            // Bloques de 1024 shorts (~10.6 ms estéreo @ 48 kHz) para baja latencia
            val chunk = ShortArray(1024)
            recorder.startRecording()
            try {
                while (isActive) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read > 0 && !isPaused) {
                        RustNativeBridge.pushInternalAudioPcm(chunk, read)
                    }
                }
            } finally {
                runCatching { recorder.stop() }
                recorder.release()
            }
        }
    }

    private suspend fun stopCaptureSession() = withContext(Dispatchers.IO) {
        internalAudioJob?.cancel()
        internalAudioJob = null

        RustNativeBridge.stopRecording()

        virtualDisplay?.release()
        virtualDisplay = null

        captureSurface?.release()
        captureSurface = null

        surfaceTexture?.release()
        surfaceTexture = null

        mediaProjection?.stop()
        mediaProjection = null

        outputTarget?.let { target ->
            recordingsRepo.finalizeOutputTarget(target)
        }
        outputTarget = null

        withContext(Dispatchers.Main) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(isPaused))
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Grabación en curso",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Controles rápidos mientras VeloceRec captura la pantalla"
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(paused: Boolean): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val pauseIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCaptureService::class.java).apply { action = ACTION_TOGGLE_PAUSE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ScreenCaptureService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_velocerec)
            .setContentTitle(if (paused) "Grabación en pausa" else "VeloceRec está grabando")
            .setContentText("Motor nativo Rust + OpenGL ES activo")
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(
                0,
                if (paused) "Reanudar" else "Pausar",
                pauseIntent
            )
            .addAction(0, "Detener", stopIntent)
            .build()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "velocerec_capture_channel"
        private const val NOTIFICATION_ID = 4042

        const val ACTION_START = "com.velocerec.studio.action.START"
        const val ACTION_TOGGLE_PAUSE = "com.velocerec.studio.action.TOGGLE_PAUSE"
        const val ACTION_STOP = "com.velocerec.studio.action.STOP"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_PROJECTION_DATA = "extra_projection_data"
        const val EXTRA_INCLUDE_MIC_TYPE = "extra_include_mic_type"
    }
}
