package com.aura.live.ui

import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/**
 * Applies the bundled Manrope family, honoring the lightweight `weight:NNN`
 * tags used throughout the XML so no extra font files or support library are
 * required.
 */
object Typefaces {

    private var base: Typeface? = null
    private val cache = HashMap<Int, Typeface>()

    fun apply(root: View) {
        walk(root)
    }

    private fun walk(view: View) {
        if (view is TextView) applyTo(view)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) walk(view.getChildAt(index))
        }
    }

    private fun applyTo(view: TextView) {
        val current = view.typeface
        if (current === Typeface.MONOSPACE) return

        val weight = weightOf(view)
        val typeface = typefaceFor(view.context, weight)
        if (Build.VERSION.SDK_INT >= 28) {
            view.typeface = typeface
        } else {
            val style = if (weight >= 600) Typeface.BOLD else Typeface.NORMAL
            view.setTypeface(typeface, style)
        }
    }

    private fun weightOf(view: TextView): Int {
        val tag = view.tag
        if (tag is String && tag.startsWith("weight:")) {
            return tag.removePrefix("weight:").toIntOrNull()?.coerceIn(100, 900) ?: 400
        }
        return if (view.typeface?.isBold == true) 700 else 400
    }

    private fun typefaceFor(context: Context, weight: Int): Typeface {
        val family = base ?: runCatching {
            Typeface.createFromAsset(context.applicationContext.assets, "fonts/Manrope.ttf")
        }.getOrDefault(Typeface.SANS_SERIF).also { base = it }

        if (Build.VERSION.SDK_INT < 28) return family
        return cache.getOrPut(weight) { Typeface.create(family, weight, false) }
    }
}
