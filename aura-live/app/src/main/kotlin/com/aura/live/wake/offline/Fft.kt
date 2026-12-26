package com.aura.live.wake.offline

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Small in-place radix-2 FFT used by the MFCC front end.
 *
 * The engine only ever transforms 512 real samples, so a compact Kotlin
 * implementation is cheaper than pulling in a native DSP library. Buffers are
 * reused between frames to avoid per-frame allocation on the capture thread.
 */
internal class Fft(private val size: Int) {

    private val cosTable = FloatArray(size / 2)
    private val sinTable = FloatArray(size / 2)
    private val reverse = IntArray(size)
    private val re = FloatArray(size)
    private val im = FloatArray(size)

    init {
        var bits = 0
        while ((1 shl bits) < size) bits++
        for (i in 0 until size) {
            var value = 0
            for (bit in 0 until bits) {
                if (i and (1 shl bit) != 0) {
                    value = value or (1 shl (bits - 1 - bit))
                }
            }
            reverse[i] = value
        }
        for (i in 0 until size / 2) {
            val angle = -2.0 * PI * i / size
            cosTable[i] = cos(angle).toFloat()
            sinTable[i] = sin(angle).toFloat()
        }
    }

    /**
     * Writes the power spectrum of [input] into [out]. [out] must have
     * `size / 2 + 1` entries. The input is zero padded when shorter.
     */
    fun power(input: FloatArray, out: FloatArray) {
        for (i in 0 until size) {
            re[i] = if (i < input.size) input[i] else 0f
            im[i] = 0f
        }
        for (i in 0 until size) {
            val j = reverse[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var length = 2
        while (length <= size) {
            val half = length / 2
            val step = size / length
            var start = 0
            while (start < size) {
                var k = 0
                for (j in start until start + half) {
                    val c = cosTable[k]
                    val s = sinTable[k]
                    val other = j + half
                    val xr = re[other] * c - im[other] * s
                    val xi = re[other] * s + im[other] * c
                    re[other] = re[j] - xr
                    im[other] = im[j] - xi
                    re[j] += xr
                    im[j] += xi
                    k += step
                }
                start += length
            }
            length = length shl 1
        }
        for (k in 0..size / 2) {
            out[k] = re[k] * re[k] + im[k] * im[k]
        }
    }
}
