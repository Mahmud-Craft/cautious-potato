package com.aura.live.operator

import com.aura.live.access.MaxAccessibility
import com.aura.live.live.ToolCall
import org.json.JSONObject
import java.util.Locale

/**
 * Shared argument parsing for every operator tool. Both the visible-activity
 * dispatcher and the background SessionHost dispatcher call this single
 * parser, so the tool surface and its validation cannot drift apart.
 */
object OperatorTools {

    sealed class Request {
        data class Command(
            val command: MaxAccessibility.SystemCommand,
            val timeoutMs: Long
        ) : Request()

        data class Rejected(val message: String) : Request()
    }

    val toolNames = setOf(
        "system_action",
        "tap",
        "long_press",
        "swipe",
        "scroll",
        "press_text",
        "type_text",
        "screen_look",
        "screen_tap",
        "screen_long_press",
        "screen_type",
        "screen_write",
        "screen_scroll",
        "screen_double_tap",
        "screen_drag",
        "screen_pinch",
        "screen_key",
        "screen_cursor",
        "screen_guide"
    )

    private val guideSecret = Regex(
        "\\b(?:enter|type|give|send|share|tell|provide|paste|input|write|re-?enter|" +
            "confirm|submit|say|read out|what(?:'s| is))\\b[^.\\n]{0,30}?\\b" +
            "(?:password|passcode|passphrase|pin|(?:verification|security|one[- ]time|" +
            "2fa|login|sms|authentication) code)s?\\b",
        RegexOption.IGNORE_CASE
    )

    private val editorKeys = setOf(
        "backspace", "delete", "enter", "tab",
        "left", "right", "up", "down", "home", "end", "select_all"
    )

    /** Returns null when [call] is not an operator tool. */
    fun parse(call: ToolCall): Request? {
        if (call.name !in toolNames) return null
        return try {
            parseOperator(call)
        } catch (error: IllegalArgumentException) {
            Request.Rejected(error.message ?: "Invalid tool arguments.")
        }
    }

    private fun parseOperator(call: ToolCall): Request {
        val args = call.args
        return when (call.name) {
            "system_action" -> {
                val action = args.optString("action", "").trim()
                if (action.isEmpty()) {
                    Request.Rejected("No system action was provided")
                } else {
                    command(MaxAccessibility.SystemCommand.GlobalAction(action))
                }
            }
            "tap" -> command(
                MaxAccessibility.SystemCommand.Tap(
                    xPercent = percent(args, "x", 50f, required = false),
                    yPercent = percent(args, "y", 50f, required = false),
                    confirm = args.optBoolean("confirm", false)
                )
            )
            "long_press" -> command(
                MaxAccessibility.SystemCommand.LongPress(
                    xPercent = percent(args, "x", 50f, required = false),
                    yPercent = percent(args, "y", 50f, required = false),
                    durationMs = args.optLong("duration_ms", 700L),
                    confirm = args.optBoolean("confirm", false)
                )
            )
            "swipe" -> command(
                MaxAccessibility.SystemCommand.Swipe(
                    fromXPercent = percent(args, "from_x", 50f, required = false),
                    fromYPercent = percent(args, "from_y", 74f, required = false),
                    toXPercent = percent(args, "to_x", 50f, required = false),
                    toYPercent = percent(args, "to_y", 30f, required = false),
                    durationMs = args.optLong("duration_ms", 300L)
                )
            )
            "scroll" -> {
                val direction = direction(args)
                command(
                    MaxAccessibility.SystemCommand.Scroll(
                        direction = direction,
                        times = args.optInt("times", 1).coerceIn(1, 8)
                    )
                )
            }
            "press_text" -> {
                val text = args.optString("text", "").trim()
                if (text.isEmpty()) {
                    Request.Rejected("No text was provided to press")
                } else {
                    command(
                        MaxAccessibility.SystemCommand.PressText(
                            text = text,
                            confirm = args.optBoolean("confirm", false)
                        )
                    )
                }
            }
            "type_text" -> command(
                MaxAccessibility.SystemCommand.TypeText(
                    text = args.optString("text", ""),
                    field = args.optString("field", "").trim()
                )
            )
            "screen_look" -> {
                val visual = args.optBoolean("visual", false)
                val grid = args.optBoolean("grid", false)
                val regionFields = listOf("region_x", "region_y", "region_width", "region_height")
                    .filter { args.has(it) && !args.isNull(it) }
                if (regionFields.isNotEmpty() && regionFields.size != 4) {
                    Request.Rejected(
                        "A region needs all four of region_x, region_y, region_width and region_height percentages."
                    )
                } else if (regionFields.isNotEmpty() && !visual) {
                    Request.Rejected("A region crop only applies when visual=true.")
                } else if (grid && !visual) {
                    Request.Rejected("grid only applies when visual=true.")
                } else {
                    val hasRegion = regionFields.size == 4
                    val rx = if (hasRegion) percent(args, "region_x", 0f, true) else 0f
                    val ry = if (hasRegion) percent(args, "region_y", 0f, true) else 0f
                    val rw = if (hasRegion) percent(args, "region_width", 1f, true) else 0f
                    val rh = if (hasRegion) percent(args, "region_height", 1f, true) else 0f
                    when {
                        hasRegion && (rw <= 0f || rh <= 0f) -> Request.Rejected(
                            "region_width and region_height must be greater than 0."
                        )
                        hasRegion && (rx + rw > 100f || ry + rh > 100f) -> Request.Rejected(
                            "The region must stay inside the screen: region_x + region_width and " +
                                "region_y + region_height must be at most 100."
                        )
                        else -> Request.Command(
                            command = MaxAccessibility.SystemCommand.Look(
                                waitMs = args.optLong("wait_ms", 0L).coerceIn(0L, 3_000L),
                                coords = args.optBoolean("coords", false),
                                visual = visual,
                                grid = grid,
                                hasRegion = hasRegion,
                                regionXPercent = rx,
                                regionYPercent = ry,
                                regionWidthPercent = rw,
                                regionHeightPercent = rh
                            ),
                            timeoutMs = if (visual) 16_000L else 11_000L
                        )
                    }
                }
            }
            "screen_tap" -> {
                val index = args.optInt("index", -1)
                val text = args.optString("text", "").trim()
                val hasX = args.has("x") && !args.isNull("x")
                val hasY = args.has("y") && !args.isNull("y")
                when {
                    hasX != hasY -> Request.Rejected(
                        "Provide both x and y percentages together, or neither."
                    )
                    hasX && hasY && (index >= 0 || text.isNotEmpty()) -> {
                        Request.Rejected(
                            "Use either x and y percentages, or an element index " +
                                "or visible label, not both."
                        )
                    }
                    hasX && hasY -> command(
                        MaxAccessibility.SystemCommand.TapNode(
                            xPercent = percent(args, "x", 50f, required = true),
                            yPercent = percent(args, "y", 50f, required = true),
                            hasPosition = true,
                            confirm = args.optBoolean("confirm", false)
                        )
                    )
                    index < 0 && text.isEmpty() -> {
                        Request.Rejected(
                            "Provide an element index from screen_look, a visible " +
                                "label, or x and y percentages."
                        )
                    }
                    else -> command(
                        MaxAccessibility.SystemCommand.TapNode(
                            index = index,
                            text = text,
                            confirm = args.optBoolean("confirm", false)
                        )
                    )
                }
            }
            "screen_long_press" -> {
                val index = args.optInt("index", -1)
                val text = args.optString("text", "").trim()
                val hasX = args.has("x") && !args.isNull("x")
                val hasY = args.has("y") && !args.isNull("y")
                when {
                    hasX != hasY -> Request.Rejected(
                        "Provide both x and y percentages together, or neither."
                    )
                    hasX && hasY && (index >= 0 || text.isNotEmpty()) -> {
                        Request.Rejected(
                            "Use either x and y percentages, or an element index " +
                                "or visible label, not both."
                        )
                    }
                    hasX && hasY -> command(
                        MaxAccessibility.SystemCommand.LongPressNode(
                            durationMs = args.optLong("duration_ms", 700L),
                            xPercent = percent(args, "x", 50f, required = true),
                            yPercent = percent(args, "y", 50f, required = true),
                            hasPosition = true,
                            confirm = args.optBoolean("confirm", false)
                        )
                    )
                    index < 0 && text.isEmpty() -> {
                        Request.Rejected(
                            "Provide an element index from screen_look, a visible " +
                                "label, or x and y percentages."
                        )
                    }
                    else -> command(
                        MaxAccessibility.SystemCommand.LongPressNode(
                            index = index,
                            text = text,
                            durationMs = args.optLong("duration_ms", 700L),
                            confirm = args.optBoolean("confirm", false)
                        )
                    )
                }
            }
            "screen_type" -> {
                val text = args.optString("text", "")
                if (text.isEmpty()) {
                    Request.Rejected("No text was provided to type.")
                } else {
                    command(
                        MaxAccessibility.SystemCommand.TypeNode(
                            index = args.optInt("index", -1),
                            text = text,
                            submit = args.optBoolean("submit", false),
                            replace = args.optBoolean("replace", true)
                        )
                    )
                }
            }
            "screen_write" -> {
                val text = args.optString("text", "")
                if (text.isEmpty()) {
                    Request.Rejected("No text was provided to type.")
                } else {
                    val units = text.codePointCount(0, text.length)
                    if (units > 400) {
                        Request.Rejected(
                            "Text is too long for keyboard-style typing (max 400 characters)."
                        )
                    } else {
                        val delay = args.optLong("key_delay_ms", 16L).coerceIn(5L, 40L)
                        Request.Command(
                            command = MaxAccessibility.SystemCommand.TypeNode(
                                index = args.optInt("index", -1),
                                text = text,
                                submit = args.optBoolean("submit", false),
                                replace = args.optBoolean("replace", true),
                                keyboard = true,
                                keyDelayMs = delay
                            ),
                            timeoutMs = (8_000L + units * delay + 2_500L)
                                .coerceAtMost(30_000L)
                        )
                    }
                }
            }
            "screen_scroll" -> {
                val direction = direction(args)
                command(
                    MaxAccessibility.SystemCommand.ScrollNode(
                        index = args.optInt("index", -1),
                        direction = direction,
                        times = args.optInt("times", 1).coerceIn(1, 6)
                    )
                )
            }
            "screen_double_tap" -> {
                val index = args.optInt("index", -1)
                val text = args.optString("text", "").trim()
                if (index >= 0 || text.isNotEmpty()) {
                    command(
                        MaxAccessibility.SystemCommand.DoubleTapNode(
                            index = index,
                            text = text,
                            confirm = args.optBoolean("confirm", false)
                        )
                    )
                } else if (args.has("x") || args.has("y")) {
                    command(
                        MaxAccessibility.SystemCommand.DoubleTapAt(
                            xPercent = percent(args, "x", 50f, required = false),
                            yPercent = percent(args, "y", 50f, required = false),
                            confirm = args.optBoolean("confirm", false)
                        )
                    )
                } else {
                    Request.Rejected(
                        "Provide an element index, a visible label, or x and y percentages."
                    )
                }
            }
            "screen_drag" -> {
                val duration = args.optLong("duration_ms", 500L).coerceIn(150L, 3_000L)
                val hold = args.optLong("hold_end_ms", 0L).coerceIn(0L, 1_500L)
                val drag = MaxAccessibility.SystemCommand.Drag(
                    fromXPercent = percent(args, "from_x", 50f, required = true),
                    fromYPercent = percent(args, "from_y", 50f, required = true),
                    toXPercent = percent(args, "to_x", 50f, required = true),
                    toYPercent = percent(args, "to_y", 50f, required = true),
                    durationMs = duration,
                    holdEndMs = hold
                )
                Request.Command(drag, maxOf(8_000L, duration + hold + 6_000L))
            }
            "screen_pinch" -> {
                val pinchDirection = args.optString("direction", "")
                    .trim()
                    .lowercase(Locale.US)
                if (pinchDirection != "in" && pinchDirection != "out") {
                    Request.Rejected("Pinch direction must be in or out.")
                } else {
                    Request.Command(
                        command = MaxAccessibility.SystemCommand.Pinch(
                            direction = pinchDirection,
                            xPercent = percent(args, "x", 50f, required = false),
                            yPercent = percent(args, "y", 50f, required = false),
                            durationMs = args.optLong("duration_ms", 320L)
                                .coerceIn(150L, 1_200L)
                        ),
                        timeoutMs = 9_000L
                    )
                }
            }
            "screen_key" -> {
                val raw = args.optString("key", "")
                if (raw.isEmpty()) {
                    Request.Rejected(
                        "No key was provided. Use a named editing key or one printable character."
                    )
                } else {
                    val key = parseEditorKey(raw)
                    if (key == null) {
                        Request.Rejected(
                            "Unknown editor key. Use one of: " +
                                editorKeys.sorted().joinToString(", ") +
                                ", space, or a single printable character."
                        )
                    } else {
                        Request.Command(
                            command = MaxAccessibility.SystemCommand.Key(
                                key = key,
                                count = args.optInt("count", 1).coerceIn(1, 20)
                            ),
                            timeoutMs = 9_000L
                        )
                    }
                }
            }
            "screen_cursor" -> {
                val action = args.optString("action", "").trim().lowercase(Locale.US)
                if (action !in setOf("show", "hide", "move", "enable", "disable", "status")) {
                    Request.Rejected(
                        "Unknown cursor action. Use show, hide, move, enable, disable or status."
                    )
                } else {
                    val hasX = args.has("x") && !args.isNull("x")
                    val hasY = args.has("y") && !args.isNull("y")
                    when {
                        action == "move" && (!hasX || !hasY) -> Request.Rejected(
                            "Cursor move requires both x and y percentages from 0 to 100."
                        )
                        hasX != hasY -> Request.Rejected(
                            "Provide both x and y percentages together, or neither."
                        )
                        action != "show" && action != "move" && (hasX || hasY) -> {
                            Request.Rejected(
                                "x and y only apply to screen_cursor show or move."
                            )
                        }
                        else -> {
                            val hasPosition = hasX && hasY
                            val x = if (hasPosition) percent(args, "x", 50f, true) else 0f
                            val y = if (hasPosition) percent(args, "y", 50f, true) else 0f
                            Request.Command(
                                command = MaxAccessibility.SystemCommand.Cursor(
                                    action = action,
                                    xPercent = x,
                                    yPercent = y,
                                    hasPosition = hasPosition
                                ),
                                timeoutMs = 9_000L
                            )
                        }
                    }
                }
            }
            "screen_guide" -> parseGuide(args)
            else -> throw IllegalArgumentException("Unknown operator tool: ${call.name}")
        }
    }


    /**
     * Parse visual-only screen_guide marks. All places are screen percentages.
     * An optional element index anchors the mark to that screen_look element.
     */
    private fun parseGuide(args: JSONObject): Request {
        val action = args.optString("action", "").trim().lowercase(Locale.US)
        if (action !in setOf(
                "point", "circle", "box", "arrow", "step", "label", "clear", "status"
            )
        ) {
            return Request.Rejected(
                "Unknown guide action. Use point, circle, box, arrow, step, label, clear or status."
            )
        }
        if (action == "clear" || action == "status") {
            return command(
                MaxAccessibility.SystemCommand.Guide(action = action),
                timeoutMs = 9_000L
            )
        }
        val index = if (args.has("index") && !args.isNull("index")) {
            val raw = args.optInt("index", -1)
            if (raw < 0) {
                return Request.Rejected("index must be an element number from screen_look.")
            }
            raw
        } else {
            -1
        }
        val hasX = args.has("x") && !args.isNull("x")
        val hasY = args.has("y") && !args.isNull("y")
        if (hasX != hasY) {
            return Request.Rejected("Provide both x and y percentages together, or neither.")
        }
        fun optionalPercent(name: String): Float? =
            if (args.has(name) && !args.isNull(name)) percent(args, name, 0f, true) else null

        val x: Float?
        val y: Float?
        if ((action == "arrow") || index < 0) {
            if (!hasX || !hasY) {
                return Request.Rejected("$action needs x and y percentages from 0 to 100.")
            }
            x = percent(args, "x", 0f, true)
            y = percent(args, "y", 0f, true)
        } else {
            x = optionalPercent("x")
            y = optionalPercent("y")
        }

        var r = 0f
        var w = 0f
        var h = 0f
        var x2 = 0f
        var y2 = 0f
        if (action == "circle") {
            if (index < 0) {
                val raw = optionalPercent("r")
                    ?: return Request.Rejected("circle needs r as a percent of the smaller screen side, 1 to 50.")
                if (raw < 1f || raw > 50f) {
                    return Request.Rejected("r must be between 1 and 50 percent.")
                }
                r = raw
            }
        } else if (action == "box") {
            if (index < 0) {
                val rawW = optionalPercent("w")
                    ?: return Request.Rejected("box needs w and h percentages, 1 to 100.")
                val rawH = optionalPercent("h")
                    ?: return Request.Rejected("box needs w and h percentages, 1 to 100.")
                if (rawW <= 0f || rawH <= 0f) {
                    return Request.Rejected("box needs positive w and h percentages.")
                }
                if ((x ?: 0f) + rawW > 100f || (y ?: 0f) + rawH > 100f) {
                    return Request.Rejected("The box must stay inside the screen: x + w and y + h at most 100.")
                }
                w = rawW
                h = rawH
            }
        } else if (action == "arrow") {
            if (index < 0) {
                if (!args.has("x2") || !args.has("y2")) {
                    return Request.Rejected("arrow needs x2 and y2 percentages, or an element index.")
                }
                x2 = percent(args, "x2", 0f, true)
                y2 = percent(args, "y2", 0f, true)
                if (x2 == x && y2 == y) {
                    return Request.Rejected("arrow needs two different points.")
                }
            } else if (!args.has("x2") && !args.has("y2")) {
                // index supplies the arrow tip; x,y is the start.
            }
        } else if (action == "step") {
            val number = args.optInt("number", 0)
            if (number < 1 || number > 99) {
                return Request.Rejected("step needs number from 1 to 99.")
            }
            return guideCommand(
                action, index, x, y, r, w, h, x2, y2, number,
                guideLabel(args), args
            )
        }

        val label = guideLabel(args)
        if (action == "label" && label.isEmpty()) {
            return Request.Rejected("label needs 1 to 80 printable characters.")
        }
        return guideCommand(action, index, x, y, r, w, h, x2, y2, 0, label, args)
    }

    private fun guideLabel(args: JSONObject): String {
        val raw = args.optString("label", "")
        val clean = raw.replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) return ""
        val length = clean.codePointCount(0, clean.length)
        if (length > 80) {
            throw IllegalArgumentException("label must be at most 80 characters.")
        }
        if (clean.any { Character.isISOControl(it.code) }) {
            throw IllegalArgumentException("label must be one printable line.")
        }
        if (guideSecret.containsMatchIn(clean)) {
            throw IllegalArgumentException(
                "Guide text may never ask for a password, PIN or verification code."
            )
        }
        return clean
    }

    private fun guideCommand(
        action: String,
        index: Int,
        x: Float?,
        y: Float?,
        r: Float,
        w: Float,
        h: Float,
        x2: Float,
        y2: Float,
        number: Int,
        label: String,
        args: JSONObject
    ): Request {
        val mark = MaxAccessibility.SystemCommand.GuideMark(
            shape = action,
            xPercent = x ?: 0f,
            yPercent = y ?: 0f,
            rPercent = r,
            wPercent = w,
            hPercent = h,
            x2Percent = x2,
            y2Percent = y2,
            number = number,
            label = label,
            keep = args.optBoolean("keep", false),
            index = index
        )
        return command(
            MaxAccessibility.SystemCommand.Guide(action = action, mark = mark),
            timeoutMs = 9_000L
        )
    }

    private fun command(
        command: MaxAccessibility.SystemCommand,
        timeoutMs: Long = MaxAccessibility.SYSTEM_TIMEOUT_MS
    ): Request = Request.Command(command, timeoutMs)

    /** Named editing keys are case-insensitive; otherwise one printable code point. */
    private fun parseEditorKey(raw: String): String? {
        val trimmed = raw.trim()
        if (raw == " " || trimmed.lowercase(Locale.US) == "space") return " "
        if (trimmed.isNotEmpty() && trimmed.lowercase(Locale.US) in editorKeys) {
            return trimmed.lowercase(Locale.US)
        }
        if (raw.codePointCount(0, raw.length) != 1) return null
        val cp = raw.codePointAt(0)
        if (Character.isISOControl(cp)) return null
        if (Character.isWhitespace(cp) && cp != ' '.code) return null
        if (!Character.isDefined(cp)) return null
        val type = Character.getType(cp)
        if (type == Character.FORMAT.toInt() ||
            type == Character.SURROGATE.toInt() ||
            type == Character.PRIVATE_USE.toInt() ||
            type == Character.UNASSIGNED.toInt()
        ) return null
        return raw
    }

    private fun direction(args: JSONObject): String {
        val direction = args.optString("direction", "down").trim().lowercase(Locale.US)
        if (direction !in setOf("up", "down", "left", "right")) {
            throw IllegalArgumentException("Unknown scroll direction: $direction")
        }
        return direction
    }

    private fun percent(
        args: JSONObject,
        name: String,
        default: Float,
        required: Boolean
    ): Float {
        if (!args.has(name)) {
            if (required) {
                throw IllegalArgumentException("$name is required, from 0 to 100.")
            }
            return default
        }
        val raw = args.optDouble(name, Double.NaN)
        if (!raw.isFinite() || raw < 0.0 || raw > 100.0) {
            throw IllegalArgumentException("$name must be a number from 0 to 100.")
        }
        return raw.toFloat()
    }
}
