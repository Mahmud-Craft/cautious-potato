package com.aura.live.adb

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.SupplicantState
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Independent implementation of a conservative Wireless-ADB helper.
 *
 * Android exposes the "Wireless debugging" switch as the global setting
 * `adb_wifi_enabled`. Reading it needs no special permission; changing it
 * needs WRITE_SECURE_SETTINGS, which a normal install can only receive once
 * through adb:
 *
 *   adb shell pm grant com.aura.live android.permission.WRITE_SECURE_SETTINGS
 *
 * Everything here fails closed. Automatic keep-alive only turns the switch on
 * while the phone is connected to a Wi-Fi network whose BSSID and SSID the
 * user explicitly trusted, whose link is encrypted, and which is not behind a
 * captive portal. If the network identity cannot be read, automatic keep-alive
 * leaves Wireless debugging off. MAX never pairs a device, never enters a
 * pairing code, and never writes adb keys.
 */
object WirelessAdb {

    const val SETTING_KEY = "adb_wifi_enabled"
    const val MAX_TIMER_MINUTES = 24 * 60
    private const val PREFS = "aura_wireless_adb"

    private const val KEY_TRUSTED = "trusted_networks"
    private const val KEY_KEEP_ALIVE = "keep_alive"
    private const val KEY_TIMER_ACTIVE = "timer_active"
    private const val KEY_TIMER_WALL_END = "timer_wall_end"
    private const val KEY_TIMER_MONO_END = "timer_mono_end"
    private const val KEY_TIMER_BOOTCOUNT = "timer_bootcount"
    private const val KEY_OFF_OBLIGATION = "off_obligation"
    private const val KEY_ENDPOINT = "endpoint"
    private const val KEY_ENDPOINT_AT = "endpoint_at"

    private const val MAX_TIMER_MS = MAX_TIMER_MINUTES * 60_000L

    private val MAC_PATTERN = Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")

    data class TrustedNetwork(val bssid: String, val ssid: String)

    data class NetworkState(
        val ok: Boolean,
        val reason: String,
        val ssid: String = "",
        val bssid: String = "",
        val security: String = "",
        val secure: Boolean = false,
        val captive: Boolean = false,
        val trusted: Boolean = false
    )

    internal fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---------------------------------------------------------------- settings

    fun canWrite(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    /** Null means Android would not tell us the state; callers fail closed. */
    fun readSystemEnabled(context: Context): Boolean? = runCatching {
        when (Settings.Global.getInt(context.contentResolver, SETTING_KEY, -1)) {
            1, 2, 3 -> true // Android 11-13 keep a few "disable pending" states at 1+
            0 -> false
            else -> null
        }
    }.getOrNull()

    /** Writes the switch and verifies Android read it back. */
    fun setSystemEnabled(context: Context, on: Boolean): Pair<String, Boolean> {
        if (!canWrite(context)) {
            return missingPermissionMessage() to false
        }
        return try {
            val wanted = if (on) 1 else 0
            Settings.Global.putInt(context.contentResolver, SETTING_KEY, wanted)
            val read = readSystemEnabled(context)
            when {
                read == on -> {
                    if (!on) clearOffObligation(context)
                    else clearOffObligation(context)
                    (if (on) "Wireless debugging is on" else "Wireless debugging is off") to true
                }
                read == null ->
                    "Android did not report the Wireless debugging state after the change." to false
                else ->
                    "Android kept Wireless debugging ${if (read) "on" else "off"} after the request." to false
            }
        } catch (error: SecurityException) {
            missingPermissionMessage() to false
        } catch (error: Exception) {
            "Could not change Wireless debugging: ${error.message ?: "settings error"}" to false
        }
    }

    fun turnOn(context: Context): Pair<String, Boolean> = setSystemEnabled(context, true)

    /**
     * Turning off is also the completion of a pending timer obligation. If the
     * write fails the obligation stays stored so the guard keeps retrying.
     */
    fun turnOff(context: Context): Pair<String, Boolean> {
        val result = setSystemEnabled(context, false)
        if (result.second) clearOffObligation(context)
        return result
    }

    private fun missingPermissionMessage(): String =
        "WRITE_SECURE_SETTINGS is not granted. Grant it once with a computer: " +
            "adb shell pm grant com.aura.live android.permission.WRITE_SECURE_SETTINGS"

    // ------------------------------------------------------------ trusted list

    fun trustedNetworks(context: Context): List<TrustedNetwork> {
        val raw = prefs(context).getString(KEY_TRUSTED, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val parts = line.split('|', limit = 2)
            if (parts.size != 2) return@mapNotNull null
            val bssid = normalizeBssid(parts[0]) ?: return@mapNotNull null
            val ssid = runCatching {
                String(Base64.decode(parts[1], Base64.NO_WRAP), StandardCharsets.UTF_8)
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            TrustedNetwork(bssid, ssid)
        }.distinct().toList()
    }

    private fun saveTrusted(context: Context, list: List<TrustedNetwork>) {
        val text = list.distinct().joinToString("\n") { entry ->
            val encoded = Base64.encodeToString(
                entry.ssid.toByteArray(StandardCharsets.UTF_8),
                Base64.NO_WRAP
            )
            "${entry.bssid}|$encoded"
        }
        prefs(context).edit().putString(KEY_TRUSTED, text).commit()
    }

    fun isTrusted(context: Context, bssid: String, ssid: String): Boolean {
        val clean = normalizeBssid(bssid) ?: return false
        return trustedNetworks(context).any { it.bssid == clean && it.ssid == ssid }
    }

    private fun normalizeBssid(raw: String): String? {
        val clean = raw.trim().lowercase(Locale.US)
        if (!MAC_PATTERN.matches(clean)) return null
        if (isPlaceholderBssid(clean)) return null
        return clean
    }

    private fun isPlaceholderBssid(bssid: String): Boolean =
        bssid == "02:00:00:00:00:00" || bssid == "00:00:00:00:00:00" ||
            bssid == "ff:ff:ff:ff:ff:ff"

    fun trustCurrentNetwork(context: Context): Pair<String, Boolean> {
        val network = inspectCurrentNetwork(context)
        if (!network.ok) {
            return "Cannot trust this Wi-Fi: ${network.reason}" to false
        }
        if (network.captive) {
            return "This Wi-Fi is behind a captive portal. It cannot be trusted." to false
        }
        if (!network.secure) {
            return "This Wi-Fi link is open or not verified as encrypted. It cannot be trusted." to false
        }
        val list = trustedNetworks(context).filterNot { it.bssid == network.bssid }.toMutableList()
        list.add(TrustedNetwork(network.bssid, network.ssid))
        saveTrusted(context, list)
        return "Trusted ${network.ssid} (${network.bssid}). Automatic keep-alive may now use this Wi-Fi." to true
    }

    fun forgetTrustedNetwork(context: Context, bssid: String?): Pair<String, Boolean> {
        val clean = bssid?.trim().orEmpty()
        if (clean.isEmpty()) {
            saveTrusted(context, emptyList())
            return "Removed every trusted Wi-Fi network." to true
        }
        val normalized = normalizeBssid(clean)
            ?: return "That BSSID is not a valid Wi-Fi access point address." to false
        val before = trustedNetworks(context)
        val after = before.filterNot { it.bssid == normalized }
        if (after.size == before.size) {
            return "No trusted entry matched $normalized." to false
        }
        saveTrusted(context, after)
        return "Forgot trusted Wi-Fi $normalized." to true
    }

    // ------------------------------------------------------------ network state

    /**
     * Reads the current Wi-Fi and decides whether automatic keep-alive may
     * treat it as trusted. Any uncertain answer is a refusal.
     */
    fun inspectCurrentNetwork(context: Context): NetworkState {
        val wifi = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return NetworkState(false, "Wi-Fi service is unavailable")
        val enabled = runCatching { wifi.isWifiEnabled }.getOrDefault(false)
        if (!enabled) return NetworkState(false, "Wi-Fi is off")

        val info: WifiInfo = try {
            wifi.connectionInfo ?: return NetworkState(false, "Wi-Fi is not connected")
        } catch (error: SecurityException) {
            return NetworkState(false, "Wi-Fi identity is not readable (permission missing)")
        } catch (error: Exception) {
            return NetworkState(false, "Wi-Fi identity is not readable")
        }

        if (info.supplicantState != SupplicantState.COMPLETED) {
            return NetworkState(false, "Wi-Fi is not connected")
        }

        val ssid = runCatching { info.ssid }.getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" && it != "0x" }
            ?: return NetworkState(false, "Wi-Fi name is hidden by Android")
        val rawBssid = runCatching { info.bssid }.getOrNull()
            ?: return NetworkState(false, "Wi-Fi access point address is hidden by Android")
        val bssid = normalizeBssid(rawBssid)
            ?: return NetworkState(false, "Wi-Fi access point address is hidden or invalid")

        val securityType = securityTypeOf(info)
            ?: return NetworkState(false, "Wi-Fi security type is unavailable", ssid, bssid)
        val secure = isSecureType(securityType)
        val securityLabel = securityLabel(securityType)
        if (!secure) {
            return NetworkState(
                ok = true,
                reason = "This Wi-Fi link is $securityLabel, so it is not allowed for automatic keep-alive.",
                ssid = ssid,
                bssid = bssid,
                security = securityLabel,
                secure = false,
                captive = false,
                trusted = false
            )
        }

        val captive = captivePortalDetected(context)
        if (captive == null) {
            return NetworkState(
                ok = true,
                reason = "Wi-Fi portal state could not be read; automatic keep-alive stays off.",
                ssid = ssid,
                bssid = bssid,
                security = securityLabel,
                secure = true,
                captive = false,
                trusted = false
            )
        }
        if (captive) {
            return NetworkState(
                ok = true,
                reason = "This Wi-Fi is behind a captive portal.",
                ssid = ssid,
                bssid = bssid,
                security = securityLabel,
                secure = true,
                captive = true,
                trusted = false
            )
        }

        val trusted = isTrusted(context, bssid, ssid)
        return NetworkState(
            ok = true,
            reason = if (trusted) "Trusted Wi-Fi" else "This Wi-Fi is not in the trusted list",
            ssid = ssid,
            bssid = bssid,
            security = securityLabel,
            secure = true,
            captive = false,
            trusted = trusted
        )
    }

    /** Null means the state could not be determined. */
    private fun captivePortalDetected(context: Context): Boolean? {
        val cm = context.applicationContext
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        return try {
            val networks = cm.allNetworks
            val caps: NetworkCapabilities? = networks
                .asSequence()
                .mapNotNull { cm.getNetworkCapabilities(it) }
                .firstOrNull { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
                ?: cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        } catch (error: Exception) {
            null
        }
    }

    private fun securityTypeOf(info: WifiInfo): Int? = try {
        val method = WifiInfo::class.java.getMethod("getCurrentSecurityType")
        val value = method.invoke(info) as? Int
        value?.takeIf { it >= 0 }
    } catch (error: Exception) {
        null
    }

    private fun isSecureType(type: Int): Boolean = when (type) {
        WifiInfo.SECURITY_TYPE_OPEN,
        WifiInfo.SECURITY_TYPE_WEP,
        WifiInfo.SECURITY_TYPE_OWE,
        WifiInfo.SECURITY_TYPE_OSEN,
        WifiInfo.SECURITY_TYPE_UNKNOWN -> false
        else -> true
    }

    private fun securityLabel(type: Int): String = when (type) {
        WifiInfo.SECURITY_TYPE_OPEN -> "open"
        WifiInfo.SECURITY_TYPE_WEP -> "WEP"
        WifiInfo.SECURITY_TYPE_PSK -> "WPA/WPA2 Personal or WPA3"
        WifiInfo.SECURITY_TYPE_EAP -> "WPA/WPA2/WPA3 Enterprise"
        WifiInfo.SECURITY_TYPE_SAE -> "WPA3 Personal"
        WifiInfo.SECURITY_TYPE_OWE -> "Enhanced Open (OWE)"
        WifiInfo.SECURITY_TYPE_OSEN -> "OSEN"
        WifiInfo.SECURITY_TYPE_WAPI_PSK -> "WAPI PSK"
        WifiInfo.SECURITY_TYPE_WAPI_CERT -> "WAPI certificate"
        WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE -> "WPA3 Enterprise"
        WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT -> "WPA3 Enterprise 192-bit"
        WifiInfo.SECURITY_TYPE_DPP -> "Wi-Fi Easy Connect"
        WifiInfo.SECURITY_TYPE_PASSPOINT_R1_R2,
        WifiInfo.SECURITY_TYPE_PASSPOINT_R3 -> "Passpoint"
        else -> "security type $type"
    }

    // ------------------------------------------------------------ keep-alive

    fun keepAliveEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_KEEP_ALIVE, false)

    fun setKeepAlive(context: Context, enabled: Boolean): Pair<String, Boolean> {
        if (!enabled) {
            prefs(context).edit().putBoolean(KEY_KEEP_ALIVE, false).commit()
            return "Automatic keep-alive is off. Wireless debugging itself was not changed." to true
        }
        if (!canWrite(context)) return missingPermissionMessage() to false
        val network = inspectCurrentNetwork(context)
        if (!network.ok) {
            return "Keep-alive stays off: ${network.reason}" to false
        }
        if (!network.secure) {
            return "Keep-alive stays off: this Wi-Fi link is ${network.security}." to false
        }
        if (network.captive) {
            return "Keep-alive stays off: this Wi-Fi is behind a captive portal." to false
        }
        if (!network.trusted) {
            return "Keep-alive stays off: trust this Wi-Fi first, then turn keep-alive on." to false
        }
        val (message, success) = setSystemEnabled(context, true)
        if (!success) return "Keep-alive stays off: $message" to false
        prefs(context).edit()
            .putBoolean(KEY_KEEP_ALIVE, true)
            .putBoolean(KEY_TIMER_ACTIVE, false)
            .remove(KEY_TIMER_WALL_END)
            .remove(KEY_TIMER_MONO_END)
            .remove(KEY_TIMER_BOOTCOUNT)
            .putBoolean(KEY_OFF_OBLIGATION, false)
            .commit()
        return "Keep-alive is on for trusted Wi-Fi ${network.ssid} (${network.bssid}). " +
            "MAX will re-enable Wireless debugging after reboots and network drops on trusted Wi-Fi, " +
            "and turn it off on untrusted Wi-Fi." to true
    }

    // ---------------------------------------------------------------- timer

    fun timerActive(context: Context): Boolean =
        prefs(context).getBoolean(KEY_TIMER_ACTIVE, false)

    fun timerRemainingMs(context: Context): Long {
        val p = prefs(context)
        if (!p.getBoolean(KEY_TIMER_ACTIVE, false)) return 0L
        val wallEnd = p.getLong(KEY_TIMER_WALL_END, 0L)
        val monoEnd = p.getLong(KEY_TIMER_MONO_END, 0L)
        val storedBoot = p.getInt(KEY_TIMER_BOOTCOUNT, -1)
        val currentBoot = bootCount(context)
        val wallRemain = wallEnd - System.currentTimeMillis()
        val monoRemain = if (currentBoot >= 0 && currentBoot == storedBoot) {
            monoEnd - SystemClock.elapsedRealtime()
        } else {
            Long.MAX_VALUE
        }
        return minOf(wallRemain, monoRemain).coerceAtMost(MAX_TIMER_MS).coerceAtLeast(0L)
    }

    fun startTimer(context: Context, minutes: Int): Pair<String, Boolean> {
        val clean = minutes.coerceIn(1, MAX_TIMER_MINUTES)
        if (!canWrite(context)) return missingPermissionMessage() to false
        val (message, success) = setSystemEnabled(context, true)
        if (!success) return "Timer was not started: $message" to false
        val duration = clean * 60_000L
        val nowWall = System.currentTimeMillis()
        val p = prefs(context)
        p.edit()
            .putBoolean(KEY_TIMER_ACTIVE, true)
            .putLong(KEY_TIMER_WALL_END, nowWall + duration)
            .putLong(KEY_TIMER_MONO_END, SystemClock.elapsedRealtime() + duration)
            .putInt(KEY_TIMER_BOOTCOUNT, bootCount(context))
            .putBoolean(KEY_KEEP_ALIVE, false)
            .putBoolean(KEY_OFF_OBLIGATION, false)
            .commit()
        val end = SimpleDateFormat("HH:mm", Locale.US).format(Date(nowWall + duration))
        return "Wireless debugging is on and will turn off at $end (in $clean minute${if (clean == 1) "" else "s"}). " +
            "The timer turns off even after a reboot or network change." to true
    }

    fun stopTimer(context: Context): Pair<String, Boolean> {
        val p = prefs(context)
        if (!p.getBoolean(KEY_TIMER_ACTIVE, false)) {
            return "No Wireless debugging timer is running." to false
        }
        p.edit()
            .putBoolean(KEY_TIMER_ACTIVE, false)
            .remove(KEY_TIMER_WALL_END)
            .remove(KEY_TIMER_MONO_END)
            .remove(KEY_TIMER_BOOTCOUNT)
            .commit()
        return "Wireless debugging timer cancelled. Wireless debugging itself was left as it is." to true
    }

    // -------------------------------------------------------------- obligation

    fun offObligationPending(context: Context): Boolean =
        prefs(context).getBoolean(KEY_OFF_OBLIGATION, false)

    private fun clearOffObligation(context: Context) {
        val p = prefs(context)
        if (p.getBoolean(KEY_OFF_OBLIGATION, false)) {
            p.edit().putBoolean(KEY_OFF_OBLIGATION, false).commit()
        }
    }

    fun needsService(context: Context): Boolean {
        val p = prefs(context)
        return p.getBoolean(KEY_KEEP_ALIVE, false) ||
            p.getBoolean(KEY_TIMER_ACTIVE, false) ||
            p.getBoolean(KEY_OFF_OBLIGATION, false)
    }

    private fun bootCount(context: Context): Int = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)

    fun onBoot(context: Context) {
        if (!needsService(context)) return
        runCatching { tick(context) }
        runCatching { com.aura.live.keep.MaxGuardService.ensureRunning(context) }
    }

    /**
     * One idempotent reconciliation pass. Called by the guard service, after a
     * boot, and after settings actions. Returns a short change note or an
     * empty string when nothing changed. Never throws.
     */
    fun tick(context: Context): String {
        return try {
            reconcile(context)
        } catch (error: Exception) {
            "wireless tick failed: ${error.message ?: "unknown"}"
        }
    }

    private fun reconcile(context: Context): String {
        val p = prefs(context)
        val notes = ArrayList<String>()

        // 1. A timer expired earlier, possibly before a reboot or while MAX was
        //    not running. Finishing the switch-off obligation comes first.
        if (p.getBoolean(KEY_OFF_OBLIGATION, false)) {
            val system = readSystemEnabled(context)
            when (system) {
                false -> {
                    p.edit().putBoolean(KEY_OFF_OBLIGATION, false).commit()
                    notes.add("timer off-obligation satisfied: Wireless debugging is already off")
                }
                null -> notes.add("timer off-obligation pending: Android did not report the setting")
                true -> {
                    val (message, ok) = setSystemEnabled(context, false)
                    if (ok) {
                        notes.add("timer expired: Wireless debugging turned off")
                    } else {
                        notes.add("timer off-obligation pending: $message")
                    }
                }
            }
            if (p.getBoolean(KEY_OFF_OBLIGATION, false)) {
                return notes.joinToString("; ")
            }
        }

        // 2. An active timer keeps the switch on until the deadline and then
        //    creates an off-obligation that is retried until it succeeds.
        if (p.getBoolean(KEY_TIMER_ACTIVE, false)) {
            val remaining = timerRemainingMs(context)
            if (remaining <= 0L) {
                p.edit()
                    .putBoolean(KEY_TIMER_ACTIVE, false)
                    .remove(KEY_TIMER_WALL_END)
                    .remove(KEY_TIMER_MONO_END)
                    .remove(KEY_TIMER_BOOTCOUNT)
                    .putBoolean(KEY_OFF_OBLIGATION, true)
                    .commit()
                return reconcile(context)
            }
            val system = readSystemEnabled(context)
            if (system == false) {
                val (message, ok) = setSystemEnabled(context, true)
                if (ok) notes.add("timer active: Wireless debugging re-enabled")
                else notes.add("timer active but could not enable: $message")
            } else if (system == null) {
                notes.add("timer active: Android did not report the setting")
            }
            return notes.joinToString("; ")
        }

        // 3. Keep-alive only acts on a trusted, encrypted, non-captive Wi-Fi.
        //    On anything else it turns the switch off if it is on.
        if (p.getBoolean(KEY_KEEP_ALIVE, false)) {
            val network = inspectCurrentNetwork(context)
            val usable = network.ok && network.secure && !network.captive && network.trusted
            val system = readSystemEnabled(context)
            if (!usable) {
                if (system == true) {
                    val (message, ok) = setSystemEnabled(context, false)
                    if (ok) notes.add("keep-alive: untrusted or unreadable Wi-Fi, Wireless debugging turned off")
                    else notes.add("keep-alive off failed: $message")
                } else if (system == null) {
                    notes.add("keep-alive: Android did not report the setting")
                }
            } else if (system == false) {
                val (message, ok) = setSystemEnabled(context, true)
                if (ok) notes.add("keep-alive: Wireless debugging enabled on trusted Wi-Fi")
                else notes.add("keep-alive could not enable: $message")
            } else if (system == null) {
                notes.add("keep-alive: Android did not report the setting")
            }
            return notes.joinToString("; ")
        }
        return ""
    }

    // -------------------------------------------------------------- endpoint

    fun cachedEndpoint(context: Context): String? =
        prefs(context).getString(KEY_ENDPOINT, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    fun cachedEndpointAgeMs(context: Context): Long {
        val at = prefs(context).getLong(KEY_ENDPOINT_AT, 0L)
        if (at <= 0L) return -1L
        return (System.currentTimeMillis() - at).coerceAtLeast(0L)
    }

    fun rememberEndpoint(context: Context, endpoint: String) {
        prefs(context).edit()
            .putString(KEY_ENDPOINT, endpoint.trim())
            .putLong(KEY_ENDPOINT_AT, System.currentTimeMillis())
            .commit()
    }

    // ------------------------------------------------------------ tool action

    /**
     * Shared entry point for the voice tools. Every action is explicit,
     * idempotent, and reports the real result. Unknown actions fail closed.
     */
    fun performAction(
        context: Context,
        action: String,
        minutes: Int = 15,
        bssid: String = ""
    ): Pair<String, Boolean> {
        return try {
            when (action.trim().lowercase(Locale.US)) {
                "on" -> turnOn(context)
                "off" -> turnOff(context)
                "timer_on" -> startTimer(context, minutes)
                "timer_off" -> stopTimer(context)
                "discover" -> {
                    val result = WirelessAdbDiscovery.discover(context)
                    result.message to result.success
                }
                "keep_alive_on" -> setKeepAlive(context, true)
                "keep_alive_off" -> setKeepAlive(context, false)
                "trust_current" -> trustCurrentNetwork(context)
                "forget_trusted" -> forgetTrustedNetwork(
                    context,
                    bssid.trim().takeIf { it.isNotEmpty() }
                )
                else -> "Unknown wifi_adb action. Use on, off, timer_on, timer_off, " +
                    "discover, keep_alive_on, keep_alive_off, trust_current, or " +
                    "forget_trusted." to false
            }
        } catch (error: Exception) {
            "Wireless ADB action failed: ${error.message ?: "unknown error"}" to false
        } finally {
            runCatching { com.aura.live.keep.MaxGuardService.reconcileRunning(context) }
        }
    }

    // ---------------------------------------------------------------- summary

    fun remainingLabel(ms: Long): String {
        if (ms <= 0L) return "none"
        val totalMinutes = (ms + 59_999L) / 60_000L
        val hours = totalMinutes / 60L
        val minutes = totalMinutes % 60L
        return when {
            hours > 0L && minutes > 0L -> "${hours}h ${minutes}m"
            hours > 0L -> "${hours}h"
            else -> "${minutes}m"
        }
    }

    fun statusText(context: Context): String {
        val system = readSystemEnabled(context)
        val canWrite = canWrite(context)
        val network = inspectCurrentNetwork(context)
        val p = prefs(context)
        val keepAlive = p.getBoolean(KEY_KEEP_ALIVE, false)
        val timerOn = p.getBoolean(KEY_TIMER_ACTIVE, false)
        val obligation = p.getBoolean(KEY_OFF_OBLIGATION, false)
        val trustedList = trustedNetworks(context)
        val endpoint = cachedEndpoint(context)
        val endpointAge = cachedEndpointAgeMs(context)

        val wifiLine = when {
            network.ok -> buildString {
                append(network.ssid).append(" (").append(network.bssid).append(") · ")
                append(network.security)
                when {
                    network.captive -> append(" · captive portal")
                    !network.secure -> append(" · open/insecure")
                    network.trusted -> append(" · trusted")
                    else -> append(" · not trusted")
                }
            }
            else -> "unavailable: ${network.reason}"
        }
        val timerLine = when {
            !timerOn -> "off"
            else -> {
                val remain = timerRemainingMs(context)
                if (remain <= 0L) "expired (switch-off pending)"
                else "${remainingLabel(remain)} left, ends at " +
                    SimpleDateFormat("HH:mm", Locale.US)
                        .format(Date(System.currentTimeMillis() + remain))
            }
        }
        val endpointLine = if (endpoint.isNullOrBlank()) {
            "none cached"
        } else {
            val ageMin = if (endpointAge >= 0L) endpointAge / 60_000L else 0L
            "$endpoint (checked ${ageMin}m ago)"
        }
        return buildString {
            append("Wireless debugging (Android): ")
            append(when (system) { true -> "on"; false -> "off"; null -> "unknown" })
            append('\n')
            append("Secure settings permission: ")
            append(if (canWrite) "granted" else "missing (one-time adb grant required)")
            append('\n')
            append("Wi-Fi: ").append(wifiLine).append('\n')
            append("Automatic keep-alive: ").append(if (keepAlive) "on" else "off").append('\n')
            append("Timer: ").append(timerLine).append('\n')
            append("Pending switch-off: ").append(if (obligation) "yes" else "no").append('\n')
            append("Trusted Wi-Fi networks: ").append(trustedList.size)
            if (trustedList.isNotEmpty()) {
                append(" (")
                append(trustedList.take(3).joinToString(", ") { "${it.ssid} ${it.bssid}" })
                if (trustedList.size > 3) append(", +${trustedList.size - 3} more")
                append(')')
            }
            append('\n')
            append("Loopback ADB endpoint: ").append(endpointLine)
        }
    }
}
