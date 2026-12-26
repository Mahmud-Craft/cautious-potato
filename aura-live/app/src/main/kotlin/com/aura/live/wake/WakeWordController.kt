package com.aura.live.wake

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.aura.live.MainActivity
import com.aura.live.R
import com.aura.live.data.Logs

/**
 * Owns the process-wide state of the offline wake word.
 *
 * The microphone belongs to exactly one owner at a time: a Gemini Live
 * session, the enrollment recorder, or the wake service. This object makes
 * that hand-off explicit so the AudioRecord instances never fight.
 */
object WakeWordController {

    const val EXTRA_WAKE_WORD = "com.aura.live.extra.WAKE_WORD"

    const val ACTION_START = "com.aura.live.wake.START"
    const val ACTION_STOP = "com.aura.live.wake.STOP"

    private const val CHANNEL_ALERT = "max_wake_word_alert"
    private const val ALERT_ID = 2202

    @Volatile
    private var instance: MaxWakeWordService? = null

    @Volatile
    var sessionActive: Boolean = false
        private set

    @Volatile
    var pausedForSession: Boolean = false
        private set

    /** True while Settings is recording voice samples. */
    @Volatile
    var enrollmentActive: Boolean = false
        private set

    /** True only while the engine actually owns AudioRecord. */
    @Volatile
    var listeningNow: Boolean = false
        private set

    /**
     * True while the full matcher is running instead of the clap gate. In the
     * default clap mode this is true for a few seconds after the user claps.
     */
    @Volatile
    var armedNow: Boolean = false
        private set

    fun canRun(context: Context): Boolean =
        WakeWordStore.enabled(context) && WakeWordStore.hasVoice(context)

    fun isRunning(): Boolean = instance != null

    /**
     * Starts the foreground service. Returns false when the user has not
     * recorded a voice sample or Android refused a background start. The UI
     * must show that refusal honestly instead of pretending the wake word is
     * listening.
     */
    fun start(context: Context): Boolean {
        // A live session owns the microphone. The setting can stay on; the
        // service is started when that owner finishes.
        if (sessionActive) return true
        // A paused flag without a live session is stale: a session ended
        // without delivering its onEnded callback (process/activity edge
        // cases). Heal it instead of silently refusing to listen forever.
        if (pausedForSession) {
            pausedForSession = false
            Logs.add("wake", "cleared a stale session pause")
        }
        if (enrollmentActive) return true
        if (!canRun(context)) return false
        val intent = Intent(context, MaxWakeWordService::class.java)
            .setAction(ACTION_START)
        return runCatching {
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            true
        }.getOrElse {
            Logs.add("wake", "wake word service start refused")
            false
        }
    }

    fun stop(context: Context) {
        runCatching { context.stopService(Intent(context, MaxWakeWordService::class.java)) }
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        WakeWordStore.setEnabled(context, enabled)
        if (enabled) {
            start(context)
        } else {
            pausedForSession = false
            enrollmentActive = false
            stop(context)
        }
    }

    /**
     * The wake service must release AudioRecord before Gemini starts. Called
     * from the foreground activity, so the direct in-process stop is immediate
     * and cannot race with the session's own AudioRecord.
     */
    fun pauseForSession(context: Context) {
        sessionActive = true
        pausedForSession = true
        enrollmentActive = false
        WakeWordStore.resolvePending(context, accepted = true)
        instance?.pauseListening()
    }

    /**
     * Gives the microphone back to the wake service after a session. If the
     * service was killed while paused, start() brings it back from the
     * foreground activity.
     */
    fun resumeAfterSession(context: Context) {
        val hadSession = sessionActive
        sessionActive = false
        pausedForSession = false
        if (hadSession) instance?.confirmSession()
        if (enrollmentActive) return
        if (!WakeWordStore.enabled(context)) return
        val running = instance
        if (running != null) {
            running.restartListening()
        } else {
            start(context)
        }
    }

    /**
     * The activity is being destroyed. The wake service is independent and
     * should keep listening if the user enabled it, so this never stops it.
     */
    fun abandonSession(context: Context) {
        val hadSession = sessionActive
        sessionActive = false
        pausedForSession = false
        if (hadSession) instance?.confirmSession()
        if (enrollmentActive || !WakeWordStore.enabled(context)) return
        val running = instance
        if (running != null) {
            running.restartListening()
        } else {
            start(context)
        }
    }

    fun markMissed(context: Context) {
        WakeWordStore.recordMiss(context)
        if (WakeWordStore.enabled(context) && !sessionActive && !enrollmentActive) {
            pausedForSession = false
            restartListening(context)
        }
    }

    fun markNotMe(context: Context) {
        val running = instance
        if (running != null) {
            running.acknowledgeFalseTrigger()
        } else {
            WakeWordStore.recordFalseAccept(context)
        }
    }

    fun restartListening(context: Context) {
        if (enrollmentActive || !canRun(context)) return
        start(context)
        instance?.restartListening()
    }

    /**
     * Settings takes the microphone for enrollment. Stopping without marking
     * a detection as accepted is important: a wake that happened just before
     * the user opened the card must not be counted as a success.
     */
    fun beginEnrollment(): Boolean {
        if (sessionActive) return false
        if (enrollmentActive) return true
        enrollmentActive = true
        pausedForSession = false
        instance?.pauseForEnrollment()
        return true
    }

    fun endEnrollment(context: Context) {
        enrollmentActive = false
        // Enrollment cannot overlap a live session, so any pause flag here is
        // stale and would otherwise keep the wake listener off indefinitely.
        pausedForSession = false
        if (!WakeWordStore.enabled(context) || sessionActive) return
        val running = instance
        if (running != null) {
            running.restartListening()
        } else {
            start(context)
        }
    }

    /**
     * Clears state left behind by a session that ended without a callback.
     * [sessionLive] must come from the authoritative session owner
     * ([com.aura.live.live.SessionHost.isActive]); a real session is never
     * disturbed.
     */
    fun reconcile(context: Context, sessionLive: Boolean) {
        if (!sessionLive) {
            if (sessionActive || pausedForSession) {
                Logs.add("wake", "cleared stale session ownership")
            }
            sessionActive = false
            pausedForSession = false
        }
        if (sessionLive) return
        if (enrollmentActive) return
        if (!WakeWordStore.enabled(context)) return
        if (!listeningNow) start(context)
    }

    fun onServiceCreated(service: MaxWakeWordService) {
        instance = service
    }

    fun onServiceDestroyed(service: MaxWakeWordService) {
        if (instance === service) {
            instance = null
            listeningNow = false
            armedNow = false
        }
    }

    fun onListeningChanged(value: Boolean) {
        listeningNow = value
        if (!value) armedNow = false
    }

    fun onArmedChanged(value: Boolean) {
        armedNow = value
    }

    /**
     * Android 15+ forbids starting a microphone foreground service from
     * BOOT_COMPLETED. Instead of failing silently, MAX posts a normal
     * notification that the user can tap to resume the wake word.
     */
    fun notifyAfterBoot(context: Context) {
        if (!WakeWordStore.enabled(context)) return
        if (!WakeWordStore.hasVoice(context)) return

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ALERT,
                    context.getString(R.string.wake_word_channel_alert),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = context.getString(R.string.wake_word_boot_text)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    setShowBadge(true)
                }
            )
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val open = PendingIntent.getActivity(
            context,
            221,
            Intent(context, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(context, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(context.getString(R.string.wake_word_boot_title))
            .setContentText(context.getString(R.string.wake_word_boot_text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
        manager.notify(ALERT_ID, notification)
        Logs.add("wake", "boot resume notification posted")
    }
}
