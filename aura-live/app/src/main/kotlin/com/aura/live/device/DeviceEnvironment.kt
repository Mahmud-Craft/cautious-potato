package com.aura.live.device

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import android.text.format.DateFormat
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import com.aura.live.access.MaxAccessibility
import com.aura.live.core.Prefs
import com.aura.live.wake.WakeWordStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

/**
 * The environment scan MAX runs when it activates.
 *
 * The goal is grounding, not surveillance: one snapshot of the phone MAX is
 * actually running on, so it stops guessing about the model, the Android
 * version, the screen, the battery, the network, what it is allowed to do, and
 * which apps exist. The compact form goes into the live system instruction;
 * `device_scan` returns the full report on demand.
 *
 * Everything here is local and app-private. No part of the scan is uploaded
 * except the short prompt block that Gemini receives for the live session.
 */
object DeviceEnvironment {

    /** A scan this old is refreshed before the next session starts. */
    private const val MAX_AGE_MS = 15 * 60_000L

    private const val PROMPT_APP_LIMIT = 28
    private const val REPORT_APP_LIMIT = 60

    @Volatile
    private var cached: DeviceProfile? = null

    private val scanRunner = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "max-device-scan").apply { isDaemon = true }
    }

    data class DeviceProfile(
        val scannedAt: Long,
        val manufacturer: String,
        val brand: String,
        val model: String,
        val device: String,
        val product: String,
        val hardware: String,
        val androidRelease: String,
        val sdk: Int,
        val securityPatch: String,
        val buildId: String,
        val abis: String,
        val screenWidth: Int,
        val screenHeight: Int,
        val densityDpi: Int,
        val refreshRate: Float,
        val orientation: String,
        val smallestWidthDp: Int,
        val locale: String,
        val timeZone: String,
        val twentyFourHour: Boolean,
        val batteryPercent: Int,
        val charging: String,
        val batteryTempC: Float,
        val network: String,
        val networkValidated: Boolean,
        val storageFree: Long,
        val storageTotal: Long,
        val ramFree: Long,
        val ramTotal: Long,
        val accessibilityOn: Boolean,
        val notificationsOn: Boolean,
        val exactAlarmsOn: Boolean,
        val overlayOn: Boolean,
        val batteryUnrestricted: Boolean,
        val keyguardLocked: Boolean,
        val keyboard: String,
        val foreground: String,
        val apps: List<String>,
        val maxVersion: String,
        val adbEnabled: Boolean,
        val wakeWordOn: Boolean
    )

    /**
     * Warm the cache from Application.onCreate without blocking the first
     * frame. The first live session normally starts after this has finished.
     */
    fun warm(context: Context) {
        if (cached != null) return
        val app = context.applicationContext
        scanRunner.execute {
            runCatching { scan(app) }
        }
    }

    /** Cached when fresh, otherwise a synchronous scan. Safe on any thread. */
    fun ensure(context: Context): DeviceProfile {
        val profile = cached
        if (profile != null && System.currentTimeMillis() - profile.scannedAt <= MAX_AGE_MS) {
            return profile
        }
        return scan(context.applicationContext)
    }

    /** Always take a new snapshot, off the caller's thread when possible. */
    fun rescan(context: Context): DeviceProfile = scan(context.applicationContext)

    @Synchronized
    fun scan(context: Context): DeviceProfile {
        val pm = context.packageManager
        val configuration = context.resources.configuration
        val locale = if (Build.VERSION.SDK_INT >= 24) {
            configuration.locales.takeIf { it.size() > 0 }?.get(0)
        } else {
            @Suppress("DEPRECATION")
            configuration.locale
        } ?: Locale.getDefault()

        val screen = screenMetrics(context)
        val battery = batteryState(context)
        val network = networkState(context)
        val storage = storageState()
        val memory = memoryState(context)
        val apps = launchableApps(context)
        val accessibilityOn = MaxAccessibility.isEnabled(context)
        val foreground = foregroundLabel(context)

        val profile = DeviceProfile(
            scannedAt = System.currentTimeMillis(),
            manufacturer = Build.MANUFACTURER.orEmpty().ifBlank { "Unknown" },
            brand = Build.BRAND.orEmpty(),
            model = Build.MODEL.orEmpty().ifBlank { "Android device" },
            device = Build.DEVICE.orEmpty(),
            product = Build.PRODUCT.orEmpty(),
            hardware = Build.HARDWARE.orEmpty(),
            androidRelease = Build.VERSION.RELEASE.orEmpty().ifBlank { "unknown" },
            sdk = Build.VERSION.SDK_INT,
            securityPatch = Build.VERSION.SECURITY_PATCH.orEmpty().ifBlank { "unknown" },
            buildId = Build.DISPLAY.orEmpty(),
            abis = Build.SUPPORTED_ABIS?.joinToString(", ").orEmpty()
                .ifBlank { Build.CPU_ABI.orEmpty() },
            screenWidth = screen.first,
            screenHeight = screen.second,
            densityDpi = context.resources.displayMetrics.densityDpi,
            refreshRate = screen.third,
            orientation = when (configuration.orientation) {
                android.content.res.Configuration.ORIENTATION_LANDSCAPE -> "landscape"
                android.content.res.Configuration.ORIENTATION_PORTRAIT -> "portrait"
                else -> "undefined"
            },
            smallestWidthDp = configuration.smallestScreenWidthDp,
            locale = locale.toLanguageTag(),
            timeZone = TimeZone.getDefault().id,
            twentyFourHour = DateFormat.is24HourFormat(context),
            batteryPercent = battery.first,
            charging = battery.second,
            batteryTempC = battery.third,
            network = network.first,
            networkValidated = network.second,
            storageFree = storage.first,
            storageTotal = storage.second,
            ramFree = memory.first,
            ramTotal = memory.second,
            accessibilityOn = accessibilityOn,
            notificationsOn = notificationsEnabled(context),
            exactAlarmsOn = exactAlarmsAllowed(context),
            overlayOn = Settings.canDrawOverlays(context),
            batteryUnrestricted = ignoringBatteryOptimisation(context),
            keyguardLocked = (context.getSystemService(Context.KEYGUARD_SERVICE)
                as? KeyguardManager)?.isKeyguardLocked == true,
            keyboard = keyboardLabel(context),
            foreground = foreground,
            apps = apps,
            maxVersion = appVersion(context),
            adbEnabled = Prefs(context).adbBridgeOn(),
            wakeWordOn = WakeWordStore.enabled(context)
        )
        cached = profile
        return profile
    }

    /** The compact block that is injected into the live system instruction. */
    fun promptBlock(profile: DeviceProfile): String = buildString {
        append("Device environment (auto-scanned ")
        append(readableTime(profile.scannedAt))
        append("; refresh with device_scan):\n")
        append("- Phone: ").append(phone(profile))
        append(" · Android ").append(profile.androidRelease)
        append(" (SDK ").append(profile.sdk).append(") · ")
        append(profile.abis.substringBefore(',').trim().ifBlank { "unknown ABI" })
        append('\n')
        append("- Screen: ").append(profile.screenWidth).append('x')
        append(profile.screenHeight).append(" px, ").append(profile.densityDpi)
        append(" dpi, ").append(formatRate(profile.refreshRate))
        append(" Hz, ").append(profile.orientation)
        append(", ").append(profile.smallestWidthDp).append(" dp wide\n")
        append("- Locale: ").append(profile.locale)
        append(" · ").append(profile.timeZone)
        append(" · ").append(if (profile.twentyFourHour) "24-hour" else "12-hour")
        append(" clock\n")
        append("- Battery: ").append(profile.batteryPercent).append("% · ")
        append(profile.charging)
        if (profile.batteryTempC > 0f) {
            append(" · ").append(String.format(Locale.US, "%.1f", profile.batteryTempC)).append("°C")
        }
        append('\n')
        append("- Network: ").append(profile.network)
        if (profile.networkValidated) append(" · validated")
        append('\n')
        append("- Storage: ").append(bytes(profile.storageFree)).append(" free of ")
        append(bytes(profile.storageTotal))
        append(" · RAM ").append(bytes(profile.ramFree)).append(" free of ")
        append(bytes(profile.ramTotal)).append('\n')
        append("- Accessibility: ")
        append(
            if (profile.accessibilityOn) {
                "on (MAX can read the screen and perform actions)"
            } else {
                "off (screen read and control are unavailable)"
            }
        )
        append('\n')
        append("- Permissions: notifications ").append(onOff(profile.notificationsOn))
        append(" · exact alarms ").append(onOff(profile.exactAlarmsOn))
        append(" · overlay ").append(onOff(profile.overlayOn))
        append(" · battery unrestricted ").append(onOff(profile.batteryUnrestricted))
        append('\n')
        append("- Apps: ").append(profile.apps.size).append(" launchable")
        if (profile.apps.isNotEmpty()) {
            append(" (")
            append(profile.apps.take(PROMPT_APP_LIMIT).joinToString(", "))
            if (profile.apps.size > PROMPT_APP_LIMIT) append(", …")
            append(')')
        }
        append('\n')
        append("- MAX ").append(profile.maxVersion)
        append(" · ADB bridge ").append(if (profile.adbEnabled) "on" else "off")
        append(" · wake word ").append(if (profile.wakeWordOn) "on" else "off")
        append('\n')
        if (profile.keyguardLocked) {
            append("- The phone is locked now. MAX cannot dismiss a secure lock screen.\n")
        }
        append("- Foreground app at scan: ").append(profile.foreground)
    }

    /** Full, human-readable report used by Settings and `device_scan`. */
    fun report(profile: DeviceProfile): String = buildString {
        append("MAX Android environment scan\n")
        append("Scanned: ").append(readableTime(profile.scannedAt)).append('\n')
        append("Device: ").append(phone(profile)).append('\n')
        append("Build: brand ").append(profile.brand)
        append(", device ").append(profile.device)
        append(", product ").append(profile.product)
        append(", hardware ").append(profile.hardware).append('\n')
        append("Android: ").append(profile.androidRelease)
        append(" (SDK ").append(profile.sdk).append("), build ")
        append(profile.buildId).append(", security patch ")
        append(profile.securityPatch).append('\n')
        append("CPU ABI: ").append(profile.abis.ifBlank { "unknown" }).append('\n')
        append("Screen: ").append(profile.screenWidth).append('x')
        append(profile.screenHeight).append(" px, ")
        append(profile.densityDpi).append(" dpi, ")
        append(formatRate(profile.refreshRate)).append(" Hz, ")
        append(profile.orientation).append(", smallest width ")
        append(profile.smallestWidthDp).append(" dp\n")
        append("Locale: ").append(profile.locale)
        append(", time zone ").append(profile.timeZone)
        append(", ").append(if (profile.twentyFourHour) "24-hour" else "12-hour")
        append(" clock\n")
        append("Battery: ").append(profile.batteryPercent).append("%, ")
        append(profile.charging)
        if (profile.batteryTempC > 0f) {
            append(", ").append(String.format(Locale.US, "%.1f", profile.batteryTempC))
                .append("°C")
        }
        append('\n')
        append("Network: ").append(profile.network)
        append(if (profile.networkValidated) ", validated" else "").append('\n')
        append("Storage: ").append(bytes(profile.storageFree)).append(" free of ")
        append(bytes(profile.storageTotal)).append('\n')
        append("Memory: ").append(bytes(profile.ramFree)).append(" free of ")
        append(bytes(profile.ramTotal)).append('\n')
        append("Accessibility: ").append(if (profile.accessibilityOn) "enabled" else "disabled")
        append("; screen reading and node actions ")
        append(if (profile.accessibilityOn) "available" else "unavailable").append('\n')
        append("Permissions: notifications ").append(onOff(profile.notificationsOn))
        append(", exact alarms ").append(onOff(profile.exactAlarmsOn))
        append(", overlay ").append(onOff(profile.overlayOn))
        append(", battery optimization exempt ").append(onOff(profile.batteryUnrestricted))
        append('\n')
        append("Lock screen: ").append(if (profile.keyguardLocked) "locked" else "not locked")
        append('\n')
        append("Keyboard: ").append(profile.keyboard).append('\n')
        append("Foreground at scan: ").append(profile.foreground).append('\n')
        append("Apps: ").append(profile.apps.size).append(" launchable")
        if (profile.apps.isNotEmpty()) {
            append("\n  ")
            append(profile.apps.take(REPORT_APP_LIMIT).joinToString(", "))
            if (profile.apps.size > REPORT_APP_LIMIT) {
                append(" … and ").append(profile.apps.size - REPORT_APP_LIMIT).append(" more")
            }
        }
        append('\n')
        append("MAX: ").append(profile.maxVersion)
        append(", ADB bridge ").append(if (profile.adbEnabled) "on" else "off")
        append(", wake word ").append(if (profile.wakeWordOn) "on" else "off")
    }

    /** One line for the Settings card. */
    fun shortLine(profile: DeviceProfile): String {
        val age = ((System.currentTimeMillis() - profile.scannedAt) / 60_000L)
            .coerceAtLeast(0L)
        val whenText = if (age <= 0L) "just now" else "$age min ago"
        return "${phone(profile)} · Android ${profile.androidRelease} · " +
            "${profile.apps.size} apps · scanned $whenText"
    }

    /** Filter the cached launchable-app list for `list_apps`. */
    fun appsMatching(context: Context, query: String): String {
        val profile = cached ?: ensure(context)
        val needle = query.trim().lowercase(Locale.US)
        val matches = if (needle.isEmpty()) {
            profile.apps
        } else {
            profile.apps.filter { it.lowercase(Locale.US).contains(needle) }
        }
        if (matches.isEmpty()) {
            return "No installed app matches: $query"
        }
        val shown = matches.take(80)
        val tail = if (matches.size > shown.size) {
            " … and ${matches.size - shown.size} more"
        } else {
            ""
        }
        return "Installed apps (${matches.size}): ${shown.joinToString(", ")}$tail"
    }

    // ------------------------------------------------------------- readings

    private fun screenMetrics(context: Context): Triple<Int, Int, Float> {
        val manager = context.getSystemService(WindowManager::class.java)
        var width = 0
        var height = 0
        if (Build.VERSION.SDK_INT >= 30) {
            val bounds = manager?.currentWindowMetrics?.bounds
            if (bounds != null) {
                width = bounds.width()
                height = bounds.height()
            }
        }
        if (width <= 0 || height <= 0) {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            manager?.defaultDisplay?.getRealMetrics(metrics)
            if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                width = metrics.widthPixels
                height = metrics.heightPixels
            } else {
                width = context.resources.displayMetrics.widthPixels
                height = context.resources.displayMetrics.heightPixels
            }
        }
        @Suppress("DEPRECATION")
        val refresh = manager?.defaultDisplay?.refreshRate ?: 60f
        return Triple(width, height, refresh)
    }

    private fun batteryState(context: Context): Triple<Int, String, Float> {
        val intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        if (intent == null) return Triple(0, "unknown", 0f)
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else 0
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val source = when (plugged) {
            BatteryManager.BATTERY_PLUGGED_AC -> "AC"
            BatteryManager.BATTERY_PLUGGED_USB -> "USB"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
            else -> ""
        }
        val charging = when {
            status == BatteryManager.BATTERY_STATUS_FULL ->
                if (source.isNotBlank()) "full ($source)" else "full"
            plugged != 0 && source.isNotBlank() -> "charging ($source)"
            plugged != 0 -> "charging"
            else -> "not charging"
        }
        val temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
        return Triple(percent, charging, temp)
    }

    private fun networkState(context: Context): Pair<String, Boolean> {
        val manager = context.getSystemService(ConnectivityManager::class.java)
            ?: return "unknown" to false
        val network = manager.activeNetwork ?: return "offline" to false
        val caps = manager.getNetworkCapabilities(network)
            ?: return "offline" to false
        val transport = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "Bluetooth"
            else -> "connected network"
        }
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        return transport to validated
    }

    private fun storageState(): Pair<Long, Long> = runCatching {
        val stat = StatFs(Environment.getDataDirectory().absolutePath)
        stat.availableBytes to stat.totalBytes
    }.getOrDefault(0L to 0L)

    private fun memoryState(context: Context): Pair<Long, Long> = runCatching {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return 0L to 0L
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        info.availMem to info.totalMem
    }.getOrDefault(0L to 0L)

    private fun launchableApps(context: Context): List<String> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return runCatching {
            pm.queryIntentActivities(intent, 0)
                .mapNotNull { info ->
                    val activity = info.activityInfo ?: return@mapNotNull null
                    if (activity.packageName == context.packageName) return@mapNotNull null
                    val label = runCatching { info.loadLabel(pm).toString() }
                        .getOrDefault(activity.packageName)
                        .replace(Regex("\\s+"), " ")
                        .trim()
                    if (label.isEmpty()) null else label
                }
                .distinct()
                .sortedWith(String.CASE_INSENSITIVE_ORDER)
        }.getOrDefault(emptyList())
    }

    private fun foregroundLabel(context: Context): String {
        val window = MaxAccessibility.foregroundWindow ?: return "unknown"
        val label = runCatching {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(window.packageName, 0)
            pm.getApplicationLabel(info).toString()
        }.getOrNull()
        return if (label.isNullOrBlank()) window.packageName
        else "$label (${window.packageName})"
    }

    private fun notificationsEnabled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission("android.permission.POST_NOTIFICATIONS") !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        return manager?.areNotificationsEnabled() ?: false
    }

    private fun exactAlarmsAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val manager = context.getSystemService(AlarmManager::class.java) ?: return false
        return manager.canScheduleExactAlarms()
    }

    private fun ignoringBatteryOptimisation(context: Context): Boolean = runCatching {
        val power = context.getSystemService(PowerManager::class.java)
        power?.isIgnoringBatteryOptimizations(context.packageName) == true
    }.getOrDefault(false)

    private fun keyboardLabel(context: Context): String {
        val id = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD
            )
        }.getOrNull().orEmpty()
        if (id.isBlank()) return "unknown"
        val manager = context.getSystemService(InputMethodManager::class.java)
        val label = manager?.enabledInputMethodList
            ?.firstOrNull { it.id == id }
            ?.let { runCatching { it.loadLabel(context.packageManager).toString() }.getOrNull() }
        return label?.ifBlank { id } ?: id
    }

    private fun appVersion(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull() ?: "unknown"

    // ------------------------------------------------------------- formatting

    private fun phone(profile: DeviceProfile): String {
        val maker = profile.manufacturer
        return if (profile.model.startsWith(maker, ignoreCase = true)) {
            profile.model
        } else {
            "$maker ${profile.model}".trim()
        }
    }

    private fun readableTime(at: Long): String =
        SimpleDateFormat("d MMM yyyy, HH:mm", Locale.US).format(Date(at))

    private fun formatRate(rate: Float): String =
        String.format(Locale.US, "%.1f", if (rate > 0f) rate else 60f)

    private fun bytes(value: Long): String {
        if (value <= 0L) return "unknown"
        val gb = value / (1024.0 * 1024.0 * 1024.0)
        if (gb >= 1.0) return String.format(Locale.US, "%.1f GB", gb)
        val mb = value / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.0f MB", mb)
    }

    private fun onOff(value: Boolean): String = if (value) "on" else "off"
}
