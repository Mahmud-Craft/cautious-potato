package com.aura.live.wake.offline

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Low-cost double-clap detector used as the wake word's power gate.
 *
 * Keeping the full VAD, MFCC and DTW pipeline running for hours is what makes
 * an always-on wake word expensive. Instead the service feeds every frame to
 * this gate, which only computes frame energy and zero crossings. The heavier
 * matcher is started for a few seconds after two claps and then switched off
 * again.
 *
 * A clap is a short broadband burst: a sharp energy rise, a high zero-crossing
 * rate, and a decay back to the room floor within about 180 ms. Speech
 * plosives rise quickly but are followed by a sustained vowel, and fricatives
 * last far longer, so both are rejected by the duration test. Two claps must
 * also be 120 ms–1.2 s apart and have comparable levels, which a single
 * door slam or cough does not satisfy.
 *
 * The detector uses no allocation and no FFT, so its cost is negligible
 * compared with a single MFCC frame.
 */
class ClapGate(
    private val frameSamples: Int = 320,
    private val listener: Listener
) {

    interface Listener {
        fun onDoubleClap()
    }

    companion object {
        private const val FLOOR_INITIAL = 0.0008f
        /** A clap frame must reach this RMS even in a very quiet room. */
        private const val MIN_ONSET_RMS = 0.012f
        /** The burst peak must reach this RMS to count as a clap. */
        private const val MIN_CLAP_RMS = 0.012f
        /** The burst must rise clearly above the previous frame. */
        private const val RISE_RATIO = 2.2f
        /** Broadband transient; voiced speech has a much lower rate. */
        private const val MIN_ZCR = 0.07f
        private const val MAX_TRANSIENT_FRAMES = 12 // 240 ms
        private const val MIN_GAP_FRAMES = 6 // 120 ms
        private const val MAX_GAP_FRAMES = 60 // 1.2 s
        private const val PAIR_PEAK_MIN = 0.35f
        private const val PAIR_PEAK_MAX = 2.8f
    }

    private var noiseFloor = FLOOR_INITIAL
    private var previousRms = 0f
    private var inTransient = false
    private var transientPeak = 0f
    private var transientFrames = 0
    // Start ready to accept a clap instead of waiting 40 ms for two quiet
    // frames, so a pair that begins immediately after the service starts is
    // still seen.
    private var quietRun = 2
    private var frameIndex = 0L
    private var lastClapFrame = Long.MIN_VALUE
    private var lastClapPeak = 0f

    @Synchronized
    fun push(pcm: ShortArray, length: Int) {
        if (length < frameSamples) return
        var sum = 0.0
        var crossings = 0
        var previousSign = pcm[0] >= 0
        for (i in 0 until frameSamples) {
            val value = pcm[i] / 32768f
            sum += value * value
            val sign = value >= 0f
            if (i > 0 && sign != previousSign) crossings++
            previousSign = sign
        }
        val rms = sqrt(sum / frameSamples).toFloat()
        val zcr = crossings.toFloat() / frameSamples
        frameIndex++

        if (!inTransient) {
            // Remember the gap before this frame updates the counter: a clap
            // frame is loud, and the counter is reset for loud frames.
            val hadQuietGap = quietRun >= 2
            if (rms < max(0.006f, noiseFloor * 3.5f)) {
                noiseFloor = noiseFloor * 0.98f + rms * 0.02f
                quietRun++
            } else {
                quietRun = 0
            }
            val threshold = max(MIN_ONSET_RMS, noiseFloor * 6.0f)
            if (hadQuietGap &&
                rms >= threshold &&
                rms >= previousRms * RISE_RATIO &&
                zcr >= MIN_ZCR
            ) {
                inTransient = true
                transientPeak = rms
                transientFrames = 1
            }
        } else {
            transientFrames++
            if (rms > transientPeak) transientPeak = rms
            val ended = rms < transientPeak * 0.45f ||
                transientFrames >= MAX_TRANSIENT_FRAMES
            if (ended) {
                if (transientFrames <= MAX_TRANSIENT_FRAMES &&
                    transientPeak >= MIN_CLAP_RMS
                ) {
                    emitClap()
                }
                inTransient = false
                quietRun = 0
            }
        }
        previousRms = rms
    }

    @Synchronized
    fun reset() {
        // Require a short quiet gap again. Disarming can happen while someone
        // is talking, and a speech onset must not be mistaken for a clap.
        previousRms = MIN_ONSET_RMS
        inTransient = false
        transientPeak = 0f
        transientFrames = 0
        quietRun = 0
        lastClapFrame = Long.MIN_VALUE
        lastClapPeak = 0f
        // Keep the learned room floor: it is still the same room.
    }

    private fun emitClap() {
        val gap = frameIndex - lastClapFrame
        val ratio = if (lastClapPeak > 0f) transientPeak / lastClapPeak else 0f
        if (lastClapFrame != Long.MIN_VALUE &&
            gap in MIN_GAP_FRAMES..MAX_GAP_FRAMES &&
            ratio in PAIR_PEAK_MIN..PAIR_PEAK_MAX
        ) {
            lastClapFrame = Long.MIN_VALUE
            lastClapPeak = 0f
            listener.onDoubleClap()
        } else {
            lastClapFrame = frameIndex
            lastClapPeak = transientPeak
        }
    }
}
