package com.velocerec.studio

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.velocerec.core.data.DisplayResolutionResolver
import com.velocerec.core.model.AudioSourceOption
import com.velocerec.core.model.RecorderStatus
import com.velocerec.core.model.RecordingItem
import com.velocerec.core.ui.theme.LocalVeloceColors
import com.velocerec.core.ui.theme.VeloceTheme
import com.velocerec.feature.library.LibraryScreen
import com.velocerec.feature.settings.SettingsScreen
import com.velocerec.feature.studio.StudioScreen
import com.velocerec.studio.service.ScreenCaptureService
import java.io.File

/**
 * Actividad principal (`MainActivity`) de VeloceRec.
 *
 * Lógica contenida aquí:
 * - Escucha las peticiones de permiso disparadas por Rust (`viewModel.rustPermissionRequests`),
 *   solicita `RECORD_AUDIO` / `POST_NOTIFICATIONS` / `MediaProjection` al usuario y
 *   arranca `ScreenCaptureService` cuando son concedidos.
 * - Implementa navegación fluida multi-pantalla (`Estudio`, `Biblioteca`, `Motor`)
 *   mediante Navigation Compose con transiciones animadas y barra inferior clara.
 */

private enum class AppRoute(val route: String, val label: String, val icon: ImageVector) {
    STUDIO("studio", "Estudio", Icons.Rounded.RadioButtonChecked),
    LIBRARY("library", "Biblioteca", Icons.Rounded.VideoLibrary),
    SETTINGS("settings", "Motor", Icons.Rounded.Tune)
}

class MainActivity : ComponentActivity() {

    private val viewModel: RecorderViewModel by viewModels()

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            viewModel.onCapturePermissionGranted(result.resultCode, result.data!!)
        } else {
            viewModel.onPermissionDeniedByUser()
        }
    }

    private fun effectiveAudioSource(): AudioSourceOption {
        val raw = viewModel.config.value.audioSource
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return raw
        return when (raw) {
            AudioSourceOption.INTERNAL -> AudioSourceOption.MUTED
            AudioSourceOption.BOTH -> AudioSourceOption.MICROPHONE
            else -> raw
        }
    }

    private val runtimePermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val audioNeed = effectiveAudioSource() != AudioSourceOption.MUTED
        val audioGranted = !audioNeed ||
            grants[Manifest.permission.RECORD_AUDIO] == true ||
            hasPermission(Manifest.permission.RECORD_AUDIO)

        if (audioGranted) {
            launchMediaProjectionPrompt()
        } else {
            viewModel.onPermissionDeniedByUser()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val config by viewModel.config.collectAsStateWithLifecycle()
            val telemetry by viewModel.telemetry.collectAsStateWithLifecycle()
            val countdown by viewModel.countdownValue.collectAsStateWithLifecycle()
            val recordings by viewModel.recordings.collectAsStateWithLifecycle()

            // Cada vez que Rust solicita permisos vía JNI, Kotlin abre el flujo del sistema primero
            LaunchedEffect(Unit) {
                viewModel.rustPermissionRequests.collect {
                    requestNeededPermissionsThenProjection()
                }
            }

            // Cuando el usuario acepta el permiso y termina la cuenta regresiva, arranca el servicio
            LaunchedEffect(Unit) {
                viewModel.launchCaptureRequests.collect { req ->
                    val svcIntent = Intent(this@MainActivity, ScreenCaptureService::class.java).apply {
                        action = ScreenCaptureService.ACTION_START
                        putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, req.resultCode)
                        putExtra(ScreenCaptureService.EXTRA_PROJECTION_DATA, req.projectionData)
                        putExtra(ScreenCaptureService.EXTRA_INCLUDE_MIC_TYPE, req.includeMicType)
                    }
                    ContextCompat.startForegroundService(this@MainActivity, svcIntent)
                }
            }

            val configuration = androidx.compose.ui.platform.LocalConfiguration.current
            val screenSize = androidx.compose.runtime.remember(
                configuration.screenWidthDp,
                configuration.screenHeightDp,
                configuration.orientation
            ) {
                DisplayResolutionResolver.getRealScreenSize(this@MainActivity)
            }

            VeloceTheme(themePreference = config.theme) {
                VeloceAppShell(
                    config = config,
                    telemetry = telemetry,
                    countdownValue = countdown,
                    recordingsCount = recordings.size,
                    recordings = recordings,
                    screenSize = screenSize,
                    onPrimaryRecordClick = viewModel::onPrimaryRecordButtonClick,
                    onPauseResumeClick = viewModel::togglePauseResume,
                    onUpdateConfig = viewModel::updateConfig,
                    onToggleTheme = viewModel::toggleDarkLightTheme,
                    onRefreshLibrary = viewModel::refreshRecordings,
                    onPlayRecording = { openVideoIntent(it) },
                    onShareRecording = { shareVideoIntent(it) },
                    onDeleteRecording = viewModel::deleteRecording
                )
            }
        }
    }

    private fun requestNeededPermissionsThenProjection() {
        val needed = mutableListOf<String>()
        if (effectiveAudioSource() != AudioSourceOption.MUTED &&
            !hasPermission(Manifest.permission.RECORD_AUDIO)
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.P &&
            !hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        ) {
            needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        if (needed.isNotEmpty()) {
            runtimePermissionsLauncher.launch(needed.toTypedArray())
        } else {
            launchMediaProjectionPrompt()
        }
    }

    private fun launchMediaProjectionPrompt() {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun resolveShareableUri(item: RecordingItem): Uri {
        val parsed = Uri.parse(item.contentUri)
        return if (parsed.scheme == "file" && parsed.path != null) {
            FileProvider.getUriForFile(
                this,
                "${packageName}.fileprovider",
                File(parsed.path!!)
            )
        } else {
            parsed
        }
    }

    private fun openVideoIntent(item: RecordingItem) {
        val uri = resolveShareableUri(item)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(intent) }
    }

    private fun shareVideoIntent(item: RecordingItem) {
        val uri = resolveShareableUri(item)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            startActivity(Intent.createChooser(intent, "Compartir grabación MP4"))
        }
    }
}

@Composable
private fun VeloceAppShell(
    config: com.velocerec.core.model.RecorderConfig,
    telemetry: com.velocerec.core.model.EngineTelemetry,
    countdownValue: Int,
    recordingsCount: Int,
    recordings: List<RecordingItem>,
    screenSize: Pair<Int, Int>,
    onPrimaryRecordClick: () -> Unit,
    onPauseResumeClick: () -> Unit,
    onUpdateConfig: ((com.velocerec.core.model.RecorderConfig) -> com.velocerec.core.model.RecorderConfig) -> Unit,
    onToggleTheme: () -> Unit,
    onRefreshLibrary: () -> Unit,
    onPlayRecording: (RecordingItem) -> Unit,
    onShareRecording: (RecordingItem) -> Unit,
    onDeleteRecording: (RecordingItem) -> Unit
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val ext = LocalVeloceColors.current

    fun navigateSingleTop(route: AppRoute) {
        navController.navigate(route.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar(
                containerColor = ext.elevatedSurface
            ) {
                AppRoute.entries.forEach { tab ->
                    val selected = currentRoute == tab.route
                    NavigationBarItem(
                        selected = selected,
                        onClick = { navigateSingleTop(tab) },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) }
                    )
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = AppRoute.STUDIO.route,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            enterTransition = {
                slideIntoContainer(
                    AnimatedContentTransitionScope.SlideDirection.Start,
                    tween(260)
                ) + fadeIn(tween(260))
            },
            exitTransition = {
                slideOutOfContainer(
                    AnimatedContentTransitionScope.SlideDirection.Start,
                    tween(260)
                ) + fadeOut(tween(220))
            },
            popEnterTransition = {
                slideIntoContainer(
                    AnimatedContentTransitionScope.SlideDirection.End,
                    tween(260)
                ) + fadeIn(tween(260))
            },
            popExitTransition = {
                slideOutOfContainer(
                    AnimatedContentTransitionScope.SlideDirection.End,
                    tween(260)
                ) + fadeOut(tween(220))
            }
        ) {
            composable(AppRoute.STUDIO.route) {
                StudioScreen(
                    config = config,
                    telemetry = telemetry,
                    countdownValue = countdownValue,
                    recordingsCount = recordingsCount,
                    screenSize = screenSize,
                    onPrimaryRecordClick = onPrimaryRecordClick,
                    onPauseResumeClick = onPauseResumeClick,
                    onUpdateConfig = onUpdateConfig,
                    onToggleTheme = onToggleTheme,
                    onNavigateLibrary = { navigateSingleTop(AppRoute.LIBRARY) },
                    onNavigateSettings = { navigateSingleTop(AppRoute.SETTINGS) }
                )
            }

            composable(AppRoute.LIBRARY.route) {
                LibraryScreen(
                    recordings = recordings,
                    themePreference = config.theme,
                    onRefresh = onRefreshLibrary,
                    onPlay = onPlayRecording,
                    onShare = onShareRecording,
                    onDelete = onDeleteRecording,
                    onToggleTheme = onToggleTheme,
                    onGoToStudio = { navigateSingleTop(AppRoute.STUDIO) }
                )
            }

            composable(AppRoute.SETTINGS.route) {
                val isRecording = telemetry.status != RecorderStatus.IDLE
                SettingsScreen(
                    config = config,
                    isRecordingActive = isRecording,
                    screenSize = screenSize,
                    onUpdateConfig = onUpdateConfig,
                    onToggleTheme = onToggleTheme
                )
            }
        }
    }
}
