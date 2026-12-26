package com.aura.live

import android.Manifest
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.aura.live.access.MaxAccessibility
import com.aura.live.assist.MaxVoiceSession
import com.aura.live.core.AppSettings
import com.aura.live.core.EmotionEngine
import com.aura.live.core.Mood
import com.aura.live.core.MoodReading
import com.aura.live.core.MoodStore
import com.aura.live.core.Prefs
import com.aura.live.data.ChatMessage
import com.aura.live.data.ChatRepository
import com.aura.live.data.Logs
import com.aura.live.data.Memory
import com.aura.live.data.TaskStore
import com.aura.live.data.TaskTools
import com.aura.live.device.DeviceEnvironment
import com.aura.live.operator.AppOpener
import com.aura.live.operator.OperatorTools
import com.aura.live.live.EndReason
import com.aura.live.live.SessionHost
import com.aura.live.live.SessionFailure
import com.aura.live.live.SessionListener
import com.aura.live.live.SessionState
import com.aura.live.adb.AdbBridge
import com.aura.live.adb.WirelessAdb
import com.aura.live.privileged.DhizukuBridge
import com.aura.live.keep.MaxGuardService
import com.aura.live.live.ScreenShareController
import com.aura.live.live.ScreenShareService
import com.aura.live.live.ToolCall
import com.aura.live.tools.ContactResolver
import com.aura.live.ui.BrowserController
import com.aura.live.ui.ChatFeed
import com.aura.live.ui.Clay
import com.aura.live.ui.OrbView
import com.aura.live.ui.SettingsGuideController
import com.aura.live.ui.SettingsSheetController
import com.aura.live.ui.Typefaces
import com.aura.live.ui.Ui
import com.aura.live.wake.WakeManager
import com.aura.live.wake.WakeWordController
import com.aura.live.wake.WakeWordStore
import com.aura.live.wifi.SafeWifiManager
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

/**
 * The single MAX screen.
 *
 * It wires the clay UI to [LiveSession], runs every tool in [onToolCall], and
 * keeps the 10-second WhatsApp / 15-second YouTube accessibility handshake.
 * Tool declarations stay in LiveSession.buildTools().
 */
class MainActivity : Activity(), SessionListener {

    private lateinit var prefs: Prefs
    private lateinit var chatRepository: ChatRepository
    private lateinit var memory: Memory
    private lateinit var moodStore: MoodStore
    private lateinit var taskStore: TaskStore
    private lateinit var chatFeed: ChatFeed
    private lateinit var settingsSheet: SettingsSheetController
    private lateinit var guideSheet: SettingsGuideController
    private lateinit var browser: BrowserController

    private lateinit var orb: OrbView
    private lateinit var assistantNameText: TextView
    private lateinit var statusText: TextView
    private lateinit var startButton: ImageButton
    private lateinit var startGlow: View
    private lateinit var actionLabel: TextView
    private lateinit var muteButton: ImageButton
    private lateinit var muteLabel: TextView
    private lateinit var clearButton: ImageButton
    private lateinit var settingsButton: ImageButton
    private lateinit var screenShareRow: View
    private lateinit var screenShareButton: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val resolver by lazy { ContactResolver(this) }
    private val workerRunner = java.util.concurrent.Executors.newSingleThreadExecutor()

    private val accessibilityListener = object : MaxAccessibility.Listener {
        override fun onWhatsAppSent(name: String, number: String) {
            handler.post { completeWhatsApp(name, number) }
        }

        override fun onYouTubePlayed(title: String) {
            handler.post { completeYouTube(title) }
        }

        override fun onSystemActionDone(
            token: Long,
            success: Boolean,
            message: String,
            visualJpeg: ByteArray?
        ) {
            handler.post { completeSystemTool(token, success, message, visualJpeg) }
        }

        override fun onAccessibilityStateChanged() {
            handler.post {
                if (!destroyed && ::settingsSheet.isInitialized) {
                    settingsSheet.refreshAccessibility()
                }
            }
        }
    }

    private val screenShareListener = object : ScreenShareController.Listener {
        override fun onScreenShareState(state: ScreenShareController.State) {
            if (destroyed) return
            applyScreenShareState(state)
            if (state == ScreenShareController.State.ERROR) {
                Ui.showToast(this@MainActivity, R.string.screen_share_failed)
            }
        }
    }

    private var currentState = SessionState.IDLE
    private var currentElapsed = 0L
    private var lastInputLevel = 0f
    private var lastOutputLevel = 0f
    private var lastMoodText = ""
    private var lastMoodAt = 0L
    private var currentMood: Mood = Mood.NEUTRAL
    private var destroyed = false
    private var userFinished = false
    private var foreground = false
    private var awaitingMicPermission = false
    private var pulseAnimator: AnimatorSet? = null

    private var pendingWhatsApp: PendingWhatsApp? = null
    private var pendingYouTube: ToolCall? = null
    private var pendingSystemTool: PendingSystemTool? = null

    /**
     * True when the activity was opened by a user-set wake alarm rather than a
     * normal launcher tap. Used to turn the screen on early.
     */
    private var wakeLaunch = false

    /**
     * True when Android routed the system assistant gesture to MAX. MAX then
     * opens the normal voice screen and starts listening when it can.
     */
    private var assistLaunch = false

    private data class PendingWhatsApp(
        val call: ToolCall,
        val displayName: String,
        val number: String
    )

    private data class PendingSystemTool(
        val call: ToolCall,
        val token: Long
    )

    private val whatsappTimeout = Runnable {
        val pending = pendingWhatsApp ?: return@Runnable
        pendingWhatsApp = null
        MaxAccessibility.disarmWhatsApp()
        completeTool(
            pending.call,
            "Opened the chat but could not press Send. Please press Send yourself.",
            false
        )
    }

    private val youtubeTimeout = Runnable {
        val call = pendingYouTube ?: return@Runnable
        pendingYouTube = null
        MaxAccessibility.disarmYouTube()
        completeTool(call, "Opened the search. Please choose the song yourself.", false)
    }

    private val systemTimeout = Runnable {
        val pending = pendingSystemTool ?: return@Runnable
        pendingSystemTool = null
        MaxAccessibility.disarmSystem(pending.token)
        completeTool(pending.call, "The action timed out. Try again.", false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wakeLaunch = intent?.getBooleanExtra(WakeManager.EXTRA_WAKE, false) == true
        assistLaunch = intent?.getBooleanExtra(MaxVoiceSession.EXTRA_ASSIST, false) == true ||
            intent?.getBooleanExtra(WakeWordController.EXTRA_WAKE_WORD, false) == true ||
            intent?.action == Intent.ACTION_ASSIST
        wakeLaunch = wakeLaunch ||
            intent?.getBooleanExtra(WakeWordController.EXTRA_WAKE_WORD, false) == true
        if (wakeLaunch && WakeManager.settings(this).screenWake) {
            WakeManager.applyScreenWake(this, true)
        }
        configureWindow()
        setContentView(R.layout.activity_main)
        if (MaxGuardService.isEnabled(this)) MaxGuardService.start(this)

        val graph = (application as AuraApp).graph
        prefs = graph.prefs
        chatRepository = graph.chat
        memory = graph.memory
        moodStore = graph.mood
        taskStore = graph.tasks

        bindViews()
        Typefaces.apply(findViewById(R.id.root))
        paintClay()

        SessionHost.init(applicationContext)
        SessionHost.attach(this)
        chatFeed = ChatFeed(
            activity = this,
            scroll = findViewById(R.id.chatScroll),
            container = findViewById(R.id.chatContainer),
            empty = findViewById(R.id.chatEmpty),
            repository = chatRepository,
            assistantName = { prefs.load().safeName }
        )
        guideSheet = SettingsGuideController(
            activity = this,
            overlay = findViewById(R.id.guideOverlay),
            prefs = prefs,
            memory = memory,
            mood = moodStore
        )
        settingsSheet = SettingsSheetController(
            activity = this,
            overlay = findViewById(R.id.settingsOverlay),
            prefs = prefs,
            memory = memory,
            chatRepository = chatRepository,
            taskStore = taskStore,
            onHistoryCleared = { if (::chatFeed.isInitialized) chatFeed.clearView() },
            onSaved = { settings -> applySettings(settings) },
            onWakeChanged = {
                if (SessionHost.isActive) applyWakeSupport(true)
            },
            onOpenGuide = { guideSheet.open() },
            onOpenBrowser = { browser.openHome() }
        )
        browser = BrowserController(
            activity = this,
            overlay = findViewById(R.id.browserOverlay),
            prefs = prefs
        )
        val initial = prefs.load()
        chatFeed.setTextScale(initial.safeChatScale)
        Clay.haptics = initial.haptics
        applySecureWindow(initial.secureWindow)

        assistantNameText.text = prefs.load().safeName
        startButton.setOnClickListener { onPrimaryAction() }
        settingsButton.setOnClickListener { settingsSheet.open() }
        muteButton.setOnClickListener { toggleMute() }
        clearButton.setOnClickListener { clearChat() }
        screenShareButton.setOnClickListener { onScreenShareAction() }

        MaxAccessibility.addListener(accessibilityListener)
        ScreenShareController.addListener(screenShareListener)

        if (SessionHost.isActive) {
            applyState(SessionHost.state())
            applyWakeSupport(true)
        } else {
            applyState(SessionState.IDLE)
        }
        chatFeed.preload()
        if (assistLaunch) {
            handler.postDelayed({ startFromAssistant() }, 450L)
        }
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        if (::browser.isInitialized) browser.onActivityResume()
        if (WakeManager.settings(this).dailyEnabled && WakeManager.canScheduleExact(this)) {
            WakeManager.scheduleDaily(this)
        }
        SafeWifiManager.sync(this)
        if (::settingsSheet.isInitialized) {
            settingsSheet.refreshAccessibility()
            settingsSheet.refreshWake()
            settingsSheet.refreshAssistant()
            settingsSheet.refreshWifi()
            settingsSheet.refreshWireless()
            settingsSheet.refreshOwner()
            settingsSheet.refreshTasks()
        }
        if (!SessionHost.isActive) {
            WakeWordController.reconcile(this, sessionLive = false)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(WakeManager.EXTRA_WAKE, false)) {
            wakeLaunch = true
            if (WakeManager.settings(this).screenWake) {
                WakeManager.applyScreenWake(this, true)
            }
        }
        if (intent.getBooleanExtra(MaxVoiceSession.EXTRA_ASSIST, false) ||
            intent.getBooleanExtra(WakeWordController.EXTRA_WAKE_WORD, false) ||
            intent.action == Intent.ACTION_ASSIST
        ) {
            assistLaunch = true
            if (intent.getBooleanExtra(WakeWordController.EXTRA_WAKE_WORD, false)) {
                wakeLaunch = true
                if (WakeManager.settings(this).screenWake) {
                    WakeManager.applyScreenWake(this, true)
                }
            }
            handler.postDelayed({ startFromAssistant() }, 250L)
        }
    }

    private fun configureWindow() {        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
    }

    private fun bindViews() {
        orb = findViewById(R.id.orb)
        assistantNameText = findViewById(R.id.assistantNameText)
        statusText = findViewById(R.id.statusText)
        startButton = findViewById(R.id.startButton)
        startGlow = findViewById(R.id.startGlow)
        actionLabel = findViewById(R.id.actionLabel)
        muteButton = findViewById(R.id.muteButton)
        muteLabel = findViewById(R.id.muteLabel)
        clearButton = findViewById(R.id.clearButton)
        settingsButton = findViewById(R.id.settingsButton)
        screenShareRow = findViewById(R.id.screenShareRow)
        screenShareButton = findViewById(R.id.screenShareButton)

        startGlow.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            gradientType = GradientDrawable.RADIAL_GRADIENT
            colors = intArrayOf(
                Color.argb(140, 90, 215, 245),
                Color.argb(40, 90, 215, 245),
                Color.TRANSPARENT
            )
            gradientRadius = Ui.dp(this@MainActivity, 46f).toFloat()
        }

        val root = findViewById<View>(R.id.root)
        val content = findViewById<View>(R.id.contentRoot)
        val browserOverlay = findViewById<View>(R.id.browserOverlay)
        root.setOnApplyWindowInsetsListener { _, insets ->
            @Suppress("DEPRECATION")
            val top = insets.systemWindowInsetTop
            @Suppress("DEPRECATION")
            val bottom = insets.systemWindowInsetBottom
            content.setPadding(0, top, 0, bottom)
            browserOverlay.setPadding(0, top, 0, bottom)
            insets
        }
    }

    private fun paintClay() {
        Clay.apply(settingsButton, Color.parseColor("#F1F4FF"), 23f, 6f)
        Clay.apply(muteButton, Color.parseColor("#F8FAFF"), 28f, 8f)
        Clay.apply(clearButton, Color.parseColor("#FFF2F8"), 28f, 8f)
        Clay.apply(startButton, Color.parseColor("#E4F7FF"), 38f, 12f)
        Clay.press(settingsButton)
        Clay.press(muteButton)
        Clay.press(clearButton)
        Clay.press(startButton)
    }

    // ------------------------------------------------------------- interaction

    private fun onPrimaryAction() {
        if (SessionHost.isActive) {
            SessionHost.stop(EndReason.USER)
            tick()
            return
        }
        if (currentState == SessionState.ERROR) SessionHost.clearError()

        val settings = prefs.load()
        if (!settings.hasKey) {
            Ui.showToast(this, R.string.api_key_required)
            settingsSheet.open(focusKey = true)
            return
        }
        if (settings.apiKey.length < 20) {
            Ui.showToast(this, R.string.api_key_short)
            settingsSheet.open(focusKey = true)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            awaitingMicPermission = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            return
        }
        tick()
        if (SessionHost.start(this, settings)) applyWakeSupport(true)
    }

    private fun beginSession() {
        if (SessionHost.isActive) return
        if (currentState == SessionState.ERROR) SessionHost.clearError()
        val settings = prefs.load()
        if (!settings.hasKey) {
            settingsSheet.open(focusKey = true)
            Ui.showToast(this, R.string.api_key_required)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            awaitingMicPermission = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            return
        }
        tick()
        if (SessionHost.start(this, settings)) applyWakeSupport(true)
    }

    /**
     * Android routed the assistant gesture to MAX. Open the normal voice
     * experience and begin listening only when a key, microphone permission
     * and an idle session make that possible. Missing setup is shown honestly
     * instead of pretending the phone heard a wake word.
     */
    private fun startFromAssistant() {
        if (destroyed || isFinishing || SessionHost.isActive) return
        assistLaunch = false
        beginSession()
    }

    private fun toggleMute() {
        val muted = !SessionHost.isMuted
        SessionHost.setMuted(muted)
        muteLabel.setText(if (muted) R.string.unmute else R.string.mute)
        muteButton.contentDescription = getString(if (muted) R.string.unmute else R.string.mute)
        muteButton.setImageResource(if (muted) R.drawable.ic_eye_off else R.drawable.ic_mic)
        muteButton.imageTintList = android.content.res.ColorStateList.valueOf(
            getColor(if (muted) R.color.red else R.color.slate)
        )
        Clay.apply(
            muteButton,
            Color.parseColor(if (muted) "#FFE1E8" else "#F8FAFF"),
            28f,
            8f
        )
        Clay.press(muteButton)
        tick()
    }

    private fun clearChat() {
        chatFeed.clear {
            Ui.showToast(this, R.string.chat_cleared)
        }
    }

    // ------------------------------------------------------------ screen share

    /**
     * Share screen is user-initiated only: the first tap opens Android's own
     * MediaProjection consent dialog, and while sharing the same pill stops
     * the share. No tool call can start capture.
     */
    private fun onScreenShareAction() {
        if (!SessionHost.isActive) {
            Ui.showToast(this, R.string.screen_share_need_session)
            return
        }
        when (ScreenShareController.state) {
            ScreenShareController.State.SHARING,
            ScreenShareController.State.STARTING -> {
                tick()
                ScreenShareController.stop(this, "user")
            }
            else -> requestScreenShare()
        }
    }

    private fun requestScreenShare() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (manager == null) {
            Ui.showToast(this, R.string.screen_share_unavailable)
            return
        }
        val consent = runCatching { manager.createScreenCaptureIntent() }.getOrNull()
        if (consent == null) {
            Ui.showToast(this, R.string.screen_share_unavailable)
            return
        }
        tick()
        runCatching { startActivityForResult(consent, REQUEST_SCREEN_SHARE) }.onFailure {
            Ui.showToast(this, R.string.screen_share_unavailable)
        }
    }

    private fun applyScreenShareState(state: ScreenShareController.State) {
        if (!::screenShareButton.isInitialized) return
        val shared = state == ScreenShareController.State.SHARING
        val starting = state == ScreenShareController.State.STARTING
        screenShareButton.setText(
            when {
                shared -> R.string.screen_share_stop
                starting -> R.string.screen_share_starting
                else -> R.string.screen_share_start
            }
        )
        screenShareButton.contentDescription = getString(R.string.screen_share_desc)
        val background = when {
            shared -> "#D8F4FF"
            starting -> "#E8ECFF"
            else -> "#F1F4FF"
        }
        Clay.apply(screenShareButton, Color.parseColor(background), 22f, 5f)
        Clay.press(screenShareButton)
        val tint = getColor(if (shared) R.color.blue else R.color.slate)
        screenShareButton.setTextColor(tint)
        screenShareButton.compoundDrawableTintList = ColorStateList.valueOf(tint)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED

        when (requestCode) {
            REQUEST_MIC -> {
                val wanted = awaitingMicPermission
                awaitingMicPermission = false
                if (granted) {
                    if (wanted) beginSession()
                    return
                }
                if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                    showPermissionSettingsDialog()
                } else {
                    Ui.showToast(this, R.string.mic_permission_required)
                }
            }
            REQUEST_CONTACTS -> {
                if (!granted) Ui.showToast(this, R.string.contacts_permission_required)
            }
            SettingsSheetController.REQUEST_WAKE_WORD_MIC,
            SettingsSheetController.REQUEST_WAKE_WORD_NOTIFICATIONS -> {
                if (::settingsSheet.isInitialized) {
                    settingsSheet.onWakeWordPermissionResult(requestCode, granted)
                }
            }
            SettingsSheetController.REQUEST_WIFI_PERMISSIONS -> {
                if (::settingsSheet.isInitialized) {
                    settingsSheet.onWifiPermissionResult()
                }
            }
            SettingsSheetController.REQUEST_WAKE_NOTIFICATIONS -> {
                if (granted) {
                    WakeManager.rescheduleIfEnabled(this)
                    Ui.showToast(this, R.string.wake_permission_granted)
                } else {
                    AlertDialog.Builder(this, R.style.Dialog_Aura)
                        .setTitle(R.string.wake_title)
                        .setMessage(R.string.wake_test_notifications_blocked)
                        .setPositiveButton(R.string.open_settings) { _, _ ->
                            runCatching {
                                startActivity(WakeManager.notificationSettingsIntent(this))
                            }
                        }
                        .setNegativeButton(R.string.not_now, null)
                        .show()
                }
                if (::settingsSheet.isInitialized) settingsSheet.refreshWake()
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == SettingsSheetController.REQUEST_ASSISTANT_ROLE) {
            if (::settingsSheet.isInitialized) settingsSheet.refreshAssistant()
            return
        }
        if (requestCode == REQUEST_SCREEN_SHARE) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                if (SessionHost.isActive) {
                    ScreenShareService.start(this, resultCode, data)
                } else {
                    Ui.showToast(this, R.string.screen_share_need_session)
                }
            } else {
                Ui.showToast(this, R.string.screen_share_cancelled)
            }
        }
    }

    private fun showPermissionSettingsDialog() {
        AlertDialog.Builder(this, R.style.Dialog_Aura)
            .setTitle(R.string.permission_denied)
            .setMessage(R.string.permission_rationale)
            .setPositiveButton(R.string.open_settings) { _, _ ->
                runCatching {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", packageName, null)
                        )
                    )
                }
            }
            .setNegativeButton(R.string.not_now, null)
            .show()
    }

    // ------------------------------------------------------------------ state

    override fun onStateChanged(state: SessionState) {
        if (destroyed) return
        applyState(state)
    }

    private fun applyState(state: SessionState) {
        currentState = state
        orb.setState(state)
        statusText.setText(Ui.statusLabel(state))
        statusText.setTextColor(getColor(R.color.slate))

        val live = state != SessionState.IDLE && state != SessionState.ERROR
        if (live) {
            startButton.setImageResource(R.drawable.ic_stop)
            startButton.contentDescription = getString(R.string.end_session)
            actionLabel.setText(R.string.end)
            startGlow.visibility = View.VISIBLE
            if (currentMood == Mood.NEUTRAL) {
                val recent = moodStore.last()
                val fresh = recent != null &&
                    System.currentTimeMillis() - recent.at < 45 * 60_000L &&
                    recent.confidence >= 0.3f &&
                    recent.mood != Mood.NEUTRAL
                if (fresh) {
                    currentMood = recent!!.mood
                }
            }
            if (currentMood != Mood.NEUTRAL) {
                orb.setMoodTint(Ui.moodColor(currentMood), true)
            }
        } else {
            startButton.setImageResource(R.drawable.ic_spark)
            startButton.contentDescription = getString(R.string.start_desc)
            actionLabel.setText(R.string.start)
            startGlow.visibility = View.INVISIBLE
        }
        actionLabel.setTextColor(getColor(R.color.text_secondary))
        setPulsing(live)
        setKeepScreenOn(live)
        Ui.setVisible(screenShareRow, live)
        if (live) applyScreenShareState(ScreenShareController.state)

        if (!live) {
            currentElapsed = 0L
            lastInputLevel = 0f
            lastOutputLevel = 0f
            orb.setLevel(0f)
            currentMood = Mood.NEUTRAL
            lastMoodText = ""
            lastMoodAt = 0L
            orb.setMoodTint(null, false)
        }
    }

    override fun onDrafts(userText: String, modelText: String) {
        if (destroyed) return
        chatFeed.setDrafts(userText, modelText)
        analyzeMood(userText)
    }

    /**
     * Transcript-based tone detection. It only reads the user's side, runs at
     * most every few seconds, and stores a hint for the next reply and the next
     * session. The orb gets a soft halo; the session state colours never change.
     */
    private fun analyzeMood(userText: String) {
        val text = userText.trim()
        if (text.length < 4 || text == lastMoodText) return
        val now = System.currentTimeMillis()
        if (now - lastMoodAt < 4_000L) return
        lastMoodText = text
        lastMoodAt = now
        if (!prefs.load().emotionalAwareness) return
        val reading: MoodReading = EmotionEngine.analyze(text, now)
        if (reading.mood == Mood.NEUTRAL || reading.confidence < 0.3f) return
        currentMood = reading.mood
        moodStore.record(reading)
        orb.setMoodTint(Ui.moodColor(reading.mood), true)
    }

    override fun onTurnSaved(message: ChatMessage) {
        if (destroyed) return
        chatFeed.appendSaved(message)
    }

    override fun onElapsed(seconds: Long) {
        if (destroyed) return
        currentElapsed = seconds
    }

    override fun onInputLevel(level: Float) {
        if (destroyed) return
        lastInputLevel = level
        orb.setLevel(max(level, lastOutputLevel * 0.92f))
    }

    override fun onOutputLevel(level: Float) {
        if (destroyed) return
        lastOutputLevel = level
        orb.setLevel(max(level, lastInputLevel * 0.9f))
    }

    override fun onFailure(failure: SessionFailure, detail: String) {
        if (destroyed || isFinishing) return
        applyWakeSupport(false)
        val message = when (failure) {
            SessionFailure.AUTH, SessionFailure.NETWORK -> getString(R.string.error_connect)
            SessionFailure.AUDIO -> getString(R.string.error_microphone)
            SessionFailure.UNKNOWN -> getString(R.string.error_generic)
        }
        AlertDialog.Builder(this, R.style.Dialog_Aura)
            .setTitle(R.string.error_title)
            .setMessage(message)
            .setPositiveButton(R.string.retry) { _, _ -> beginSession() }
            .setNegativeButton(R.string.dismiss) { _, _ ->
                SessionHost.clearError()
                applyState(SessionState.IDLE)
            }
            .setCancelable(false)
            .show()
    }

    override fun onEnded(reason: EndReason) {
        if (destroyed) return
        applyWakeSupport(false)
        applyState(SessionState.IDLE)
    }

    override fun onPause() {
        super.onPause()
        foreground = false
        if (::browser.isInitialized) browser.onActivityPause()
    }

    override fun onStop() {
        super.onStop()
        // A live session is user-initiated work. Home, screen-off and another
        // app coming to the front keep it running behind MaxSessionService,
        // which owns the microphone foreground notification and End action.
        // Back, task removal or an explicit End still stops it in onDestroy.
        Logs.add("session", "activity stopped; session active=${SessionHost.isActive}")
    }

    override fun onDestroy() {
        destroyed = true
        SessionHost.detach(this)
        applyWakeSupport(false)
        if (::settingsSheet.isInitialized) settingsSheet.release()
        if (::browser.isInitialized) browser.destroy()
        MaxAccessibility.removeListener(accessibilityListener)
        ScreenShareController.removeListener(screenShareListener)
        handler.removeCallbacksAndMessages(null)
        workerRunner.shutdownNow()
        MaxAccessibility.disarmWhatsApp()
        MaxAccessibility.disarmYouTube()
        pendingSystemTool?.let { MaxAccessibility.disarmSystem(it.token) }
        pendingSystemTool = null
        // The screen is only a viewer. Android and OEM cleaners destroy it in
        // the background while the foreground service keeps the process alive;
        // that must not end a session the user is still having. Only a real
        // finish (Back, task removal, notification End) shuts the session down.
        // Only the user's own Back ends the session. Some OEMs (OriginOS)
        // finish the activity when it goes to the background; that must not
        // count as "stop". Task removal is handled by the service's
        // onTaskRemoved(), and the notification End is handled there too.
        if (userFinished) {
            SessionHost.shutdown()
            SafeWifiManager.shutdown(this)
        } else {
            Logs.add("session", "activity destroyed; session kept alive")
        }
        pulseAnimator?.cancel()
        pulseAnimator = null
        super.onDestroy()
    }

    override fun onBackPressed() {
        if (browser.isOpen) {
            browser.close()
        } else if (guideSheet.isOpen) {
            guideSheet.close()
        } else if (settingsSheet.isOpen) {
            if (!settingsSheet.handleBack()) settingsSheet.dismissSaving()
        } else {
            userFinished = true
            super.onBackPressed()
        }
    }

    private fun applySettings(settings: AppSettings) {
        assistantNameText.text = settings.safeName
        chatFeed.setTextScale(settings.safeChatScale)
        Clay.haptics = settings.haptics
        applySecureWindow(settings.secureWindow)
        if (::browser.isInitialized) browser.applyDisplaySettings()
        MaxAccessibility.refreshCursorSettings()
        chatFeed.preload()
        if (SessionHost.isActive) applyWakeSupport(true)
    }

    /** FLAG_SECURE keeps the conversation out of the recent-apps preview. */
    private fun applySecureWindow(enabled: Boolean) {
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    // ------------------------------------------------------------------ tools

    override fun onToolCall(call: ToolCall) {
        if (destroyed) return
        chatFeed.startTool(call.id, call.name)
        if (TaskTools.isTaskTool(call.name)) {
            val outcome = TaskTools.execute(
                call,
                taskStore,
                prefs.planningEnabledOn(),
                prefs.missionsEnabledOn(),
                prefs.missionDefaultMinutes()
            )
            completeTool(call, outcome.message, outcome.success)
            if (::settingsSheet.isInitialized && settingsSheet.isOpen) {
                settingsSheet.refreshTasks()
            }
            return
        }
        val operatorRequest = OperatorTools.parse(call)
        if (operatorRequest != null) {
            when (operatorRequest) {
                is OperatorTools.Request.Command -> runSystemCommand(
                    call,
                    operatorRequest.command,
                    operatorRequest.timeoutMs
                )
                is OperatorTools.Request.Rejected -> completeTool(
                    call,
                    operatorRequest.message,
                    false
                )
            }
            return
        }
        when (call.name) {
            "set_torch" -> {
                val on = call.args.optBoolean("on", false)
                val result = setTorch(on)
                completeTool(call, result, result == "torch on" || result == "torch off")
            }
            "get_time" -> completeTool(call, currentTime(), true)
            "get_battery" -> completeTool(call, batteryStatus(), true)
            "open_app" -> {
                AppOpener.open(this, call.args.optString("name", "")) { result, success ->
                    if (destroyed) {
                        SessionHost.respondToTool(call.id, call.name, result)
                    } else {
                        completeTool(call, result, success)
                    }
                }
            }
            "set_volume" -> {
                val percent = call.args.optInt("percent", 50)
                completeTool(call, setVolume(percent), true)
            }
            "whatsapp_message" -> handleWhatsApp(call)
            "play_youtube" -> handleYouTube(call)
            "set_wakeup" -> handleSetWakeup(call)
            "cancel_wakeup" -> {
                WakeManager.setDailyEnabled(this, false)
                WakeManager.cancelDaily(this)
                completeTool(call, "Wake alarm cancelled", true)
            }
            "wake_now" -> {
                val seconds = call.args.optInt("delay_seconds", 3).coerceIn(1, 60)
                val scheduled = WakeManager.testWake(this, seconds)
                val result = when {
                    !scheduled && !WakeManager.canScheduleExact(this) ->
                        "Wake not sent: exact-alarm permission is required"
                    !scheduled && !WakeManager.notificationsAllowed(this) ->
                        "Wake not sent: notification permission is required"
                    !scheduled -> "Wake could not be scheduled"
                    !WakeManager.fullScreenAllowed(this) ->
                        "Wake sent in $seconds seconds, but full-screen permission is missing"
                    else -> "Wake sent in $seconds seconds"
                }
                completeTool(call, result, scheduled)
            }
            "wake_status" -> completeTool(call, wakeStatus(), true)
            "remember" -> {
                val fact = call.args.optString("fact", "").trim()
                val note = memory.remember(fact)
                completeTool(
                    call,
                    if (note != null) "Remembered as [[${note.title}]]" else "Could not save that memory",
                    note != null
                )
            }
            "create_note" -> {
                val title = call.args.optString("title", "").trim()
                val body = call.args.optString("body", "").trim()
                val tags = call.args.optString("tags", "").trim()
                val note = if (title.isNotEmpty() && body.isNotEmpty()) {
                    memory.createNote(title, body, tags)
                } else null
                completeTool(
                    call,
                    if (note != null) "Created [[${note.title}]]" else "Could not create that note",
                    note != null
                )
            }
            "search_memories" -> {
                val query = call.args.optString("query", "").trim()
                if (query.isEmpty()) {
                    completeTool(call, "Search query is empty", false)
                } else {
                    completeTool(call, memory.searchResult(query), true)
                }
            }
            "read_note" -> {
                val title = call.args.optString("title", "").trim()
                val note = memory.read(title)
                completeTool(
                    call,
                    if (note != null) memory.readResult(title)
                    else "No note titled: $title",
                    note != null
                )
            }
            "forget" -> {
                val about = call.args.optString("about", "").trim()
                val removed = memory.remove(about)
                completeTool(
                    call,
                    if (removed > 0) "Forgot: $about" else "No memory matched: $about",
                    removed > 0
                )
            }
            "list_memories" -> completeTool(call, memory.listResult(), true)
            "device_scan" -> withDeviceScan(call) { context ->
                DeviceEnvironment.report(DeviceEnvironment.rescan(context))
            }
            "list_apps" -> withDeviceScan(call) { context ->
                DeviceEnvironment.appsMatching(context, call.args.optString("query", ""))
            }
            "web_search" -> withBrowser(call) { done ->
                browser.search(call.args.optString("query", ""), done)
            }
            "browse_open" -> withBrowser(call) { done ->
                browser.open(call.args.optString("url", ""), done)
            }
            "browse_read" -> withBrowser(call) { done -> browser.read(done) }
            "browse_click" -> withBrowser(call) { done ->
                browser.click(call.args.optString("text", ""), done)
            }
            "browse_type" -> withBrowser(call) { done ->
                browser.type(
                    text = call.args.optString("text", ""),
                    field = call.args.optString("field", ""),
                    submit = call.args.optBoolean("submit", false),
                    callback = done
                )
            }
            "browse_submit" -> withBrowser(call) { done -> browser.submit(done) }
            "browse_scroll" -> withBrowser(call) { done ->
                browser.scroll(call.args.optString("direction", "down"), done)
            }
            "browse_back" -> withBrowser(call) { done -> browser.back(done) }
            "adb_status" -> withAdb(call) {
                AdbBridge.status(prefs.load())
            }
            "adb_shell" -> withAdb(call) {
                AdbBridge.shellText(
                    settings = prefs.load(),
                    serial = call.args.optString("serial", ""),
                    command = call.args.optString("command", "")
                )
            }
            "adb_connect" -> withAdb(call) {
                AdbBridge.connectText(prefs.load(), call.args.optString("address", ""))
            }
            "adb_disconnect" -> withAdb(call) {
                AdbBridge.disconnectText(prefs.load(), call.args.optString("address", ""))
            }
            "wifi_adb_status" -> withAdb(call) {
                WirelessAdb.statusText(this) to true
            }
            "wifi_adb" -> withAdb(call) {
                WirelessAdb.performAction(
                    context = this,
                    action = call.args.optString("action", ""),
                    minutes = call.args.optInt("minutes", 15),
                    bssid = call.args.optString("bssid", "")
                )
            }
            "device_owner_status" -> withAdb(call) {
                DhizukuBridge.statusText(this) to true
            }
            "device_owner" -> handleDeviceOwnerTool(call)

            else -> completeTool(call, "Unknown tool: ${call.name}", false)
        }
    }

    /**
     * Dhizuku's permission prompt is a real activity, so it needs MAX in the
     * foreground. The other owner actions are binder calls and run on the
     * worker thread like ADB.
     */
    private fun handleDeviceOwnerTool(call: ToolCall) {
        val action = call.args.optString("action", "").trim().lowercase(Locale.US)
        if (action == "request_permission") {
            if (!foreground) {
                completeTool(
                    call,
                    "MAX is in the background. Open MAX to show Dhizuku's permission prompt.",
                    false
                )
                return
            }
            val (message, success) = DhizukuBridge.requestPermission(this) { granted ->
                handler.post {
                    if (::settingsSheet.isInitialized) settingsSheet.refreshOwner()
                    Logs.add(
                        "owner",
                        if (granted) "Dhizuku API permission granted"
                        else "Dhizuku API permission not granted"
                    )
                }
            }
            completeTool(call, message, success)
            return
        }
        withAdb(call) {
            DhizukuBridge.performAction(
                context = this,
                action = action,
                permission = call.args.optString("permission", "")
            )
        }
    }

    /**
     * Browser actions need the visible activity because the user must be able
     * to watch the page. A background call answers honestly instead of driving
     * a hidden WebView.
     */
    private fun withBrowser(call: ToolCall, action: ((String, Boolean) -> Unit) -> Unit) {
        if (!foreground) {
            completeTool(call, "MAX is in the background. Open MAX to use the browser.", false)
            return
        }
        action { result, success -> completeTool(call, result, success) }
    }

    /**
     * ADB is a network call, so it runs on a worker thread and the reply is
     * posted back to the UI thread. The settings gate and command guard live in
     * [AdbBridge], not in the model.
     */
    private fun withAdb(call: ToolCall, action: () -> Pair<String, Boolean>) {
        workerRunner.execute {
            val (result, success) = try {
                action()
            } catch (error: Exception) {
                "ADB error: ${error.message ?: "unknown failure"}" to false
            }
            handler.post { completeTool(call, result, success) }
        }
    }

    /**
     * The activation scan reads PackageManager, battery, network and screen
     * state, so refreshes run on the same worker as ADB and reply on the UI
     * thread. The cached profile keeps the ordinary path cheap.
     */
    private fun withDeviceScan(call: ToolCall, action: (Context) -> String) {
        workerRunner.execute {
            val (result, success) = try {
                val text = action(this@MainActivity)
                text to !text.startsWith("No installed app matches")
            } catch (error: Exception) {
                "Device scan failed: ${error.message ?: "unknown failure"}" to false
            }
            handler.post { completeTool(call, result, success) }
        }
    }

    private fun completeTool(
        call: ToolCall,
        result: String,
        success: Boolean,
        visualJpeg: ByteArray? = null
    ) {
        if (destroyed) return
        chatFeed.finishTool(call.id, result, success)
        SessionHost.respondToTool(call.id, call.name, result, visualJpeg)
    }

    /**
     * Arms one time-limited system command. The accessibility service executes
     * it and calls back exactly once; this activity never assumes success.
     */
    private fun runSystemCommand(
        call: ToolCall,
        command: MaxAccessibility.SystemCommand,
        timeoutMs: Long = MaxAccessibility.SYSTEM_TIMEOUT_MS
    ) {
        if (!MaxAccessibility.isEnabled(this)) {
            completeTool(
                call,
                "Accessibility is off. Turn it on in Settings.",
                false
            )
            return
        }

        pendingSystemTool?.let { old ->
            handler.removeCallbacks(systemTimeout)
            pendingSystemTool = null
            MaxAccessibility.disarmSystem(old.token)
            completeTool(old.call, "The previous system action did not finish", false)
        }

        val token = MaxAccessibility.armSystem(command, timeoutMs)
        pendingSystemTool = PendingSystemTool(call, token)
        handler.postDelayed(
            systemTimeout,
            timeoutMs + 2_500L
        )
    }

    private fun completeSystemTool(
        token: Long,
        success: Boolean,
        message: String,
        visualJpeg: ByteArray? = null
    ) {
        val pending = pendingSystemTool ?: return
        if (pending.token != token) return
        handler.removeCallbacks(systemTimeout)
        pendingSystemTool = null
        completeTool(pending.call, message, success, visualJpeg)
    }

    // ------------------------------------------------------------------ wake

    private fun handleSetWakeup(call: ToolCall) {
        val hour = call.args.optInt("hour", -1)
        val minute = call.args.optInt("minute", -1)
        if (hour !in 0..23 || minute !in 0..59) {
            completeTool(call, "Invalid wake time. Use hour 0-23 and minute 0-59.", false)
            return
        }
        WakeManager.setDailyTime(this, hour, minute)
        WakeManager.setDailyEnabled(this, true)
        val scheduled = WakeManager.scheduleDaily(this)
        val time = String.format(Locale.US, "%02d:%02d", hour, minute)
        val missing = when {
            !WakeManager.notificationsAllowed(this) -> "notification permission"
            !WakeManager.fullScreenAllowed(this) -> "full-screen permission"
            else -> null
        }
        val result = when {
            !scheduled ->
                "Wake time $time saved, but exact-alarm permission is required. Turn it on in Settings > Wake-up system."
            missing != null -> "Wake alarm set for $time, but $missing is required"
            else -> "Wake alarm set for $time"
        }
        completeTool(call, result, scheduled)
    }

    private fun wakeStatus(): String {
        val settings = WakeManager.settings(this)
        val time = String.format(
            Locale.US,
            "%02d:%02d",
            settings.dailyHour,
            settings.dailyMinute
        )
        val nextAt = WakeManager.nextAlarmAt(this)
        val next = if (settings.dailyEnabled && nextAt > 0L) {
            SimpleDateFormat("EEE d MMM, h:mm a", Locale.ENGLISH).format(Date(nextAt))
        } else {
            "Not set"
        }
        val exact = if (WakeManager.canScheduleExact(this)) "ready" else "Permission required"
        val notifications =
            if (WakeManager.notificationsAllowed(this)) "ready" else "Permission required"
        val fullScreen =
            if (WakeManager.fullScreenAllowed(this)) "ready" else "Permission required"
        val battery =
            if (WakeManager.batteryUnrestricted(this)) "unrestricted" else "optimized"
        val wakeWord = when {
            !WakeWordStore.enabled(this) -> "off"
            !WakeWordStore.hasVoice(this) -> "on, voice samples missing"
            WakeWordController.sessionActive -> "on, paused for the live session"
            !WakeWordController.listeningNow -> "on, but the listener is not running"
            else -> "on, listening for \"${WakeWordStore.phrase(this)}\""
        }
        return buildString {
            append("screen wake ").append(if (settings.screenWake) "on" else "off")
            append(", CPU lock ").append(if (settings.cpuWakeLock) "on" else "off")
            append(", daily ").append(time).append(' ')
            append(if (settings.dailyEnabled) "on" else "off")
            append(", next ").append(next)
            append(", exact ").append(exact)
            append(", notifications ").append(notifications)
            append(", full-screen ").append(fullScreen)
            append(", battery ").append(battery)
            append(", boot restore ").append(if (settings.bootRestore) "on" else "off")
            append(", wake word ").append(wakeWord)
        }
    }

    // ---------------------------------------------------------------- torch

    private fun setTorch(on: Boolean): String {
        return try {
            val manager = getSystemService(Context.CAMERA_SERVICE) as? CameraManager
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
    }

    // ---------------------------------------------------------------- clock

    private fun currentTime(): String =
        SimpleDateFormat("EEEE, d MMMM yyyy, h:mm a", Locale.ENGLISH).format(Date())

    // -------------------------------------------------------------- battery

    private fun batteryStatus(): String {
        val intent = registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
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

    // ---------------------------------------------------------------- volume

    private fun setVolume(percent: Int): String {
        val target = percent.coerceIn(0, 100)
        val manager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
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

    // ------------------------------------------------------------- whatsapp

    private fun handleWhatsApp(call: ToolCall) {
        val spoken = call.args.optString("name", "").trim()
        val message = call.args.optString("message", "")

        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), REQUEST_CONTACTS)
            completeTool(call, "Contacts permission is required. Turn it on in Settings.", false)
            return
        }
        if (spoken.isEmpty() || message.isBlank()) {
            completeTool(call, "Contact not found: $spoken", false)
            return
        }

        when (val match = resolver.find(spoken)) {
            is ContactResolver.Match.Multiple -> {
                completeTool(
                    call,
                    "Multiple contacts found: ${match.names.joinToString(", ")}. Say the full name.",
                    false
                )
            }
            is ContactResolver.Match.NotFound -> {
                val suffix = if (match.suggestions.isEmpty()) {
                    ""
                } else {
                    ". Similar: ${match.suggestions.joinToString(", ")}"
                }
                completeTool(call, "Contact not found: $spoken$suffix", false)
            }
            is ContactResolver.Match.Found -> {
                sendWhatsApp(call, match.name, match.number, message)
            }
        }
    }

    private fun sendWhatsApp(
        call: ToolCall,
        displayName: String,
        number: String,
        message: String
    ) {
        if (!MaxAccessibility.isEnabled(this)) {
            openWhatsApp(number, message)
            completeTool(
                call,
                "Accessibility is off. Turn it on in Settings, or press Send yourself now.",
                false
            )
            return
        }

        pendingWhatsApp?.let { old ->
            handler.removeCallbacks(whatsappTimeout)
            completeTool(old.call, "Opened the chat but could not press Send. Please press Send yourself.", false)
        }
        pendingWhatsApp = PendingWhatsApp(call, displayName, number)
        // Arm before the intent so the first WhatsApp window event is allowed.
        MaxAccessibility.armWhatsApp(displayName, number)
        if (!openWhatsApp(number, message)) {
            pendingWhatsApp = null
            MaxAccessibility.disarmWhatsApp()
            completeTool(call, "WhatsApp did not open. Check the app.", false)
            return
        }
        handler.postDelayed(whatsappTimeout, MaxAccessibility.WHATSAPP_TIMEOUT_MS)
    }

    private fun openWhatsApp(number: String, message: String): Boolean {
        val encoded = runCatching { URLEncoder.encode(message, "UTF-8") }.getOrDefault("")
        val url = "https://wa.me/$number?text=$encoded"
        return try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(MaxAccessibility.WHATSAPP_PACKAGE)
            )
            true
        } catch (error: Exception) {
            false
        }
    }

    private fun completeWhatsApp(name: String, number: String) {
        val pending = pendingWhatsApp ?: return
        handler.removeCallbacks(whatsappTimeout)
        pendingWhatsApp = null
        completeTool(
            pending.call,
            "Message sent to ${pending.displayName} (${number.takeLast(4)})",
            true
        )
    }

    // --------------------------------------------------------------- youtube

    private fun handleYouTube(call: ToolCall) {
        val query = call.args.optString("query", "").trim()
        if (query.isEmpty()) {
            completeTool(call, "Opened the search. Please choose the song yourself.", false)
            return
        }
        if (!MaxAccessibility.isEnabled(this)) {
            openYouTube(query)
            completeTool(call, "Opened the search. Please choose the song yourself.", false)
            return
        }

        pendingYouTube?.let { old ->
            handler.removeCallbacks(youtubeTimeout)
            completeTool(old, "Opened the search. Please choose the song yourself.", false)
        }
        pendingYouTube = call
        // Arm before the intent so the first YouTube window event is allowed.
        MaxAccessibility.armYouTube()
        if (!openYouTube(query)) {
            pendingYouTube = null
            MaxAccessibility.disarmYouTube()
            completeTool(call, "YouTube did not open. Check the app.", false)
            return
        }
        handler.postDelayed(youtubeTimeout, MaxAccessibility.YOUTUBE_TIMEOUT_MS)
    }

    private fun openYouTube(query: String): Boolean {
        val encoded = runCatching { URLEncoder.encode(query, "UTF-8") }.getOrDefault("")
        val url = "https://www.youtube.com/results?search_query=$encoded"
        return try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .setPackage(MaxAccessibility.YOUTUBE_PACKAGE)
            )
            true
        } catch (error: Exception) {
            false
        }
    }

    private fun completeYouTube(title: String) {
        val call = pendingYouTube ?: return
        handler.removeCallbacks(youtubeTimeout)
        pendingYouTube = null
        completeTool(call, "Playing: $title", true)
    }

    // ------------------------------------------------------------------ misc

    private fun setKeepScreenOn(on: Boolean) {
        if (on) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /**
     * Applies only the wake options the user enabled. Screen wake is a window
     * flag; CPU wake is a short-lived partial lock held only while live.
     */
    private fun applyWakeSupport(live: Boolean) {
        val settings = WakeManager.settings(this)
        if (live) {
            WakeManager.applyScreenWake(this, settings.screenWake)
        } else {
            WakeManager.applyScreenWake(this, false)
        }
    }

    private fun setPulsing(on: Boolean) {
        if (on) {
            if (pulseAnimator != null) return
            val scaleX = ObjectAnimator.ofFloat(startGlow, View.SCALE_X, 0.96f, 1.10f)
            val scaleY = ObjectAnimator.ofFloat(startGlow, View.SCALE_Y, 0.96f, 1.10f)
            val alpha = ObjectAnimator.ofFloat(startGlow, View.ALPHA, 0.45f, 0.95f)
            listOf(scaleX, scaleY, alpha).forEach {
                it.duration = 1_500L
                it.repeatCount = ValueAnimator.INFINITE
                it.repeatMode = ValueAnimator.REVERSE
            }
            pulseAnimator = AnimatorSet().apply {
                playTogether(scaleX, scaleY, alpha)
                interpolator = AccelerateDecelerateInterpolator()
                start()
            }
        } else {
            pulseAnimator?.cancel()
            pulseAnimator = null
            startGlow.scaleX = 1f
            startGlow.scaleY = 1f
            startGlow.alpha = 1f
        }
    }

    private fun tick() {
        if (Build.VERSION.SDK_INT >= 26) {
            val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
            runCatching {
                vibrator?.vibrate(
                    android.os.VibrationEffect.createOneShot(
                        14,
                        android.os.VibrationEffect.DEFAULT_AMPLITUDE
                    )
                )
            }
        }
    }

    private companion object {
        const val REQUEST_MIC = 41
        const val REQUEST_CONTACTS = 42
        const val REQUEST_SCREEN_SHARE = 43
    }
}
