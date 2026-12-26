package com.aura.live.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import com.aura.live.live.SessionState
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * The 3D clay orb. No rings, no bitmaps: a soft gradient sphere with a ground
 * shadow, a top-left gloss, and squash-and-stretch driven by real audio levels.
 * When quiet it breathes slowly.
 */
class OrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val moodPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val spherePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.1f * density
    }

    private val sphereRect = RectF()
    private val shadowRect = RectF()
    private val sheenRect = RectF()
    private val clipPath = Path()

    private var state = SessionState.IDLE
    private var targetLevel = 0f
    private var smoothLevel = 0f
    private var time = 0f
    private var lastFrameNanos = 0L

    private var primary = Color.parseColor("#5AD7F5")
    private var secondary = Color.parseColor("#5B7CFA")
    private var targetPrimary = primary
    private var targetSecondary = secondary

    // A quiet emotional halo. It never replaces the state palette, so the orb
    // still tells the truth about connecting/listening/speaking.
    private var moodColor = Color.parseColor("#5B7CFA")
    private var targetMoodAlpha = 0f
    private var moodAlpha = 0f

    fun setMoodTint(color: Int?, visible: Boolean) {
        if (color != null) moodColor = color
        targetMoodAlpha = if (visible && color != null) 1f else 0f
        invalidate()
    }

    fun setState(next: SessionState) {
        if (state == next) return
        state = next
        val palette = paletteFor(next)
        targetPrimary = palette.first
        targetSecondary = palette.second
        invalidate()
    }

    fun setLevel(level: Float) {
        targetLevel = level.coerceIn(0f, 1f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = System.nanoTime()
        val delta = if (lastFrameNanos == 0L) 0f else (now - lastFrameNanos) / 1_000_000_000f
        lastFrameNanos = now
        time += delta.coerceAtMost(0.05f)
        smoothLevel += (targetLevel - smoothLevel) * 0.12f
        primary = mix(primary, targetPrimary, 0.10f)
        secondary = mix(secondary, targetSecondary, 0.10f)
        moodAlpha += (targetMoodAlpha - moodAlpha) * 0.06f

        val width = width.toFloat()
        val height = height.toFloat()
        if (width <= 0f || height <= 0f) {
            postInvalidateOnAnimation()
            return
        }

        val breath = sin(time * 1.15f) * 0.012f
        val level = smoothLevel
        val radius = min(width, height) * 0.33f
        val centerX = width / 2f
        val centerY = height * 0.47f

        val squashX = 1f + level * 0.13f
        val squashY = (1f - level * 0.06f + breath).coerceAtLeast(0.82f)
        val radiusX = radius * squashX
        val radiusY = radius * squashY

        // Ambient glow.
        glowPaint.shader = RadialGradient(
            centerX,
            centerY,
            radius * 2.3f,
            withAlpha(primary, 82),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(centerX, centerY, radius * 2.3f, glowPaint)

        // Emotional halo: a soft outer wash that fades in only when a recent
        // transcript carries a mood. Kept under the sphere so it reads as light,
        // not as a second state indicator.
        if (moodAlpha > 0.01f) {
            moodPaint.shader = RadialGradient(
                centerX,
                centerY,
                radius * 2.0f,
                withAlpha(moodColor, (moodAlpha * 52).toInt()),
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(centerX, centerY, radius * 2.0f, moodPaint)
        }

        // Ground shadow grows with the orb and softens as it flattens.
        val shadowWidth = radius * (1.75f + level * 0.18f)
        val shadowHeight = radius * (0.30f + level * 0.05f)
        shadowRect.set(
            centerX - shadowWidth,
            centerY + radiusY * 0.92f - shadowHeight,
            centerX + shadowWidth,
            centerY + radiusY * 0.92f + shadowHeight
        )
        shadowPaint.shader = RadialGradient(
            centerX,
            centerY + radiusY * 0.92f,
            shadowWidth,
            withAlpha(Color.parseColor("#3B4C82"), (58 + level * 34).toInt()),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        canvas.drawOval(shadowRect, shadowPaint)

        // Sphere base.
        sphereRect.set(
            centerX - radiusX,
            centerY - radiusY,
            centerX + radiusX,
            centerY + radiusY
        )
        spherePaint.shader = RadialGradient(
            centerX - radiusX * 0.34f,
            centerY - radiusY * 0.38f,
            radius * 1.75f,
            lighten(primary, 0.42f),
            darken(primary, 0.20f),
            Shader.TileMode.CLAMP
        )
        canvas.drawOval(sphereRect, spherePaint)

        clipPath.reset()
        clipPath.addOval(sphereRect, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)

        // Secondary reflected color from the lower-right.
        sheenPaint.shader = RadialGradient(
            centerX + radiusX * 0.55f,
            centerY + radiusY * 0.48f,
            radius * 1.05f,
            withAlpha(secondary, 120),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        canvas.drawOval(sphereRect, sheenPaint)

        // Top-left white gloss.
        sheenRect.set(
            centerX - radiusX * 0.68f,
            centerY - radiusY * 0.72f,
            centerX + radiusX * 0.10f,
            centerY - radiusY * 0.06f
        )
        sheenPaint.shader = RadialGradient(
            centerX - radiusX * 0.36f,
            centerY - radiusY * 0.46f,
            radius * 0.52f,
            withAlpha(Color.WHITE, 225),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        canvas.drawOval(sheenRect, sheenPaint)
        canvas.restore()

        // Soft clay rim.
        rimPaint.color = withAlpha(Color.WHITE, 90)
        canvas.drawOval(sphereRect, rimPaint)

        // A tiny secondary sheen dot keeps the form from looking flat.
        val dotX = centerX + cos(time * 0.8f) * radiusX * 0.05f
        val dotY = centerY - radiusY * 0.62f
        rimPaint.color = withAlpha(Color.WHITE, 150)
        canvas.drawCircle(dotX, dotY, radius * 0.018f, rimPaint)

        postInvalidateOnAnimation()
    }

    private fun paletteFor(state: SessionState): Pair<Int, Int> = when (state) {
        SessionState.IDLE -> Color.parseColor("#8FD8F0") to Color.parseColor("#7C9BFA")
        SessionState.CONNECTING -> Color.parseColor("#FFD79A") to Color.parseColor("#7C8CFF")
        SessionState.LISTENING -> Color.parseColor("#5AD7F5") to Color.parseColor("#5B7CFA")
        SessionState.HEARING -> Color.parseColor("#62E0F2") to Color.parseColor("#5B7CFA")
        SessionState.THINKING -> Color.parseColor("#C3B5FF") to Color.parseColor("#7C8CFF")
        SessionState.SPEAKING -> Color.parseColor("#FFB7D5") to Color.parseColor("#7C8CFF")
        SessionState.RECONNECTING -> Color.parseColor("#FFD79A") to Color.parseColor("#7C8CFF")
        SessionState.ERROR -> Color.parseColor("#FFB3C1") to Color.parseColor("#9B7BFF")
    }

    private fun mix(from: Int, to: Int, amount: Float): Int {
        val t = amount.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt(),
            (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt(),
            (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt()
        )
    }

    private fun lighten(color: Int, amount: Float): Int = mix(color, Color.WHITE, amount)

    private fun darken(color: Int, amount: Float): Int = mix(color, Color.BLACK, amount)

    private fun withAlpha(color: Int, alpha: Int): Int = Color.argb(
        alpha.coerceIn(0, 255),
        Color.red(color),
        Color.green(color),
        Color.blue(color)
    )
}
