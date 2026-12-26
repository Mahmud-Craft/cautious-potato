package com.aura.live.wake

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import com.aura.live.MainActivity
import com.aura.live.R
import com.aura.live.data.Logs
import java.util.Calendar

/**
 * Every wake-up mechanism MAX can honestly support.
 *
 * It owns only user-set alarms and user-toggled session helpers. It never starts
 * microphones, never dismisses a secure keyguard, and never reschedules itself
 * unless the user enabled the daily alarm and boot restore.
 */
object WakeManager {

    const val EXTRA_WAKE = "com.aura.live.extra.WAKE"

    const val ACTION_DAILY = "com.aura.live.wake.DAILY"
    const val ACTION_TEST = "com.aura.live.wake.TEST"

    private const val PREFS = "aura_wake"
    private const val KEY_SCREEN = "screen_wake"
    private const val KEY_CPU = "cpu_wake"
    private const val KEY_DAILY = "daily_enabled"
    private const val KEY_HOUR = "daily_hour"
    private const val KEY_MINUTE = "daily_minute"
    private const val KEY_BOOT = "boot_restore"
    private const val KEY_NEXT_AT = "next_alarm_at"

    private const val REQ_DAILY = 210
    private const val REQ_TEST = 211
    private const val REQ_CONTENT = 212
    private const val CHANNEL_ID = "max_wake"
    private const val NOTIFICATION_ID = 2101

    data class WakeSettings(
        val screenWake: Boolean = true,
        val cpuWakeLock: Boolean = true,
        val dailyEnabled: Boolean = false,
        val dailyHour: Int = 7,
        val dailyMinute: Int = 30,
        val bootRestore: Boolean = true
    )

    fun settings(context: Context): WakeSettings {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return WakeSettings(
            screenWake = prefs.getBoolean(KEY_SCREEN, true),
            cpuWakeLock = prefs.getBoolean(KEY_CPU, true),
            dailyEnabled = prefs.getBoolean(KEY_DAILY, false),
            dailyHour = prefs.getInt(KEY_HOUR, 7).coerceIn(0, 23),
            dailyMinute = prefs.getInt(KEY_MINUTE, 30).coerceIn(0, 59),
            bootRestore = prefs.getBoolean(KEY_BOOT, true)
        )
    }

    fun setScreenWake(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SCREEN, enabled).apply()
    }

    fun setCpuWakeLock(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CPU, enabled).apply()
    }

    fun setBootRestore(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_BOOT, enabled).apply()
    }

    fun setDailyEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DAILY, enabled).apply()
        if (!enabled) cancelDaily(context)
    }

    fun setDailyTime(context: Context, hour: Int, minute: Int) {
        prefs(context).edit()
            .putInt(KEY_HOUR, hour.coerceIn(0, 23))
            .putInt(KEY_MINUTE, minute.coerceIn(0, 59))
            .apply()
    }

    fun nextAlarmAt(context: Context): Long =
        prefs(context).getLong(KEY_NEXT_AT, 0L)

    // ------------------------------------------------------------- scheduling

    fun scheduleDaily(context: Context): Boolean {
        val settings = settings(context)
        if (!settings.dailyEnabled) return false
        if (!canScheduleExact(context)) return false

        val trigger = nextDailyTrigger(settings.dailyHour, settings.dailyMinute)
        val showIntent = contentIntent(context)
        val operation = operationIntent(context, ACTION_DAILY, REQ_DAILY)
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return false

        return runCatching {
            manager.setAlarmClock(
                AlarmManager.AlarmClockInfo(trigger, showIntent),
                operation
            )
            storeNext(context, trigger)
            Logs.add("wake", "daily alarm scheduled")
            true
        }.getOrElse {
            Logs.add("wake", "daily alarm schedule failed")
            false
        }
    }

    fun cancelDaily(context: Context) {
        val operation = PendingIntent.getBroadcast(
            context,
            REQ_DAILY,
            Intent(context, WakeReceiver::class.java).setAction(ACTION_DAILY),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (operation != null) {
            val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            runCatching { manager?.cancel(operation) }
            operation.cancel()
        }
        storeNext(context, 0L)
    }

    /** Schedules a one-off wake so the user can verify the chain. */
    fun testWake(context: Context, seconds: Int = 15): Boolean {
        if (!canScheduleExact(context) || !notificationsAllowed(context)) return false
        val trigger = System.currentTimeMillis() +
            seconds.coerceIn(1, 60) * 1_000L
        val operation = operationIntent(context, ACTION_TEST, REQ_TEST)
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return false
        return runCatching {
            manager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                trigger,
                operation
            )
            Logs.add("wake", "test alarm scheduled")
            true
        }.getOrElse {
            Logs.add("wake", "test alarm schedule failed")
            false
        }
    }

    fun rescheduleIfEnabled(context: Context) {
        val settings = settings(context)
        if (settings.dailyEnabled) scheduleDaily(context)
    }

    fun restoreAfterBoot(context: Context) {
        val settings = settings(context)
        if (settings.dailyEnabled && settings.bootRestore) {
            scheduleDaily(context)
            Logs.add("wake", "alarm restored after boot")
        }
    }

    // ------------------------------------------------------------- alarm fire

    fun handleAlarm(context: Context, action: String?) {
        val settings = settings(context)
        if (action == ACTION_DAILY && !settings.dailyEnabled) return

        val wakeLock = acquireBriefWakeLock(context)
        try {
            createChannel(context)
            postWakeNotification(context)
            if (action == ACTION_DAILY) {
                // Re-arm the next day's alarm; one exact alarm per day.
                scheduleDaily(context)
            }
            Logs.add("wake", if (action == ACTION_TEST) "test fired" else "daily fired")
        } finally {
            runCatching { wakeLock?.release() }
        }
    }

    private fun postWakeNotification(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as? NotificationManager ?: return
        if (!notificationsAllowed(context)) {
            Logs.add("wake", "notification blocked")
            return
        }

        val contentIntent = contentIntent(context)
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_spark)
            .setContentTitle(context.getString(R.string.wake_notif_title))
            .setContentText(context.getString(R.string.wake_notif_text))
            .setContentIntent(contentIntent)
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setAutoCancel(true)

        if (Build.VERSION.SDK_INT < 34 || fullScreenAllowed(context)) {
            builder.setFullScreenIntent(contentIntent, true)
        }
        manager.notify(NOTIFICATION_ID, builder.build())
    }

    private fun createChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.wake_notif_channel),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.wake_notif_channel_desc)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun acquireBriefWakeLock(context: Context): PowerManager.WakeLock? {
        val manager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return null
        return runCatching {
            manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MAX:wakeup").apply {
                setReferenceCounted(false)
                acquire(10_000L)
            }
        }.getOrNull()
    }

    // -------------------------------------------------------------- intent

    private fun contentIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            putExtra(EXTRA_WAKE, true)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
        return PendingIntent.getActivity(
            context,
            REQ_CONTENT,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun operationIntent(
        context: Context,
        action: String,
        requestCode: Int
    ): PendingIntent {
        val intent = Intent(context, WakeReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun nextDailyTrigger(hour: Int, minute: Int): Long {
        val now = Calendar.getInstance()
        val target = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (target.timeInMillis <= now.timeInMillis + 1_000L) {
            target.add(Calendar.DAY_OF_YEAR, 1)
        }
        return target.timeInMillis
    }

    private fun storeNext(context: Context, at: Long) {
        prefs(context).edit().putLong(KEY_NEXT_AT, at).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ------------------------------------------------------------- capability

    fun canScheduleExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return false
        return runCatching { manager.canScheduleExactAlarms() }.getOrDefault(false)
    }

    fun notificationsAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as? NotificationManager ?: return false
        return manager.areNotificationsEnabled()
    }

    fun fullScreenAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as? NotificationManager ?: return false
        return runCatching { manager.canUseFullScreenIntent() }.getOrDefault(false)
    }

    fun batteryUnrestricted(context: Context): Boolean {
        val manager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return false
        return runCatching {
            manager.isIgnoringBatteryOptimizations(context.packageName)
        }.getOrDefault(false)
    }

    /** Priority order for the one settings button in the wake card. */
    fun firstMissingCapability(context: Context): String? = when {
        !canScheduleExact(context) -> CAP_EXACT
        !notificationsAllowed(context) -> CAP_NOTIFICATIONS
        !fullScreenAllowed(context) -> CAP_FULL_SCREEN
        !batteryUnrestricted(context) -> CAP_BATTERY
        else -> null
    }

    const val CAP_EXACT = "exact"
    const val CAP_NOTIFICATIONS = "notifications"
    const val CAP_FULL_SCREEN = "fullscreen"
    const val CAP_BATTERY = "battery"

    fun exactAlarmSettingsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
            android.net.Uri.parse("package:${context.packageName}")
        )

    fun notificationSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)

    fun fullScreenSettingsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
            android.net.Uri.parse("package:${context.packageName}")
        )

    fun batteryRequestIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            android.net.Uri.parse("package:${context.packageName}")
        )

    fun batterySettingsIntent(): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    // --------------------------------------------------------- screen helper

    /**
     * Turns the display on and lets MAX appear over the keyguard. It does not
     * dismiss a secure lock, so the user's PIN/pattern/fingerprint still rules.
     */
    @Suppress("DEPRECATION")
    fun applyScreenWake(activity: Activity, enabled: Boolean) {
        if (enabled) {
            if (Build.VERSION.SDK_INT >= 27) {
                activity.setShowWhenLocked(true)
                activity.setTurnScreenOn(true)
            } else {
                activity.window.addFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                )
            }
        } else {
            if (Build.VERSION.SDK_INT >= 27) {
                activity.setShowWhenLocked(false)
                activity.setTurnScreenOn(false)
            } else {
                activity.window.clearFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                )
            }
        }
    }
}
