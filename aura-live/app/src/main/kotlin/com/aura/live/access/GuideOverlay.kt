package com.aura.live.access

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.aura.live.data.Logs
import com.aura.live.operator.OperatorGuard
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * MAX's visual-only Guide layer, adapted from Open Skydive's draw overlay.
 *
 * Marks are drawn on a TYPE_ACCESSIBILITY_OVERLAY owned by the service. The
 * window is never focusable, never touchable, never clickable and marked
 * unimportant for accessibility, so it can only be seen: it cannot receive
 * touches, capture input, become an accessibility target or grant access.
 * Every mark is one-shot guidance placed by an explicit screen_guide tool
 * call; nothing here activates, presses or types into an app.
 *
 * Non-keep marks fade after a few seconds. Keep marks stay while the same app
 * window is in front, and everything clears on screen-off, lock, a window
 * switch, service interruption/stop or an explicit clear.
 */
class GuideOverlay(private val service: AccessibilityService) {

    data class ControlResult(val success: Boolean, val message: String)

    private data class Mark(
        val id: Long,
        val shape: String,
        val x: Float,
        val y: Float,
        val r: Float,
        val w: Float,
        val h: Float,
        val x2: Float,
        val y2: Float,
        val number: Int,
        val label: String,
        val keep: Boolean,
        val color: Int
    )

    private val handler = Handler(Looper.getMainLooper())
    private val appContext = service.applicationContext
    private val manager = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    private val density = service.resources.displayMetrics.density
    private val powerManager =
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val keyguardManager =
        appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
    private val marks = ArrayList<Mark>()
    private var nextId = 1L
    private var overlayView: GuideView? = null
    private var params: WindowManager.LayoutParams? = null
    private var activeManager: WindowManager? = null
    private var destroyed = false
    private var overlayFailureLogged = false
    private var overlayReadyLogged = false
    private val expireRunnables = HashMap<Long, Runnable>()

    /** Apply one screen_guide action. [resolveElement] maps a screen_look index to bounds. */
    fun control(
        actionRaw: String,
        mark: MaxAccessibility.SystemCommand.GuideMark,
        resolveElement: (Int) -> Rect?
    ): ControlResult {
        val action = actionRaw.trim().lowercase(Locale.US)
        if (action == "status") return ControlResult(true, statusMessage())
        if (action == "clear") {
            clearAll()
            return ControlResult(true, "Cleared all guide marks.")
        }
        if (destroyed) return ControlResult(false, "Guide overlay is not available.")
        val blocked = OperatorGuard.resolve(service, allowOwn = true)
        if (blocked is OperatorGuard.Target.Blocked) {
            return ControlResult(false, blocked.message)
        }
        if (!screenUsable()) {
            return ControlResult(false, "The screen is off or locked, so guidance cannot be shown now.")
        }
        if (action !in SHAPES) {
            return ControlResult(false, "Unknown guide action. Use point, circle, box, arrow, step, label, clear or status.")
        }
        val keep = mark.keep
        if (keep && marks.count { it.keep } >= MAX_KEEP) {
            return ControlResult(false, "At most $MAX_KEEP kept guide marks; clear or erase first.")
        }
        if (marks.size >= MAX_MARKS) {
            removeOldestTransient()
            if (marks.size >= MAX_MARKS) {
                return ControlResult(false, "Too many guide marks are showing; clear them first.")
            }
        }

        val built = buildMark(action, mark, resolveElement)
            ?: return ControlResult(false, buildFailureMessage(action, mark))

        val color = if (keep) KEEP_COLOR else ACCENT_COLOR
        val added = Mark(
            id = nextId++,
            shape = action,
            x = built.x,
            y = built.y,
            r = built.r,
            w = built.w,
            h = built.h,
            x2 = built.x2,
            y2 = built.y2,
            number = built.number,
            label = built.label,
            keep = keep,
            color = color
        )
        marks.add(added)
        if (!showOverlay()) {
            marks.remove(added)
            return ControlResult(
                false,
                "Could not show the guide overlay. Check Settings > Logs for the overlay error."
            )
        }
        refreshView()
        if (!keep) {
            val runnable = Runnable {
                expireRunnables.remove(added.id)
                if (marks.remove(added)) {
                    if (marks.isEmpty()) removeOverlay() else refreshView()
                }
            }
            expireRunnables[added.id] = runnable
            handler.postDelayed(runnable, TRANSIENT_MS)
        }
        return ControlResult(true, successMessage(action, keep, marks.size))
    }

    /** Clear every mark and remove the overlay. */
    fun clearAll() {
        expireRunnables.values.forEach { handler.removeCallbacks(it) }
        expireRunnables.clear()
        marks.clear()
        removeOverlay()
    }

    /** Screen-off/lock: drop everything so nothing lingers into a secure screen. */
    fun refreshScreenState() {
        if (destroyed) return
        if (!screenUsable()) clearAll()
    }

    /** Window switch: static guidance could point at the wrong app, so clear it. */
    fun onWindowChanged() {
        if (marks.isNotEmpty()) clearAll()
    }

    /** Temporarily hide while looking or taking a screenshot, keeping the marks. */
    fun hideWindow() {
        removeOverlay()
    }

    /** Put the marks back after a temporary hide when the screen is usable. */
    fun restoreIfVisible() {
        if (destroyed || marks.isEmpty() || !screenUsable()) return
        if (showOverlay()) refreshView()
    }

    fun onInterrupt() {
        clearAll()
    }

    fun onUnbind() {
        clearAll()
    }

    fun destroy() {
        destroyed = true
        clearAll()
    }

    private data class Built(
        val x: Float,
        val y: Float,
        val r: Float = 0f,
        val w: Float = 0f,
        val h: Float = 0f,
        val x2: Float = 0f,
        val y2: Float = 0f,
        val number: Int = 0,
        val label: String = ""
    )

    private fun buildMark(
        shape: String,
        mark: MaxAccessibility.SystemCommand.GuideMark,
        resolveElement: (Int) -> Rect?
    ): Built? {
        if (mark.index >= 0) {
            val bounds = resolveElement(mark.index) ?: return null
            if (bounds.width() <= 0 || bounds.height() <= 0) return null
            val (screenW, screenH) = screenSize()
            if (screenW <= 0f || screenH <= 0f) return null
            val left = bounds.left.coerceIn(0, screenW.roundToInt()) * 100f / screenW
            val top = bounds.top.coerceIn(0, screenH.roundToInt()) * 100f / screenH
            val right = bounds.right.coerceIn(0, screenW.roundToInt()) * 100f / screenW
            val bottom = bounds.bottom.coerceIn(0, screenH.roundToInt()) * 100f / screenH
            val centerX = (left + right) / 2f
            val centerY = (top + bottom) / 2f
            val widthPct = (right - left).coerceAtLeast(1f)
            val heightPct = (bottom - top).coerceAtLeast(1f)
            return when (shape) {
                "box" -> Built(
                    x = left, y = top, w = widthPct, h = heightPct,
                    label = cleanLabel(mark.label)
                )
                "circle" -> Built(
                    x = centerX, y = centerY,
                    r = max(widthPct, heightPct) * 0.65f,
                    label = cleanLabel(mark.label)
                )
                "arrow" -> {
                    val startX = mark.xPercent.coerceIn(0f, 100f)
                    val startY = mark.yPercent.coerceIn(0f, 100f)
                    Built(
                        x = startX, y = startY, x2 = centerX, y2 = centerY,
                        label = cleanLabel(mark.label)
                    )
                }
                "step" -> Built(
                    x = centerX, y = centerY,
                    number = mark.number.coerceIn(1, 99),
                    label = cleanLabel(mark.label)
                )
                "label" -> Built(
                    x = centerX, y = centerY,
                    label = cleanLabel(mark.label).ifEmpty { "Element ${mark.index}" }
                )
                else -> Built(
                    x = centerX, y = centerY,
                    label = cleanLabel(mark.label)
                )
            }
        }
        return when (shape) {
            "point" -> Built(
                x = mark.xPercent, y = mark.yPercent,
                label = cleanLabel(mark.label)
            )
            "circle" -> Built(
                x = mark.xPercent, y = mark.yPercent,
                r = mark.rPercent.coerceIn(1f, 50f),
                label = cleanLabel(mark.label)
            )
            "box" -> Built(
                x = mark.xPercent, y = mark.yPercent,
                w = mark.wPercent, h = mark.hPercent,
                label = cleanLabel(mark.label)
            )
            "arrow" -> Built(
                x = mark.xPercent, y = mark.yPercent,
                x2 = mark.x2Percent, y2 = mark.y2Percent,
                label = cleanLabel(mark.label)
            )
            "step" -> Built(
                x = mark.xPercent, y = mark.yPercent,
                number = mark.number.coerceIn(1, 99),
                label = cleanLabel(mark.label)
            )
            "label" -> Built(
                x = mark.xPercent, y = mark.yPercent,
                label = cleanLabel(mark.label)
            )
            else -> null
        }
    }

    private fun buildFailureMessage(
        shape: String,
        mark: MaxAccessibility.SystemCommand.GuideMark
    ): String = if (mark.index >= 0) {
        "Element #${mark.index} is not available in the latest screen_look. Run screen_look again or use coordinates."
    } else {
        "Could not place the $shape guide mark. Check its coordinates."
    }

    private fun cleanLabel(raw: String): String =
        raw.replace(Regex("[\\p{Cntrl}]+"), " ").trim().take(MAX_LABEL)

    private fun successMessage(shape: String, keep: Boolean, count: Int): String {
        val life = if (keep) "kept until clear, lock or a window switch" else "shown briefly"
        return "Guide $shape $life. Visual only; nothing was pressed (" +
            "$count mark${if (count == 1) "" else "s"} visible)."
    }

    private fun statusMessage(): String {
        val visible = marks.size
        val kept = marks.count { it.keep }
        return if (visible == 0) {
            "No guide marks are showing."
        } else {
            "$visible guide mark${if (visible == 1) "" else "s"} visible " +
                "($kept kept). They are visual only and never touch or press anything."
        }
    }

    private fun removeOldestTransient() {
        val first = marks.firstOrNull { !it.keep } ?: return
        expireRunnables.remove(first.id)?.let { handler.removeCallbacks(it) }
        marks.remove(first)
    }

    private fun screenUsable(): Boolean {
        val interactive = powerManager?.isInteractive ?: true
        val locked = keyguardManager?.isKeyguardLocked ?: false
        return interactive && !locked
    }

    private fun screenSize(): Pair<Float, Float> = ScreenMetrics.realSize(service)

    private fun showOverlay(): Boolean {
        if (destroyed || marks.isEmpty()) return false
        overlayView?.let { return true }
        val (screenW, screenH) = screenSize()
        if (screenW <= 0f || screenH <= 0f) return false
        val layout = buildLayout(screenW.roundToInt(), screenH.roundToInt())
        val primaryManager = service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        var primaryFailure: String? = null
        if (primaryManager != null) {
            val view = GuideView(service, density)
            try {
                primaryManager.addView(view, layout)
                attach(view, primaryManager, layout)
                return true
            } catch (error: Exception) {
                primaryFailure = "${error.javaClass.simpleName}: " +
                    (error.message?.take(80) ?: "no message")
            }
        } else {
            primaryFailure = "no window manager"
        }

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
                val fallbackLayout = buildLayout(screenW.roundToInt(), screenH.roundToInt())
                val view = GuideView(context, context.resources.displayMetrics.density)
                try {
                    fallbackManager.addView(view, fallbackLayout)
                    attach(view, fallbackManager, fallbackLayout)
                    if (!overlayReadyLogged) {
                        overlayReadyLogged = true
                        Logs.add("access", "guide overlay ready (window context fallback)")
                    }
                    return true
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
            Logs.add("access", "guide overlay unavailable: $detail")
        }
        return false
    }

    private fun attach(
        view: GuideView,
        windowManager: WindowManager,
        layout: WindowManager.LayoutParams
    ) {
        overlayView = view
        params = layout
        activeManager = windowManager
        if (!overlayReadyLogged) {
            overlayReadyLogged = true
            Logs.add("access", "guide overlay ready")
        }
    }

    private fun refreshView() {
        overlayView?.setMarks(marks.toList())
    }

    private fun removeOverlay() {
        val view = overlayView
        val windowManager = activeManager
        overlayView = null
        params = null
        activeManager = null
        if (view != null && windowManager != null) {
            runCatching { windowManager.removeView(view) }
        }
    }

    private fun buildLayout(widthPx: Int, heightPx: Int): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            widthPx,
            heightPx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
    }

    private class GuideView(
        context: Context,
        private val density: Float
    ) : View(context) {

        private var marks: List<Mark> = emptyList()
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 14f * density
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.LEFT
        }
        private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#10141F")
            textSize = 15f * density
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val underlay = Color.parseColor("#CC10141F")
        private val pillFill = Color.parseColor("#E610141F")

        init {
            isFocusable = false
            isClickable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            contentDescription = null
            setWillNotDraw(false)
        }

        fun setMarks(next: List<Mark>) {
            marks = next
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f || marks.isEmpty()) return
            for (mark in marks) {
                drawMark(canvas, mark, w, h)
            }
        }

        private fun drawMark(canvas: Canvas, mark: Mark, w: Float, h: Float) {
            val cx = w * mark.x / 100f
            val cy = h * mark.y / 100f
            val darkWidth = 6f * density
            val lineWidth = 3.2f * density
            when (mark.shape) {
                "point" -> {
                    val radius = 16f * density
                    strokePaint.strokeWidth = darkWidth
                    strokePaint.color = underlay
                    canvas.drawCircle(cx, cy, radius + 1.5f * density, strokePaint)
                    strokePaint.strokeWidth = lineWidth
                    strokePaint.color = mark.color
                    canvas.drawCircle(cx, cy, radius, strokePaint)
                    fillPaint.color = mark.color
                    canvas.drawCircle(cx, cy, 4.5f * density, fillPaint)
                    if (mark.label.isNotEmpty()) {
                        drawPill(
                            canvas, mark.label,
                            cx + radius + 8f * density,
                            cy - 15f * density,
                            mark.color, w, h
                        )
                    }
                }
                "circle" -> {
                    val radius = min(w, h) * mark.r.coerceIn(1f, 50f) / 100f
                    strokePaint.strokeWidth = darkWidth
                    strokePaint.color = underlay
                    canvas.drawOval(
                        RectF(cx - radius, cy - radius, cx + radius, cy + radius),
                        strokePaint
                    )
                    strokePaint.strokeWidth = lineWidth
                    strokePaint.color = mark.color
                    canvas.drawOval(
                        RectF(cx - radius, cy - radius, cx + radius, cy + radius),
                        strokePaint
                    )
                    if (mark.label.isNotEmpty()) {
                        drawPill(
                            canvas, mark.label,
                            cx - radius * 0.6f,
                            cy - radius - 34f * density,
                            mark.color, w, h
                        )
                    }
                }
                "box" -> {
                    val left = w * mark.x / 100f
                    val top = h * mark.y / 100f
                    val right = w * (mark.x + mark.w) / 100f
                    val bottom = h * (mark.y + mark.h) / 100f
                    val rect = RectF(left, top, right, bottom)
                    val corner = 12f * density
                    fillPaint.color = withAlpha(mark.color, 34)
                    canvas.drawRoundRect(rect, corner, corner, fillPaint)
                    strokePaint.strokeWidth = darkWidth
                    strokePaint.color = underlay
                    canvas.drawRoundRect(rect, corner, corner, strokePaint)
                    strokePaint.strokeWidth = lineWidth
                    strokePaint.color = mark.color
                    canvas.drawRoundRect(rect, corner, corner, strokePaint)
                    if (mark.label.isNotEmpty()) {
                        drawPill(
                            canvas, mark.label,
                            left + 6f * density,
                            top - 36f * density,
                            mark.color, w, h
                        )
                    }
                }
                "arrow" -> {
                    val x1 = w * mark.x / 100f
                    val y1 = h * mark.y / 100f
                    val x2 = w * mark.x2 / 100f
                    val y2 = h * mark.y2 / 100f
                    drawArrow(canvas, x1, y1, x2, y2, mark.color, darkWidth, lineWidth)
                    if (mark.label.isNotEmpty()) {
                        drawPill(
                            canvas, mark.label,
                            (x1 + x2) / 2f - 40f * density,
                            (y1 + y2) / 2f - 40f * density,
                            mark.color, w, h
                        )
                    }
                }
                "step" -> {
                    val radius = 17f * density
                    strokePaint.strokeWidth = darkWidth
                    strokePaint.color = underlay
                    canvas.drawCircle(cx, cy, radius + 1.5f * density, strokePaint)
                    fillPaint.color = mark.color
                    canvas.drawCircle(cx, cy, radius, fillPaint)
                    val baseline = cy - (numberPaint.descent() + numberPaint.ascent()) / 2f
                    canvas.drawText(mark.number.toString(), cx, baseline, numberPaint)
                    if (mark.label.isNotEmpty()) {
                        drawPill(
                            canvas, mark.label,
                            cx + radius + 8f * density,
                            cy - 15f * density,
                            mark.color, w, h
                        )
                    }
                }
                "label" -> {
                    drawPill(
                        canvas, mark.label.ifEmpty { "Here" },
                        cx, cy, mark.color, w, h
                    )
                }
            }
        }

        private fun drawArrow(
            canvas: Canvas,
            x1: Float,
            y1: Float,
            x2: Float,
            y2: Float,
            color: Int,
            darkWidth: Float,
            lineWidth: Float
        ) {
            val dx = x2 - x1
            val dy = y2 - y1
            if (dx == 0f && dy == 0f) return
            val angle = atan2(dy, dx)
            val headLength = 22f * density
            val headWidth = 10f * density
            val ux = dx / (kotlin.math.hypot(dx, dy))
            val uy = dy / (kotlin.math.hypot(dx, dy))
            val shaftEndX = x2 - ux * headLength * 0.72f
            val shaftEndY = y2 - uy * headLength * 0.72f

            strokePaint.strokeWidth = darkWidth
            strokePaint.color = underlay
            canvas.drawLine(x1, y1, shaftEndX, shaftEndY, strokePaint)
            strokePaint.strokeWidth = lineWidth
            strokePaint.color = color
            canvas.drawLine(x1, y1, shaftEndX, shaftEndY, strokePaint)

            val baseX = x2 - cos(angle) * headLength
            val baseY = y2 - sin(angle) * headLength
            val perpX = -sin(angle) * headWidth
            val perpY = cos(angle) * headWidth
            val head = Path().apply {
                moveTo(x2, y2)
                lineTo(baseX + perpX, baseY + perpY)
                lineTo(baseX - perpX, baseY - perpY)
                close()
            }
            strokePaint.strokeWidth = darkWidth * 0.8f
            strokePaint.color = underlay
            canvas.drawPath(head, strokePaint)
            fillPaint.color = color
            canvas.drawPath(head, fillPaint)
        }

        private fun drawPill(
            canvas: Canvas,
            text: String,
            anchorX: Float,
            anchorY: Float,
            color: Int,
            viewW: Float,
            viewH: Float
        ) {
            if (text.isEmpty()) return
            val horizontalPad = 10f * density
            val verticalPad = 6f * density
            val textWidth = textPaint.measureText(text)
            val boxWidth = textWidth + horizontalPad * 2
            val metrics = textPaint.fontMetrics
            val boxHeight = (metrics.descent - metrics.ascent) + verticalPad * 2
            val left = anchorX.coerceIn(4f * density, max(4f * density, viewW - boxWidth - 4f * density))
            val top = anchorY.coerceIn(4f * density, max(4f * density, viewH - boxHeight - 4f * density))
            val rect = RectF(left, top, left + boxWidth, top + boxHeight)
            val corner = 10f * density
            fillPaint.color = pillFill
            canvas.drawRoundRect(rect, corner, corner, fillPaint)
            strokePaint.strokeWidth = 2f * density
            strokePaint.color = color
            canvas.drawRoundRect(rect, corner, corner, strokePaint)
            val baseline = top + verticalPad - metrics.ascent
            canvas.drawText(text, left + horizontalPad, baseline, textPaint)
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
        val SHAPES = setOf("point", "circle", "box", "arrow", "step", "label")
        val ACCENT_COLOR = Color.parseColor("#5AD7F5")
        val KEEP_COLOR = Color.parseColor("#FFC857")
        const val MAX_MARKS = 32
        const val MAX_KEEP = 12
        const val MAX_LABEL = 80
        const val TRANSIENT_MS = 9_000L
    }
}
