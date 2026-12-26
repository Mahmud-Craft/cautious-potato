package com.aura.live.keep

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import com.aura.live.MainActivity
import com.aura.live.R
import com.aura.live.access.MaxAccessibility
import com.aura.live.access.MaxAccessibilityService
import com.aura.live.adb.WirelessAdb
import com.aura.live.data.Logs

/**
 * A small foreground service that keeps MAX's process alive so aggressive
 * OEM cleanup (OriginOS, MIUI, EMUI, ColorOS, OneUI) is less likely to turn
 * the Accessibility service off. It also watches Accessibility.
 *
 * When the guard switch is on and Accessibility was previously on, MAX
 * re-enables only its own Accessibility service by adding its component to
 * Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES (preserving every other
 * service) and setting ACCESSIBILITY_ENABLED to 1. That write needs the
 * one-time WRITE_SECURE_SETTINGS grant; without it, or if verification fails,
 * the guard posts a notification that opens the system switch instead. The
 * guard never changes Accessibility while its own switch is off.
 */
class MaxGuardService : Service() {

    companion object {
        private const val PREFS = "aura_guard"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_SEEN_ON = "seen_on"

        private const val CHANNEL_ONGOING = "max_guard"
        private const val CHANNEL_ALERT = "max_guard_alert"
        private const val ONGOING_ID = 3101
        private const val ALERT_ID = 3102
        private const val CHECK_MS = 20_000L

        fun isEnabled(context: Context): Boolean =
            prefs(context).getBoolean(KEY_ENABLED, true)

        /** Guard is needed when the user enabled it or wireless rules need a tick. */
        fun shouldRun(context: Context): Boolean =
            isEnabled(context) || WirelessAdb.needsService(context)

        fun setEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
            if (enabled) {
                start(context)
            } else if (!WirelessAdb.needsService(context)) {
                stop(context)
            }
        }

        /**
         * Starts the guard only when something actually needs it. Called after
         * boot and after wireless keep-alive or timer changes; never starts the
         * service just because MAX is installed.
         */
        fun ensureRunning(context: Context) {
            if (shouldRun(context)) start(context)
        }

        /** Starts the guard when needed and stops it when nothing needs it. */
        fun reconcileRunning(context: Context) {
            if (shouldRun(context)) start(context) else stop(context)
        }

        fun start(context: Context) {
            val intent = Intent(context, MaxGuardService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure {
                Logs.add("guard", "foreground service start failed")
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, MaxGuardService::class.java)) }
        }

        /** True after Accessibility has been seen on at least once. */
        fun hasSeenAccessibility(context: Context): Boolean =
            prefs(context).getBoolean(KEY_SEEN_ON, false)

        /** Record that Accessibility really connected, without waiting for a poll tick. */
        fun markAccessibilitySeen(context: Context) {
            val p = prefs(context)
            if (!p.getBoolean(KEY_SEEN_ON, false)) {
                p.edit().putBoolean(KEY_SEEN_ON, true).apply()
            }
        }

        /**
         * Adds only MAX's own service to the existing Accessibility service
         * list and verifies Android stored both writes. Requires the one-time
         * WRITE_SECURE_SETTINGS grant. Used by the guard and by the in-app
         * "Turn on Accessibility" action when the grant is already present.
         */
        fun enableAccessibility(context: Context): Boolean = runCatching {
            if (!WirelessAdb.canWrite(context)) return false
            val resolver = context.contentResolver
            val component = ComponentName(context, MaxAccessibilityService::class.java)
            val flattened = component.flattenToString()
            val current = Settings.Secure.getString(
                resolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            val existing = current.split(':')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val updated = if (existing.any { isMaxService(it, component) }) {
                existing
            } else {
                existing + flattened
            }
            Settings.Secure.putString(
                resolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                updated.joinToString(":")
            )
            Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)

            val saved = Settings.Secure.getString(
                resolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            val savedEnabled = Settings.Secure.getInt(
                resolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0
            )
            val ok = savedEnabled == 1 &&
                saved.split(':').map { it.trim() }.filter { it.isNotEmpty() }
                    .any { isMaxService(it, component) }
            if (ok) markAccessibilitySeen(context)
            ok
        }.getOrDefault(false)

        private fun isMaxService(entry: String, component: ComponentName): Boolean {
            val parsed = ComponentName.unflattenFromString(entry)
            if (parsed != null) {
                return parsed.packageName == component.packageName &&
                    parsed.className == component.className
            }
            return entry.equals(component.flattenToString(), ignoreCase = true)
        }

        private fun prefs(context: Context) =
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    private val handler = Handler(Looper.getMainLooper())
    private var alertPosted = false
    private var autoReenabledForOutage = false
    private var lastWirelessNote = ""
    private var lastNotifGuard = true

    private val check = object : Runnable {
        override fun run() {
            val guard = isEnabled(this@MaxGuardService)
            if (guard != lastNotifGuard) {
                startInForeground()
            }
            if (guard) {
                runCatching { checkAccessibility() }
            } else {
                autoReenabledForOutage = false
                if (alertPosted) {
                    notificationManager()?.cancel(ALERT_ID)
                    alertPosted = false
                }
            }
            runCatching { runWirelessTick() }
            if (!shouldRun(this@MaxGuardService)) {
                stopSelf()
                return
            }
            handler.postDelayed(this, CHECK_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!shouldRun(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        startInForeground()
        handler.removeCallbacks(check)
        handler.post(check)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        notificationManager()?.cancel(ALERT_ID)
        super.onDestroy()
    }

    private fun startInForeground() {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val guardOn = isEnabled(this)
        lastNotifGuard = guardOn
        val notification = Notification.Builder(this, CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.ic_spark)
            .setContentTitle(
                getString(
                    if (guardOn) R.string.guard_notif_title
                    else R.string.guard_wireless_notif_title
                )
            )
            .setContentText(
                getString(
                    if (guardOn) R.string.guard_notif_text
                    else R.string.guard_wireless_notif_text
                )
            )
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .apply {
                if (Build.VERSION.SDK_INT >= 31) {
                    setForegroundServiceBehavior(
                        Notification.FOREGROUND_SERVICE_IMMEDIATE
                    )
                }
            }
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                ONGOING_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(ONGOING_ID, notification)
        }
    }

    private fun runWirelessTick() {
        val note = WirelessAdb.tick(this)
        if (note.isBlank()) {
            lastWirelessNote = ""
            return
        }
        if (note != lastWirelessNote) {
            lastWirelessNote = note
            Logs.add("wireless", note.take(240))
        }
    }

    private fun checkAccessibility() {
        // Never re-enable Accessibility while the user's guard switch is off.
        if (!isEnabled(this)) return

        val enabled = MaxAccessibility.isEnabled(this)
        if (enabled) {
            markSeenOn()
            autoReenabledForOutage = false
            if (alertPosted) {
                notificationManager()?.cancel(ALERT_ID)
                alertPosted = false
            }
            return
        }

        // Only act if Accessibility was actually on before. On a fresh
        // install the user has not enabled it yet, so a warning would lie.
        if (!seenOn()) return

        if (WirelessAdb.canWrite(this) && autoEnableAccessibility()) {
            if (!autoReenabledForOutage) {
                autoReenabledForOutage = true
                Logs.add(
                    "guard",
                    "accessibility was off; re-enabled MAX accessibility service"
                )
            }
            if (alertPosted) {
                notificationManager()?.cancel(ALERT_ID)
                alertPosted = false
            }
            return
        }

        if (!alertPosted) postOffAlert()
    }

    /**
     * Adds only MAX's own service to the existing Accessibility service list
     * and verifies Android stored both writes. Requires WRITE_SECURE_SETTINGS.
     */
    private fun autoEnableAccessibility(): Boolean = enableAccessibility(this)

    private fun seenOn(): Boolean = hasSeenAccessibility(this)

    private fun markSeenOn() {
        markAccessibilitySeen(this)
    }

    private fun postOffAlert() {
        val manager = notificationManager() ?: return
        val fix = PendingIntent.getActivity(
            this,
            1,
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_spark)
            .setContentTitle(getString(R.string.guard_off_title))
            .setContentText(getString(R.string.guard_off_text))
            .setContentIntent(fix)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_ERROR)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(0, getString(R.string.guard_off_action), fix)
            .build()
        manager.notify(ALERT_ID, notification)
        alertPosted = true
        Logs.add("guard", "accessibility is off, alert posted")
    }

    private fun createChannels() {
        val manager = notificationManager() ?: return
        val ongoing = NotificationChannel(
            CHANNEL_ONGOING,
            getString(R.string.guard_notif_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.guard_notif_channel_desc)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        val alert = NotificationChannel(
            CHANNEL_ALERT,
            getString(R.string.guard_off_title),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.guard_off_text)
            setShowBadge(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(ongoing)
        manager.createNotificationChannel(alert)
    }

    private fun notificationManager(): NotificationManager? =
        getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
}
