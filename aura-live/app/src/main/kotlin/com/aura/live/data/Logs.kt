package com.aura.live.data

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * In-memory diagnostic log for the Settings → Logs screen.
 *
 * Never put an API key, audio, transcript text, contact number, or message body
 * in here. Tool names and short outcomes are enough to debug.
 */
object Logs {

    private const val MAX_LINES = 200
    private val lines = ArrayDeque<String>(MAX_LINES)
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun add(tag: String, message: String) {
        val clean = message.replace('\n', ' ').take(240)
        lines.addLast("${timeFormat.format(Date())}  $tag  $clean")
        while (lines.size > MAX_LINES) lines.removeFirst()
    }

    @Synchronized
    fun tail(limit: Int = 120): List<String> {
        if (lines.isEmpty()) return emptyList()
        return lines.toList().takeLast(limit)
    }

    @Synchronized
    fun clear() = lines.clear()
}
