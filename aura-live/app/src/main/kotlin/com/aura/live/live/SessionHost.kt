package com.aura.live.live

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import com.aura.live.AuraApp
import com.aura.live.access.MaxAccessibility
import com.aura.live.adb.AdbBridge
import com.aura.live.adb.WirelessAdb
import com.aura.live.privileged.DhizukuBridge
import com.aura.live.core.AppSettings
import com.aura.live.core.MoodStore
import com.aura.live.data.ChatMessage
import com.aura.live.data.Logs
import com.aura.live.data.TaskTools
import com.aura.live.device.DeviceEnvironment
import com.aura.live.operator.AppOpener
import com.aura.live.operator.OperatorTools
import com.aura.live.wake.WakeManager
import com.aura.live.wake.WakeWordController
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Process-wide owner of the live session.
 *
 * The session used to live inside [com.aura.live.MainActivity]. That made it
 * die whenever Android or an OEM destroyed the activity (Home, screen-off,
 * "don't keep activities", OriginOS task cleaning), even though the foreground
 * service was still running. The session now lives here, in the application
 * scope, so the visible screen is only a viewer that can attach and detach.
 *
 * Ownership rules:
 *  - [SessionHost] always listens to the one [LiveSession].
 *  - [MainActivity] attaches as a [SessionListener] while it is alive and
 *    detaches in onDestroy. A surviving session is replayed on attach.
 *  - Tool calls go to the attached activity. With no activity attached (the
 *    background case), device-only tools run here, and screen and gesture
 *    tools run through the accessibility service, so MAX can keep working in
 *    another app. Only tools that need MAX's own visible window (the browser,
 *    WhatsApp and YouTube flows) answer honestly instead of pretending.
 */
object SessionHost : SessionListener, MaxAccessibility.Listener {

    private var appContext: Context? = null
    private var session: LiveSession? = null
    private var ui: SessionListener? = null
    private var lastElapsed = 0L
    private var anchorToken = 0
    private val adbRunner = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var pendingSystemCall: ToolCall? = null
    private var pendingSystemToken = 0L

    private val systemTimeout = Runnable {
        val call = pendingSystemCall ?: return@Runnable
        val token = pendingSystemToken
        pendingSystemCall = null
        pendingSystemToken = 0L
        MaxAccessibility.disarmSystem(token)
        respondToTool(call.id, call.name, "The action timed out. Try again.")
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        MaxAccessibility.addListener(this)
    }

    val isActive: Boolean
        get() = session?.isActive == true

    val isMuted: Boolean
        get() = session?.isMuted == true

    fun state(): SessionState = session?.state ?: SessionState.IDLE

    /** Called from Activity.onCreate, after the views exist. */
    fun attach(listener: SessionListener) {
        ui = listener
        val live = session ?: return
        listener.onStateChanged(live.state)
        if (live.isActive) listener.onElapsed(lastElapsed)
    }

    /** Called from Activity.onDestroy. The session itself is left alone. */
    fun detach(listener: SessionListener) {
        if (ui === listener) ui = null
    }

    /**
     * Starts a session from a visible screen. Android only allows a microphone
     * foreground service to start while the app is in use, so [host] must be
     * the activity the user is looking at.
     */
    fun start(host: Context, settings: AppSettings): Boolean {
        val context = host.applicationContext
        appContext = context
        if (session?.isActive == true) return true

        val live = session ?: create(context).also { session = it }
        WakeWordController.pauseForSession(context)
        anchorToken++
        SessionForeground.start(host, anchorToken)
        val environment = runCatching {
            DeviceEnvironment.promptBlock(DeviceEnvironment.ensure(context))
        }.getOrDefault("")
        live.start(settings, MoodStore(context).promptLine(), environment)
        if (!live.isActive) {
            // The session failed before it could deliver onEnded. Give the
            // microphone back to the wake listener instead of leaving the
            // process paused forever.
            ScreenShareController.stop(context, "session_failed")
            WakeWordController.resumeAfterSession(context)
            SessionForeground.stop(context)
            return false
        }
        live.setScreenShareActive(
            ScreenShareController.state == ScreenShareController.State.SHARING
        )
        Logs.add("session", "host started")
        return true
    }

    /** One screen frame from the user-approved share, or false if not live. */
    fun sendScreenFrame(jpeg: ByteArray): Boolean =
        session?.sendScreenFrame(jpeg) == true

    fun setScreenShareActive(active: Boolean) {
        session?.setScreenShareActive(active)
    }

    fun stop(reason: EndReason = EndReason.USER) {
        val live = session
        if (live?.isActive == true) {
            live.stop(reason)
            return
        }
        appContext?.let {
            ScreenShareController.stop(it, "session_stopped")
            WakeWordController.resumeAfterSession(it)
            SessionForeground.stop(it)
        }
    }

    /**
     * The user finished the task (Back, task removal, notification End) or the
     * app is going away for good. End the session and hand the microphone back
     * to the wake listener.
     */
    fun shutdown() {
        val live = session
        var ended = false
        if (live != null) {
            if (live.isActive) {
                live.stop(EndReason.USER)
                ended = true
            }
            live.destroy()
        }
        session = null
        lastElapsed = 0L
        appContext?.let { ScreenShareController.stop(it, "session_shutdown") }
        if (!ended) appContext?.let { WakeWordController.resumeAfterSession(it) }
    }

    fun setMuted(muted: Boolean) {
        session?.setMuted(muted)
    }

    fun clearError() {
        session?.clearError()
    }

    fun respondToTool(
        callId: String,
        name: String,
        result: String,
        visualJpeg: ByteArray? = null
    ) {
        session?.respondToTool(callId, name, result, visualJpeg)
    }

    /**
     * The anchor service is gone. A session without its microphone foreground
     * service would be killed by Android anyway, so end it visibly.
     */
    fun onAnchorLost(token: Int) {
        if (token == 0 || token != anchorToken) return
        if (session?.isActive == true) {
            Logs.add("session", "foreground anchor lost; ending session")
            session?.stop(EndReason.USER)
        } else if (WakeWordController.sessionActive) {
            // The session object already ended but the wake controller was
            // never told. Heal it so the microphone is not left paused.
            appContext?.let { WakeWordController.resumeAfterSession(it) }
        }
    }

    private fun create(context: Context): LiveSession {
        val app = context.applicationContext as AuraApp
        return LiveSession(
            repository = app.graph.chat,
            memory = app.graph.memory,
            taskStore = app.graph.tasks,
            listener = this,
            audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        )
    }

    // ------------------------------------------------------- listener bridge

    override fun onStateChanged(state: SessionState) {
        ui?.onStateChanged(state)
    }

    override fun onDrafts(userText: String, modelText: String) {
        ui?.onDrafts(userText, modelText)
    }

    override fun onTurnSaved(message: ChatMessage) {
        ui?.onTurnSaved(message)
    }

    override fun onElapsed(seconds: Long) {
        lastElapsed = seconds
        ui?.onElapsed(seconds)
    }

    override fun onInputLevel(level: Float) {
        ui?.onInputLevel(level)
    }

    override fun onOutputLevel(level: Float) {
        ui?.onOutputLevel(level)
    }

    override fun onToolCall(call: ToolCall) {
        val listener = ui
        if (listener != null) {
            listener.onToolCall(call)
        } else {
            runBackgroundTool(call)
        }
    }

    /**
     * Screen actions also arrive here when the activity is gone. The
     * accessibility service is still alive, so MAX can keep working in another
     * app; each completion carries the token so only its owner answers.
     */
    override fun onSystemActionDone(
        token: Long,
        success: Boolean,
        message: String,
        visualJpeg: ByteArray?
    ) {
        if (pendingSystemToken == 0L || token != pendingSystemToken) return
        val call = pendingSystemCall ?: return
        mainHandler.removeCallbacks(systemTimeout)
        pendingSystemCall = null
        pendingSystemToken = 0L
        respondToTool(call.id, call.name, message, visualJpeg)
    }

    override fun onWhatsAppSent(name: String, number: String) = Unit

    override fun onYouTubePlayed(title: String) = Unit

    override fun onFailure(failure: SessionFailure, detail: String) {
        val context = appContext
        if (context != null) {
            ScreenShareController.stop(context, "session_failed")
            WakeWordController.resumeAfterSession(context)
            SessionForeground.stop(context)
        }
        Logs.add("session", "host failure ${failure.name.lowercase()}")
        ui?.onFailure(failure, detail)
    }

    override fun onEnded(reason: EndReason) {
        val context = appContext
        if (context != null) {
            ScreenShareController.stop(context, "session_ended")
            WakeWordController.resumeAfterSession(context)
            SessionForeground.stop(context)
        }
        Logs.add("session", "host ended (${reason.name.lowercase()})")
        lastElapsed = 0L
        ui?.onEnded(reason)
    }

    // -------------------------------------------------- background tools

    /**
     * With no screen attached we can still run the tools that only need a
     * device context. Anything that needs the activity (chat chips, dialogs,
     * WhatsApp/YouTube hand-off) answers honestly so the model never claims a
     * false success.
     */
    private fun runBackgroundTool(call: ToolCall) {
        val context = appContext ?: return
        if (TaskTools.isTaskTool(call.name)) {
            val graph = (context.applicationContext as? AuraApp)?.graph
            if (graph == null) {
                respondToTool(call.id, call.name, "Task storage is not available.")
            } else {
                val outcome = TaskTools.execute(
                    call,
                    graph.tasks,
                    graph.prefs.planningEnabledOn(),
                    graph.prefs.missionsEnabledOn(),
                    graph.prefs.missionDefaultMinutes()
                )
                Logs.add(
                    "tool",
                    "${call.name} background ${if (outcome.success) "ok" else "blocked"}"
                )
                respondToTool(call.id, call.name, outcome.message)
            }
            return
        }
        if (call.name == "adb_status" || call.name == "adb_shell" ||
            call.name == "adb_connect" || call.name == "adb_disconnect"
        ) {
            runBackgroundAdb(context, call)
            return
        }
        val ownerAction = call.args.optString("action", "").trim().lowercase(Locale.US)
        if (call.name == "wifi_adb_status" || call.name == "wifi_adb" ||
            call.name == "device_owner_status" ||
            (call.name == "device_owner" && ownerAction != "request_permission")
        ) {
            runBackgroundPrivileged(context, call, ownerAction)
            return
        }
        val operatorRequest = OperatorTools.parse(call)
        if (operatorRequest != null) {
            when (operatorRequest) {
                is OperatorTools.Request.Command -> runBackgroundSystem(
                    call,
                    operatorRequest.command,
                    operatorRequest.timeoutMs
                )
                is OperatorTools.Request.Rejected -> respondToTool(
                    call.id,
                    call.name,
                    operatorRequest.message
                )
            }
            return
        }
        val memory = (context.applicationContext as? AuraApp)?.graph?.memory
        if (call.name == "open_app") {
            runBackgroundOpenApp(context, call)
            return
        }
        var result = "MAX is in the background. Open MAX to use that action."
        var success = false

        when (call.name) {
            "get_time" -> {
                result = SimpleDateFormat(
                    "EEEE, d MMMM yyyy, h:mm a",
                    Locale.ENGLISH
                ).format(Date())
                success = true
            }
            "get_battery" -> {
                result = backgroundBattery(context)
                success = true
            }
            "set_torch" -> {
                result = backgroundTorch(context, call.args.optBoolean("on", false))
                success = result == "torch on" || result == "torch off"
            }
            "set_volume" -> {
                result = backgroundVolume(context, call.args.optInt("percent", 50))
                success = true
            }
            "remember" -> if (memory != null) {
                val fact = call.args.optString("fact", "").trim()
                val note = memory.remember(fact)
                result = if (note != null) "Remembered as [[${note.title}]]"
                else "Could not save that memory"
                success = note != null
            }
            "create_note" -> if (memory != null) {
                val title = call.args.optString("title", "").trim()
                val body = call.args.optString("body", "").trim()
                val tags = call.args.optString("tags", "").trim()
                val note = if (title.isNotEmpty() && body.isNotEmpty()) {
                    memory.createNote(title, body, tags)
                } else null
                result = if (note != null) "Created [[${note.title}]]"
                else "Could not create that note"
                success = note != null
            }
            "search_memories" -> if (memory != null) {
                val query = call.args.optString("query", "").trim()
                result = if (query.isEmpty()) "Search query is empty"
                else memory.searchResult(query)
                success = query.isNotEmpty()
            }
            "read_note" -> if (memory != null) {
                val title = call.args.optString("title", "").trim()
                val note = memory.read(title)
                result = if (note != null) memory.readResult(title)
                else "No note titled: $title"
                success = note != null
            }
            "forget" -> if (memory != null) {
                val about = call.args.optString("about", "").trim()
                val removed = memory.remove(about)
                result = if (removed > 0) "Forgot: $about" else "No memory matched: $about"
                success = removed > 0
            }
            "list_memories" -> if (memory != null) {
                result = memory.listResult()
                success = true
            }
            "device_scan" -> {
                runBackgroundScan(call, fullReport = true)
                return
            }
            "list_apps" -> {
                runBackgroundScan(call, fullReport = false)
                return
            }
            "web_search",
            "browse_open",
            "browse_read",
            "browse_click",
            "browse_type",
            "browse_submit",
            "browse_scroll",
            "browse_back" -> {
                result = "MAX is in the background. Open MAX to use the browser."
                success = false
            }
            "cancel_wakeup" -> {
                WakeManager.setDailyEnabled(context, false)
                WakeManager.cancelDaily(context)
                result = "Wake alarm cancelled"
                success = true
            }
            "device_owner" -> {
                result = "MAX is in the background. Open MAX to show Dhizuku's permission prompt."
                success = false
            }
        }

        Logs.add("tool", "${call.name} background ${if (success) "ok" else "blocked"}")
        respondToTool(call.id, call.name, result)
    }

    /** Read-only environment tools work without a visible screen. */
    private fun runBackgroundScan(call: ToolCall, fullReport: Boolean) {
        val context = appContext ?: return
        adbRunner.execute {
            val (result, success) = try {
                if (fullReport) {
                    DeviceEnvironment.report(DeviceEnvironment.rescan(context)) to true
                } else {
                    val text = DeviceEnvironment.appsMatching(
                        context,
                        call.args.optString("query", "")
                    )
                    text to !text.startsWith("No installed app matches")
                }
            } catch (error: Exception) {
                "Device scan failed: ${error.message ?: "unknown failure"}" to false
            }
            Logs.add("tool", "${call.name} background ${if (success) "ok" else "blocked"}")
            mainHandler.post { respondToTool(call.id, call.name, result) }
        }
    }

    /**
     * Screen actions use the same short-lived armed command as the visible
     * path. MAX keeps working in another app; it never acts without a tool.
     */
    private fun runBackgroundSystem(
        call: ToolCall,
        command: MaxAccessibility.SystemCommand,
        timeoutMs: Long = MaxAccessibility.SYSTEM_TIMEOUT_MS
    ) {
        val context = appContext ?: return
        if (!MaxAccessibility.isEnabled(context)) {
            respondToTool(call.id, call.name, "Accessibility is off. Turn it on in Settings.")
            return
        }
        pendingSystemCall?.let { old ->
            val oldToken = pendingSystemToken
            mainHandler.removeCallbacks(systemTimeout)
            pendingSystemCall = null
            pendingSystemToken = 0L
            MaxAccessibility.disarmSystem(oldToken)
            respondToTool(old.id, old.name, "The previous system action did not finish.")
        }
        val token = MaxAccessibility.armSystem(command, timeoutMs)
        pendingSystemCall = call
        pendingSystemToken = token
        mainHandler.postDelayed(systemTimeout, timeoutMs + 2_500L)
    }

    /**
     * ADB only needs the network, so it keeps working with no activity
     * attached. The settings and guard are shared with the foreground path.
     */
    private fun runBackgroundAdb(context: Context, call: ToolCall) {
        val settings = (context.applicationContext as? AuraApp)?.graph?.prefs?.load()
        if (settings == null) {
            respondToTool(call.id, call.name, "ADB settings are not available")
            return
        }
        adbRunner.execute {
            val (result, success) = try {
                if (call.name == "adb_status") {
                    AdbBridge.status(settings)
                } else if (call.name == "adb_connect") {
                    AdbBridge.connectText(settings, call.args.optString("address", ""))
                } else if (call.name == "adb_disconnect") {
                    AdbBridge.disconnectText(settings, call.args.optString("address", ""))
                } else {
                    AdbBridge.shellText(
                        settings = settings,
                        serial = call.args.optString("serial", ""),
                        command = call.args.optString("command", "")
                    )
                }
            } catch (error: Exception) {
                "ADB error: ${error.message ?: "unknown failure"}" to false
            }
            Logs.add("tool", "${call.name} background ${if (success) "ok" else "blocked"}")
            mainHandler.post { respondToTool(call.id, call.name, result) }
        }
    }

    /**
     * Wireless ADB and Dhizuku actions only need the application context, so
     * they keep working while the activity is gone. The permission prompt
     * itself is handled in the foreground refusal above.
     */
    private fun runBackgroundPrivileged(
        context: Context,
        call: ToolCall,
        ownerAction: String
    ) {
        adbRunner.execute {
            val (result, success) = try {
                when (call.name) {
                    "wifi_adb_status" -> WirelessAdb.statusText(context) to true
                    "wifi_adb" -> WirelessAdb.performAction(
                        context = context,
                        action = call.args.optString("action", ""),
                        minutes = call.args.optInt("minutes", 15),
                        bssid = call.args.optString("bssid", "")
                    )
                    "device_owner_status" -> DhizukuBridge.statusText(context) to true
                    else -> DhizukuBridge.performAction(
                        context = context,
                        action = ownerAction,
                        permission = call.args.optString("permission", "")
                    )
                }
            } catch (error: Exception) {
                "Privileged action failed: ${error.message ?: "unknown failure"}" to false
            }
            Logs.add("tool", "${call.name} background ${if (success) "ok" else "blocked"}")
            mainHandler.post { respondToTool(call.id, call.name, result) }
        }
    }

    private fun backgroundBattery(context: Context): String {
        val intent = context.registerReceiver(
            null,
            android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)
        ) ?: return "Battery information is unavailable"
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else 0
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val source = when (plugged) {
            BatteryManager.BATTERY_PLUGGED_AC -> "AC"
            BatteryManager.BATTERY_PLUGGED_USB -> "USB"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
            else -> null
        }
        val charging = plugged != 0 ||
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val full = status == BatteryManager.BATTERY_STATUS_FULL || percent >= 100
        return when {
            full && source != null -> "Battery $percent%, charger connected ($source), fully charged"
            full -> "Battery $percent%, fully charged"
            charging && source != null -> "Battery $percent%, charger connected ($source), charging"
            charging -> "Battery $percent%, charging"
            else -> "Battery $percent%, charger not connected"
        }
    }

    private fun backgroundTorch(context: Context, on: Boolean): String = try {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return "Torch failed: camera service unavailable"
        val id = manager.cameraIdList.firstOrNull { cameraId ->
            runCatching {
                manager.getCameraCharacteristics(cameraId)
                    .get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            }.getOrDefault(false)
        } ?: manager.cameraIdList.firstOrNull()
        ?: return "Torch failed: no camera found"
        manager.setTorchMode(id, on)
        if (on) "torch on" else "torch off"
    } catch (security: SecurityException) {
        "Torch failed: permission not granted"
    } catch (error: Exception) {
        "torch fail: ${error.message ?: "camera busy"}"
    }

    private fun backgroundVolume(context: Context, percent: Int): String {
        val target = percent.coerceIn(0, 100)
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return "Volume could not be set"
        runCatching {
            val musicMax = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val musicValue = (musicMax * target / 100f).toInt().coerceIn(0, musicMax)
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, musicValue, 0)
            val callMax = manager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            val callValue = (callMax * target / 100f).toInt().coerceIn(0, callMax)
            manager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, callValue, 0)
        }.onFailure {
            return "Volume could not be set: ${it.message ?: "audio busy"}"
        }
        val maxValue = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val now = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val shown = if (maxValue > 0) now * 100 / maxValue else target
        return "Volume is now $shown%"
    }

    /** App launches use the shared resolver and report only after confirmation. */
    private fun runBackgroundOpenApp(context: Context, call: ToolCall) {
        AppOpener.open(context, call.args.optString("name", "")) { result, success ->
            Logs.add("tool", "open_app background ${if (success) "ok" else "blocked"}")
            respondToTool(call.id, call.name, result)
        }
    }
}
