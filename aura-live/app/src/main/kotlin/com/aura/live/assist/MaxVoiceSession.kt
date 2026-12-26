package com.aura.live.assist

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionSession
import com.aura.live.MainActivity
import com.aura.live.data.Logs

/**
 * A minimal assistant session. Android shows this when the user uses the
 * assistant gesture; we open MAX and close the session immediately so the user
 * gets the familiar voice screen instead of an empty system overlay.
 */
class MaxVoiceSession(context: Context) : VoiceInteractionSession(context) {

    companion object {
        const val EXTRA_ASSIST = "com.aura.live.extra.ASSIST"
        const val EXTRA_FROM_KEYGUARD = "com.aura.live.extra.FROM_KEYGUARD"
    }

    override fun onCreate() {
        super.onCreate()
        Logs.add("assist", "session created")
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val fromKeyguard = args?.getBoolean(EXTRA_FROM_KEYGUARD, false) == true
        Logs.add("assist", "session shown flags=$showFlags keyguard=$fromKeyguard")
        openMax(fromKeyguard)
    }

    private fun openMax(fromKeyguard: Boolean) {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            putExtra(EXTRA_ASSIST, true)
            putExtra(EXTRA_FROM_KEYGUARD, fromKeyguard)
        }

        val started = runCatching { startVoiceActivity(intent) }.isSuccess
        if (!started) {
            runCatching { context.startActivity(intent) }.onFailure {
                Logs.add("assist", "could not open MAX: ${it.javaClass.simpleName}")
            }
        }
        Handler(Looper.getMainLooper()).postDelayed({
            runCatching { finish() }
        }, 300L)
    }
}
