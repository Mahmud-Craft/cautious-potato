package com.aura.live.live

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import android.os.SystemClock
import com.aura.live.data.Logs
import java.util.concurrent.LinkedBlockingQueue
import kotlin.math.min
import kotlin.math.sqrt

/**
 * AudioIO.kt owns both directions.
 *
 * Input is 16 kHz mono PCM16 from VOICE_COMMUNICATION, with platform echo
 * cancellation and noise suppression. The microphone stays half-duplex with
 * the assistant: while [AudioOutput] has audio queued, is writing it, or is
 * still draining it through the speaker (plus a short room-reverb tail),
 * every captured frame is replaced with silence before it reaches Gemini.
 *
 * That is deliberately stronger than a level threshold. The Live API
 * generates audio faster than real time, so a server-side arrival timestamp
 * can expire while seconds of speech are still in the local playback queue;
 * speaker bleed then crossed the old RMS gate and made Gemini interrupt
 * itself. [AudioOutput.isAudible] follows the actual queue and AudioTrack
 * playback head instead, so no echoed audio is sent at all.
 *
 * Output is 24 kHz mono PCM16 played as USAGE_VOICE_COMMUNICATION speech.
 * The session keeps the phone in MODE_IN_COMMUNICATION and routes to the
 * built-in loudspeaker while MAX is live.
 */
class AudioInput(
    private val onChunk: (ByteArray) -> Unit,
    private val onLevel: (Float) -> Unit,
    private val isAssistantAudible: () -> Boolean = { false },
    private val onVoiceSent: () -> Unit = {}
) {

    @Volatile
    private var running = false

    @Volatile
    private var muted = false

    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        val minBuffer = AudioRecord.getMinBufferSize(
            LiveProtocol.INPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return false

        val bufferSize = maxOf(minBuffer * 2, 6400)
        val preferred = createRecorder(MediaRecorder.AudioSource.VOICE_COMMUNICATION, bufferSize)
        val recorder = preferred
            ?: createRecorder(MediaRecorder.AudioSource.MIC, bufferSize)
            ?: return false
        if (preferred == null) Logs.add("audio", "mic fallback to MIC source")

        record = recorder
        running = true
        runCatching { recorder.startRecording() }
            .onFailure {
                running = false
                recorder.release()
                record = null
                return false
            }

        enableDsp(recorder)

        thread = Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val buffer = ByteArray(READ_CHUNK_BYTES)
            val recorder = recorder
            var smooth = 0f
            while (running) {
                val read = runCatching { recorder.read(buffer, 0, buffer.size) }
                    .getOrDefault(-1)
                if (read <= 0) {
                    if (read == AudioRecord.ERROR_DEAD_OBJECT) break
                    continue
                }

                var sum = 0.0
                var index = 0
                while (index + 1 < read) {
                    val sample = ((buffer[index + 1].toInt() shl 8) or
                        (buffer[index].toInt() and 0xFF)).toShort().toInt()
                    sum += (sample * sample).toDouble()
                    index += 2
                }
                val rms = sqrt(sum / (read / 2).coerceAtLeast(1)).toFloat() / 32768f
                val gated = muted || isAssistantAudible()

                if (gated) {
                    // Do not let speaker bleed (or its residual echo) reach the
                    // server, and do not flash the orb as if the user spoke.
                    smooth = 0f
                    onLevel(0f)
                    onChunk(ByteArray(read))
                } else {
                    smooth = smooth * 0.72f + rms * 0.28f
                    onLevel(min(1f, smooth * 4.5f))
                    if (rms >= VOICE_SENT_RMS) onVoiceSent()
                    onChunk(buffer.copyOf(read))
                }
            }
            onLevel(0f)
        }.apply {
            name = "max-mic"
            isDaemon = true
            start()
        }
        return true
    }

    fun setMuted(value: Boolean) {
        muted = value
    }

    fun stop() {
        running = false
        val recorder = record
        record = null
        thread?.interrupt()
        thread = null
        releaseDsp()
        if (recorder != null) {
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
        }
        onLevel(0f)
    }

    private fun createRecorder(source: Int, bufferSize: Int): AudioRecord? {
        val recorder = runCatching {
            AudioRecord(
                source,
                LiveProtocol.INPUT_SAMPLE_RATE,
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

    private fun enableDsp(recorder: AudioRecord) {
        if (AcousticEchoCanceler.isAvailable()) {
            echoCanceler = runCatching {
                AcousticEchoCanceler.create(recorder.audioSessionId)
                    ?.apply { enabled = true }
            }.getOrNull()
        }
        if (NoiseSuppressor.isAvailable()) {
            noiseSuppressor = runCatching {
                NoiseSuppressor.create(recorder.audioSessionId)
                    ?.apply { enabled = true }
            }.getOrNull()
        }
    }

    private fun releaseDsp() {
        runCatching { echoCanceler?.enabled = false }
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { noiseSuppressor?.enabled = false }
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
    }

    companion object {
        /** 100 ms of 16 kHz mono PCM16, matching the documented chunk size. */
        private const val READ_CHUNK_BYTES = 3200

        /** Input above this RMS counts as user voice rather than room noise. */
        private const val VOICE_SENT_RMS = 0.02f
    }
}

class AudioOutput(private val onLevel: (Float) -> Unit) {

    private val queue = LinkedBlockingQueue<ByteArray>()

    @Volatile
    private var running = false

    private var track: AudioTrack? = null
    private var thread: Thread? = null

    // Echo-gate state. All guarded by the AudioOutput monitor.
    private var queuedChunks = 0
    private var writing = false
    private var writeGeneration = 0
    private var framesWritten = 0L
    private var baseHead = 0L
    private var bufferMs = 200L
    private var lastPendingAt = 0L
    private var lastWriteDoneAt = 0L
    private var holdUntil = 0L

    @Synchronized
    fun start(): Boolean {
        if (running) return true
        val minBuffer = AudioTrack.getMinBufferSize(
            LiveProtocol.OUTPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return false

        val bufferBytes = maxOf(minBuffer * 2, 9600)
        val audioTrack = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(LiveProtocol.OUTPUT_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return false

        if (audioTrack.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { audioTrack.release() }
            return false
        }

        queuedChunks = 0
        writing = false
        writeGeneration++
        framesWritten = 0L
        bufferMs = (bufferBytes / 2L) * 1000L / LiveProtocol.OUTPUT_SAMPLE_RATE
        lastPendingAt = 0L
        lastWriteDoneAt = 0L
        holdUntil = 0L
        track = audioTrack
        running = true
        runCatching { audioTrack.play() }
        baseHead = runCatching {
            audioTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        }.getOrDefault(0L)

        thread = Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            while (running) {
                val chunk = try {
                    queue.take()
                } catch (interrupted: InterruptedException) {
                    break
                }
                val output = track ?: break
                val token = beginWrite()
                if (token < 0) break
                val written = runCatching { output.write(chunk, 0, chunk.size) }
                    .getOrDefault(-1)
                val accepted = endWrite(token, if (written > 0) written / 2L else 0L)
                if (accepted && written > 0) {
                    onLevel(levelOf(chunk, written))
                }
            }
            onLevel(0f)
        }.apply {
            name = "max-audio-out"
            isDaemon = true
            start()
        }
        return true
    }

    @Synchronized
    fun enqueue(pcm: ByteArray) {
        if (!running || pcm.isEmpty()) return
        queuedChunks++
        queue.offer(pcm)
    }

    /**
     * True while assistant audio is queued, being written, or still audible
     * from the speaker, plus a short tail for room echo and effect latency.
     */
    @Synchronized
    fun isAudible(now: Long = SystemClock.elapsedRealtime()): Boolean {
        if (!running) return false
        if (writing || queuedChunks > 0) {
            lastPendingAt = now
            return true
        }
        if (now < holdUntil) return true
        val output = track
        if (output != null && lastWriteDoneAt > 0L &&
            now - lastWriteDoneAt <= bufferMs + PLAYBACK_HEAD_TIMEOUT_MS
        ) {
            val head = runCatching { output.playbackHeadPosition }
                .getOrDefault(0).toLong() and 0xFFFFFFFFL
            var played = head - baseHead
            if (played < 0L) played += 1L shl 32
            if (framesWritten - played > 0L) {
                lastPendingAt = now
                return true
            }
        }
        if (lastPendingAt > 0L && now - lastPendingAt < ECHO_TAIL_MS) return true
        return false
    }

    @Synchronized
    private fun beginWrite(): Int {
        if (!running) return -1
        writing = true
        if (queuedChunks > 0) queuedChunks--
        lastPendingAt = SystemClock.elapsedRealtime()
        return writeGeneration
    }

    @Synchronized
    private fun endWrite(token: Int, frames: Long): Boolean {
        if (token != writeGeneration) return false
        writing = false
        if (frames > 0L) framesWritten += frames
        lastWriteDoneAt = SystemClock.elapsedRealtime()
        return true
    }

    private fun levelOf(chunk: ByteArray, length: Int): Float {
        var sum = 0.0
        var index = 0
        val end = min(length, chunk.size)
        while (index + 1 < end) {
            val sample = ((chunk[index + 1].toInt() shl 8) or
                (chunk[index].toInt() and 0xFF)).toShort().toInt()
            sum += (sample * sample).toDouble()
            index += 2
        }
        val rms = sqrt(sum / (end / 2).coerceAtLeast(1)).toDouble().toFloat() / 32768f
        return min(1f, rms * 5f)
    }

    @Synchronized
    fun interrupt() {
        queue.clear()
        queuedChunks = 0
        writing = false
        writeGeneration++
        framesWritten = 0L
        lastPendingAt = 0L
        lastWriteDoneAt = 0L
        holdUntil = SystemClock.elapsedRealtime() + INTERRUPT_TAIL_MS
        val audioTrack = track
        if (audioTrack != null) {
            runCatching { audioTrack.pause() }
            runCatching { audioTrack.flush() }
            baseHead = runCatching {
                audioTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            }.getOrDefault(0L)
            if (running) runCatching { audioTrack.play() }
        }
        onLevel(0f)
    }

    @Synchronized
    fun stop() {
        running = false
        queue.clear()
        queuedChunks = 0
        writing = false
        writeGeneration++
        framesWritten = 0L
        lastPendingAt = 0L
        lastWriteDoneAt = 0L
        holdUntil = 0L
        thread?.interrupt()
        thread = null
        val audioTrack = track
        track = null
        if (audioTrack != null) {
            runCatching { audioTrack.pause() }
            runCatching { audioTrack.flush() }
            runCatching { audioTrack.stop() }
            runCatching { audioTrack.release() }
        }
        onLevel(0f)
    }

    private companion object {
        /** Room reverb / AEC tail after the playback head catches up. */
        const val ECHO_TAIL_MS = 280L

        /** Keep gating briefly after an explicit flush. */
        const val INTERRUPT_TAIL_MS = 220L

        /** How long the playback head may lag after the last write. */
        const val PLAYBACK_HEAD_TIMEOUT_MS = 150L
    }
}

/** Session-wide audio routing helpers. */
object AudioIO {

    fun enterCallMode(manager: AudioManager?) {
        if (manager == null) return
        runCatching { manager.mode = AudioManager.MODE_IN_COMMUNICATION }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val speaker = manager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                if (speaker != null) manager.setCommunicationDevice(speaker)
            } else {
                @Suppress("DEPRECATION")
                manager.isSpeakerphoneOn = true
            }
        }
    }

    fun exitCallMode(manager: AudioManager?) {
        if (manager == null) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                manager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                manager.isSpeakerphoneOn = false
            }
        }
        runCatching { manager.mode = AudioManager.MODE_NORMAL }
    }
}
