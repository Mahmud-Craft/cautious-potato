package com.aura.live.access

import android.accessibilityservice.AccessibilityService
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import com.aura.live.core.Prefs
import com.aura.live.data.Logs
import java.util.Locale
import kotlin.math.roundToInt

/**
 * MAX-controlled mouse-like accessibility cursor.
 *
 * It is a TYPE_ACCESSIBILITY_OVERLAY owned by the accessibility service. The
 * window is never focusable, never touchable, never clickable and is marked
 * unimportant for accessibility, so it can only be seen: it cannot receive
 * touches, capture input, become an accessibility target or grant access.
 *
 * MAX can enable or disable it, show and pin it visible at a percentage
 * position, move it, hide it, or query its state through `screen_cursor`.
 * Normal actions briefly show it as feedback unless MAX disabled it. A pinned
 * cursor stays visible across actions, hides while the screen is off or locked
 * and returns after unlock, and is restored after service reconnect. Explicit
 * hide, disable, screen-off/lock and service stop remove the overlay window.
 *
 * OperatorGuard still decides whether a screen action is allowed; the overlay
 * never grants access and never acts as an input source.
 */
class AgentCursor(private val service: AccessibilityService) {

    data class ControlResult(val success: Boolean, val message: String)

    private val handler = Handler(Looper.getMainLooper())
    private val appContext = service.applicationContext
    private val legacyPrefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val settings = Prefs(appContext)
    private val powerManager =
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val keyguardManager =
        appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager

    private var density = service.resources.displayMetrics.density
    private var scale = settings.cursorSizePercent() / 100f
    private val tipPx: Float get() = TIP_DP * density * scale
    private val windowPx: Float get() = WINDOW_DP * density * scale
    private val scaledDensity: Float get() = density * scale
    private var autoLingerMs = settings.cursorLingerMs().toLong()
    private var rippleEnabled = settings.cursorRippleOn()

    private var enabled = settings.cursorEnabledOn()
    private var pinned = legacyPrefs.getBoolean(KEY_PINNED, false)
    private var lastXPercent = storedPercent(KEY_X)
    private var lastYPercent = storedPercent(KEY_Y)
    private var destroyed = false
    private var cursorView: CursorView? = null
    private var params: WindowManager.LayoutParams? = null
    private var activeManager: WindowManager? = null
    private var moveAnimator: ValueAnimator? = null
    private var pulseAnimator: ValueAnimator? = null
    private var currentX = 0f
    private var currentY = 0f
    private var overlayFailureLogged = false
    private var overlayReadyLogged = false

    private val hideRunnable = Runnable { removeOverlay() }

    private val releaseRunnable = Runnable {
        val cursor = cursorView ?: return@Runnable
        if (cursor.holding) {
            cursor.holding = false
            pulse()
        }
    }

    /** Apply one explicit cursor control action from MAX's `screen_cursor` tool. */
    fun control(
        action: String,
        xPercent: Float? = null,
        yPercent: Float? = null
    ): ControlResult {
        val cleanAction = action.trim().lowercase(Locale.US)
        val hasX = xPercent != null
        val hasY = yPercent != null
        if (cleanAction != "show" && cleanAction != "move" && (hasX || hasY)) {
            return ControlResult(false, "x and y only apply to screen_cursor show or move.")
        }
        if (hasX != hasY) {
            return ControlResult(false, "Provide both x and y percentages, or neither.")
        }
        val position = if (hasX && hasY) {
            if (xPercent == null || yPercent == null ||
                !xPercent.isFinite() || !yPercent.isFinite() ||
                xPercent < 0f || xPercent > 100f ||
                yPercent < 0f || yPercent > 100f
            ) {
                return ControlResult(false, "x and y must be numbers from 0 to 100.")
            }
            xPercent to yPercent
        } else {
            null
        }
        return when (cleanAction) {
            "status" -> ControlResult(true, statusMessage())
            "enable" -> enableAndShow()
            "disable" -> disableCursor()
            "hide" -> hideByControl()
            "show" -> showByControl(position)
            "move" -> moveByControl(position)
            else -> ControlResult(
                false,
                "Unknown cursor action. Use show, hide, move, enable, disable or status."
            )
        }
    }

    /** Restore the pinned overlay after a temporary hide or service reconnect. */
    fun restoreIfPinned() {
        if (destroyed || !enabled || !pinned) return
        if (!screenUsable()) {
            removeOverlay()
            return
        }
        if (cursorView != null) return
        if (showAtPercent(lastXPercent, lastYPercent, pressed = false)) {
            pulse()
        }
    }

    /** React to screen-off/lock/unlock so a pinned cursor returns after unlock. */
    fun refreshScreenState() {
        if (destroyed) return
        if (!enabled || !screenUsable()) {
            removeOverlay()
            return
        }
        if (pinned) restoreIfPinned()
    }

    /** Service connected: load current settings and restore a pinned cursor. */
    fun onServiceConnected() {
        reloadCore()
        refreshScreenState()
    }

    /**
     * Reload pointer settings after the user saves Settings. Applies live:
     * a disabled cursor disappears; a size/density change rebuilds the window
     * at the same pixel position; linger, ripple and scale update in place.
     */
    fun refreshSettings() {
        if (destroyed) return
        val wasEnabled = enabled
        val oldScale = scale
        val oldDensity = density
        reloadCore()
        val geometryChanged = scale != oldScale || density != oldDensity
        if (!enabled) {
            removeOverlay()
            if (wasEnabled) Logs.add("access", "cursor disabled from settings")
            return
        }
        if (geometryChanged && cursorView != null) {
            val x = currentX
            val y = currentY
            removeOverlay()
            if (showAt(x, y, pressed = false) && !pinned) {
                scheduleHide(autoLingerMs)
            }
        }
        cursorView?.rippleEnabled = rippleEnabled
        if (pinned) restoreIfPinned()
        if (!wasEnabled) Logs.add("access", "cursor enabled from settings")
    }

    /**
     * Rotation or display resize: the old pixel coordinates are stale, so
     * rebuild the overlay and re-anchor from the stored percentage position.
     */
    fun onConfigurationChanged() {
        if (destroyed) return
        val wasVisible = pinned || cursorView != null
        removeOverlay()
        reloadCore()
        if (!enabled || !screenUsable()) return
        if (wasVisible && showAtPercent(lastXPercent, lastYPercent, pressed = false)) {
            if (!pinned) scheduleHide(autoLingerMs)
        }
        Logs.add("access", "cursor re-anchored after configuration change")
    }

    private fun reloadCore() {
        enabled = settings.cursorEnabledOn()
        scale = settings.cursorSizePercent() / 100f
        autoLingerMs = settings.cursorLingerMs().toLong()
        rippleEnabled = settings.cursorRippleOn()
        density = service.resources.displayMetrics.density
        cursorView?.rippleEnabled = rippleEnabled
    }

    private fun enableAndShow(): ControlResult {
        enabled = true
        pinned = true
        persistState()
        val position = positionText()
        if (!screenUsable()) {
            removeOverlay()
            return ControlResult(
                true,
                "Cursor enabled and pinned at $position. The screen is off or locked, " +
                    "so it will appear after unlock."
            )
        }
        if (!showAtPercent(lastXPercent, lastYPercent, pressed = false)) {
            return ControlResult(
                false,
                "Cursor is enabled, but the overlay could not be shown. " +
                    "Check Settings > Logs for the overlay error."
            )
        }
        pulse()
        return ControlResult(true, "Cursor enabled and pinned visible at $position.")
    }

    private fun disableCursor(): ControlResult {
        val wasOn = enabled || pinned || cursorView != null
        enabled = false
        pinned = false
        persistState()
        removeOverlay()
        return ControlResult(
            true,
            if (wasOn) {
                "Cursor disabled and hidden at ${positionText()}. It will not appear " +
                    "during screen actions until enabled again."
            } else {
                "Cursor already disabled and hidden at ${positionText()}."
            }
        )
    }

    private fun hideByControl(): ControlResult {
        val wasShown = pinned || cursorView != null
        pinned = false
        persistState()
        removeOverlay()
        return ControlResult(
            true,
            when {
                !enabled -> "Cursor is hidden and disabled. Use screen_cursor action=enable " +
                    "to turn it on again."
                wasShown -> "Cursor hidden at ${positionText()}. Automatic action feedback " +
                    "remains available while enabled; use action=disable to turn it off completely."
                else -> "Cursor already hidden. Automatic action feedback remains available " +
                    "while enabled; use action=disable to turn it off completely."
            }
        )
    }

    private fun showByControl(position: Pair<Float, Float>?): ControlResult {
        if (!enabled) {
            return ControlResult(false, "Cursor is disabled. Use screen_cursor action=enable first.")
        }
        if (!screenUsable()) {
            return ControlResult(false, "The screen is off or locked, so the cursor cannot be shown now.")
        }
        if (position != null) {
            setPosition(position.first, position.second)
            persistPosition()
        }
        if (!showAtPercent(lastXPercent, lastYPercent, pressed = false)) {
            return ControlResult(
                false,
                "Could not show the cursor overlay. Check Settings > Logs for the overlay error."
            )
        }
        pinned = true
        persistState()
        pulse()
        return ControlResult(
            true,
            "Cursor shown and pinned visible at ${positionText()}. It stays across actions " +
                "until hidden, disabled, screen-off or service stop, and returns after unlock " +
                "or service reconnect."
        )
    }

    private fun moveByControl(position: Pair<Float, Float>?): ControlResult {
        if (!enabled) {
            return ControlResult(false, "Cursor is disabled. Use screen_cursor action=enable first.")
        }
        if (position == null) {
            return ControlResult(false, "Cursor move requires both x and y percentages from 0 to 100.")
        }
        if (!screenUsable()) {
            return ControlResult(false, "The screen is off or locked, so the cursor cannot be moved now.")
        }
        setPosition(position.first, position.second)
        persistPosition()
        if (!showAtPercent(lastXPercent, lastYPercent, pressed = false)) {
            return ControlResult(
                false,
                "Could not show the cursor overlay. Check Settings > Logs for the overlay error."
            )
        }
        pinned = true
        persistState()
        pulse()
        return ControlResult(true, "Cursor moved to ${positionText()} and pinned visible.")
    }

    private fun statusMessage(): String {
        val state = when {
            !enabled -> "disabled and hidden"
            cursorView != null && pinned -> "enabled and pinned visible"
            cursorView != null -> "enabled and visible"
            pinned -> "enabled and pinned, currently hidden until the screen is on and unlocked"
            else -> "enabled and hidden"
        }
        return "Cursor is $state at ${positionText()}."
    }

    private fun positionText(): String =
        "${formatPercent(lastXPercent)}%,${formatPercent(lastYPercent)}%"

    private fun formatPercent(value: Float): String {
        val safe = if (value.isFinite()) value.coerceIn(0f, 100f) else DEFAULT_PERCENT
        return String.format(Locale.US, "%.1f", safe).trimEnd('0').trimEnd('.')
    }

    private fun storedPercent(key: String): Float {
        val value = legacyPrefs.getFloat(key, DEFAULT_PERCENT)
        return if (value.isFinite()) value.coerceIn(0f, 100f) else DEFAULT_PERCENT
    }

    private fun setPosition(xPercent: Float, yPercent: Float) {
        lastXPercent = xPercent.coerceIn(0f, 100f)
        lastYPercent = yPercent.coerceIn(0f, 100f)
    }

    private fun persistState() {
        legacyPrefs.edit()
            .putBoolean(KEY_PINNED, pinned)
            .apply()
        settings.setCursorEnabled(enabled)
    }

    private fun persistPosition() {
        legacyPrefs.edit()
            .putFloat(KEY_X, lastXPercent)
            .putFloat(KEY_Y, lastYPercent)
            .apply()
    }

    private fun rememberPixelPosition(x: Float, y: Float) {
        val (width, height) = screenSize()
        if (width <= 0f || height <= 0f) return
        setPosition(x / width * 100f, y / height * 100f)
        persistPosition()
    }

    private fun screenSize(): Pair<Float, Float> = ScreenMetrics.realSize(service)

    private fun screenUsable(): Boolean {
        val interactive = powerManager?.isInteractive ?: true
        val locked = keyguardManager?.isKeyguardLocked ?: false
        return interactive && !locked
    }

    private fun showAtPercent(xPercent: Float, yPercent: Float, pressed: Boolean): Boolean {
        val (width, height) = screenSize()
        val x = width * xPercent.coerceIn(0f, 100f) / 100f
        val y = height * yPercent.coerceIn(0f, 100f) / 100f
        return showAt(x, y, pressed, fromPercent = true)
    }

    private fun effectiveLinger(lingerMs: Long): Long =
        if (lingerMs < 0L) autoLingerMs else lingerMs

    /** Show a quick click at the target. */
    fun tap(x: Float, y: Float, lingerMs: Long = AUTO_LINGER) {
        if (!showAt(x, y, pressed = false)) return
        pulse()
        scheduleHide(effectiveLinger(lingerMs))
    }

    /** Show a held press at the target for [durationMs]. */
    fun press(
        x: Float,
        y: Float,
        durationMs: Long,
        lingerMs: Long = AUTO_LINGER
    ) {
        if (!showAt(x, y, pressed = true)) return
        val hold = durationMs.coerceIn(1L, 4_000L)
        scheduleHide(hold + effectiveLinger(lingerMs))
        handler.removeCallbacks(releaseRunnable)
        handler.postDelayed(releaseRunnable, hold)
    }

    /** Show the pointer at the start and animate it along a straight gesture. */
    fun glide(
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        durationMs: Long,
        lingerMs: Long = AUTO_LINGER
    ) {
        if (!showAt(fromX, fromY, pressed = false)) return
        pulse()
        val length = durationMs.coerceAtLeast(1L)
        animateTo(fromX, fromY, toX, toY, length)
        scheduleHide(length + effectiveLinger(lingerMs))
    }

    /** Start a continued drag; [maxVisibleMs] is extended by [moveTo]. */
    fun beginPress(x: Float, y: Float, maxVisibleMs: Long) {
        if (!showAt(x, y, pressed = true)) return
        scheduleHide(maxVisibleMs)
    }

    /** Follow a continued drag to the next point over [durationMs]. */
    fun moveTo(x: Float, y: Float, durationMs: Long, lingerMs: Long = AUTO_LINGER) {
        val cursor = cursorView
        if (cursor == null) {
            if (!showAt(x, y, pressed = true)) return
            scheduleHide(durationMs.coerceAtLeast(1L) + effectiveLinger(lingerMs))
            return
        }
        val startX = currentX
        val startY = currentY
        val length = durationMs.coerceAtLeast(1L)
        animateTo(startX, startY, x, y, length)
        scheduleHide(length + effectiveLinger(lingerMs))
    }

    /** Release the drag highlight and update the remembered pointer position. */
    fun endPress(lingerMs: Long = AUTO_LINGER) {
        handler.removeCallbacks(releaseRunnable)
        val cursor = cursorView ?: return
        cursor.holding = false
        rememberPixelPosition(currentX, currentY)
        pulse()
        scheduleHide(effectiveLinger(lingerMs))
    }

    /** Restart the pulse without moving the pointer. */
    fun pulseNow(lingerMs: Long = AUTO_LINGER) {
        if (cursorView == null) return
        pulse()
        scheduleHide(effectiveLinger(lingerMs))
    }

    /** Stop showing a failed or interrupted gesture quickly. */
    fun dismissSoon(delayMs: Long = 350L) {
        handler.removeCallbacks(releaseRunnable)
        cursorView?.holding = false
        scheduleHide(delayMs)
    }

    /**
     * Temporarily remove the overlay while preserving a pinned state. Used
     * around look/screenshots and when the service is torn down; the service
     * calls restoreIfPinned() after a look/screenshot and on reconnect.
     */
    fun hideNow() {
        removeOverlay()
    }

    /** Service teardown: cancel everything and release the overlay window. */
    fun destroy() {
        destroyed = true
        removeOverlay()
    }

    private fun removeOverlay() {
        handler.removeCallbacks(hideRunnable)
        handler.removeCallbacks(releaseRunnable)
        moveAnimator?.cancel()
        moveAnimator = null
        pulseAnimator?.cancel()
        pulseAnimator = null
        val cursor = cursorView
        val windowManager = activeManager
        cursorView = null
        params = null
        activeManager = null
        if (cursor != null && windowManager != null) {
            runCatching { windowManager.removeView(cursor) }
        }
    }

    private fun scheduleHide(delayMs: Long) {
        handler.removeCallbacks(hideRunnable)
        if (pinned) return
        handler.postDelayed(hideRunnable, delayMs.coerceAtLeast(MIN_VISIBLE_MS))
    }

    private fun pulse() {
        val cursor = cursorView ?: return
        if (!rippleEnabled) {
            pulseAnimator?.cancel()
            pulseAnimator = null
            cursor.pulse = 0f
            return
        }
        pulseAnimator?.cancel()
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = PULSE_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { animation ->
                if (cursorView === cursor) {
                    cursor.pulse = animation.animatedValue as Float
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (cursorView === cursor && pulseAnimator === animation) {
                        cursor.pulse = 1f
                    }
                }
            })
        }
        pulseAnimator = animator
        animator.start()
    }

    private fun showAt(
        x: Float,
        y: Float,
        pressed: Boolean,
        fromPercent: Boolean = false
    ): Boolean {
        if (destroyed || !enabled || !screenUsable()) return false
        handler.removeCallbacks(hideRunnable)
        handler.removeCallbacks(releaseRunnable)
        cancelMove()
        pulseAnimator?.cancel()
        pulseAnimator = null
        val cursor = ensureView(x, y) ?: return false
        cursor.holding = pressed
        cursor.pulse = 0f
        if (!place(x, y, cursor)) return false
        if (!fromPercent) rememberPixelPosition(x, y)
        cursor.invalidate()
        return true
    }

    private fun ensureView(x: Float, y: Float): CursorView? {
        cursorView?.let { return it }
        val layout = buildLayout(x, y)
        val primaryManager = service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        var primaryFailure: String? = null
        if (primaryManager != null) {
            val view = CursorView(service, scaledDensity, rippleEnabled)
            try {
                primaryManager.addView(view, layout)
                attach(view, primaryManager, layout, x, y)
                return view
            } catch (error: Exception) {
                primaryFailure = "${error.javaClass.simpleName}: " +
                    (error.message?.take(80) ?: "no message")
            }
        } else {
            primaryFailure = "no window manager"
        }

        // Some OEM builds reject an overlay added through the service window
        // manager. On Android 11+ retry once with the dedicated accessibility
        // window context, which is the other supported owner of this window.
        var fallbackFailure: String? = null
        if (Build.VERSION.SDK_INT >= 30) {
            val context = runCatching {
                service.createWindowContext(
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    null
                )
            }.getOrNull()
            val fallbackManager = context?.let {
                runCatching {
                    it.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                }.getOrNull()
            }
            if (context != null && fallbackManager != null) {
                val densityHere = context.resources.displayMetrics.density
                val fallbackLayout = buildLayout(x, y)
                val view = CursorView(context, densityHere * scale, rippleEnabled)
                try {
                    fallbackManager.addView(view, fallbackLayout)
                    attach(view, fallbackManager, fallbackLayout, x, y)
                    if (!overlayReadyLogged) {
                        overlayReadyLogged = true
                        Logs.add("access", "pointer overlay ready (window context fallback)")
                    }
                    return view
                } catch (error: Exception) {
                    fallbackFailure = "${error.javaClass.simpleName}: " +
                        (error.message?.take(80) ?: "no message")
                }
            } else {
                fallbackFailure = "window context unavailable"
            }
        }

        if (!overlayFailureLogged) {
            overlayFailureLogged = true
            val detail = buildString {
                append(primaryFailure)
                if (Build.VERSION.SDK_INT >= 30) {
                    append("; fallback ")
                    append(fallbackFailure ?: "failed")
                }
            }
            Logs.add("access", "pointer overlay unavailable: $detail")
        }
        return null
    }

    private fun attach(
        view: CursorView,
        manager: WindowManager,
        layout: WindowManager.LayoutParams,
        x: Float,
        y: Float
    ) {
        cursorView = view
        params = layout
        activeManager = manager
        currentX = x
        currentY = y
        if (!overlayReadyLogged) {
            overlayReadyLogged = true
            Logs.add("access", "pointer overlay ready")
        }
    }

    private fun buildLayout(x: Float, y: Float): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            windowPx.roundToInt(),
            windowPx.roundToInt(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = (x - tipPx).roundToInt()
            this.y = (y - tipPx).roundToInt()
            if (Build.VERSION.SDK_INT >= 30) {
                // Ignore status bar, navigation bar and cutout insets so the
                // window's top-left is the real display origin and the arrow
                // tip lands exactly on the gesture point.
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun place(x: Float, y: Float, cursor: CursorView): Boolean {
        val manager = activeManager ?: return false
        val layout = params ?: return false
        currentX = x
        currentY = y
        val nextX = (x - tipPx).roundToInt()
        val nextY = (y - tipPx).roundToInt()
        if (layout.x == nextX && layout.y == nextY) return true
        layout.x = nextX
        layout.y = nextY
        return try {
            manager.updateViewLayout(cursor, layout)
            true
        } catch (_: Exception) {
            hideNow()
            false
        }
    }

    private fun animateTo(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ) {
        cancelMove()
        if (endX == startX && endY == startY) {
            cursorView?.let { place(endX, endY, it) }
            return
        }
        val cursor = cursorView ?: return
        var cancelled = false
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            // Gesture strokes move at a constant speed; matching that linear
            // motion keeps the pointer on the same path as the dispatched touch.
            interpolator = LinearInterpolator()
            addUpdateListener { animation ->
                val fraction = animation.animatedValue as Float
                val x = startX + (endX - startX) * fraction
                val y = startY + (endY - startY) * fraction
                if (cursorView === cursor) place(x, y, cursor)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (moveAnimator === animation) moveAnimator = null
                    if (!cancelled && cursorView === cursor) {
                        rememberPixelPosition(endX, endY)
                    }
                }
            })
        }
        moveAnimator = animator
        animator.start()
    }

    private fun cancelMove() {
        moveAnimator?.cancel()
        moveAnimator = null
    }

    /** Draws a classic arrow pointer with a soft presence ring behind its tip. */
    private class CursorView(
        context: Context,
        private val density: Float,
        rippleEnabled: Boolean
    ) : View(context) {

        var rippleEnabled: Boolean = rippleEnabled
            set(value) {
                if (field != value) {
                    field = value
                    if (!value) pulse = 0f
                    invalidate()
                }
            }

        var pulse: Float = 0f
            set(value) {
                field = value.coerceIn(0f, 1f)
                invalidate()
            }

        var holding: Boolean = false
            set(value) {
                if (field != value) {
                    field = value
                    invalidate()
                }
            }

        private val tipX = TIP_DP * density
        private val tipY = TIP_DP * density
        private val outlineWidth = 2.4f * density
        private val haloFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val haloStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.8f * density
        }
        private val arrow = Path().apply {
            val x = tipX
            val y = tipY
            moveTo(x, y)
            lineTo(x, y + 21.3f * density)
            lineTo(x + 5.75f * density, y + 15.5f * density)
            lineTo(x + 9.9f * density, y + 23.9f * density)
            lineTo(x + 13.8f * density, y + 22.2f * density)
            lineTo(x + 9.7f * density, y + 13.9f * density)
            lineTo(x + 16.6f * density, y + 13.9f * density)
            close()
        }
        private val arrowFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#F8FAFF")
        }
        private val arrowOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = outlineWidth
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            color = Color.parseColor("#2B3350")
        }

        init {
            isFocusable = false
            isClickable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            contentDescription = null
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val accent = if (holding) Color.parseColor("#D89A3C") else Color.parseColor("#5AD7F5")
            val wave = pulse.coerceIn(0f, 1f)
            if (rippleEnabled) {
                val radius = (11.5f + wave * 7.0f) * density
                haloFill.color = withAlpha(accent, if (holding) 94 else 68 - (wave * 26f).toInt())
                haloStroke.color = withAlpha(accent, if (holding) 210 else 175)
                canvas.drawCircle(tipX, tipY, radius, haloFill)
                canvas.drawCircle(tipX, tipY, radius, haloStroke)
            } else {
                val radius = 11.5f * density
                haloFill.color = withAlpha(accent, if (holding) 88 else 44)
                haloStroke.color = withAlpha(accent, if (holding) 205 else 145)
                canvas.drawCircle(tipX, tipY, radius, haloFill)
                canvas.drawCircle(tipX, tipY, radius, haloStroke)
            }
            if (holding) {
                haloFill.color = withAlpha(accent, 150)
                canvas.drawCircle(tipX, tipY, 4.8f * density, haloFill)
            }
            canvas.drawPath(arrow, arrowFill)
            canvas.drawPath(arrow, arrowOutline)
        }

        private fun withAlpha(color: Int, alpha: Int): Int {
            return Color.argb(
                alpha.coerceIn(0, 255),
                Color.red(color),
                Color.green(color),
                Color.blue(color)
            )
        }
    }

    private companion object {
        const val WINDOW_DP = 52f
        const val TIP_DP = 20f
        const val PULSE_MS = 360L
        const val AUTO_LINGER = -1L
        const val MIN_VISIBLE_MS = 220L

        const val PREFS_NAME = "aura_cursor"
        const val KEY_PINNED = "pinned"
        const val KEY_X = "x_percent"
        const val KEY_Y = "y_percent"
        const val DEFAULT_PERCENT = 50f
    }
}
