package com.aura.live.live

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.aura.live.MainActivity
import com.aura.live.R
import com.aura.live.data.Logs
import com.aura.live.wake.WakeManager

/**
 * Foreground anchor for a live MAX session.
 *
 * It owns two things Android needs while MAX is in the background:
 *  - the `microphone` foreground-service type, which is what lets the session
 *    keep recording after the activity is gone, and
 *  - the ongoing notification with an End action.
 *
 * The [LiveSession] itself lives in [SessionHost], in the application scope, so
 * destroying [MainActivity] no longer destroys the conversation. This service
 * keeps the whole process alive and is the visible consent surface.
 */
class MaxSessionService : Service() {

    companion object {
        const val ACTION_START = "com.aura.live.session.START"
        const val ACTION_END_SESSION = "com.aura.live.session.END_SESSION"
        const val ACTION_STOP = "com.aura.live.session.STOP"
        const val EXTRA_TOKEN = "com.aura.live.session.TOKEN"

        private const val CHANNEL = "max_live_session"
        private const val NOTIFICATION_ID = 2301
        private const val PENDING_END = 231
        private const val PENDING_OPEN = 232
    }

    private var foreground = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var anchorToken = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.hasExtra(EXTRA_TOKEN) == true) {
            anchorToken = intent.getIntExtra(EXTRA_TOKEN, 0)
        }
        when (intent?.action) {
            ACTION_END_SESSION, ACTION_STOP -> {
                Logs.add("session", "session end requested from notification")
                SessionHost.stop(EndReason.USER)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        if (!foreground) {
            val started = runCatching { startInForeground() }.isSuccess
            if (!started) {
                Logs.add("session", "session foreground service refused")
                SessionHost.onAnchorLost(anchorToken)
                stopSelf()
                return START_NOT_STICKY
            }
            foreground = true
            acquireWakeLockIfEnabled()
            Logs.add("session", "session foreground service started")
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the task away is an explicit "stop". Never leave a hidden
        // microphone behind. Home and screen-off do not remove the task.
        Logs.add("session", "task removed; ending session")
        SessionHost.stop(EndReason.USER)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        foreground = false
        releaseWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        Logs.add("session", "session foreground service stopped")
        // If the anchor dies while a session is still active, the session
        // cannot legally keep the microphone. End it instead of leaking audio.
        SessionHost.onAnchorLost(anchorToken)
        super.onDestroy()
    }

    private fun startInForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun acquireWakeLockIfEnabled() {
        if (!WakeManager.settings(this).cpuWakeLock) return
        val manager = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = runCatching {
            manager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "MAX:voice-session"
            ).apply {
                setReferenceCounted(false)
                acquire(60 * 60 * 1000L)
            }
        }.getOrNull()
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        wakeLock = null
        if (lock.isHeld) runCatching { lock.release() }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            PENDING_OPEN,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // The service handles End itself, so it still works when the activity
        // has been destroyed and no receiver is registered.
        val end = PendingIntent.getService(
            this,
            PENDING_END,
            Intent(this, MaxSessionService::class.java).setAction(ACTION_END_SESSION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(R.string.session_service_title))
            .setContentText(getString(R.string.session_service_text))
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(0, getString(R.string.session_service_end), end)
            .apply {
                if (Build.VERSION.SDK_INT >= 31) {
                    setForegroundServiceBehavior(
                        Notification.FOREGROUND_SERVICE_IMMEDIATE
                    )
                }
            }
            .build()
    }

    private fun createChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                getString(R.string.session_service_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.session_service_channel_desc)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
        )
    }
}

/**
 * Process-wide control for the live-session foreground anchor. Starting it is
 * always requested from the visible activity, which is what Android requires
 * for a microphone foreground service.
 */
object SessionForeground {

    fun start(context: Context, token: Int) {
        val intent = Intent(context, MaxSessionService::class.java)
            .setAction(MaxSessionService.ACTION_START)
            .putExtra(MaxSessionService.EXTRA_TOKEN, token)
        runCatching {
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }.onFailure {
            Logs.add("session", "session foreground start failed")
        }
    }

    fun stop(context: Context) {
        runCatching {
            context.stopService(Intent(context, MaxSessionService::class.java))
        }
    }
}
