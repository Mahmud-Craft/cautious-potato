package com.aura.live.wake.offline

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.aura.live.data.Logs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Opens the single 16 kHz mono capture stream used by both the wake service
 * and the enrollment recorder. Keeping the format identical means a voice
 * sample and a live utterance go through exactly the same feature pipeline.
 *
 * Microphone sources differ between vendors. `VOICE_RECOGNITION` is the best
 * choice when the device exposes it, but some OEM builds (vivo/OriginOS,
 * MIUI, OneUI) initialise it but never deliver audio, or refuse it while
 * another app is releasing the microphone. [openStarted] therefore walks a
 * small list of sources, starts each one, and keeps the first that actually
 * reports RECORDSTATE_RECORDING. That single change fixes the case where both
 * enrollment and the wake listener saw a silent or missing stream.
 */
object WakeAudio {

    const val SAMPLE_RATE = 16_000
    const val FRAME_SAMPLES = 320 // 20 ms

    /**
     * Ordered from best to most compatible. VOICE_RECOGNITION disables most
     * vendor processing; MIC is the plain capture path; VOICE_COMMUNICATION is
     * the path the live session already uses successfully on these phones.
     */
    private val SOURCES = intArrayOf(
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        MediaRecorder.AudioSource.MIC,
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        MediaRecorder.AudioSource.DEFAULT
    )

    /** Builds an initialized recorder without starting it. */
    fun open(): AudioRecord? {
        for (source in SOURCES) {
            val recorder = build(source) ?: continue
            return recorder
        }
        return null
    }

    /**
     * Opens and starts a recorder, trying every known source. Returns only a
     * recorder that is genuinely recording, so callers never sit in a read
     * loop on a stream the vendor silently muted.
     */
    fun openStarted(): AudioRecord? {
        for (source in SOURCES) {
            val recorder = build(source) ?: continue
            val started = runCatching { recorder.startRecording() }.isSuccess &&
                recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING
            if (started) {
                Logs.add("wake", "microphone opened (${name(source)})")
                return recorder
            }
            Logs.add("wake", "microphone source ${name(source)} did not start")
            runCatching { recorder.release() }
        }
        Logs.add("wake", "no microphone source could start")
        return null
    }

    private fun build(source: Int): AudioRecord? {
        val minimum = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minimum <= 0) return null
        // A little headroom stops the capture thread from missing reads on a
        // busy device without keeping the microphone awake any longer.
        val bufferSize = max(minimum * 2, FRAME_SAMPLES * 16)
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val recorder = runCatching {
            AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .build()
        }.getOrNull() ?: runCatching {
            // The deprecated constructor is what AudioInput already uses on
            // these devices; keep it as a fallback for vendor HALs that
            // reject the Builder path.
            @Suppress("DEPRECATION")
            AudioRecord(
                source,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        }.getOrNull() ?: return null

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            return null
        }
        return recorder
    }

    private fun name(source: Int): String = when (source) {
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        MediaRecorder.AudioSource.MIC -> "MIC"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        MediaRecorder.AudioSource.DEFAULT -> "DEFAULT"
        else -> source.toString()
    }
}

/**
 * Re-chunks arbitrary AudioRecord reads into exact [FRAME_SAMPLES] frames.
 *
 * `AudioRecord.read()` is allowed to return fewer samples than requested (a
 * short read happens after an interruption, a vendor HAL, or a stream that is
 * stopping). The segmenter needs whole 20 ms frames, so without this assembler
 * a short read silently threw the samples away and neither enrollment nor the
 * wake listener ever saw the phrase.
 */
class FrameAssembler(private val frameSamples: Int = WakeAudio.FRAME_SAMPLES) {

    private val frame = ShortArray(frameSamples)
    private var filled = 0

    fun push(pcm: ShortArray, length: Int, onFrame: (ShortArray, Int) -> Unit) {
        if (length <= 0) return
        var offset = 0
        while (offset < length) {
            val take = minOf(frameSamples - filled, length - offset)
            System.arraycopy(pcm, offset, frame, filled, take)
            filled += take
            offset += take
            if (filled == frameSamples) {
                onFrame(frame, frameSamples)
                filled = 0
            }
        }
    }

    fun reset() {
        filled = 0
    }

    /** RMS of a raw PCM16 read, used for the enrollment level meter. */
    companion object {
        fun rms(pcm: ShortArray, length: Int): Float {
            if (length <= 0) return 0f
            var sum = 0.0
            var index = 0
            while (index < length) {
                val value = pcm[index] / 32768f
                sum += value * value
                index++
            }
            return sqrt(sum / length).toFloat()
        }
    }
}
