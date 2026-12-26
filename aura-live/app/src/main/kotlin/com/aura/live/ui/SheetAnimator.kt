package com.aura.live.ui

import android.animation.Animator
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * One consistent open/close motion for both bottom sheets. Kept deliberately
 * small and framework-only so it can be reused by any future screen.
 */
class SheetAnimator(
    private val overlay: View,
    private val panel: View,
    private val scrim: View
) {

    private val context = overlay.context
    private var running: Animator? = null

    val isOpen: Boolean get() = overlay.visibility == View.VISIBLE

    fun show() {
        if (isOpen && running == null) return
        running?.cancel()
        overlay.visibility = View.VISIBLE
        scrim.alpha = 0f
        panel.translationY = Ui.dp(context, 42f).toFloat()
        panel.alpha = 0.35f

        val set = AnimatorSet()
        set.playTogether(
            ObjectAnimator.ofFloat(scrim, View.ALPHA, 0f, 1f),
            ObjectAnimator.ofFloat(panel, View.TRANSLATION_Y, Ui.dp(context, 42f).toFloat(), 0f),
            ObjectAnimator.ofFloat(panel, View.ALPHA, 0.35f, 1f)
        )
        set.duration = 280L
        set.interpolator = DecelerateInterpolator(1.7f)
        set.addListener(object : SimpleAnimatorListener() {
            override fun onAnimationEnd(animation: Animator) {
                if (running === animation) running = null
            }
        })
        running = set
        set.start()
    }

    fun hide(onHidden: () -> Unit = {}) {
        running?.cancel()
        if (!isOpen) {
            onHidden()
            return
        }

        val set = AnimatorSet()
        set.playTogether(
            ObjectAnimator.ofFloat(scrim, View.ALPHA, scrim.alpha, 0f),
            ObjectAnimator.ofFloat(panel, View.TRANSLATION_Y, 0f, Ui.dp(context, 52f).toFloat()),
            ObjectAnimator.ofFloat(panel, View.ALPHA, panel.alpha, 0f)
        )
        set.duration = 200L
        set.interpolator = DecelerateInterpolator(1.4f)
        set.addListener(object : SimpleAnimatorListener() {
            override fun onAnimationEnd(animation: Animator) {
                if (running === animation) running = null
                overlay.visibility = View.GONE
                panel.translationY = 0f
                panel.alpha = 1f
                scrim.alpha = 1f
                onHidden()
            }
        })
        running = set
        set.start()
    }

    private open class SimpleAnimatorListener : Animator.AnimatorListener {
        override fun onAnimationStart(animation: Animator) = Unit
        override fun onAnimationEnd(animation: Animator) = Unit
        override fun onAnimationCancel(animation: Animator) = Unit
        override fun onAnimationRepeat(animation: Animator) = Unit
    }
}
