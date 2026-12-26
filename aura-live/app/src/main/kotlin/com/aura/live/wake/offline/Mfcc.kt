package com.aura.live.wake.offline

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 16 kHz MFCC front end tuned for short, speaker-dependent wake phrases.
 *
 * One frame is 25 ms with a 10 ms hop. The output vector is:
 * `[log energy, c1 .. c12]`, with cepstral mean normalisation applied to
 * c1..c12 only. Mean normalisation makes the match far less sensitive to
 * microphone gain, room colouring, and how close the phone is held.
 *
 * The extractor holds reusable buffers. Call it from one thread at a time;
 * the engine and the enrollment recorder each own their own instance.
 */
class MfccExtractor(
    private val sampleRate: Int = 16_000,
    private val frameLength: Int = 400,
    private val hopLength: Int = 160,
    fftSize: Int = 512,
    private val filterCount: Int = 26,
    private val cepstra: Int = 13
) {

    private val fft = Fft(fftSize)
    private val window = FloatArray(frameLength) {
        0.54f - 0.46f * cos(2.0 * PI * it / (frameLength - 1)).toFloat()
    }
    private val power = FloatArray(fftSize / 2 + 1)
    private val working = FloatArray(frameLength)
    private val melEnergy = FloatArray(filterCount)
    private val filterStart = IntArray(filterCount)
    private val filterWeights: Array<FloatArray>
    private val dct = Array(cepstra) { FloatArray(filterCount) }

    init {
        val lowMel = hzToMel(60.0)
        val highMel = hzToMel(sampleRate / 2.0 - 100.0)
        val points = DoubleArray(filterCount + 2) {
            melToHz(lowMel + (highMel - lowMel) * it / (filterCount + 1))
        }
        val bins = IntArray(points.size) {
            ((points[it] / sampleRate) * fftSize).roundToInt()
                .coerceIn(0, fftSize / 2)
        }
        filterWeights = Array(filterCount) { index ->
            val left = points[index]
            val centre = points[index + 1]
            val right = points[index + 2]
            val start = bins[index]
            val end = bins[index + 2]
            filterStart[index] = start
            FloatArray(max(1, end - start + 1)) { offset ->
                val hz = (start + offset).toDouble() * sampleRate / fftSize
                val weight = if (hz <= centre) {
                    (hz - left) / (centre - left)
                } else {
                    (right - hz) / (right - centre)
                }
                weight.coerceIn(0.0, 1.0).toFloat()
            }
        }
        val scale = sqrt(2.0 / filterCount)
        for (k in 1 until cepstra) {
            for (m in 0 until filterCount) {
                dct[k][m] = (scale * cos(PI * k * (m + 0.5) / filterCount)).toFloat()
            }
        }
    }

    /** Number of 10 ms frames [extract] would produce for [samples] samples. */
    fun frameCount(samples: Int): Int =
        if (samples < frameLength) 0 else (samples - frameLength) / hopLength + 1

    /**
     * Turns PCM16 samples into mean-normalised feature frames. The extractor
     * never keeps a reference to the input array, so the caller may reuse it
     * immediately afterwards.
     */
    fun extract(pcm: ShortArray, length: Int = pcm.size): Array<FloatArray> {
        if (length < frameLength) return emptyArray()
        val frames = (length - frameLength) / hopLength + 1
        val out = Array(frames) { FloatArray(cepstra) }
        var previous = 0f
        for (t in 0 until frames) {
            val offset = t * hopLength
            var energy = 0.0
            for (i in 0 until frameLength) {
                val sample = pcm[offset + i] / 32768f
                val emphasised = sample - 0.97f * previous
                previous = sample
                val windowed = emphasised * window[i]
                working[i] = windowed
                energy += windowed * windowed
            }
            fft.power(working, power)

            for (f in 0 until filterCount) {
                var sum = 0f
                val start = filterStart[f]
                val weights = filterWeights[f]
                for (i in weights.indices) {
                    sum += power[start + i] * weights[i]
                }
                melEnergy[f] = ln(max(sum.toDouble(), 1e-9)).toFloat()
            }

            out[t][0] = ln(max(energy / frameLength, 1e-9)).toFloat()
            for (k in 1 until cepstra) {
                var sum = 0f
                val weights = dct[k]
                for (m in 0 until filterCount) {
                    sum += melEnergy[m] * weights[m]
                }
                out[t][k] = sum
            }
        }
        normalise(out)
        return out
    }

    /**
     * Cepstral mean normalisation over every dimension. VAD has already
     * confirmed speech, so removing the absolute level makes the match
     * robust to microphone gain and how far the phone is held.
     */
    private fun normalise(frames: Array<FloatArray>) {
        if (frames.isEmpty()) return
        for (d in 0 until cepstra) {
            var mean = 0.0
            for (frame in frames) mean += frame[d]
            mean /= frames.size
            for (frame in frames) frame[d] = (frame[d] - mean).toFloat()
        }
    }

    private fun hzToMel(hz: Double): Double =
        2595.0 * log10(1.0 + hz / 700.0)

    private fun melToHz(mel: Double): Double =
        700.0 * (10.0.pow(mel / 2595.0) - 1.0)
}
