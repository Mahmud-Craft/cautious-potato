package com.aura.live.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * ClayDrawable is the one surface used by cards, bubbles, chips, and buttons.
 *
 * It draws:
 *  - a soft dark shadow below/right,
 *  - a bright glossy rim above/left,
 *  - a light gradient inside above/left,
 *  - a subtle darker gradient inside below/right.
 *
 * Pressing flips the shadow direction and shrinks the surface slightly.
 */
class ClayDrawable(
    context: Context,
    private val color: Int,
    radiusDp: Float = 28f,
    depthDp: Float = 8f
) : Drawable() {

    private val density = context.resources.displayMetrics.density
    private val radius = radiusDp * density
    private val depth = depthDp * density

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val light = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val path = Path()
    private val rect = RectF()

    private var pressed = false

    fun setPressed(value: Boolean) {
        if (pressed == value) return
        pressed = value
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return

        val inset = if (pressed) depth * 0.35f else 0f
        rect.set(
            b.left + inset,
            b.top + inset,
            b.right - inset,
            b.bottom - inset
        )

        val direction = if (pressed) -1f else 1f
        val shadowBase = darken(color, 0.48f)
        val layers = 6
        for (index in layers downTo 1) {
            val fraction = index / layers.toFloat()
            val offset = depth * fraction
            shadow.color = withAlpha(shadowBase, (34 + 14 * (layers - index)).coerceAtMost(72))
            val left = rect.left + offset * 0.30f * direction
            val top = rect.top + offset * 0.72f * direction
            canvas.drawRoundRect(
                left,
                top,
                rect.right + offset * 0.30f * direction,
                rect.bottom + offset * 0.72f * direction,
                radius,
                radius,
                shadow
            )
        }

        fill.color = color
        canvas.drawRoundRect(rect, radius, radius, fill)

        path.reset()
        path.addRoundRect(rect, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(path)

        light.shader = LinearGradient(
            rect.left,
            rect.top,
            rect.right,
            rect.bottom,
            withAlpha(Color.WHITE, 105),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(rect, light)

        light.shader = LinearGradient(
            rect.right,
            rect.bottom,
            rect.left,
            rect.top,
            withAlpha(darken(color, 0.35f), 45),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(rect, light)
        canvas.restore()
        light.shader = null

        rim.color = withAlpha(Color.WHITE, if (pressed) 90 else 160)
        canvas.drawRoundRect(
            rect.left + 0.8f * density,
            rect.top + 0.8f * density,
            rect.right - 0.8f * density,
            rect.bottom - 0.8f * density,
            radius,
            radius,
            rim
        )

        if (pressed) {
            shadow.color = withAlpha(darken(color, 0.55f), 32)
            canvas.drawRoundRect(rect, radius, radius, shadow)
        }
    }

    override fun setAlpha(alpha: Int) {
        fill.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fill.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Drawable")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private fun darken(source: Int, amount: Float): Int {
        val factor = 1f - amount.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(source) * factor).toInt(),
            (Color.green(source) * factor).toInt(),
            (Color.blue(source) * factor).toInt()
        )
    }

    private fun withAlpha(source: Int, alpha: Int): Int =
        Color.argb(
            alpha.coerceIn(0, 255),
            Color.red(source),
            Color.green(source),
            Color.blue(source)
        )
}

object Clay {

    /** Set from the saved interface preference before the first press. */
    @Volatile
    var haptics: Boolean = true

    fun apply(
        view: View,
        color: Int,
        radiusDp: Float = 28f,
        depthDp: Float = 8f
    ): ClayDrawable {
        val drawable = ClayDrawable(view.context, color, radiusDp, depthDp)
        view.background = drawable
        view.clipToOutline = false
        return drawable
    }

    /**
     * Press feedback: the surface sinks, the shadow flips, and it springs back
     * on release. Kept as a touch listener so normal click handling still runs.
     */
    fun press(view: View) {
        view.setOnTouchListener { target, event ->
            val drawable = target.background as? ClayDrawable
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    target.animate().cancel()
                    target.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90L).start()
                    drawable?.setPressed(true)
                    if (haptics) {
                        target.performHapticFeedback(
                            android.view.HapticFeedbackConstants.KEYBOARD_TAP
                        )
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    target.animate().cancel()
                    target.animate().scaleX(1f).scaleY(1f).setDuration(180L).start()
                    drawable?.setPressed(false)
                }
            }
            false
        }
    }
}

/**
 * The pastel room behind the clay: a soft vertical gradient plus three large,
 * very low-alpha radial blobs that give the screen depth.
 */
class PastelBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val top = Color.parseColor("#EEF1FB")
    private val bottom = Color.parseColor("#DCE3F6")
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val blobPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private data class Blob(
        val x: Float,
        val y: Float,
        val radius: Float,
        val color: Int
    )

    private val blobs = listOf(
        Blob(0.84f, 0.12f, 0.46f, Color.argb(118, 247, 201, 221)),
        Blob(0.12f, 0.40f, 0.52f, Color.argb(96, 191, 227, 255)),
        Blob(0.68f, 0.86f, 0.48f, Color.argb(92, 211, 200, 255))
    )

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        basePaint.shader = LinearGradient(
            0f,
            0f,
            0f,
            height.toFloat(),
            top,
            bottom,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), basePaint)

        val minSide = minOf(width, height).toFloat()
        for (blob in blobs) {
            val cx = width * blob.x
            val cy = height * blob.y
            val radius = minSide * blob.radius
            blobPaint.shader = RadialGradient(
                cx,
                cy,
                radius,
                blob.color,
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, radius, blobPaint)
        }
        blobPaint.shader = null
    }
}
