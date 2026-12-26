package com.aura.live.wake

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.aura.live.adb.WirelessAdb
import com.aura.live.data.Logs
import com.aura.live.keep.MaxGuardService

/**
 * Restores the user's wake alarm after a reboot, app update, or clock change.
 * It only restores an alarm the user already enabled.
 */
class WakeBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                WakeManager.restoreAfterBoot(context)
                WirelessAdb.onBoot(context)
                MaxGuardService.ensureRunning(context)
                // Android 15+ refuses a microphone foreground service from
                // BOOT_COMPLETED, so MAX asks the user to resume it instead
                // of pretending the wake word survived the reboot.
                WakeWordController.notifyAfterBoot(context)
                Logs.add("wake", "boot/update received")
            }

            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> {
                WakeManager.rescheduleIfEnabled(context)
                Logs.add("wake", "clock changed, alarm rescheduled")
            }
        }
    }
}
