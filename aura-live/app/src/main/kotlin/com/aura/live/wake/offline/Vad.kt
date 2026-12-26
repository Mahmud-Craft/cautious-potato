package com.aura.live.wake.offline

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Energy based voice activity detection and utterance segmentation.
 *
 * The detector adapts to the room's noise floor so a quiet bedroom and a noisy
 * street both work without a configuration knob. It emits one utterance after
 * a short trailing silence (or when the maximum length is reached), which is
 * what both the wake verifier and the enrollment recorder need.
 *
 * The absolute floor is deliberately low. Speech from across a room reaches
 * the microphone at a small fraction of the level of speech right next to it,
 * and the previous 0.008 RMS floor rejected those quiet phrases before the
 * matcher ever saw them. The adaptive part still keeps a noisy room quiet: a
 * frame must stand clear of the measured background, and a finished utterance
 * must have a peak above the background as well.
 */
class WakeSegmenter(
    private val sampleRate: Int = 16_000,
    private val frameSamples: Int = 320,
    private val prerollFrames: Int = 8,
    private val onsetFrames: Int = 2,
    private val endSilenceFrames: Int = 15,
    private val minSpeechFrames: Int = 10,
    private val maxSpeechFrames: Int = 95,
    private val listener: Listener
) {

    interface Listener {
        fun onUtterance(pcm: ShortArray, durationMs: Int)
    }

    companion object {
        /** About -53 dBFS: quiet, but well above 16-bit dither. */
        private const val ABSOLUTE_FLOOR = 0.0022f
        /** A frame must be this many times the measured room floor. */
        private const val FLOOR_RATIO = 2.2f
    }

    private val preroll = ArrayDeque<ShortArray>()
    private val collected = ArrayList<ShortArray>()
    // Reused across utterances. It grows to the longest phrase once and then
    // never allocates again, so a service that listens for hours is not
    // creating and collecting a 640-byte array every 20 ms of speech.
    private val framePool = ArrayList<ShortArray>()
    private var usedFrames = 0
    private var noiseFloor = 0.0008f
    private var speaking = false
    private var onsetRun = 0
    private var silenceRun = 0

    @Synchronized
    fun push(pcm: ShortArray, length: Int) {
        if (length < frameSamples) return
        val energy = rms(pcm, frameSamples)
        val speech = energy >= max(ABSOLUTE_FLOOR, noiseFloor * FLOOR_RATIO)
        if (!speech) {
            // Track the floor only in silence so a long sentence cannot teach
            // the detector that speech is the new background.
            noiseFloor = noiseFloor * 0.98f + energy * 0.02f
        }

        if (!speaking) {
            // Reuse a preroll slot instead of allocating a new array every
            // 20 ms. While the room is quiet this loop runs ~50 times a second
            // for hours, and the old copy-per-frame was pure garbage.
            val slot = if (preroll.size >= prerollFrames) {
                preroll.removeFirst()
            } else {
                ShortArray(frameSamples)
            }
            System.arraycopy(pcm, 0, slot, 0, frameSamples)
            preroll.addLast(slot)
            if (speech) {
                onsetRun++
                if (onsetRun >= onsetFrames) {
                    speaking = true
                    collected.clear()
                    usedFrames = 0
                    // Keep only the frames immediately before onset so the
                    // first consonant survives without a block of silence.
                    while (preroll.size > 3) preroll.removeFirst()
                    while (preroll.isNotEmpty()) {
                        collected.add(takeFrame(preroll.removeFirst()))
                    }
                    silenceRun = 0
                    onsetRun = 0
                }
            } else {
                onsetRun = 0
            }
            return
        }

        collected.add(takeFrame(pcm))
        if (speech) {
            silenceRun = 0
        } else {
            silenceRun++
        }
        if (silenceRun >= endSilenceFrames || collected.size >= maxSpeechFrames) {
            finish()
        }
    }

    @Synchronized
    fun reset() {
        speaking = false
        onsetRun = 0
        silenceRun = 0
        preroll.clear()
        collected.clear()
        usedFrames = 0
    }

    private fun takeFrame(pcm: ShortArray): ShortArray {
        val frame = if (usedFrames < framePool.size) {
            framePool[usedFrames]
        } else {
            ShortArray(frameSamples).also { framePool.add(it) }
        }
        usedFrames++
        System.arraycopy(pcm, 0, frame, 0, frameSamples)
        return frame
    }

    private fun finish() {
        speaking = false
        // Trim trailing silence but keep about 80 ms so a soft final
        // consonant is not chopped off.
        val trim = (silenceRun - 4).coerceAtLeast(0)
        val end = (collected.size - trim).coerceAtLeast(1)
        val frames = collected.subList(0, end)
        // A noisy room can keep the end-of-speech counter alive until the
        // 1.9 s cap. Trim low-energy lead-in and lead-out relative to this
        // utterance's own peak so the stored template (and the matched
        // utterance) stays the length of the actual phrase. Two frames of
        // margin keep the first and last consonants.
        var first = 0
        var last = frames.size - 1
        var peak = 0f
        if (frames.isNotEmpty()) {
            val energies = FloatArray(frames.size) { rms(frames[it]) }
            for (energy in energies) if (energy > peak) peak = energy
            if (frames.size > 8) {
                // Never cut above 45% of the peak, otherwise a quiet phrase in
                // a slightly noisy room would be trimmed down to nothing.
                val cut = min(
                    max(noiseFloor * 1.2f, peak * 0.12f),
                    peak * 0.45f
                )
                while (first < last && energies[first] < cut) first++
                while (last > first && energies[last] < cut) last--
                first = (first - 2).coerceAtLeast(0)
                last = (last + 2).coerceAtMost(frames.size - 1)
            }
        }
        val kept = frames.subList(first, last + 1)
        val pcm = ShortArray(kept.size * frameSamples)
        var offset = 0
        for (frame in kept) {
            System.arraycopy(frame, 0, pcm, offset, frameSamples)
            offset += frameSamples
        }
        val frameCount = kept.size
        collected.clear()
        preroll.clear()
        usedFrames = 0
        silenceRun = 0
        onsetRun = 0
        // A burst of noise can satisfy the onset test, but it has no peak
        // above the room floor. Drop it instead of paying for MFCC and DTW.
        val audible = peak >= max(ABSOLUTE_FLOOR, noiseFloor * 1.5f)
        if (audible && frameCount >= minSpeechFrames) {
            listener.onUtterance(pcm, pcm.size * 1000 / sampleRate)
        }
    }

    private fun rms(frame: ShortArray, length: Int = frame.size): Float {
        var sum = 0.0
        for (i in 0 until length) {
            val value = frame[i] / 32768f
            sum += value * value
        }
        return sqrt(sum / length).toFloat()
    }
}
