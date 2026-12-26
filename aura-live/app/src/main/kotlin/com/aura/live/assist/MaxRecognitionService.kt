package com.aura.live.assist

import android.content.Intent
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import com.aura.live.data.Logs

/**
 * Android requires every VoiceInteractionService metadata to name a
 * recognitionService, even on Android 12+ where the platform no longer uses
 * it. MAX does its own audio through Gemini Live, so this service exists only
 * to satisfy that contract and never returns fake words.
 */
class MaxRecognitionService : RecognitionService() {

    override fun onStartListening(intent: Intent, listener: Callback) {
        Logs.add("assist", "recognition requested; MAX uses its own live audio")
        runCatching { listener.error(SpeechRecognizer.ERROR_CLIENT) }
    }

    override fun onStopListening(listener: Callback) {
        runCatching { listener.error(SpeechRecognizer.ERROR_CLIENT) }
    }

    override fun onCancel(listener: Callback) {
        runCatching { listener.error(SpeechRecognizer.ERROR_CLIENT) }
    }
}
