package com.aura.live.assist

import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import com.aura.live.data.Logs

/**
 * Creates the short-lived session that Android asks for when the assistant
 * gesture fires. MAX does not keep a floating panel: the session immediately
 * hands control to MainActivity and finishes.
 */
class MaxVoiceSessionService : VoiceInteractionSessionService() {

    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        Logs.add("assist", "new assistant session")
        return MaxVoiceSession(this)
    }
}
