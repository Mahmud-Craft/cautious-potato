package com.aura.live.data

/**
 * Formats saved chat turns into a bounded transcript block for the system
 * prompt. Newest turns win when the character budget is tight, and the output
 * is chronological. The system prompt labels this block as old reference
 * data, never as a new spoken request.
 */
object ChatTranscript {

    fun block(
        messages: List<ChatMessage>,
        maxChars: Int = 3_500,
        perMessageChars: Int = 400
    ): String {
        if (messages.isEmpty() || maxChars <= 0) return ""
        val safePerMessage = perMessageChars.coerceAtLeast(40)
        val lines = ArrayList<String>()
        var used = 0
        for (message in messages.asReversed()) {
            val text = message.text.trim().replace(WHITESPACE, " ")
            if (text.isEmpty()) continue
            val role = if (message.role == ChatRole.USER) "User" else "MAX"
            val clipped = if (text.length > safePerMessage) {
                text.take(safePerMessage - 1).trimEnd() + "…"
            } else {
                text
            }
            var line = "- $role: $clipped"
            if (used + line.length + 4 > maxChars) {
                if (lines.isNotEmpty()) break
                line = line.take(maxChars)
            }
            lines += line
            used += line.length + 1
        }
        if (lines.isEmpty()) return ""
        lines.reverse()
        return lines.joinToString("\n")
    }

    private val WHITESPACE = Regex("\\s+")
}
