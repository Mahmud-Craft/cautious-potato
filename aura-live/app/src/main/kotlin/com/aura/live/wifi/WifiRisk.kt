package com.aura.live.wifi

import android.net.wifi.ScanResult
import android.os.Build
import java.util.Locale

/** Security advertised by a scanned access point. */
enum class WifiSecurity {
    OPEN,
    ENHANCED_OPEN,
    WEP,
    WPA,
    WPA2,
    WPA3,
    ENTERPRISE,
    UNKNOWN
}

/** Result of MAX's checks for one network. */
enum class WifiVerdict {
    SAFE,
    CHECKING,
    CONNECTED,
    REJECTED
}

data class WifiCandidate(
    val ssid: String,
    val bssid: String,
    val security: WifiSecurity,
    val rssi: Int,
    val frequency: Int,
    val capabilities: String
) {
    val isFree: Boolean
        get() = security == WifiSecurity.OPEN || security == WifiSecurity.ENHANCED_OPEN

    val securityLabel: String
        get() = when (security) {
            WifiSecurity.OPEN -> "Open (unencrypted)"
            WifiSecurity.ENHANCED_OPEN -> "Enhanced Open (OWE)"
            WifiSecurity.WEP -> "WEP"
            WifiSecurity.WPA -> "WPA"
            WifiSecurity.WPA2 -> "WPA2"
            WifiSecurity.WPA3 -> "WPA3"
            WifiSecurity.ENTERPRISE -> "Enterprise"
            WifiSecurity.UNKNOWN -> "Unknown security"
        }
}

data class WifiChecked(
    val candidate: WifiCandidate,
    val verdict: WifiVerdict,
    val reasons: List<String>,
    val warnings: List<String>,
    val score: Int
)

/**
 * Local heuristics for spotting risky free Wi-Fi before MAX asks Android to
 * connect, plus live checks after association (in SafeWifiManager).
 *
 * These checks are deliberately conservative and explain every rejection.
 * They are best-effort signals, not proof that a network is safe: an evil twin
 * can imitate almost any scan-time attribute. That is why live captive-portal,
 * DNS and TLS checks run before the connection is kept.
 */
object WifiRisk {

    private val MAC = Regex("^([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}$")
    private val BAIT_NAMES = listOf(
        "freewifi",
        "freeinternet",
        "publicwifi",
        "openwifi",
        "freehotspot",
        "wififree",
        "internetgratis",
        "gratiswifi",
        "freenetwifi",
        "clickforwifi",
        "connectfree"
    )

    fun securityOf(capabilities: String): WifiSecurity {
        val caps = capabilities.uppercase(Locale.US)
        val hasWep = caps.contains("WEP")
        val hasEnterprise = caps.contains("EAP") || caps.contains("802.1X") ||
            caps.contains("WPA2-ENT") || caps.contains("WPA3-ENT")
        val hasWpa3 = caps.contains("WPA3") || caps.contains("SAE")
        val hasOwe = caps.contains("OWE")
        val hasWpa2 = caps.contains("WPA2") || caps.contains("RSN") ||
            caps.contains("CCMP") || caps.contains("TKIP")
        val hasWpa = caps.contains("WPA-") || caps.contains("WPA_") ||
            caps.contains("WPA-PSK")
        val hasUnknown = caps.contains("WAPI")

        return when {
            hasWep -> WifiSecurity.WEP
            hasEnterprise -> WifiSecurity.ENTERPRISE
            hasWpa3 -> WifiSecurity.WPA3
            hasOwe -> WifiSecurity.ENHANCED_OPEN
            hasWpa2 -> WifiSecurity.WPA2
            hasWpa -> WifiSecurity.WPA
            hasUnknown -> WifiSecurity.UNKNOWN
            else -> WifiSecurity.OPEN
        }
    }

    fun parseResults(results: List<ScanResult>): List<WifiCandidate> {
        val byKey = LinkedHashMap<String, WifiCandidate>()
        for (result in results) {
            val ssid = result.SSID ?: ""
            val bssid = result.BSSID ?: ""
            val caps = result.capabilities ?: ""
            val candidate = WifiCandidate(
                ssid = ssid,
                bssid = bssid.uppercase(Locale.US),
                security = securityOf(caps),
                rssi = result.level,
                frequency = result.frequency,
                capabilities = caps
            )
            val key = candidate.ssid + "|" + candidate.bssid
            val previous = byKey[key]
            if (previous == null || candidate.rssi > previous.rssi) {
                byKey[key] = candidate
            }
        }
        return byKey.values.toList()
    }

    fun evaluate(target: WifiCandidate, all: List<WifiCandidate>): WifiChecked {
        val reasons = ArrayList<String>()
        val warnings = ArrayList<String>()
        val scored = ArrayList<String>()
        var score = 0
        val caps = target.capabilities.uppercase(Locale.US)
        val ssid = target.ssid

        if (!target.isFree) {
            reasons += "Password-protected network (not free)"
        }
        if (ssid.isBlank() || ssid.equals(target.bssid, ignoreCase = true)) {
            reasons += "Hidden SSID"
        }
        if (hasHiddenCharacters(ssid)) {
            reasons += "SSID contains hidden or control characters"
        }
        if (target.security == WifiSecurity.ENHANCED_OPEN && Build.VERSION.SDK_INT < 29) {
            reasons += "Enhanced Open needs Android 10 or newer"
        }

        if (!MAC.matches(target.bssid)) {
            reasons += "Missing or invalid BSSID"
        } else {
            val first = target.bssid.substringBefore(':').toIntOrNull(16) ?: 0
            if (target.bssid == "00:00:00:00:00:00") {
                reasons += "All-zero BSSID"
            }
            if (first and 0x01 != 0) {
                reasons += "Multicast BSSID"
            }
            if (first and 0x02 != 0) {
                reasons += "Locally administered BSSID (often used by a spoofed access point)"
                score += 5
            }
        }

        if (caps.contains("IBSS") || caps.contains("ADHOC") || caps.contains("AD-HOC")) {
            reasons += "Ad-hoc or peer-to-peer network, not a normal hotspot"
        }

        val sameName = all.filter {
            it.ssid.isNotBlank() &&
                it.ssid.trim().equals(ssid.trim(), ignoreCase = true)
        }
        val distinctBssids = sameName.map { it.bssid.uppercase(Locale.US) }.toSet()
        if (distinctBssids.size > 1) {
            val vendorPrefixes = distinctBssids
                .filter { MAC.matches(it) && (it.substringBefore(':').toIntOrNull(16)
                    ?.and(0x02) == 0) }
                .map { it.take(8) }
                .toSet()
            if (vendorPrefixes.size > 1) {
                reasons += "Same name is broadcast by access points with different " +
                    "hardware vendors (possible evil twin)"
                score += 5
            } else {
                warnings += "Same name is broadcast by ${distinctBssids.size} access " +
                    "points; common in large venues, but confirm it is the venue's network"
                scored += "several access points share this name"
                score += 1
            }
        }
        val securityTypes = sameName.map { it.security }.toSet()
        if (securityTypes.size > 1) {
            reasons += "Same name advertises different security types (possible evil twin)"
            score += 5
        }
        val aliases = all
            .filter { it.bssid.equals(target.bssid, ignoreCase = true) && it.ssid.isNotBlank() }
            .map { it.ssid.trim() }
            .toSet()
        if (aliases.size > 1) {
            warnings += "One access point advertises multiple network names"
            scored += "one access point advertises several names"
            score += 1
        }

        if (target.rssi < -85) {
            reasons += "Signal too weak for reliable checks (${target.rssi} dBm)"
        }

        val normalized = ssid.lowercase(Locale.US)
            .replace(Regex("[\\s_\\-]+"), "")
        if (normalized.isNotEmpty() && BAIT_NAMES.any { normalized.contains(it) }) {
            warnings += "Generic “free Wi-Fi” lure name, commonly imitated by rogue hotspots"
            scored += "generic free-Wi-Fi lure name"
            score += 2
        }
        if (caps.contains("WPS")) {
            warnings += "WPS is enabled on this access point"
            scored += "WPS enabled"
            score += 1
        }
        if (target.security == WifiSecurity.ENHANCED_OPEN) {
            warnings += "Encrypted open network (OWE) — no password, but the link is encrypted"
        } else if (target.security == WifiSecurity.OPEN) {
            warnings += "Open Wi-Fi — traffic is not encrypted at the link layer"
        }

        if (reasons.isEmpty() && score >= 3) {
            reasons += "Multiple risk indicators: " + scored.joinToString(", ")
        }

        return WifiChecked(
            candidate = target,
            verdict = if (reasons.isEmpty()) WifiVerdict.SAFE else WifiVerdict.REJECTED,
            reasons = reasons,
            warnings = warnings,
            score = score
        )
    }

    fun compare(a: WifiChecked, b: WifiChecked): Int {
        val byScore = a.score.compareTo(b.score)
        if (byScore != 0) return byScore
        return b.candidate.rssi.compareTo(a.candidate.rssi)
    }

    private fun hasHiddenCharacters(text: String): Boolean = text.any { ch ->
        val code = ch.code
        code < 0x20 || code == 0x7F ||
            code in 0x200B..0x200F ||
            code in 0x202A..0x202E ||
            code in 0x2060..0x206F ||
            code == 0xFEFF ||
            code in 0xE0000..0xE007F
    }
}
