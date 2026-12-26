package com.aura.live.wake

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Receives only MAX's own wake alarms. It is not exported, so another app
 * cannot trigger a wake notification through this receiver.
 */
class WakeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            WakeManager.ACTION_DAILY,
            WakeManager.ACTION_TEST -> {
                WakeManager.handleAlarm(context, intent.action)
            }
        }
    }
}
