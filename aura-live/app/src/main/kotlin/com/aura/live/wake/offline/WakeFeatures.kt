package com.aura.live.wake.offline

import kotlin.math.max
import kotlin.math.sqrt

/**
 * Feature transforms shared by the matcher and the enrollment calibration.
 *
 * [MfccExtractor] already removes the per-dimension mean, which makes the
 * match independent of microphone gain and of a static room colouring. That is
 * not enough at a distance: when the phone sits across the room the quiet parts
 * of the phrase sit close to the noise floor, so the *spread* of the features
 * shrinks even though their shape is intact. [normalise] additionally divides
 * every dimension by its own standard deviation (cepstral mean and variance
 * normalisation). A close utterance and a distant, quieter one then land on the
 * same scale before DTW compares them.
 *
 * Coarse features are the static MFCC frames, subsampled by two. They are
 * cheap enough to run first on every captured utterance. Strict features add
 * deltas, which catch the movement of the phrase and suppress steady room
 * noise or a hum that happens to share the same average spectrum.
 */
object WakeFeatures {

    /**
     * Smallest standard deviation used as a divisor. Without a floor a nearly
     * constant dimension (typically a high cepstral coefficient in a quiet
     * room) would be amplified into pure noise.
     */
    private const val SD_FLOOR = 0.10f

    /**
     * Mean and variance normalisation over one utterance.
     *
     * Stored templates are already mean-normalised, so applying this to them
     * as well is safe: subtracting an (already zero) mean changes nothing and
     * the stored variance is preserved.
     */
    fun normalise(frames: Array<FloatArray>): Array<FloatArray> {
        if (frames.isEmpty()) return frames
        val dim = frames[0].size
        val out = Array(frames.size) { FloatArray(dim) }
        for (d in 0 until dim) {
            var mean = 0.0
            for (frame in frames) mean += frame[d]
            mean /= frames.size
            var variance = 0.0
            for (frame in frames) {
                val value = frame[d] - mean
                variance += value * value
            }
            val sd = max(sqrt(variance / frames.size).toFloat(), SD_FLOOR)
            for (t in frames.indices) {
                out[t][d] = ((frames[t][d] - mean) / sd).toFloat()
            }
        }
        return out
    }

    /** Convenience for one-off comparisons outside the streaming matcher. */
    fun strict(frames: Array<FloatArray>): Array<FloatArray> = deltas(normalise(frames))

    /** Static, mean/variance-normalised frames for the cheap gate. */
    fun coarse(frames: Array<FloatArray>, factor: Int = 2): Array<FloatArray> {
        if (factor <= 1 || frames.size <= factor) return frames
        val count = (frames.size + factor - 1) / factor
        return Array(count) { index ->
            frames[(index * factor).coerceAtMost(frames.size - 1)]
        }
    }

    /** Mean/variance-normalised frames plus deltas for the strict verifier. */
    fun deltas(frames: Array<FloatArray>): Array<FloatArray> {
        if (frames.isEmpty()) return frames
        val dim = frames[0].size
        val out = Array(frames.size) { FloatArray(dim * 2) }
        for (t in frames.indices) {
            val before = frames.getOrNull(t - 1) ?: frames[t]
            val after = frames.getOrNull(t + 1) ?: frames[t]
            for (d in 0 until dim) {
                out[t][d] = frames[t][d]
                out[t][dim + d] = (after[d] - before[d]) / 2f
            }
        }
        return out
    }
}
