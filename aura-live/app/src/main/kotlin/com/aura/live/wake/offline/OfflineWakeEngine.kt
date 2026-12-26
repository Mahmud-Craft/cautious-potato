package com.aura.live.wake.offline

/**
 * Two-layer verifier for one completed utterance.
 *
 * Layer 1 (the gate) runs coarse subsequence DTW over subsampled MFCCs. It is
 * cheap and rejects most speech before the strict pass.
 *
 * Layer 2 runs full DTW with deltas on the best candidates, requires the match
 * to begin near the start of the utterance, checks the duration, and compares
 * every stored false-trigger template. That is what stops a sentence that
 * merely contains "Max" in the middle from opening the assistant.
 */
class WakeMatcher(private val profile: WakeProfile) {

    data class Result(
        val accepted: Boolean,
        val confidence: Float,
        val distance: Float,
        val reason: String,
        val nearMiss: Boolean
    )

    private class Prepared(
        val coarse: Array<FloatArray>,
        val strict: Array<FloatArray>
    )

    private val positives: List<Prepared> = profile.positives.map { prepare(it.frames) }
    private val negatives: List<Prepared> = profile.negatives.map { prepare(it.frames) }

    private fun prepare(frames: Array<FloatArray>): Prepared {
        val normalised = WakeFeatures.normalise(frames)
        return Prepared(
            coarse = WakeFeatures.coarse(normalised),
            strict = WakeFeatures.deltas(normalised)
        )
    }

    fun evaluate(frames: Array<FloatArray>, durationMs: Int): Result {
        if (positives.isEmpty()) return reject("no-voice", Float.MAX_VALUE)
        if (frames.size < profile.minFrames()) return reject("short", Float.MAX_VALUE)
        if (frames.size > profile.maxFrames()) return reject("long", Float.MAX_VALUE)

        // Normalise once and reuse it for the gate and the strict pass. The
        // variance normalisation is what keeps a distant, quieter utterance on
        // the same scale as the close-range enrollment samples.
        val normalised = WakeFeatures.normalise(frames)
        val coarse = WakeFeatures.coarse(normalised)
        var gateCost = Float.MAX_VALUE
        for (template in positives) {
            val match = Dtw.prefixMatch(
                template.coarse,
                coarse,
                maxStart = 0.60f,
                maxEnd = 1f
            ) ?: continue
            if (match.cost < gateCost) gateCost = match.cost
        }
        if (gateCost > profile.gateDistance()) {
            return reject("gate", gateCost)
        }

        val strict = WakeFeatures.deltas(normalised)
        var bestCost = Float.MAX_VALUE
        for (template in positives) {
            val match = Dtw.prefixMatch(
                template.strict,
                strict,
                maxStart = 0.45f,
                maxEnd = 0.90f
            ) ?: continue
            if (match.cost < bestCost) bestCost = match.cost
        }
        if (bestCost == Float.MAX_VALUE) {
            return reject("offset", gateCost)
        }

        var negativeCost = Float.MAX_VALUE
        for (template in negatives) {
            val match = Dtw.prefixMatch(
                template.strict,
                strict,
                maxStart = 0.65f,
                maxEnd = 0.97f
            ) ?: continue
            if (match.cost < negativeCost) negativeCost = match.cost
        }
        if (negativeCost != Float.MAX_VALUE &&
            (negativeCost <= profile.negativeDistance() ||
                negativeCost < bestCost * 0.92f)
        ) {
            return Result(
                accepted = false,
                confidence = 0f,
                distance = bestCost,
                reason = "negative",
                nearMiss = false
            )
        }

        val accept = profile.acceptDistance()
        val confidence = ((accept * 1.25f - bestCost) / (accept * 1.25f))
            .coerceIn(0f, 1f)
        if (bestCost <= accept) {
            return Result(true, confidence, bestCost, "accepted", false)
        }
        // Only a phrase-length utterance can teach the detector something
        // useful. A long sentence that merely contains the word is rejected
        // without feeding the adaptation path.
        val near = bestCost <= accept * 1.22f &&
            durationMs <= profile.calibration.maxDurationMs * 1.20f
        return Result(false, confidence, bestCost, "far", near)
    }

    private fun reject(reason: String, distance: Float): Result =
        Result(false, 0f, distance, reason, false)
}

/**
 * Streams PCM frames into the segmenter and verifies each finished utterance.
 *
 * Call [feed] from one capture thread. The callbacks are invoked on that same
 * thread; the service posts them to its main-thread handler before touching
 * notifications or UI.
 */
class OfflineWakeEngine(
    profile: WakeProfile,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        fun onDetected(
            confidence: Float,
            distance: Float,
            frames: Array<FloatArray>,
            durationMs: Int
        )

        fun onRejected(
            reason: String,
            nearMiss: Boolean,
            distance: Float,
            frames: Array<FloatArray>,
            durationMs: Int
        )
    }

    private val extractor = MfccExtractor()
    private val matcher = WakeMatcher(profile)
    private val segmenter = WakeSegmenter(
        listener = object : WakeSegmenter.Listener {
            override fun onUtterance(pcm: ShortArray, durationMs: Int) {
                val frames = extractor.extract(pcm)
                if (frames.size < 5) return
                val result = matcher.evaluate(frames, durationMs)
                if (result.accepted) {
                    callbacks.onDetected(
                        result.confidence,
                        result.distance,
                        frames,
                        durationMs
                    )
                } else {
                    callbacks.onRejected(
                        result.reason,
                        result.nearMiss,
                        result.distance,
                        frames,
                        durationMs
                    )
                }
            }
        }
    )

    fun feed(pcm: ShortArray, length: Int) {
        segmenter.push(pcm, length)
    }

    fun reset() {
        segmenter.reset()
    }
}
