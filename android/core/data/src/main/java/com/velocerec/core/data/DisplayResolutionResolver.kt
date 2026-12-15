package com.velocerec.core.data

import android.content.Context
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import com.velocerec.core.model.ResolutionPreset

/**
 * Utilidad para consultar las dimensiones físicas reales de la pantalla del teléfono.
 *
 * Lógica contenida aquí:
 * - Lee `maximumWindowMetrics` en Android 11+ (API 30+) o `Display.getRealMetrics` en
 *   Android 9-10 (API 28-29) para incluir toda la pantalla física (sin recortes de barras).
 * - Resuelve el ancho y alto de captura respetando la proporción nativa del dispositivo.
 */
object DisplayResolutionResolver {

    fun getRealScreenSize(context: Context): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.maximumWindowMetrics.bounds
                if (bounds.width() > 0 && bounds.height() > 0) {
                    return bounds.width() to bounds.height()
                }
            }
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay?.getRealMetrics(dm)
            if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                return dm.widthPixels to dm.heightPixels
            }
        }
        val fallback = context.resources.displayMetrics
        return fallback.widthPixels.coerceAtLeast(720) to fallback.heightPixels.coerceAtLeast(1280)
    }

    fun resolveCaptureSize(context: Context, preset: ResolutionPreset): Pair<Int, Int> {
        val (screenW, screenH) = getRealScreenSize(context)
        return preset.resolveForScreen(screenW, screenH)
    }
}
