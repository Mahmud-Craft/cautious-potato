package com.aura.live.wake.offline

import android.content.Context
import com.aura.live.data.Logs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The thresholds learned from the user's voice samples.
 *
 * Distances are DTW costs, so they live on the same scale as
 * [Dtw.Match.cost]. `strictAccept` is the largest cost still treated as the
 * wake word; `gateAccept` is the looser first-layer cost; `negativeAccept`
 * rejects anything that matches a stored false trigger more closely.
 */
data class WakeCalibration(
    val strictAccept: Float,
    val gateAccept: Float,
    val negativeAccept: Float,
    val minDurationMs: Int,
    val maxDurationMs: Int
) {

    fun toJson(): JSONObject = JSONObject()
        .put("strict", strictAccept.toDouble())
        .put("gate", gateAccept.toDouble())
        .put("negative", negativeAccept.toDouble())
        .put("minDuration", minDurationMs)
        .put("maxDuration", maxDurationMs)

    companion object {
        val DEFAULT = WakeCalibration(
            strictAccept = 1.30f,
            gateAccept = 1.90f,
            negativeAccept = 1.00f,
            minDurationMs = 260,
            maxDurationMs = 1_400
        )

        fun fromJson(json: JSONObject): WakeCalibration = WakeCalibration(
            strictAccept = json.optDouble("strict", DEFAULT.strictAccept.toDouble())
                .toFloat().coerceIn(0.25f, 6f),
            gateAccept = json.optDouble("gate", DEFAULT.gateAccept.toDouble())
                .toFloat().coerceIn(0.3f, 8f),
            negativeAccept = json.optDouble("negative", DEFAULT.negativeAccept.toDouble())
                .toFloat().coerceIn(0.2f, 6f),
            minDurationMs = json.optInt("minDuration", DEFAULT.minDurationMs)
                .coerceIn(120, 3_000),
            maxDurationMs = json.optInt("maxDuration", DEFAULT.maxDurationMs)
                .coerceIn(300, 4_000)
        )
    }
}

/**
 * An immutable snapshot used by the engine and the settings screen.
 *
 * Sensitivity is the user's slider plus a bounded offset from feedback:
 * missed wakes raise it, false triggers lower it. Thresholds scale with it,
 * so a single number explains every distance decision.
 */
data class WakeProfile(
    val phrase: String,
    val calibration: WakeCalibration,
    val sensitivity: Float,
    val positives: List<WakeTemplate>,
    val negatives: List<WakeTemplate>,
    val hits: Int = 0,
    val falseAccepts: Int = 0,
    val misses: Int = 0,
    val nearMisses: Int = 0
) {

    val ready: Boolean get() = positives.isNotEmpty()

    fun effectiveSensitivity(): Float =
        (sensitivity + misses * 0.05f - falseAccepts * 0.08f).coerceIn(0f, 1f)

    fun sensitivityScale(): Float = 0.78f + 0.44f * effectiveSensitivity()

    fun acceptDistance(): Float = calibration.strictAccept * sensitivityScale()

    fun gateDistance(): Float = calibration.gateAccept * sensitivityScale()

    fun negativeDistance(): Float = calibration.negativeAccept * sensitivityScale()

    fun minFrames(): Int =
        ((calibration.minDurationMs * 0.65f) / 10f).toInt().coerceAtLeast(5)

    fun maxFrames(): Int {
        // A request may continue after the phrase ("MAX, what time is it?"),
        // so the upper bound is generous; the start guard is what stops a
        // mention in the middle of a sentence.
        val longest = maxOf(calibration.maxDurationMs * 2.4f, 2_000f)
        return (longest / 10f).toInt().coerceAtLeast(minFrames() + 4)
    }

    fun learningSummary(): String = String.format(
        java.util.Locale.US,
        "%d heard · %d false · %d missed · %d voice sample%s · sensitivity %.2f",
        hits,
        falseAccepts,
        misses,
        positives.size,
        if (positives.size == 1) "" else "s",
        effectiveSensitivity()
    )
}

/** On-disk profile: calibration plus every feature template. */
data class StoredProfile(
    val calibration: WakeCalibration,
    val positives: List<WakeTemplate>,
    val negatives: List<WakeTemplate>
)

/**
 * Atomic JSON storage for the voice profile. Everything stays in the app's
 * private files directory; no audio and no identifiers are written.
 */
object TemplateStore {

    const val MAX_POSITIVES = 6
    const val MAX_NEGATIVES = 8

    private const val DIR = "wake"
    private const val FILE = "voice_profile.json"
    // Version 2 adds per-utterance variance normalisation. Version 1 profiles
    // are re-calibrated from their stored feature templates on load, so the
    // user does not have to record the three samples again.
    private const val VERSION = 2
    private const val MAX_BYTES = 2L * 1024L * 1024L

    fun file(context: Context): File = File(directory(context), FILE)

    fun load(context: Context): StoredProfile? {
        val file = file(context)
        if (!file.isFile || file.length() <= 0L || file.length() > MAX_BYTES) return null
        return runCatching {
            val json = JSONObject(file.readText())
            val version = json.optInt("version", 1)
            val positives = readTemplates(json.optJSONArray("positives"))
            val negatives = readTemplates(json.optJSONArray("negatives"))
            val calibration = if (version >= VERSION || positives.isEmpty()) {
                json.optJSONObject("calibration")
                    ?.let { WakeCalibration.fromJson(it) }
                    ?: WakeCalibration.DEFAULT
            } else {
                // Version 1 calibrated its thresholds on the old distance
                // scale. Recompute them from the stored templates with the
                // current features instead of forcing a re-recording.
                Logs.add("wake", "upgrading the voice profile to robust features")
                WakeEnrollment.calibrate(
                    positives.map { EnrollmentSample(it.frames, it.durationMs) }
                )
            }
            val stored = StoredProfile(calibration, positives, negatives)
            if (version < VERSION) write(context, stored)
            stored
        }.getOrElse {
            Logs.add("wake", "voice profile could not be read")
            null
        }
    }

    fun save(context: Context, profile: WakeProfile) {
        write(
            context,
            StoredProfile(
                calibration = profile.calibration,
                positives = profile.positives.take(MAX_POSITIVES),
                negatives = profile.negatives.take(MAX_NEGATIVES)
            )
        )
    }

    private fun write(context: Context, stored: StoredProfile) {
        val json = JSONObject()
            .put("version", VERSION)
            .put("calibration", stored.calibration.toJson())
            .put("positives", writeTemplates(stored.positives.take(MAX_POSITIVES)))
            .put("negatives", writeTemplates(stored.negatives.take(MAX_NEGATIVES)))
        val target = file(context)
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, target.name + ".part")
        runCatching {
            temp.writeText(json.toString())
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
        }.onFailure {
            runCatching { temp.delete() }
            Logs.add("wake", "voice profile could not be saved")
        }
    }

    fun delete(context: Context) {
        runCatching { file(context).delete() }
    }

    private fun directory(context: Context): File =
        File(context.filesDir, DIR).apply { mkdirs() }

    private fun readTemplates(array: JSONArray?): List<WakeTemplate> {
        if (array == null) return emptyList()
        val result = ArrayList<WakeTemplate>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            WakeTemplate.fromJson(item)?.let { result.add(it) }
        }
        return result
    }

    private fun writeTemplates(templates: List<WakeTemplate>): JSONArray {
        val array = JSONArray()
        for (template in templates) array.put(template.toJson())
        return array
    }
}
