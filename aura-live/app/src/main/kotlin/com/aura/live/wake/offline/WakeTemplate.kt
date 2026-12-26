package com.aura.live.wake.offline

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * One stored utterance for the offline wake engine.
 *
 * Only MFCC features are kept. Raw audio is never written to disk. A positive
 * template is the wake word as the user says it; a negative template is a
 * phrase that MAX woke on by mistake and should learn to ignore.
 */
data class WakeTemplate(
    val id: String,
    val negative: Boolean,
    val frames: Array<FloatArray>,
    val durationMs: Int,
    val createdAt: Long,
    val tentative: Boolean = false
) {

    fun toJson(): JSONObject {
        val json = JSONObject()
        json.put("id", id)
        json.put("negative", negative)
        json.put("duration", durationMs)
        json.put("created", createdAt)
        json.put("tentative", tentative)
        val rows = JSONArray()
        val limit = minOf(frames.size, MAX_FRAMES)
        for (i in 0 until limit) {
            val row = JSONArray()
            for (value in frames[i]) {
                row.put((value * 10_000f).roundToInt() / 10_000.0)
            }
            rows.put(row)
        }
        json.put("frames", rows)
        return json
    }

    companion object {
        const val MAX_FRAMES = 160

        fun fromJson(json: JSONObject): WakeTemplate? {
            val rows = json.optJSONArray("frames") ?: return null
            if (rows.length() == 0) return null
            val frames = ArrayList<FloatArray>(rows.length())
            for (i in 0 until rows.length()) {
                val row = rows.optJSONArray(i) ?: continue
                if (row.length() == 0) continue
                val values = FloatArray(row.length())
                for (j in 0 until row.length()) {
                    values[j] = row.optDouble(j, 0.0).toFloat()
                }
                frames.add(values)
            }
            if (frames.isEmpty()) return null
            return WakeTemplate(
                id = json.optString("id", "sample").ifBlank { "sample" },
                negative = json.optBoolean("negative", false),
                frames = frames.toTypedArray(),
                durationMs = json.optInt("duration", frames.size * 10)
                    .coerceIn(120, 4_000),
                createdAt = json.optLong("created", 0L),
                tentative = json.optBoolean("tentative", false)
            )
        }
    }
}
