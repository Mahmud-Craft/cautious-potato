package com.aura.live.access

import android.content.Context
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager

/**
 * One source of truth for the real display size in pixels.
 *
 * Android 11+ exposes WindowManager.maximumWindowMetrics, which ignores the
 * status bar, navigation bar and cutout insets. Using it for both gesture
 * coordinates and the cursor overlay keeps the visual pointer exactly on the
 * touch point. Older releases fall back to getRealMetrics and finally the
 * resource display metrics.
 */
object ScreenMetrics {

    fun realSize(context: Context): Pair<Float, Float> {
        val manager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (Build.VERSION.SDK_INT >= 30 && manager != null) {
            val bounds = runCatching { manager.maximumWindowMetrics.bounds }.getOrNull()
            if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                return bounds.width().toFloat() to bounds.height().toFloat()
            }
            val current = runCatching { manager.currentWindowMetrics.bounds }.getOrNull()
            if (current != null && current.width() > 0 && current.height() > 0) {
                return current.width().toFloat() to current.height().toFloat()
            }
        }
        if (manager != null && Build.VERSION.SDK_INT < 30) {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            runCatching { manager.defaultDisplay?.getRealMetrics(metrics) }
            if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                return metrics.widthPixels.toFloat() to metrics.heightPixels.toFloat()
            }
        }
        val fallback = context.resources.displayMetrics
        return fallback.widthPixels.toFloat() to fallback.heightPixels.toFloat()
    }
}
