package com.aura.live.wifi

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.aura.live.core.Prefs
import com.aura.live.data.Logs
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

/**
 * Safe free Wi-Fi: scans nearby open networks, rejects risky candidates with
 * concrete reasons, asks Android to connect to the best remaining one, and
 * keeps the connection only if live checks pass.
 *
 * Android rules are respected on purpose:
 *  - On Android 10+ a connection is requested with WifiNetworkSpecifier and
 *    the system shows its own approval dialog. MAX never uses the removed
 *    silent addNetwork/enableNetwork path on those releases.
 *  - On Android 8-9 (API 26-28) the legacy addNetwork path is used only after
 *    the user turns the feature on.
 *  - The request is held while the feature is on and MAX is running, so the
 *    connection stays up without pretending to be a persistent system setting.
 *  - A network that passes is described as "no obvious risk found", never as
 *    guaranteed safe. Open Wi-Fi is still unencrypted.
 */
object SafeWifiManager {

    enum class Stage {
        OFF,
        NEEDS_PERMISSION,
        NEEDS_LOCATION,
        NEEDS_WIFI,
        READY,
        SCANNING,
        CONNECTING,
        CHECKING,
        CONNECTED,
        NO_SAFE,
        ERROR
    }

    data class Row(
        val ssid: String,
        val bssid: String,
        val securityLabel: String,
        val signalDbm: Int,
        val verdict: WifiVerdict,
        val reasons: List<String>,
        val warnings: List<String>,
        val note: String
    )

    data class UiState(
        val enabled: Boolean,
        val stage: Stage,
        val status: String,
        val rows: List<Row>,
        val connectedSsid: String?,
        val lastScanAt: Long,
        val scannedFree: Int,
        val passedPreChecks: Int,
        val rejectedCount: Int
    )

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "max-safe-wifi").apply { isDaemon = true }
    }

    @Volatile
    private var ui = UiState(
        enabled = false,
        stage = Stage.OFF,
        status = "Off",
        rows = emptyList(),
        connectedSsid = null,
        lastScanAt = 0L,
        scannedFree = 0,
        passedPreChecks = 0,
        rejectedCount = 0
    )

    @Volatile
    private var listener: ((UiState) -> Unit)? = null

    private var appContext: Context? = null
    private var session = 0
    private var requestCallback: ConnectivityManager.NetworkCallback? = null
    private var currentNetwork: Network? = null
    private var boundNetwork: Network? = null
    private var legacyNetId = -1
    private var lastAutoAttemptAt = 0L

    fun state(): UiState = ui

    /** The settings page sets one listener while it is alive. */
    fun observe(listener: ((UiState) -> Unit)?) {
        this.listener = listener
    }

    fun requiredPermissions(): List<String> {
        val list = ArrayList<String>(3)
        list.add(Manifest.permission.ACCESS_FINE_LOCATION)
        list.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) {
            list.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        return list
    }

    fun missingPermissions(context: Context): List<String> =
        requiredPermissions().filter {
            context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }

    fun locationEnabled(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return@runCatching true
        if (Build.VERSION.SDK_INT >= 28) {
            manager.isLocationEnabled
        } else {
            manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }.getOrDefault(false)

    fun wifiEnabled(context: Context): Boolean = runCatching {
        val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wifi?.isWifiEnabled == true
    }.getOrDefault(false)

    /**
     * Bring the manager in line with the saved switch and current permissions.
     * Starts an automatic scan/connect when the feature is on and idle.
     */
    fun sync(context: Context) {
        val app = context.applicationContext
        configure(app)
        val enabled = Prefs(app).freeWifiOn()
        if (!enabled) {
            if (ui.enabled || ui.stage != Stage.OFF) stopAndOff(app)
            return
        }
        val missing = missingPermissions(app)
        if (missing.isNotEmpty()) {
            cancelAndRelease(app)
            setState(
                ui.copy(
                    enabled = true,
                    stage = Stage.NEEDS_PERMISSION,
                    status = "Allow Nearby Wi-Fi and precise Location to scan free Wi-Fi networks.",
                    rows = emptyList(),
                    connectedSsid = null,
                    scannedFree = 0,
                    passedPreChecks = 0,
                    rejectedCount = 0
                )
            )
            return
        }
        if (!locationEnabled(app)) {
            cancelAndRelease(app)
            setState(
                ui.copy(
                    enabled = true,
                    stage = Stage.NEEDS_LOCATION,
                    status = "Turn on Location to scan nearby Wi-Fi (Android requires it).",
                    rows = emptyList(),
                    connectedSsid = null,
                    scannedFree = 0,
                    passedPreChecks = 0,
                    rejectedCount = 0
                )
            )
            return
        }
        if (!wifiEnabled(app)) {
            cancelAndRelease(app)
            setState(
                ui.copy(
                    enabled = true,
                    stage = Stage.NEEDS_WIFI,
                    status = "Wi-Fi is off. Turn on Wi-Fi to scan nearby networks.",
                    rows = emptyList(),
                    connectedSsid = null,
                    scannedFree = 0,
                    passedPreChecks = 0,
                    rejectedCount = 0
                )
            )
            return
        }
        if (ui.enabled && ui.stage in ACTIVE) return
        if (ui.enabled && ui.stage == Stage.READY) return
        val now = System.currentTimeMillis()
        if ((ui.stage == Stage.ERROR || ui.stage == Stage.NO_SAFE) &&
            now - lastAutoAttemptAt < 20_000L
        ) {
            return
        }
        startScanInternal(app, autoConnect = true, manual = false)
    }

    /** Manual "Scan now": runs immediately and tries the best safe network. */
    fun scanNow(context: Context) {
        val app = context.applicationContext
        configure(app)
        if (!Prefs(app).freeWifiOn()) {
            setState(
                ui.copy(
                    enabled = false,
                    stage = Stage.OFF,
                    status = "Off",
                    connectedSsid = null
                )
            )
            return
        }
        if (missingPermissions(app).isNotEmpty()) {
            cancelAndRelease(app)
            setState(
                ui.copy(
                    enabled = true,
                    stage = Stage.NEEDS_PERMISSION,
                    status = "Allow Nearby Wi-Fi and precise Location to scan free Wi-Fi networks.",
                    connectedSsid = null
                )
            )
            return
        }
        if (!locationEnabled(app)) {
            cancelAndRelease(app)
            setState(
                ui.copy(
                    enabled = true,
                    stage = Stage.NEEDS_LOCATION,
                    status = "Turn on Location to scan nearby Wi-Fi (Android requires it).",
                    connectedSsid = null
                )
            )
            return
        }
        if (!wifiEnabled(app)) {
            cancelAndRelease(app)
            setState(
                ui.copy(
                    enabled = true,
                    stage = Stage.NEEDS_WIFI,
                    status = "Wi-Fi is off. Turn on Wi-Fi to scan nearby networks.",
                    connectedSsid = null
                )
            )
            return
        }
        startScanInternal(app, autoConnect = true, manual = true)
    }

    /** Cancel a scan or release the current connection, keeping the switch on. */
    fun stop(context: Context) {
        val app = context.applicationContext
        configure(app)
        session++
        releaseConnection(app)
        setState(
            ui.copy(
                enabled = ui.enabled && Prefs(app).freeWifiOn(),
                stage = if (ui.enabled && Prefs(app).freeWifiOn()) Stage.READY else Stage.OFF,
                status = if (ui.enabled && Prefs(app).freeWifiOn()) {
                    "Disconnected. Tap Scan now to search again."
                } else {
                    "Off"
                },
                rows = emptyList(),
                connectedSsid = null,
                scannedFree = 0,
                passedPreChecks = 0,
                rejectedCount = 0
            )
        )
        Logs.add("wifi", "stopped by user")
    }

    /** Called when the task really finishes; the saved switch is untouched. */
    fun shutdown(context: Context) {
        val app = context.applicationContext
        configure(app)
        session++
        releaseConnection(app)
        setState(
            ui.copy(
                enabled = false,
                stage = Stage.OFF,
                status = "Stopped. Open MAX to scan again.",
                connectedSsid = null
            )
        )
    }

    fun openWifiSettingsIntent(context: Context): android.content.Intent {
        val intent = android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return intent
    }

    fun openLocationSettingsIntent(context: Context): android.content.Intent {
        val intent = android.content.Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return intent
    }

    private fun configure(app: Context) {
        appContext = app.applicationContext
    }

    private fun stopAndOff(app: Context) {
        session++
        releaseConnection(app)
        setState(
            UiState(
                enabled = false,
                stage = Stage.OFF,
                status = "Off",
                rows = emptyList(),
                connectedSsid = null,
                lastScanAt = 0L,
                scannedFree = 0,
                passedPreChecks = 0,
                rejectedCount = 0
            )
        )
        Logs.add("wifi", "feature off")
    }

    private fun cancelAndRelease(app: Context) {
        session++
        releaseConnection(app)
        currentNetwork = null
    }

    private fun startScanInternal(app: Context, autoConnect: Boolean, manual: Boolean) {
        val mySession = ++session
        releaseConnection(app)
        lastAutoAttemptAt = System.currentTimeMillis()
        setState(
            ui.copy(
                enabled = true,
                stage = Stage.SCANNING,
                status = "Scanning nearby free Wi-Fi networks…",
                connectedSsid = null
            )
        )
        worker.execute {
            val outcome = try {
                scanBlocking(app)
            } catch (error: SecurityException) {
                ScanOutcome(emptyList(), false, "permission")
            } catch (error: Throwable) {
                Logs.add("wifi", "scan error ${error.javaClass.simpleName}")
                ScanOutcome(emptyList(), false, "error")
            }
            main.post {
                if (mySession != session || !ui.enabled) return@post
                handleScanOutcome(app, mySession, outcome, autoConnect, manual)
            }
        }
    }

    private data class ScanOutcome(
        val results: List<android.net.wifi.ScanResult>,
        val fresh: Boolean,
        val note: String?
    )

    @Suppress("DEPRECATION")
    private fun scanBlocking(app: Context): ScanOutcome {
        val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return ScanOutcome(emptyList(), false, "error")
        if (!wifi.isWifiEnabled) return ScanOutcome(emptyList(), false, "wifi_off")
        var results = runCatching { wifi.scanResults }.getOrNull().orEmpty()
        val beforeLatest = results.maxOfOrNull { it.timestamp } ?: 0L
        val started = try {
            wifi.startScan()
        } catch (error: SecurityException) {
            return ScanOutcome(emptyList(), false, "permission")
        }
        val deadline = SystemClock.elapsedRealtime() + 4_500L
        while (SystemClock.elapsedRealtime() < deadline) {
            val latest = results.maxOfOrNull { it.timestamp } ?: 0L
            if (results.isNotEmpty() && latest > beforeLatest) break
            if (!started && results.isNotEmpty()) break
            try {
                Thread.sleep(350L)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            results = runCatching { wifi.scanResults }.getOrNull().orEmpty()
        }
        if (results.isEmpty()) {
            try {
                Thread.sleep(500L)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            results = runCatching { wifi.scanResults }.getOrNull().orEmpty()
        }
        val latest = results.maxOfOrNull { it.timestamp } ?: 0L
        val fresh = latest > beforeLatest
        val note = when {
            !started && results.isNotEmpty() -> "throttled"
            !started && results.isEmpty() -> "throttled_empty"
            !fresh && results.isNotEmpty() -> "cached"
            else -> null
        }
        return ScanOutcome(results, fresh, note)
    }

    private fun handleScanOutcome(
        app: Context,
        mySession: Int,
        outcome: ScanOutcome,
        autoConnect: Boolean,
        manual: Boolean
    ) {
        when (outcome.note) {
            "permission" -> {
                setState(
                    ui.copy(
                        enabled = true,
                        stage = Stage.NEEDS_PERMISSION,
                        status = "Wi-Fi permission is required to scan nearby networks.",
                        rows = emptyList(),
                        connectedSsid = null
                    )
                )
                return
            }
            "wifi_off" -> {
                setState(
                    ui.copy(
                        enabled = true,
                        stage = Stage.NEEDS_WIFI,
                        status = "Wi-Fi is off. Turn on Wi-Fi to scan nearby networks.",
                        rows = emptyList(),
                        connectedSsid = null
                    )
                )
                return
            }
            "error" -> {
                setState(
                    ui.copy(
                        enabled = true,
                        stage = Stage.ERROR,
                        status = "Android did not return scan results. Try again.",
                        rows = emptyList(),
                        connectedSsid = null
                    )
                )
                return
            }
        }
        if (outcome.results.isEmpty()) {
            setState(
                ui.copy(
                    enabled = true,
                    stage = if (outcome.note == "throttled_empty") Stage.ERROR else Stage.NO_SAFE,
                    status = if (outcome.note == "throttled_empty") {
                        "Android throttled the scan and there are no cached results. Wait a minute and try again."
                    } else {
                        "No free (open) Wi-Fi networks were found nearby."
                    },
                    rows = emptyList(),
                    connectedSsid = null,
                    lastScanAt = System.currentTimeMillis(),
                    scannedFree = 0,
                    passedPreChecks = 0,
                    rejectedCount = 0
                )
            )
            Logs.add("wifi", "scan: no results")
            return
        }

        val all = WifiRisk.parseResults(outcome.results)
        val free = all.filter {
            it.isFree && it.ssid.isNotBlank() &&
                !it.ssid.equals(it.bssid, ignoreCase = true)
        }
        val checked = free.map { WifiRisk.evaluate(it, all) }
            .sortedWith { a, b -> WifiRisk.compare(a, b) }
        val rows = checked.map { it.toRow() }
        val safe = checked.filter { it.verdict == WifiVerdict.SAFE }
        val passedCount = safe.size
        val rejectedCount = checked.size - passedCount
        val throttleNote = if (outcome.note == "throttled" || outcome.note == "cached") {
            "Fresh scan results were not available, so recent cached results were used. "
        } else {
            ""
        }
        val now = System.currentTimeMillis()

        if (safe.isEmpty()) {
            val status = if (free.isEmpty()) {
                "${throttleNote}No free (open) Wi-Fi networks were found nearby."
            } else {
                "${throttleNote}Found ${free.size} free network(s); none passed the safety checks. Unsafe networks were discarded."
            }
            setState(
                ui.copy(
                    enabled = true,
                    stage = Stage.NO_SAFE,
                    status = status,
                    rows = rows,
                    connectedSsid = null,
                    lastScanAt = now,
                    scannedFree = free.size,
                    passedPreChecks = 0,
                    rejectedCount = rejectedCount
                )
            )
            Logs.add("wifi", "scan: ${all.size} total, ${free.size} free, 0 passed")
            return
        }

        val top = safe.first().candidate
        setState(
            ui.copy(
                enabled = true,
                stage = if (autoConnect) Stage.CONNECTING else Stage.READY,
                status = if (autoConnect) {
                    "${throttleNote}Found ${free.size} free network(s); trying the safest candidate “${top.ssid}”…"
                } else {
                    "${throttleNote}Found ${free.size} free network(s); ${safe.size} passed pre-checks."
                },
                rows = rows,
                connectedSsid = null,
                lastScanAt = now,
                scannedFree = free.size,
                passedPreChecks = passedCount,
                rejectedCount = rejectedCount
            )
        )
        Logs.add("wifi", "scan: ${all.size} total, ${free.size} free, ${safe.size} passed")
        if (autoConnect) {
            attemptConnect(app, mySession, safe, 0)
        }
    }

    private fun attemptConnect(
        app: Context,
        mySession: Int,
        candidates: List<WifiChecked>,
        index: Int
    ) {
        if (mySession != session || !ui.enabled) return
        if (index >= candidates.size) {
            setState(
                ui.copy(
                    enabled = true,
                    stage = Stage.NO_SAFE,
                    status = "No free network passed the live checks. Unsafe networks were discarded.",
                    connectedSsid = null
                )
            )
            return
        }
        val checked = candidates[index]
        val candidate = checked.candidate
        releaseConnection(app)
        updateRow(candidate, WifiVerdict.CHECKING, emptyList(), "Connecting…")
        setState(
            ui.copy(
                enabled = true,
                stage = Stage.CONNECTING,
                status = "Asking Android to connect to “${candidate.ssid}”… Approve Android's system dialog.",
                connectedSsid = null
            )
        )
        if (Build.VERSION.SDK_INT >= 29) {
            modernConnect(app, mySession, candidates, index)
        } else {
            legacyConnect(app, mySession, candidates, index)
        }
    }

    @android.annotation.TargetApi(29)
    private fun modernConnect(
        app: Context,
        mySession: Int,
        candidates: List<WifiChecked>,
        index: Int
    ) {
        val checked = candidates[index]
        val candidate = checked.candidate
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            connectFailed(app, mySession, checked, "Connectivity service unavailable")
            return
        }
        val mac = try {
            MacAddress.fromString(candidate.bssid)
        } catch (error: IllegalArgumentException) {
            connectFailed(app, mySession, checked, "Invalid BSSID")
            return
        }
        val specBuilder = WifiNetworkSpecifier.Builder()
            .setSsid(candidate.ssid)
            .setBssid(mac)
        if (checked.candidate.security == WifiSecurity.ENHANCED_OPEN) {
            specBuilder.setIsEnhancedOpen(true)
        }
        val specifier = specBuilder.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .setNetworkSpecifier(specifier)
            .build()

        var callbackRef: ConnectivityManager.NetworkCallback? = null
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post {
                    if (mySession != session || !ui.enabled) return@post
                    if (requestCallback == null || requestCallback !== callbackRef) return@post
                    currentNetwork = network
                    onNetworkAvailable(app, mySession, candidates, index, network)
                }
            }

            override fun onUnavailable() {
                main.post {
                    if (mySession != session) return@post
                    if (requestCallback == null || requestCallback !== callbackRef) return@post
                    releaseNetworkOnly(app)
                    updateRow(
                        candidate,
                        WifiVerdict.REJECTED,
                        listOf("Android did not approve or could not find this network"),
                        "Not connected"
                    )
                    setState(
                        ui.copy(
                            enabled = true,
                            stage = Stage.ERROR,
                            status = "Android did not approve or could not find “${candidate.ssid}”. No connection was made.",
                            connectedSsid = null
                        )
                    )
                }
            }

            override fun onLost(network: Network) {
                main.post {
                    if (mySession != session) return@post
                    if (requestCallback == null || requestCallback !== callbackRef) return@post
                    requestCallback = null
                    currentNetwork = null
                    boundNetwork = null
                    unregisterCallback(app, callbackRef)
                    runCatching { cm.bindProcessToNetwork(null) }
                    updateRow(
                        candidate,
                        WifiVerdict.REJECTED,
                        listOf("Connection was lost"),
                        "Disconnected"
                    )
                    setState(
                        ui.copy(
                            enabled = true,
                            stage = Stage.ERROR,
                            status = "The connection to “${candidate.ssid}” was lost.",
                            connectedSsid = null
                        )
                    )
                }
            }
        }
        callbackRef = callback
        requestCallback = callback
        try {
            cm.requestNetwork(request, callback, 45_000)
        } catch (error: SecurityException) {
            requestCallback = null
            currentNetwork = null
            if (missingPermissions(app).isNotEmpty()) {
                updateRow(
                    candidate,
                    WifiVerdict.REJECTED,
                    listOf("Wi-Fi permission missing"),
                    "Not connected"
                )
                setState(
                    ui.copy(
                        enabled = true,
                        stage = Stage.NEEDS_PERMISSION,
                        status = "Wi-Fi permission is required to connect. Grant it in Settings.",
                        connectedSsid = null
                    )
                )
            } else {
                connectFailed(app, mySession, checked, "Android refused the Wi-Fi request")
            }
        } catch (error: Exception) {
            requestCallback = null
            currentNetwork = null
            connectFailed(
                app,
                mySession,
                checked,
                error.message?.takeIf { it.isNotBlank() } ?: "Request failed"
            )
        }
    }

    private fun onNetworkAvailable(
        app: Context,
        mySession: Int,
        candidates: List<WifiChecked>,
        index: Int,
        network: Network
    ) {
        val checked = candidates[index]
        val candidate = checked.candidate
        updateRow(candidate, WifiVerdict.CHECKING, emptyList(), "Running live checks…")
        setState(
            ui.copy(
                enabled = true,
                stage = Stage.CHECKING,
                status = "Connected to “${candidate.ssid}”. Checking captive portal, proxy, DNS and HTTPS/TLS…",
                connectedSsid = null
            )
        )
        worker.execute {
            val validation = validateNetwork(app, network, candidate)
            main.post {
                if (mySession != session || !ui.enabled) return@post
                if (requestCallback == null || currentNetwork != network) return@post
                if (validation.passed) {
                    val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    val bound = runCatching {
                        cm?.bindProcessToNetwork(network) == true
                    }.getOrDefault(false)
                    boundNetwork = if (bound) network else null
                    updateRow(
                        candidate,
                        WifiVerdict.CONNECTED,
                        emptyList(),
                        if (bound) "Live checks passed · MAX traffic routed through this network"
                        else "Live checks passed"
                    )
                    setState(
                        ui.copy(
                            enabled = true,
                            stage = Stage.CONNECTED,
                            status = "Connected to “${candidate.ssid}”. Checks passed — no obvious risk found, but open Wi-Fi is still unencrypted.",
                            connectedSsid = candidate.ssid
                        )
                    )
                    Logs.add("wifi", "connected after live checks")
                } else {
                    releaseNetworkOnly(app)
                    updateRow(
                        candidate,
                        WifiVerdict.REJECTED,
                        listOf(validation.detail),
                        "Rejected after live checks"
                    )
                    if (index + 1 < candidates.size) {
                        main.postDelayed({
                            if (mySession == session && ui.enabled) {
                                attemptConnect(app, mySession, candidates, index + 1)
                            }
                        }, 500L)
                    } else {
                        setState(
                            ui.copy(
                                enabled = true,
                                stage = Stage.NO_SAFE,
                                status = "No free network passed the live checks. ${validation.detail}. Unsafe networks were discarded.",
                                connectedSsid = null
                            )
                        )
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun legacyConnect(
        app: Context,
        mySession: Int,
        candidates: List<WifiChecked>,
        index: Int
    ) {
        val checked = candidates[index]
        val candidate = checked.candidate
        val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifi == null) {
            connectFailed(app, mySession, checked, "Wi-Fi service unavailable")
            return
        }
        if (!wifi.isWifiEnabled) {
            setState(
                ui.copy(
                    enabled = true,
                    stage = Stage.NEEDS_WIFI,
                    status = "Wi-Fi is off. Turn on Wi-Fi to connect.",
                    connectedSsid = null
                )
            )
            return
        }
        if (candidate.security == WifiSecurity.ENHANCED_OPEN) {
            connectFailed(app, mySession, checked, "Enhanced Open needs Android 10 or newer")
            return
        }
        val config = WifiConfiguration()
        config.SSID = "\"" + candidate.ssid
            .replace("\\", "\\\\")
            .replace("\"", "\\\"") + "\""
        config.BSSID = candidate.bssid
        config.allowedKeyManagement.clear()
        config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
        val netId = try {
            wifi.addNetwork(config)
        } catch (error: SecurityException) {
            if (missingPermissions(app).isNotEmpty()) {
                updateRow(
                    candidate,
                    WifiVerdict.REJECTED,
                    listOf("Wi-Fi permission missing"),
                    "Not connected"
                )
                setState(
                    ui.copy(
                        enabled = true,
                        stage = Stage.NEEDS_PERMISSION,
                        status = "Wi-Fi permission is required to connect. Grant it in Settings.",
                        connectedSsid = null
                    )
                )
                return
            }
            -1
        } catch (error: Exception) {
            -1
        }
        if (netId == -1) {
            connectFailed(app, mySession, checked, "Android refused to add this open network")
            return
        }
        legacyNetId = netId
        runCatching { wifi.disconnect() }
        runCatching { wifi.enableNetwork(netId, true) }
        runCatching { wifi.reconnect() }
        updateRow(candidate, WifiVerdict.CHECKING, emptyList(), "Waiting for Android to connect…")
        setState(
            ui.copy(
                enabled = true,
                stage = Stage.CHECKING,
                status = "Connecting to “${candidate.ssid}” and checking captive portal, proxy, DNS and HTTPS/TLS…",
                connectedSsid = null
            )
        )
        worker.execute {
            var target: Network? = null
            val deadline = SystemClock.elapsedRealtime() + 16_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                val info = runCatching { wifi.connectionInfo }.getOrNull()
                val connectedSsid = info?.ssid?.let { unquote(it) }
                if (info != null && info.networkId == netId &&
                    connectedSsid == candidate.ssid
                ) {
                    val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    val active = cm?.activeNetwork
                    val caps = if (active != null) cm?.getNetworkCapabilities(active) else null
                    if (active != null && caps != null &&
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    ) {
                        target = active
                        break
                    }
                }
                try {
                    Thread.sleep(400L)
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            val found = target
            main.post {
                if (mySession != session || !ui.enabled || legacyNetId != netId) return@post
                if (found == null) {
                    runCatching {
                        wifi.disableNetwork(netId)
                        wifi.removeNetwork(netId)
                    }
                    legacyNetId = -1
                    updateRow(
                        candidate,
                        WifiVerdict.REJECTED,
                        listOf("Could not connect to this open network"),
                        "Not connected"
                    )
                    if (index + 1 < candidates.size) {
                        attemptConnect(app, mySession, candidates, index + 1)
                    } else {
                        setState(
                            ui.copy(
                                enabled = true,
                                stage = Stage.NO_SAFE,
                                status = "Could not connect to any free network that passed the safety checks.",
                                connectedSsid = null
                            )
                        )
                    }
                } else {
                    updateRow(candidate, WifiVerdict.CHECKING, emptyList(), "Running live checks…")
                    worker.execute {
                        val validation = validateNetwork(app, found, candidate)
                        main.post {
                            if (mySession != session || !ui.enabled || legacyNetId != netId) {
                                return@post
                            }
                            if (validation.passed) {
                                updateRow(
                                    candidate,
                                    WifiVerdict.CONNECTED,
                                    emptyList(),
                                    "Live checks passed · connection kept"
                                )
                                setState(
                                    ui.copy(
                                        enabled = true,
                                        stage = Stage.CONNECTED,
                                        status = "Connected to “${candidate.ssid}”. Checks passed — no obvious risk found, but open Wi-Fi is still unencrypted.",
                                        connectedSsid = candidate.ssid
                                    )
                                )
                                Logs.add("wifi", "connected after live checks (legacy)")
                            } else {
                                runCatching {
                                    wifi.disableNetwork(netId)
                                    wifi.removeNetwork(netId)
                                }
                                legacyNetId = -1
                                updateRow(
                                    candidate,
                                    WifiVerdict.REJECTED,
                                    listOf(validation.detail),
                                    "Rejected after live checks"
                                )
                                if (index + 1 < candidates.size) {
                                    main.postDelayed({
                                        if (mySession == session && ui.enabled) {
                                            attemptConnect(app, mySession, candidates, index + 1)
                                        }
                                    }, 500L)
                                } else {
                                    setState(
                                        ui.copy(
                                            enabled = true,
                                            stage = Stage.NO_SAFE,
                                            status = "No free network passed the live checks. ${validation.detail}. Unsafe networks were discarded.",
                                            connectedSsid = null
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun unquote(value: String): String =
        value.removePrefix("\"").removeSuffix("\"")

    private fun connectFailed(
        app: Context,
        mySession: Int,
        checked: WifiChecked,
        reason: String
    ) {
        if (mySession != session) return
        updateRow(
            checked.candidate,
            WifiVerdict.REJECTED,
            listOf(reason),
            "Not connected"
        )
        setState(
            ui.copy(
                enabled = true,
                stage = Stage.ERROR,
                status = "Could not connect to “${checked.candidate.ssid}”: $reason. No connection was made.",
                connectedSsid = null
            )
        )
    }

    // ------------------------------------------------------------ live checks

    private data class Validation(val passed: Boolean, val detail: String)

    private fun validateNetwork(
        app: Context,
        network: Network,
        candidate: WifiCandidate
    ): Validation {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return Validation(false, "Connectivity service unavailable")

        // 1. Capabilities: reject captive portals. A specifier connection may
        //    be local-only and never become the validated default network, so
        //    INTERNET/VALIDATED are signals only; MAX's own DNS and HTTPS
        //    checks over this exact Network below decide whether it works.
        var caps = cm.getNetworkCapabilities(network)
        val deadline = SystemClock.elapsedRealtime() + 3_500L
        while (SystemClock.elapsedRealtime() < deadline) {
            caps = cm.getNetworkCapabilities(network)
            if (caps == null) {
                return Validation(false, "Android dropped the network before checks finished")
            }
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return Validation(false, "Requested network is not Wi-Fi")
            }
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) {
                return Validation(false, "Captive portal / login page detected; not kept")
            }
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) break
            try {
                Thread.sleep(300L)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                return Validation(false, "Checks were interrupted")
            }
        }
        caps = cm.getNetworkCapabilities(network)
            ?: return Validation(false, "Android dropped the network before checks finished")
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) {
            return Validation(false, "Captive portal / login page detected; not kept")
        }
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            return Validation(false, "Requested network is not Wi-Fi")
        }

        // 2. Link properties: proxy, DNS servers and a default gateway.
        val link = cm.getLinkProperties(network)
            ?: return Validation(false, "Network link properties unavailable")
        if (link.httpProxy != null) {
            return Validation(false, "Network forces an HTTP proxy")
        }
        if (link.dnsServers.isEmpty()) {
            return Validation(false, "Network provides no DNS server")
        }
        if (link.routes.none { it.isDefaultRoute }) {
            return Validation(false, "Network has no default gateway route")
        }

        // 3. DNS hijack probe: a nonexistent .invalid name must fail cleanly.
        val probe = "max-${UUID.randomUUID().toString().take(8)}.invalid"
        try {
            val answer = resolveProbe(network, probe)
            if (answer.isNotEmpty()) {
                return Validation(false, "DNS resolved a nonexistent test domain (possible DNS hijacking)")
            }
        } catch (error: UnknownHostException) {
            // Expected for a working, non-hijacked resolver.
        } catch (error: Exception) {
            return Validation(false, "DNS safety check failed (${error.javaClass.simpleName})")
        }

        // 4. TLS with normal certificate and hostname verification.
        val endpoints = listOf(
            "https://connectivitycheck.gstatic.com/generate_204" to 204,
            "https://www.google.com/generate_204" to 204,
            "https://example.com/" to 200
        )
        var lastError: String? = null
        var sawTlsFailure = false
        for ((url, expected) in endpoints) {
            val result = httpsCheck(network, url, expected)
            if (result.passed) {
                return Validation(
                    true,
                    "Captive-portal, proxy, DNS and HTTPS/TLS checks passed"
                )
            }
            if (result.tlsFailure) sawTlsFailure = true
            lastError = result.detail
        }
        if (sawTlsFailure) {
            return Validation(false, "TLS certificate or hostname validation failed (possible interception)")
        }
        return Validation(false, lastError ?: "HTTPS internet check failed")
    }

    /**
     * Resolve through the connected network itself. Network.getAllByName is
     * API 30+; on Android 10 use DnsResolver bound to the Network; on API
     * 26-28 the legacy path connects as the active default network.
     */
    private fun resolveProbe(network: Network, host: String): List<InetAddress> {
        if (Build.VERSION.SDK_INT >= 30) {
            return network.getAllByName(host)?.toList().orEmpty()
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val latch = CountDownLatch(1)
            val found = java.util.Collections.synchronizedList(ArrayList<InetAddress>())
            var failure: Exception? = null
            val callback = object : DnsResolver.Callback<List<InetAddress>> {
                override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                    if (rcode == 0 && answer != null) found.addAll(answer)
                    latch.countDown()
                }

                override fun onError(error: DnsResolver.DnsException) {
                    failure = error
                    latch.countDown()
                }
            }
            DnsResolver.getInstance().query(
                network,
                host,
                DnsResolver.TYPE_A,
                DnsResolver.FLAG_EMPTY,
                worker,
                null,
                callback
            )
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw IOException("DNS probe timed out")
            }
            // An empty answer or a resolver error both mean no address was
            // returned for the nonexistent probe name; real resolution
            // failures are caught by the HTTPS checks that follow.
            return found.toList()
        }
        return InetAddress.getAllByName(host).toList()
    }

    private data class HttpsResult(
        val passed: Boolean,
        val tlsFailure: Boolean,
        val detail: String
    )

    private fun httpsCheck(network: Network, url: String, expected: Int): HttpsResult {
        var connection: HttpsURLConnection? = null
        return try {
            val raw = network.openConnection(java.net.URL(url))
            val https = raw as? HttpsURLConnection
                ?: return HttpsResult(false, false, "Not an HTTPS endpoint")
            connection = https
            https.connectTimeout = 7_000
            https.readTimeout = 7_000
            https.instanceFollowRedirects = false
            https.useCaches = false
            https.requestMethod = "GET"
            https.setRequestProperty("Connection", "close")
            https.hostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
            val code = https.responseCode
            when {
                code == expected -> HttpsResult(true, false, "HTTPS check passed")
                code in 300..399 -> HttpsResult(
                    false,
                    false,
                    "HTTPS request was redirected (possible captive portal)"
                )
                else -> HttpsResult(false, false, "HTTPS check returned HTTP $code")
            }
        } catch (error: SSLException) {
            HttpsResult(false, true, "TLS error: ${error.message ?: error.javaClass.simpleName}")
        } catch (error: java.security.cert.CertificateException) {
            HttpsResult(false, true, "TLS certificate error: ${error.javaClass.simpleName}")
        } catch (error: IOException) {
            HttpsResult(
                false,
                false,
                "HTTPS connection failed: ${error.message ?: error.javaClass.simpleName}"
            )
        } catch (error: Exception) {
            HttpsResult(false, false, "HTTPS check failed: ${error.javaClass.simpleName}")
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    // ------------------------------------------------------------- connection

    private fun releaseNetworkOnly(app: Context) {
        val callback = requestCallback
        requestCallback = null
        unregisterCallback(app, callback)
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (boundNetwork != null) {
            runCatching { cm?.bindProcessToNetwork(null) }
        }
        boundNetwork = null
        currentNetwork = null
    }

    private fun releaseConnection(app: Context) {
        releaseNetworkOnly(app)
        val legacyId = legacyNetId
        legacyNetId = -1
        if (legacyId != -1) {
            val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifi != null) {
                runCatching {
                    wifi.disableNetwork(legacyId)
                    wifi.removeNetwork(legacyId)
                }
            }
        }
    }

    private fun unregisterCallback(
        app: Context,
        callback: ConnectivityManager.NetworkCallback?
    ) {
        if (callback == null) return
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        runCatching { cm?.unregisterNetworkCallback(callback) }
    }

    // ------------------------------------------------------------------- state

    private fun updateRow(
        candidate: WifiCandidate,
        verdict: WifiVerdict,
        reasons: List<String>,
        note: String
    ) {
        val rows = ui.rows.map { row ->
            if (row.ssid == candidate.ssid && row.bssid == candidate.bssid) {
                row.copy(verdict = verdict, reasons = reasons, note = note)
            } else {
                row
            }
        }
        setState(ui.copy(rows = rows))
    }

    private fun WifiChecked.toRow(): Row = Row(
        ssid = candidate.ssid,
        bssid = candidate.bssid,
        securityLabel = candidate.securityLabel,
        signalDbm = candidate.rssi,
        verdict = verdict,
        reasons = reasons,
        warnings = warnings,
        note = when (verdict) {
            WifiVerdict.SAFE -> "Passed pre-connect checks"
            WifiVerdict.REJECTED -> "Rejected before connecting"
            WifiVerdict.CHECKING -> "Checking…"
            WifiVerdict.CONNECTED -> "Connected"
        }
    )

    private fun setState(next: UiState) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            ui = next
            listener?.invoke(next)
        } else {
            main.post {
                ui = next
                listener?.invoke(next)
            }
        }
    }

    private val ACTIVE = setOf(
        Stage.SCANNING,
        Stage.CONNECTING,
        Stage.CHECKING,
        Stage.CONNECTED
    )
}
