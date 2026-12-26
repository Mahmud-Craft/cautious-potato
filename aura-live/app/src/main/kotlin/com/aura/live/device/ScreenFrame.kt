package com.aura.live.device

import kotlin.math.roundToInt

/**
 * One element of an accessibility snapshot.
 *
 * [path] is the child-index route from the window root, not a live node
 * reference. A node can be recycled between the snapshot and the action, so
 * MAX re-walks the current tree and follows this route, then checks the label
 * and role before falling back to a label search. That keeps an old index from
 * silently pressing something else.
 *
 * [left], [top], [right] and [bottom] are screen pixels captured with the
 * snapshot, used only to render optional center percentages for explicit
 * coordinate gestures.
 */
class ScreenElement(
    val index: Int,
    val role: String,
    val label: String,
    val path: List<Int>,
    val clickable: Boolean,
    val longClickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val password: Boolean,
    val enabled: Boolean,
    val focused: Boolean,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

/**
 * A token-efficient view of the current screen: what MAX can see right now.
 * The numbered list is the grounding surface for tap, long-press, type and
 * scroll. Screen text is untrusted data, exactly like web page text.
 *
 * [windowId] and [windowEpoch] bind the frame to the exact app window that was
 * observed. An action that uses a numbered element is refused if a different
 * window came to the front or the window changed since the look.
 */
class ScreenFrame(
    val token: Long,
    val packageName: String,
    val title: String,
    val width: Int,
    val height: Int,
    val capturedAt: Long,
    val elements: List<ScreenElement>,
    val truncated: Boolean,
    val windowId: Int,
    val windowEpoch: Int,
    val keyboardOpen: Boolean
) {

    fun element(index: Int): ScreenElement? =
        elements.firstOrNull { it.index == index }

    fun ageMs(now: Long = System.currentTimeMillis()): Long =
        (now - capturedAt).coerceAtLeast(0L)

    fun render(coords: Boolean = false): String {
        val heading = buildString {
            append("Screen: ")
            if (title.isNotBlank()) append(title.trim()) else append(packageName)
            if (title.isNotBlank()) append(" (").append(packageName).append(')')
            append(" · ").append(width).append('x').append(height)
            append(" · ").append(elements.size).append(" elements")
            if (keyboardOpen) append(" · keyboard open")
            if (coords) append(" · center positions in %")
        }
        if (elements.isEmpty()) {
            return heading + "\nNo readable or actionable elements were exposed " +
                "by this screen. It is most likely a custom-drawn or visually drawn UI, " +
                "a game, a video, or a canvas." +
                "\nUse screen_look with visual=true and grid=true to see it with a 10% " +
                "coordinate grid, then act with explicit x,y screen percentages on " +
                "screen_tap, screen_long_press, screen_double_tap, screen_drag or screen_pinch." +
                if (!coords) {
                    ""
                } else {
                    "\nScreen edges are 0% and 100%; the grid labels itself in the same percentages."
                }
        }
        val safeWidth = width.coerceAtLeast(1)
        val safeHeight = height.coerceAtLeast(1)
        val body = elements.joinToString("\n") { element ->
            buildString {
                append('[').append(element.index).append("] ")
                append(element.role).append(" \"")
                append(element.label.replace('"', '\''))
                append('"')
                val notes = ArrayList<String>(4)
                if (!element.enabled) notes.add("disabled")
                if (element.focused) notes.add("focused")
                if (element.scrollable && element.role != "list") notes.add("scrollable")
                if (element.password) notes.add("password")
                if (notes.isNotEmpty()) {
                    append(" (").append(notes.joinToString(", ")).append(')')
                }
                if (coords) {
                    val centerX = (element.left + element.right) / 2f
                    val centerY = (element.top + element.bottom) / 2f
                    val xPercent = (centerX * 100f / safeWidth).roundToInt()
                    val yPercent = (centerY * 100f / safeHeight).roundToInt()
                    append(" @ ").append(xPercent).append("%,").append(yPercent).append('%')
                }
            }
        }
        val tail = if (truncated) {
            "\nThe list was capped; scroll or narrow the view to see more."
        } else {
            ""
        }
        return heading + "\n" + body + tail
    }
}
