package com.aura.live.assist

import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import com.aura.live.data.Logs

/**
 * MAX as an Android digital assistant.
 *
 * This is the only public, non-root way for a third-party app to take part in
 * the system assistant experience: the user selects MAX in the assistant role,
 * and Android then routes the assistant gesture, the long-press home action and
 * headset assistant keys to this service.
 *
 * It is not a hotword engine. Android 12 moved AlwaysOnHotwordDetector and
 * HotwordDetectionService behind @SystemApi, so a sideloaded app cannot listen
 * for "MAX" while the screen is off. When the service is launched, it opens the
 * normal MAX screen and starts a live session if the key and microphone are
 * ready.
 */
class MaxVoiceInteractionService : VoiceInteractionService() {

    override fun onReady() {
        super.onReady()
        Logs.add("assist", "voice interaction service ready")
    }

    override fun onLaunchVoiceAssistFromKeyguard() {
        super.onLaunchVoiceAssistFromKeyguard()
        Logs.add("assist", "assistant launched from keyguard")
        val args = Bundle().apply {
            putBoolean(MaxVoiceSession.EXTRA_FROM_KEYGUARD, true)
        }
        runCatching {
            showSession(args, VoiceInteractionSession.SHOW_WITH_ASSIST)
        }.onFailure {
            Logs.add("assist", "keyguard session failed: ${it.javaClass.simpleName}")
        }
    }

    override fun onShutdown() {
        Logs.add("assist", "voice interaction service shutdown")
        super.onShutdown()
    }
}
