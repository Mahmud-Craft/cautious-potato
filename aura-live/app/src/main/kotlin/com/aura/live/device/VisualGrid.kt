package com.aura.live.device

/**
 * Pure coordinate math for the 10% grid that `screen_look(visual=true,
 * grid=true)` draws on a screenshot. Lines sit at every global 10% of the
 * full screen. When a crop region is requested the image shows only that
 * slice, but each line is still labeled with its full-screen percentage so
 * the model can convert a visible target straight into screen_tap x,y.
 */
object VisualGrid {
    const val STEP_PERCENT = 10
    const val FIRST_LINE = 10
    const val LAST_LINE = 90

    data class Line(val percent: Int, val fraction: Float)

    /**
     * Lines strictly inside the visible image. [startPercent] and
     * [spanPercent] describe the shown slice of the full screen (0..100).
     * [fraction] is 0..1 across the image's width or height.
     */
    fun lines(startPercent: Float, spanPercent: Float): List<Line> {
        if (spanPercent <= 0f) return emptyList()
        val result = ArrayList<Line>(9)
        var percent = FIRST_LINE
        while (percent <= LAST_LINE) {
            val fraction = (percent - startPercent) / spanPercent
            if (fraction > 0f && fraction < 1f) {
                result.add(Line(percent, fraction))
            }
            percent += STEP_PERCENT
        }
        return result
    }

    fun label(percent: Int): String = "$percent%"
}
