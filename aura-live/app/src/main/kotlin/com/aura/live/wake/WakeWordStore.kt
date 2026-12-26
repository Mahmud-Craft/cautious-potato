package com.aura.live.wake

import android.content.Context
import com.aura.live.data.Logs
import com.aura.live.wake.offline.Dtw
import com.aura.live.wake.offline.EnrollmentSample
import com.aura.live.wake.offline.TemplateStore
import com.aura.live.wake.offline.WakeCalibration
import com.aura.live.wake.offline.WakeEnrollment
import com.aura.live.wake.offline.WakeFeatures
import com.aura.live.wake.offline.WakeProfile
import com.aura.live.wake.offline.WakeTemplate

/**
 * Persistent settings and the local learning loop for the offline wake word.
 *
 * Everything here is on-device: MFCC templates, calibrated thresholds,
 * sensitivity, and bounded feedback counters. No audio is stored, no account
 * is needed, and nothing is sent anywhere.
 */
object WakeWordStore {

    const val DEFAULT_PHRASE = "MAX"
    const val DEFAULT_SENSITIVITY = 0.5f

    private const val PREFS = "aura_wake_word"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PHRASE = "phrase"
    private const val KEY_SENSITIVITY = "sensitivity"
    private const val KEY_HITS = "hits"
    private const val KEY_FALSE = "false_accepts"
    private const val KEY_MISSES = "misses"
    private const val KEY_NEAR = "near_misses"
    private const val KEY_PENDING_AT = "pending_at"
    private const val KEY_CLAP = "clap_wake"

    fun enabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun phrase(context: Context): String =
        prefs(context).getString(KEY_PHRASE, DEFAULT_PHRASE)
            ?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_PHRASE

    fun setPhrase(context: Context, phrase: String) {
        val clean = phrase.trim().replace(Regex("\\s+"), " ")
        if (clean.isNotEmpty()) {
            prefs(context).edit().putString(KEY_PHRASE, clean.take(48)).apply()
        }
    }

    fun sensitivity(context: Context): Float =
        prefs(context).getFloat(KEY_SENSITIVITY, DEFAULT_SENSITIVITY)
            .coerceIn(0f, 1f)

    fun setSensitivity(context: Context, value: Float) {
        prefs(context).edit()
            .putFloat(KEY_SENSITIVITY, value.coerceIn(0f, 1f))
            .apply()
    }

    /** Compatibility with the settings slider; the value is the base now. */
    fun setBaseSensitivity(context: Context, value: Float) = setSensitivity(context, value)

    /**
     * Clap mode keeps the expensive matcher off until the user claps twice,
     * which is the battery-friendly default. Turning it off brings back the
     * continuous matcher for users whose claps are not detected in a noisy
     * room.
     */
    fun clapWake(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CLAP, true)

    fun setClapWake(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_CLAP, value).apply()
    }

    fun hasVoice(context: Context): Boolean =
        profile(context).positives.isNotEmpty()

    /**
     * Reads the current profile. The template file is the source of truth for
     * calibration and features; counters and the slider live in preferences.
     */
    @Synchronized
    fun profile(context: Context): WakeProfile {
        val stored = TemplateStore.load(context)
        val p = prefs(context)
        return WakeProfile(
            phrase = phrase(context),
            calibration = stored?.calibration ?: WakeCalibration.DEFAULT,
            sensitivity = sensitivity(context),
            positives = stored?.positives.orEmpty(),
            negatives = stored?.negatives.orEmpty(),
            hits = p.getInt(KEY_HITS, 0).coerceAtLeast(0),
            falseAccepts = p.getInt(KEY_FALSE, 0).coerceAtLeast(0),
            misses = p.getInt(KEY_MISSES, 0).coerceAtLeast(0),
            nearMisses = p.getInt(KEY_NEAR, 0).coerceAtLeast(0)
        )
    }

    @Synchronized
    fun save(context: Context, profile: WakeProfile) {
        TemplateStore.save(context, profile)
        prefs(context).edit()
            .putInt(KEY_HITS, profile.hits)
            .putInt(KEY_FALSE, profile.falseAccepts)
            .putInt(KEY_MISSES, profile.misses)
            .putInt(KEY_NEAR, profile.nearMisses)
            .apply()
    }

    /**
     * Replaces the enrolled positives with a fresh set of samples. Existing
     * false-trigger guards are kept, because they describe sounds the user
     * already rejected and are still valid.
     */
    @Synchronized
    fun installEnrollment(context: Context, samples: List<EnrollmentSample>) {
        if (samples.isEmpty()) return
        val current = profile(context)
        val updated = current.copy(
            calibration = WakeEnrollment.calibrate(samples),
            positives = WakeEnrollment.templates(samples),
            hits = 0,
            falseAccepts = 0,
            misses = 0,
            nearMisses = 0
        )
        save(context, updated)
        Logs.add("wake", "voice enrolled from ${samples.size} samples")
    }

    /**
     * Adds a diverse, accepted utterance as an extra positive template. This
     * is the local adaptation to a new room or a new way of saying the phrase.
     * It is bounded: at most six positives and only candidates that are
     * genuinely different from what is already stored.
     */
    @Synchronized
    fun adaptAccepted(context: Context, frames: Array<FloatArray>, durationMs: Int): Boolean {
        val current = profile(context)
        val candidate = trimToPhrase(current, frames)
        if (candidate.size < 6) return false
        if (current.positives.size >= TemplateStore.MAX_POSITIVES) return false
        val accept = current.acceptDistance()
        val candidateFeatures = WakeFeatures.strict(candidate)
        var nearest = Float.MAX_VALUE
        for (template in current.positives) {
            val match = Dtw.fullMatch(
                WakeFeatures.strict(template.frames),
                candidateFeatures
            ) ?: continue
            if (match.cost < nearest) nearest = match.cost
        }
        if (nearest < accept * 0.30f) return false
        if (nearest > accept * 1.45f) return false
        val now = System.currentTimeMillis()
        val template = WakeTemplate(
            id = "auto_${now.toString(36)}",
            negative = false,
            frames = candidate,
            durationMs = minOf(durationMs, candidate.size * 10),
            createdAt = now
        )
        save(context, current.copy(positives = current.positives + template))
        Logs.add("wake", "voice sample adapted")
        return true
    }

    /**
     * A near miss is an utterance that almost matched. After two of them the
     * closest one is stored as a tentative template and the next attempt is
     * much more likely to succeed. Tentatives are capped at two and are
     * removed when the user reports the same phrase as a false trigger.
     */
    @Synchronized
    fun adaptNearMiss(
        context: Context,
        frames: Array<FloatArray>,
        durationMs: Int,
        distance: Float
    ): Boolean {
        if (frames.size < 6) return false
        val current = profile(context)
        val count = current.nearMisses + 1
        if (count < 2) {
            save(context, current.copy(nearMisses = count))
            return false
        }
        if (current.positives.size >= TemplateStore.MAX_POSITIVES ||
            current.positives.count { it.tentative } >= 2 ||
            distance > current.acceptDistance() * 1.25f
        ) {
            save(context, current.copy(nearMisses = 0))
            return false
        }
        val candidate = trimToPhrase(current, frames)
        val now = System.currentTimeMillis()
        val template = WakeTemplate(
            id = "tent_${now.toString(36)}",
            negative = false,
            frames = candidate,
            durationMs = minOf(durationMs, candidate.size * 10),
            createdAt = now,
            tentative = true
        )
        save(context, current.copy(
            positives = current.positives + template,
            nearMisses = 0
        ))
        Logs.add("wake", "near miss adapted into a tentative sample")
        return true
    }

    /**
     * Stores the last wake utterance as a false trigger after "Not me". Future
     * utterances that match it more closely than the wake phrase are rejected.
     */
    @Synchronized
    fun addNegative(context: Context, frames: Array<FloatArray>, durationMs: Int) {
        if (frames.size < 6) return
        val current = profile(context)
        val candidate = trimToPhrase(current, frames)
        val now = System.currentTimeMillis()
        val template = WakeTemplate(
            id = "neg_${now.toString(36)}",
            negative = true,
            frames = candidate,
            durationMs = minOf(durationMs, candidate.size * 10),
            createdAt = now
        )
        val negatives = (current.negatives + template).takeLast(TemplateStore.MAX_NEGATIVES)
        save(context, current.copy(
            negatives = negatives,
            falseAccepts = (current.falseAccepts + 1).coerceAtMost(30),
            nearMisses = 0
        ))
        Logs.add("wake", "false trigger stored as a negative sample")
    }

    @Synchronized
    fun recordHit(context: Context) {
        val current = profile(context)
        val hits = (current.hits + 1).coerceAtMost(100)
        // Every ten accepted wakes, let old mistakes fade so a bad week does
        // not permanently deafen the detector.
        val decay = hits % 10 == 0
        save(context, current.copy(
            hits = hits,
            falseAccepts = if (decay) current.falseAccepts / 2 else current.falseAccepts,
            misses = if (decay) current.misses / 2 else current.misses,
            nearMisses = if (decay) 0 else current.nearMisses
        ))
    }

    @Synchronized
    fun recordFalseAccept(context: Context) {
        val current = profile(context)
        // If the most recently learned tentative sample caused this, drop it.
        val positives = current.positives.toMutableList()
        val index = positives.indexOfLast { it.tentative }
        if (index >= 0) positives.removeAt(index)
        save(context, current.copy(
            positives = positives,
            falseAccepts = (current.falseAccepts + 1).coerceAtMost(30),
            nearMisses = 0
        ))
        Logs.add("wake", "false accept noted, sensitivity lowered")
    }

    @Synchronized
    fun recordMiss(context: Context) {
        val current = profile(context)
        save(context, current.copy(
            misses = (current.misses + 1).coerceAtMost(20),
            nearMisses = 0
        ))
        Logs.add("wake", "miss noted, sensitivity raised")
    }

    @Synchronized
    fun removeTemplate(context: Context, id: String) {
        val current = profile(context)
        save(context, current.copy(
            positives = current.positives.filterNot { it.id == id },
            negatives = current.negatives.filterNot { it.id == id }
        ))
    }

    /** Clears feedback and adapted templates but keeps the enrolled voice. */
    @Synchronized
    fun resetLearning(context: Context) {
        val current = profile(context)
        save(context, current.copy(
            positives = current.positives.filterNot { it.tentative },
            hits = 0,
            falseAccepts = 0,
            misses = 0,
            nearMisses = 0
        ))
        prefs(context).edit().remove(KEY_PENDING_AT).apply()
    }

    /** Removes every voice sample and threshold. The user must enroll again. */
    @Synchronized
    fun deleteVoice(context: Context) {
        TemplateStore.delete(context)
        prefs(context).edit()
            .putInt(KEY_HITS, 0)
            .putInt(KEY_FALSE, 0)
            .putInt(KEY_MISSES, 0)
            .putInt(KEY_NEAR, 0)
            .remove(KEY_PENDING_AT)
            .apply()
        Logs.add("wake", "voice profile deleted")
    }

    /**
     * A live utterance may contain a request after the wake word. Store only
     * about one phrase length so an adapted template never learns the request.
     */
    private fun trimToPhrase(
        profile: WakeProfile,
        frames: Array<FloatArray>
    ): Array<FloatArray> {
        val limit = minOf(
            WakeTemplate.MAX_FRAMES,
            ((profile.calibration.maxDurationMs * 1.15f) / 10f).toInt()
                .coerceAtLeast(10)
        )
        return if (frames.size <= limit) frames else frames.copyOfRange(0, limit)
    }

    fun learningSummary(context: Context): String =
        profile(context).learningSummary()

    fun sampleSummary(context: Context): String {
        val profile = profile(context)
        return String.format(
            java.util.Locale.US,
            "%d voice sample%s · %d false trigger%s",
            profile.positives.size,
            if (profile.positives.size == 1) "" else "s",
            profile.negatives.size,
            if (profile.negatives.size == 1) "" else "s"
        )
    }

    // -------------------------------------------------- pending detection

    fun markPending(context: Context) {
        prefs(context).edit()
            .putLong(KEY_PENDING_AT, System.currentTimeMillis())
            .apply()
    }

    /**
     * A detection is accepted when a live session starts. If MAX fires again
     * before that, the first detection was probably a false accept.
     */
    fun resolvePending(context: Context, accepted: Boolean, maxAgeMs: Long = 12_000L) {
        val at = prefs(context).getLong(KEY_PENDING_AT, 0L)
        if (at <= 0L) return
        val age = System.currentTimeMillis() - at
        if (accepted && age > 45_000L) {
            prefs(context).edit().remove(KEY_PENDING_AT).apply()
            return
        }
        if (!accepted && age < maxAgeMs) return
        prefs(context).edit().remove(KEY_PENDING_AT).apply()
        if (accepted) recordHit(context) else recordFalseAccept(context)
    }

    fun pendingOlderThan(context: Context, ageMs: Long): Boolean {
        val at = prefs(context).getLong(KEY_PENDING_AT, 0L)
        return at > 0L && System.currentTimeMillis() - at >= ageMs
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
