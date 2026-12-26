package com.aura.live.wake.offline

import android.content.Context
import android.media.AudioRecord
import android.os.SystemClock
import com.aura.live.data.Logs
import kotlin.math.max
import kotlin.math.sqrt

/** One utterance captured during enrollment, reduced to features. */
data class EnrollmentSample(
    val frames: Array<FloatArray>,
    val durationMs: Int
)

/**
 * Calibration from a handful of the user's own utterances.
 *
 * The three samples give us the natural spread of this speaker saying the
 * phrase. Thresholds sit just beyond that spread, so a slightly different
 * delivery still matches while unrelated speech does not. No pretrained model,
 * account, or network request is involved.
 */
object WakeEnrollment {

    const val SAMPLE_COUNT = 3
    const val MIN_SAMPLES = 2

    fun calibrate(samples: List<EnrollmentSample>): WakeCalibration {
        require(samples.isNotEmpty()) { "no samples" }

        val normalised = samples.map { WakeFeatures.normalise(it.frames) }
        val strict = normalised.map { WakeFeatures.deltas(it) }
        val coarse = normalised.map { WakeFeatures.coarse(it) }
        var maxStrict = 0f
        var maxCoarse = 0f
        for (i in strict.indices) {
            for (j in i + 1 until strict.size) {
                Dtw.fullMatch(strict[i], strict[j])?.let {
                    if (it.cost > maxStrict) maxStrict = it.cost
                }
                Dtw.fullMatch(coarse[i], coarse[j])?.let {
                    if (it.cost > maxCoarse) maxCoarse = it.cost
                }
            }
        }

        // The three samples are recorded close to the phone. At a distance the
        // same phrase is quieter and its quiet parts sit closer to the noise
        // floor, which raises the DTW cost even though the shape is unchanged.
        // A wider margin (2.3x the worst within-speaker pair) accepts that
        // natural spread while unrelated speech still sits several times
        // further away. The absolute term keeps a very consistent speaker from
        // ending up with a threshold that is too tight to be useful.
        val strictAccept = (maxStrict * 2.30f + 0.18f).coerceIn(0.55f, 4.5f)
        val gateAccept = max(maxCoarse * 2.30f + 0.25f, strictAccept * 1.10f)
            .coerceIn(0.80f, 7.0f)

        val durations = samples.map { it.durationMs }
        val shortest = durations.minOrNull() ?: 500
        val longest = durations.maxOrNull() ?: 900
        val minDuration = (shortest * 0.72f).toInt().coerceAtLeast(220)
        // A wake phrase is short. Cap the window so one noisy sample cannot
        // turn the detector into a sentence matcher.
        val maxDuration = (longest * 1.35f).toInt()
            .coerceAtLeast(minDuration + 260)
            .coerceAtMost(1_800)

        return WakeCalibration(
            strictAccept = strictAccept,
            gateAccept = gateAccept,
            negativeAccept = strictAccept * 0.82f,
            minDurationMs = minDuration,
            maxDurationMs = maxDuration
        )
    }

    fun templates(samples: List<EnrollmentSample>): List<WakeTemplate> {
        val now = System.currentTimeMillis()
        return samples.take(TemplateStore.MAX_POSITIVES).mapIndexed { index, sample ->
            WakeTemplate(
                id = "voice_${now.toString(36)}_$index",
                negative = false,
                frames = sample.frames,
                durationMs = sample.durationMs,
                createdAt = now
            )
        }
    }
}

/**
 * Records the enrollment utterances with the same VAD and MFCC pipeline the
 * detector uses.
 *
 * Every read is non-blocking, so a vendor microphone that stops delivering
 * samples can never hang the dialog forever: the loop keeps checking a
 * deadline and reports a specific error instead. Short reads are reassembled
 * into exact 20 ms frames so no part of the phrase is lost. The optional
 * [onLevel] callback feeds a small meter in Settings, which makes a silent
 * microphone visible instead of a mystery.
 */
class WakeEnrollmentSession(
    context: Context,
    private val targetCount: Int = WakeEnrollment.SAMPLE_COUNT,
    private val onProgress: (collected: Int, target: Int) -> Unit,
    private val onLevel: (level: Float) -> Unit = {},
    private val onFinished: (samples: List<EnrollmentSample>) -> Unit,
    private val onError: (code: String) -> Unit
) {

    private val samples = ArrayList<EnrollmentSample>(targetCount)
    private val extractor = MfccExtractor()

    @Volatile
    private var cancelled = false

    @Volatile
    private var recorder: AudioRecord? = null

    private var thread: Thread? = null

    @Volatile
    private var reported = false

    fun start() {
        if (thread != null) return
        thread = Thread({ run() }, "max-wake-enroll").apply {
            priority = Thread.NORM_PRIORITY
            start()
        }
    }

    fun cancel() {
        cancelled = true
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
    }

    private fun fail(code: String) {
        if (cancelled || reported) return
        reported = true
        Logs.add("wake", "enrollment failed: $code")
        onError(code)
    }

    private fun run() {
        // The wake service releases AudioRecord just before enrollment. Some
        // devices need a moment before a new stream can open, and a vendor HAL
        // can keep the old source busy for a second or two. Retry for ~3 s
        // instead of failing on the first three quick attempts.
        var record: AudioRecord? = null
        var attempt = 0
        while (record == null && attempt < 12 && !cancelled) {
            if (attempt > 0) {
                try {
                    Thread.sleep(250L)
                } catch (_: InterruptedException) {
                    break
                }
            }
            attempt++
            record = WakeAudio.openStarted()
        }
        if (record == null) {
            fail("mic")
            return
        }
        val capture = record
        recorder = capture
        val buffer = ShortArray(WakeAudio.FRAME_SAMPLES)
        val assembler = FrameAssembler()
        val segmenter = WakeSegmenter(
            sampleRate = WakeAudio.SAMPLE_RATE,
            frameSamples = buffer.size,
            listener = object : WakeSegmenter.Listener {
                override fun onUtterance(pcm: ShortArray, durationMs: Int) {
                    if (cancelled) return
                    // Enrollment wants one short phrase, not a cough or a
                    // whole sentence that happens to contain the word. The
                    // VAD already trims trailing silence, so this is generous.
                    if (durationMs < 220 || durationMs > 2_000) return
                    val frames = extractor.extract(pcm)
                    if (frames.size < 6) return
                    synchronized(samples) {
                        samples.add(EnrollmentSample(frames, durationMs))
                        onProgress(samples.size, targetCount)
                    }
                    Logs.add("wake", "enrollment sample ${samples.size} captured")
                }
            }
        )
        val started = SystemClock.elapsedRealtime()
        var lastSampleAt = started
        var lastDataAt = started
        var lastCount = 0
        var level = 0f
        var lastLevelAt = 0L
        try {
            while (!cancelled) {
                val read = try {
                    capture.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                } catch (_: Throwable) {
                    AudioRecord.ERROR_INVALID_OPERATION
                }
                if (read < 0) {
                    fail("mic")
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (read > 0) {
                    lastDataAt = now
                    assembler.push(buffer, read) { frame, length ->
                        segmenter.push(frame, length)
                    }
                    val instant = FrameAssembler.rms(buffer, read)
                    level = level * 0.65f + instant * 0.35f
                    if (now - lastLevelAt >= 100L) {
                        lastLevelAt = now
                        // Square-root scale so a quiet room and a loud phrase
                        // both move the meter. 0.15 RMS is full scale.
                        onLevel(sqrt((level / 0.15f).coerceIn(0f, 1f)))
                    }
                } else {
                    // No samples yet. Sleep briefly instead of spinning; the
                    // deadline checks below still run.
                    try {
                        Thread.sleep(8L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }

                val count = synchronized(samples) { samples.size }
                if (count >= targetCount) break
                // Only a *new* sample resets the "waiting for speech" timer.
                // Resetting it on every read made the dialog wait the full
                // 45 s after the first sample even when the user had stopped.
                if (count > lastCount) {
                    lastCount = count
                    lastSampleAt = now
                }
                if (now - lastSampleAt > 15_000L) {
                    fail("silence")
                    return
                }
                if (now - lastDataAt > 5_000L) {
                    fail("mic")
                    return
                }
                if (now - started > 40_000L) {
                    fail("silence")
                    return
                }
            }
            if (cancelled) return
            val result = synchronized(samples) { ArrayList(samples) }
            if (result.size < WakeEnrollment.MIN_SAMPLES) {
                fail("silence")
            } else if (!reported) {
                reported = true
                onLevel(0f)
                Logs.add("wake", "enrollment finished with ${result.size} samples")
                onFinished(result)
            }
        } catch (_: Throwable) {
            fail("mic")
        } finally {
            onLevel(0f)
            synchronized(this) {
                if (recorder === capture) recorder = null
            }
            runCatching { capture.stop() }
            runCatching { capture.release() }
        }
    }
}
