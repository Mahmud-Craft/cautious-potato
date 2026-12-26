package com.aura.live.wake.offline

import kotlin.math.sqrt

/**
 * Dynamic time warping for short phrases.
 *
 * [prefixMatch] aligns a short query (the stored wake phrase) against a longer
 * sequence (the captured utterance). It allows the match to begin anywhere in
 * the sequence and stops before the end, which is exactly what a wake word in
 * front of a request needs: "MAX, what is the time" must match at the start
 * and ignore the rest.
 *
 * The returned [Match.cost] is normalised per query frame, so a threshold does
 * not depend on how long the phrase is. [Match.start] and [Match.end] are
 * fractions of the sequence and let the verifier reject matches that only
 * appear in the middle of a sentence.
 */
object Dtw {

    data class Match(val cost: Float, val start: Float, val end: Float)

    /**
     * Subsequence DTW. Every query frame must be consumed; the sequence may be
     * longer on either side. Returns null when the allowed window is empty.
     */
    fun prefixMatch(
        query: Array<FloatArray>,
        sequence: Array<FloatArray>,
        maxStart: Float = 0.35f,
        maxEnd: Float = 0.9f
    ): Match? {
        if (query.isEmpty() or sequence.isEmpty()) return null
        if (query[0].size != sequence[0].size) return null
        val n = query.size
        val m = sequence.size

        var previous = FloatArray(m)
        var current = FloatArray(m)
        var previousStart = IntArray(m)
        var currentStart = IntArray(m)

        for (j in 0 until m) {
            previous[j] = distance(query[0], sequence[j])
            previousStart[j] = j
        }
        for (i in 1 until n) {
            val queryFrame = query[i]
            for (j in 0 until m) {
                var best = previous[j]
                var start = previousStart[j]
                if (j > 0) {
                    if (current[j - 1] < best) {
                        best = current[j - 1]
                        start = currentStart[j - 1]
                    }
                    if (previous[j - 1] < best) {
                        best = previous[j - 1]
                        start = previousStart[j - 1]
                    }
                }
                current[j] = best + distance(queryFrame, sequence[j])
                currentStart[j] = start
            }
            val swapCost = previous
            previous = current
            current = swapCost
            val swapStart = previousStart
            previousStart = currentStart
            currentStart = swapStart
        }

        var bestCost = Float.MAX_VALUE
        var bestEnd = -1
        for (j in 0 until m) {
            val startFraction = previousStart[j].toFloat() / m
            val endFraction = (j + 1).toFloat() / m
            if (startFraction > maxStart || endFraction > maxEnd) continue
            if (previous[j] < bestCost) {
                bestCost = previous[j]
                bestEnd = j
            }
        }
        if (bestEnd < 0) return null
        return Match(
            cost = bestCost / n,
            start = previousStart[bestEnd].toFloat() / m,
            end = (bestEnd + 1).toFloat() / m
        )
    }

    /** Symmetric full match, used only while calibrating from voice samples. */
    fun fullMatch(a: Array<FloatArray>, b: Array<FloatArray>): Match? =
        prefixMatch(a, b, maxStart = 1f, maxEnd = 1f)

    private fun distance(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (i in a.indices) {
            val d = a[i] - b[i]
            sum += d * d
        }
        return sqrt(sum)
    }
}
