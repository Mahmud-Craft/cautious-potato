package com.aura.live.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.service.voice.VoiceInteractionService
import android.text.Editable
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import com.aura.live.R
import com.aura.live.access.MaxAccessibility
import com.aura.live.adb.WirelessAdb
import com.aura.live.adb.WirelessAdbDiscovery
import com.aura.live.assist.MaxVoiceInteractionService
import com.aura.live.core.AppSettings
import com.aura.live.core.Prefs
import com.aura.live.data.ChatRepository
import com.aura.live.data.Logs
import com.aura.live.data.Memory
import com.aura.live.data.MissionPolicy
import com.aura.live.data.TaskCounts
import com.aura.live.data.TaskRecord
import com.aura.live.data.TaskStatus
import com.aura.live.data.TaskStore
import com.aura.live.device.DeviceEnvironment
import com.aura.live.keep.MaxGuardService
import com.aura.live.live.VoiceCatalog
import com.aura.live.privileged.DhizukuBridge
import com.aura.live.wifi.SafeWifiManager
import com.aura.live.wifi.WifiVerdict
import com.aura.live.wake.WakeManager
import com.aura.live.wake.WakeWordController
import com.aura.live.wake.WakeWordStore
import com.aura.live.wake.offline.EnrollmentSample
import com.aura.live.wake.offline.WakeEnrollmentSession
import com.aura.live.wake.offline.WakeProfile
import com.aura.live.wake.offline.WakeTemplate
import kotlin.math.roundToInt
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The clay settings panel. Everything the user changes is staged in [draft]
 * and written when they press Save or Back.
 *
 * The API key is never shown in full unless the eye is pressed. Even then it is
 * only visible inside this field; it never reaches Logs, chips, or tool output.
 */
class SettingsSheetController(
    private val activity: Activity,
    private val overlay: View,
    private val prefs: Prefs,
    private val memory: Memory,
    private val chatRepository: ChatRepository,
    private val taskStore: TaskStore,
    private val onHistoryCleared: () -> Unit = {},
    private val onSaved: (AppSettings) -> Unit,
    private val onWakeChanged: () -> Unit = {},
    private val onOpenGuide: () -> Unit = {},
    private val onOpenBrowser: () -> Unit = {}
) {

    private val scrim: View = overlay.findViewById(R.id.settingsScrim)
    private val panel: View = overlay.findViewById(R.id.settingsPanel)
    private val scroll: ScrollView = overlay.findViewById(R.id.settingsScroll)
    private val home: LinearLayout = overlay.findViewById(R.id.settingsHome)
    private val newPages: LinearLayout = overlay.findViewById(R.id.settingsNewPages)
    private val pageTitle: TextView = overlay.findViewById(R.id.settingsPageTitle)
    private val pageSubtitle: TextView = overlay.findViewById(R.id.settingsPageSubtitle)

    private val nameCard: View = overlay.findViewById(R.id.nameCard)
    private val voiceCard: View = overlay.findViewById(R.id.voiceCard)
    private val behaviorCard: View = overlay.findViewById(R.id.behaviorCard)
    private val keyCard: View = overlay.findViewById(R.id.keyCard)
    private val memoriesCard: View = overlay.findViewById(R.id.memoriesCard)
    private val webCard: View = overlay.findViewById(R.id.webCard)
    private val accessCard: View = overlay.findViewById(R.id.accessCard)
    private val assistantCard: View = overlay.findViewById(R.id.assistantCard)
    private val logsCard: View = overlay.findViewById(R.id.logsCard)
    private val deviceScanCard: View = overlay.findViewById(R.id.deviceScanCard)
    private val wakeCard: View = overlay.findViewById(R.id.wakeCard)
    private val wakeWordCard: View = overlay.findViewById(R.id.wakeWordCard)

    /** The XML cards, hidden and re-shown one page at a time. */
    private val allCards: List<View> by lazy {
        listOf(
            nameCard, voiceCard, behaviorCard, assistantCard,
            wakeCard, wakeWordCard, keyCard, memoriesCard, webCard,
            adbCard, accessCard, deviceScanCard, logsCard
        )
    }

    /** Cards built here because they are entirely new. */
    private lateinit var interfaceCard: LinearLayout
    private lateinit var screenCard: LinearLayout
    private lateinit var aboutCard: LinearLayout
    private lateinit var wifiCard: LinearLayout
    private lateinit var wirelessCard: LinearLayout
    private lateinit var ownerCard: LinearLayout
    private lateinit var cursorCard: LinearLayout
    private lateinit var tasksCard: LinearLayout
    private lateinit var historyCard: LinearLayout
    private val extraCards = ArrayList<LinearLayout>(9)

    private lateinit var interfaceHapticsSwitch: Switch
    private lateinit var interfaceScaleSeek: SeekBar
    private lateinit var interfaceScaleValue: TextView
    private lateinit var interfaceSecureSwitch: Switch
    private lateinit var screenMasterSwitch: Switch
    private lateinit var screenDirectOpenSwitch: Switch
    private lateinit var screenSettleSeek: SeekBar
    private lateinit var screenSettleValue: TextView
    private lateinit var screenMaxSeek: SeekBar
    private lateinit var screenMaxValue: TextView
    private lateinit var screenOffNote: TextView

    private lateinit var wifiMasterSwitch: Switch
    private lateinit var wifiStatusText: TextView
    private lateinit var wifiResultsList: LinearLayout
    private lateinit var wifiScanButton: Button
    private lateinit var wifiStopButton: Button
    private lateinit var wifiGrantButton: Button
    private lateinit var wifiWifiSettingsButton: Button
    private lateinit var wifiLocationSettingsButton: Button

    private lateinit var wirelessStatusText: TextView
    private lateinit var wirelessKeepAliveSwitch: Switch
    private lateinit var ownerStatusText: TextView

    private lateinit var cursorEnabledSwitch: Switch
    private lateinit var cursorSizeSeek: SeekBar
    private lateinit var cursorSizeValue: TextView
    private lateinit var cursorLingerSeek: SeekBar
    private lateinit var cursorLingerValue: TextView
    private lateinit var cursorRippleSwitch: Switch
    private lateinit var cursorStatusText: TextView

    private lateinit var tasksPlanningSwitch: Switch
    private lateinit var tasksMissionsSwitch: Switch
    private lateinit var tasksMissionMinutesSeek: SeekBar
    private lateinit var tasksMissionMinutesValue: TextView
    private lateinit var tasksMaxSeek: SeekBar
    private lateinit var tasksMaxValue: TextView
    private lateinit var tasksStatusText: TextView
    private lateinit var tasksEmptyText: TextView
    private lateinit var tasksList: LinearLayout

    private lateinit var historyContextSeek: SeekBar
    private lateinit var historyContextValue: TextView
    private lateinit var historyStatusText: TextView
    private lateinit var historyKeyStatusText: TextView
    private lateinit var historyTasksStatusText: TextView

    private val searchInput: EditText = overlay.findViewById(R.id.settingsSearch)
    private val clearKeyButton: Button = overlay.findViewById(R.id.clearKeyButton)
    private var searchQuery = ""
    private var savedChatCount = 0
    private var bindingCursor = false
    private var bindingTasks = false
    private var bindingHistory = false
    private val privilegedExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor()
    private var bindingWireless = false

    private val memoryExportButton: Button =
        overlay.findViewById(R.id.memoryExportButton)
    private val memoryClearButton: Button =
        overlay.findViewById(R.id.memoryClearButton)
    private val logsCopyButton: Button = overlay.findViewById(R.id.logsCopyButton)
    private val logsClearButton: Button = overlay.findViewById(R.id.logsClearButton)
    private val webZoomSeek: SeekBar = overlay.findViewById(R.id.webZoomSeek)
    private val webZoomValue: TextView = overlay.findViewById(R.id.webZoomValue)
    private val webWideSwitch: Switch = overlay.findViewById(R.id.webWideSwitch)

    private var currentPage = Page.HOME
    private var bindingInterface = false
    private var bindingScreen = false
    private var bindingWeb = false
    private var bindingWifi = false

    private val ACCENT_BLUE = Color.parseColor("#5B7CFA")
    private val ACCENT_INDIGO = Color.parseColor("#7C8CFF")
    private val ACCENT_CYAN = Color.parseColor("#3FA8C9")
    private val ACCENT_AMBER = Color.parseColor("#D89A3C")
    private val ACCENT_GREEN = Color.parseColor("#3E9E6B")
    private val ACCENT_RED = Color.parseColor("#D9526B")
    private val ACCENT_VIOLET = Color.parseColor("#8B7BD8")

    /**
     * Every control lives on its own page. The home hub is built at runtime;
     * the other pages reuse the existing XML cards.
     */
    private enum class Page(val title: Int, val subtitle: Int) {
        HOME(R.string.settings_title, R.string.settings_home_subtitle),
        IDENTITY(R.string.settings_page_identity, R.string.settings_page_identity_sub),
        BEHAVIOUR(R.string.settings_page_behaviour, R.string.settings_page_behaviour_sub),
        INTERFACE(R.string.settings_page_interface, R.string.settings_page_interface_sub),
        WAKE(R.string.settings_page_wake, R.string.settings_page_wake_sub),
        WAKE_WORD(R.string.settings_page_wake_word, R.string.settings_page_wake_word_sub),
        PRIVACY(R.string.settings_page_privacy, R.string.settings_page_privacy_sub),
        MEMORY(R.string.settings_page_memory, R.string.settings_page_memory_sub),
        BROWSER(R.string.settings_page_browser, R.string.settings_page_browser_sub),
        SCREEN(R.string.settings_page_screen, R.string.settings_page_screen_sub),
        DEVICE(R.string.settings_page_device, R.string.settings_page_device_sub),
        WIFI(R.string.settings_page_wifi, R.string.settings_page_wifi_sub),
        ADB(R.string.settings_page_adb, R.string.settings_page_adb_sub),
        WIRELESS(R.string.settings_page_wireless, R.string.settings_page_wireless_sub),
        OWNER(R.string.settings_page_owner, R.string.settings_page_owner_sub),
        CURSOR(R.string.settings_page_cursor, R.string.settings_page_cursor_sub),
        TASKS(R.string.settings_page_tasks, R.string.settings_page_tasks_sub),
        HISTORY(R.string.settings_page_history, R.string.settings_page_history_sub),
        ADVANCED(R.string.settings_page_advanced, R.string.settings_page_advanced_sub),
        ABOUT(R.string.settings_page_about, R.string.settings_page_about_sub)
    }

    private data class HubRow(
        val iconRes: Int,
        val accent: Int,
        val titleRes: Int,
        val summary: String,
        val keywords: String,
        val open: () -> Unit
    )

    private data class HubGroup(val labelRes: Int, val rows: List<HubRow>)

    private val behaviorPills: List<TextView> = listOf(
        overlay.findViewById(R.id.behaviorWarm),
        overlay.findViewById(R.id.behaviorBalanced),
        overlay.findViewById(R.id.behaviorFocused)
    )
    private val behaviorStyleHelp: TextView =
        overlay.findViewById(R.id.behaviorStyleHelp)
    private val behaviorEmotionSwitch: Switch =
        overlay.findViewById(R.id.behaviorEmotionSwitch)
    private val behaviorWitSwitch: Switch =
        overlay.findViewById(R.id.behaviorWitSwitch)
    private val behaviorProactiveSwitch: Switch =
        overlay.findViewById(R.id.behaviorProactiveSwitch)
    private val webPills: List<TextView> = listOf(
        overlay.findViewById(R.id.webEngineDuck),
        overlay.findViewById(R.id.webEngineGoogle),
        overlay.findViewById(R.id.webEngineBing)
    )
    private val webEngineHelp: TextView = overlay.findViewById(R.id.webEngineHelp)
    private val openBrowserButton: Button = overlay.findViewById(R.id.openBrowserButton)
    private val adbCard: View = overlay.findViewById(R.id.adbCard)
    private val adbEnableSwitch: Switch = overlay.findViewById(R.id.adbEnableSwitch)
    private val adbHostInput: EditText = overlay.findViewById(R.id.adbHostInput)
    private val adbPortInput: EditText = overlay.findViewById(R.id.adbPortInput)
    private val adbTestButton: Button = overlay.findViewById(R.id.adbTestButton)
    private val adbStatus: TextView = overlay.findViewById(R.id.adbStatus)
    private val adbTestExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor()

    private val nameInput: EditText = overlay.findViewById(R.id.assistantNameInput)
    private val voiceRow: View = overlay.findViewById(R.id.voiceRow)
    private val voiceName: TextView = overlay.findViewById(R.id.voiceName)
    private val keyInput: EditText = overlay.findViewById(R.id.apiKeyInput)
    private val toggleKey: ImageButton = overlay.findViewById(R.id.toggleKeyButton)
    private val memoryList: LinearLayout = overlay.findViewById(R.id.memoryList)
    private val memoriesEmpty: TextView = overlay.findViewById(R.id.memoriesEmpty)
    private val memoryVaultStatus: TextView =
        overlay.findViewById(R.id.memoryVaultStatus)
    private val accessibilityStatus: TextView = overlay.findViewById(R.id.accessibilityStatus)
    private val accessibilityAutoStatus: TextView =
        overlay.findViewById(R.id.accessibilityAutoStatus)
    private val accessibilityButton: Button = overlay.findViewById(R.id.accessibilityButton)
    private val keepAliveSwitch: Switch = overlay.findViewById(R.id.keepAliveSwitch)
    private val keepAliveStatus: TextView = overlay.findViewById(R.id.keepAliveStatus)
    private val accessibilityOemButton: Button =
        overlay.findViewById(R.id.accessibilityOemButton)
    private val accessibilityAppInfoButton: Button =
        overlay.findViewById(R.id.accessibilityAppInfoButton)
    private val assistantStatus: TextView = overlay.findViewById(R.id.assistantStatus)
    private val assistantButton: Button = overlay.findViewById(R.id.assistantButton)
    private val assistantSettingsButton: Button =
        overlay.findViewById(R.id.assistantSettingsButton)
    private val logsText: TextView = overlay.findViewById(R.id.logsText)
    private val deviceScanSummary: TextView = overlay.findViewById(R.id.deviceScanSummary)
    private val deviceScanButton: Button = overlay.findViewById(R.id.deviceScanButton)
    private val appVersion: TextView = overlay.findViewById(R.id.appVersion)
    private val backButton: View = overlay.findViewById(R.id.backSettingsButton)
    private val saveButton: Button = overlay.findViewById(R.id.saveSettingsButton)
    private val guideButton: Button = overlay.findViewById(R.id.guideButton)

    private val wakeScreenSwitch: Switch = overlay.findViewById(R.id.wakeScreenSwitch)
    private val wakeScreenStatus: TextView = overlay.findViewById(R.id.wakeScreenStatus)
    private val wakeCpuSwitch: Switch = overlay.findViewById(R.id.wakeCpuSwitch)
    private val wakeCpuStatus: TextView = overlay.findViewById(R.id.wakeCpuStatus)
    private val wakeAlarmSwitch: Switch = overlay.findViewById(R.id.wakeAlarmSwitch)
    private val wakeAlarmStatus: TextView = overlay.findViewById(R.id.wakeAlarmStatus)
    private val wakeTimeRow: View = overlay.findViewById(R.id.wakeTimeRow)
    private val wakeTimeLabel: TextView = overlay.findViewById(R.id.wakeTimeLabel)
    private val wakeTimeButton: Button = overlay.findViewById(R.id.wakeTimeButton)
    private val wakeBootSwitch: Switch = overlay.findViewById(R.id.wakeBootSwitch)
    private val wakeBootStatus: TextView = overlay.findViewById(R.id.wakeBootStatus)
    private val wakeBatteryStatus: TextView = overlay.findViewById(R.id.wakeBatteryStatus)
    private val wakeFixButton: Button = overlay.findViewById(R.id.wakeFixButton)
    private val wakeTestButton: Button = overlay.findViewById(R.id.wakeTestButton)

    private val wakeWordStatus: TextView = overlay.findViewById(R.id.wakeWordStatus)
    private val wakeWordSwitch: Switch = overlay.findViewById(R.id.wakeWordSwitch)
    private val wakeWordClapSwitch: Switch = overlay.findViewById(R.id.wakeWordClapSwitch)
    private val wakeWordClapHelp: TextView = overlay.findViewById(R.id.wakeWordClapHelp)
    private val wakeWordVoiceStatus: TextView =
        overlay.findViewById(R.id.wakeWordVoiceStatus)
    private val wakeWordVoiceButton: Button = overlay.findViewById(R.id.wakeWordVoiceButton)
    private val wakeWordSensitivity: SeekBar = overlay.findViewById(R.id.wakeWordSensitivity)
    private val wakeWordSensitivityValue: TextView =
        overlay.findViewById(R.id.wakeWordSensitivityValue)
    private val wakeWordVariantList: LinearLayout = overlay.findViewById(R.id.wakeWordVariantList)
    private val wakeWordVariantsEmpty: TextView =
        overlay.findViewById(R.id.wakeWordVariantsEmpty)
    private val wakeWordLearningStatus: TextView =
        overlay.findViewById(R.id.wakeWordLearningStatus)
    private val wakeWordMissedButton: Button = overlay.findViewById(R.id.wakeWordMissedButton)
    private val wakeWordNotMeButton: Button = overlay.findViewById(R.id.wakeWordNotMeButton)
    private val wakeWordResetButton: Button = overlay.findViewById(R.id.wakeWordResetButton)

    private val animator = SheetAnimator(overlay, panel, scrim)

    private var draft = AppSettings()
    private var revealed = false
    private var bindingWake = false
    private var bindingWakeWord = false
    private var bindingAccessibility = false
    private var wakeEnrolling = false
    private var wakeEnableAfterEnrollment = false
    private var pendingWakeEnable = false
    private var pendingVoiceRecord = false
    private var wakeEnrollDialog: AlertDialog? = null
    private var wakeEnrollment: WakeEnrollmentSession? = null

    val isOpen: Boolean get() = animator.isOpen

    init {
        backButton.setOnClickListener {
            if (!handleBack()) saveAndClose()
        }
        scrim.setOnClickListener { close() }
        saveButton.setOnClickListener { saveAndClose() }
        guideButton.setOnClickListener { onOpenGuide() }
        deviceScanButton.setOnClickListener { showDeviceScan() }
        openBrowserButton.setOnClickListener {
            saveAndClose()
            onOpenBrowser()
        }
        memoryExportButton.setOnClickListener { exportVault() }
        memoryClearButton.setOnClickListener { confirmClearMemories() }
        logsCopyButton.setOnClickListener { copyLogs() }
        logsClearButton.setOnClickListener { clearLogs() }
        toggleKey.setOnClickListener { toggleReveal() }
        clearKeyButton.setOnClickListener { confirmClearKey() }
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty().trim()
                if (isOpen && currentPage == Page.HOME) bindHome()
            }
        })
        adbEnableSwitch.setOnCheckedChangeListener { _, checked ->
            draft = draft.copy(adbEnabled = checked)
            adbStatus.setText(
                if (checked) R.string.adb_status_idle else R.string.adb_bridge_off
            )
        }
        adbTestButton.setOnClickListener { testAdbConnection() }
        voiceRow.setOnClickListener { chooseVoice() }
        accessibilityButton.setOnClickListener { openAccessibilitySettings() }
        accessibilityOemButton.setOnClickListener { openOemSettings() }
        accessibilityAppInfoButton.setOnClickListener { openAppInfo() }
        assistantButton.setOnClickListener { requestAssistantRole() }
        assistantSettingsButton.setOnClickListener { openAssistantSettings() }
        keepAliveSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingAccessibility) return@setOnCheckedChangeListener
            MaxGuardService.setEnabled(activity, checked)
            bindAccessibility()
        }
        wakeTimeButton.setOnClickListener { chooseWakeTime() }
        wakeFixButton.setOnClickListener { fixWakeCapability() }
        wakeTestButton.setOnClickListener { runWakeTest() }
        wakeScreenSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingWake) return@setOnCheckedChangeListener
            WakeManager.setScreenWake(activity, checked)
            bindWake()
            onWakeChanged()
        }
        wakeCpuSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingWake) return@setOnCheckedChangeListener
            WakeManager.setCpuWakeLock(activity, checked)
            bindWake()
            onWakeChanged()
        }
        wakeAlarmSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingWake) return@setOnCheckedChangeListener
            WakeManager.setDailyEnabled(activity, checked)
            if (checked) {
                WakeManager.scheduleDaily(activity)
                onWakeChanged()
            }
            bindWake()
        }
        wakeBootSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingWake) return@setOnCheckedChangeListener
            WakeManager.setBootRestore(activity, checked)
            bindWake()
        }

        wakeWordSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingWakeWord || wakeEnrolling) return@setOnCheckedChangeListener
            if (checked) {
                requestWakeWordEnable()
            } else {
                disableWakeWord()
            }
        }
        wakeWordClapSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingWakeWord) return@setOnCheckedChangeListener
            WakeWordStore.setClapWake(activity, checked)
            if (WakeWordStore.enabled(activity) && !WakeWordController.sessionActive) {
                WakeWordController.restartListening(activity)
            }
            bindWakeWord()
        }
        wakeWordVoiceButton.setOnClickListener { requestWakeWordVoice() }
        wakeWordMissedButton.setOnClickListener {
            WakeWordController.markMissed(activity)
            Ui.showToast(activity, R.string.wake_word_missed_toast)
            bindWakeWord()
        }
        wakeWordNotMeButton.setOnClickListener {
            WakeWordController.markNotMe(activity)
            Ui.showToast(activity, R.string.wake_word_not_me_toast)
            bindWakeWord()
        }
        wakeWordResetButton.setOnClickListener {
            WakeWordStore.resetLearning(activity)
            if (WakeWordStore.enabled(activity) && !WakeWordController.sessionActive) {
                WakeWordController.restartListening(activity)
            }
            Ui.showToast(activity, R.string.wake_word_reset_toast)
            bindWakeWord()
        }
        wakeWordSensitivity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                wakeWordSensitivityValue.text = String.format(
                    Locale.US,
                    "%.2f",
                    progress.coerceIn(0, 100) / 100f
                )
            }

            override fun onStartTrackingTouch(bar: SeekBar?) = Unit

            override fun onStopTrackingTouch(bar: SeekBar?) {
                if (bindingWakeWord || bar == null) return
                WakeWordStore.setBaseSensitivity(activity, bar.progress / 100f)
                if (WakeWordStore.enabled(activity) && !WakeWordController.sessionActive) {
                    WakeWordController.restartListening(activity)
                }
                bindWakeWord()
            }
        })

        setupBehavior()
        setupSearchEngine()
        setupBrowserDisplay()
        buildExtraCards()

        Clay.apply(nameCard, Color.parseColor("#FBFBFF"), 28f, 7f)
        Clay.apply(voiceCard, Color.parseColor("#F7FAFF"), 28f, 7f)
        Clay.apply(behaviorCard, Color.parseColor("#F7F8FF"), 28f, 7f)
        Clay.apply(keyCard, Color.parseColor("#F8F7FF"), 28f, 7f)
        Clay.apply(memoriesCard, Color.parseColor("#FFF8FB"), 28f, 7f)
        Clay.apply(webCard, Color.parseColor("#F6FBFF"), 28f, 7f)
        Clay.apply(adbCard, Color.parseColor("#F5F8FF"), 28f, 7f)
        Clay.apply(accessCard, Color.parseColor("#F4FBFF"), 28f, 7f)
        Clay.apply(assistantCard, Color.parseColor("#F7F8FF"), 28f, 7f)
        Clay.apply(logsCard, Color.parseColor("#F8FAFF"), 28f, 7f)
        Clay.apply(deviceScanCard, Color.parseColor("#F4FAFF"), 28f, 7f)
        Clay.apply(wakeCard, Color.parseColor("#F6F9FF"), 28f, 7f)
        Clay.apply(wakeWordCard, Color.parseColor("#F5FBFF"), 28f, 7f)
        Clay.apply(accessibilityButton, Color.parseColor("#E7F3FF"), 20f, 5f)
        Clay.apply(accessibilityOemButton, Color.parseColor("#F1F5FF"), 20f, 5f)
        Clay.apply(accessibilityAppInfoButton, Color.parseColor("#F6F8FF"), 20f, 5f)
        Clay.apply(assistantButton, Color.parseColor("#E7F3FF"), 20f, 5f)
        Clay.apply(assistantSettingsButton, Color.parseColor("#F1F5FF"), 20f, 5f)
        Clay.apply(wakeFixButton, Color.parseColor("#E7F3FF"), 20f, 5f)
        Clay.apply(wakeTestButton, Color.parseColor("#F1EDFF"), 20f, 5f)
        Clay.apply(wakeWordVoiceButton, Color.parseColor("#E7F3FF"), 20f, 5f)
        Clay.apply(wakeWordMissedButton, Color.parseColor("#EAF9F2"), 18f, 4f)
        Clay.apply(wakeWordNotMeButton, Color.parseColor("#FFF1F3"), 18f, 4f)
        Clay.apply(wakeWordResetButton, Color.parseColor("#F6F8FF"), 18f, 4f)
        Clay.apply(saveButton, Color.parseColor("#DDF4FF"), 24f, 8f)
        Clay.apply(memoryExportButton, Color.parseColor("#EEF4FF"), 16f, 4f)
        Clay.apply(memoryClearButton, Color.parseColor("#FFF1F3"), 16f, 4f)
        Clay.apply(logsCopyButton, Color.parseColor("#EEF4FF"), 16f, 4f)
        Clay.apply(logsClearButton, Color.parseColor("#FFF1F3"), 16f, 4f)
        Clay.apply(clearKeyButton, Color.parseColor("#FFF1F3"), 18f, 4f)
        Clay.press(clearKeyButton)
        Clay.apply(adbTestButton, Color.parseColor("#E7F3FF"), 20f, 5f)
        Clay.press(adbTestButton)
        Clay.press(deviceScanButton)
        Clay.press(accessibilityButton)
        Clay.press(accessibilityOemButton)
        Clay.press(accessibilityAppInfoButton)
        Clay.press(assistantButton)
        Clay.press(assistantSettingsButton)
        Clay.press(wakeFixButton)
        Clay.press(wakeTestButton)
        Clay.press(wakeWordVoiceButton)
        Clay.press(wakeWordMissedButton)
        Clay.press(wakeWordNotMeButton)
        Clay.press(wakeWordResetButton)
        Clay.press(memoryExportButton)
        Clay.press(memoryClearButton)
        Clay.press(logsCopyButton)
        Clay.press(logsClearButton)
        Clay.press(saveButton)
    }

    /**
     * The settings are grouped into four sections. The pill bar jumps to a
     * section and follows the scroll position, so the categories stay useful
     * in a sheet that is taller than the screen.
     */
    /**
     * The three manner pills and the three behaviour switches only change the
     * draft until Save. Style is a tone hint; the switches are honest booleans.
     */
    private fun setupBehavior() {
        val styles = listOf(
            AppSettings.STYLE_WARM,
            AppSettings.STYLE_BALANCED,
            AppSettings.STYLE_FOCUSED
        )
        behaviorPills.forEachIndexed { index, pill ->
            pill.setOnClickListener {
                draft = draft.copy(behaviorStyle = styles[index])
                bindBehaviorStyle()
            }
        }
        behaviorEmotionSwitch.setOnCheckedChangeListener { _, checked ->
            draft = draft.copy(emotionalAwareness = checked)
        }
        behaviorWitSwitch.setOnCheckedChangeListener { _, checked ->
            draft = draft.copy(dryWit = checked)
        }
        behaviorProactiveSwitch.setOnCheckedChangeListener { _, checked ->
            draft = draft.copy(proactiveHelp = checked)
        }
    }

    /**
     * The search engine is an honest preference: it changes the URL MAX
     * loads, not what a page or a tool result says. Only Save writes it.
     */
    private fun setupSearchEngine() {
        val engines = listOf(
            AppSettings.SEARCH_DUCKDUCKGO,
            AppSettings.SEARCH_GOOGLE,
            AppSettings.SEARCH_BING
        )
        webPills.forEachIndexed { index, pill ->
            pill.setOnClickListener {
                draft = draft.copy(searchEngine = engines[index])
                bindSearchEngine()
            }
        }
    }

    private fun bindSearchEngine() {
        val engines = listOf(
            AppSettings.SEARCH_DUCKDUCKGO,
            AppSettings.SEARCH_GOOGLE,
            AppSettings.SEARCH_BING
        )
        webPills.forEachIndexed { index, pill ->
            val active = draft.safeSearchEngine == engines[index]
            pill.setBackgroundResource(
                if (active) R.drawable.bg_category_pill_active
                else R.drawable.bg_category_pill
            )
            pill.setTextColor(
                activity.getColor(if (active) R.color.slate else R.color.text_secondary)
            )
        }
        webEngineHelp.text = activity.getString(
            R.string.web_engine_current,
            when (draft.safeSearchEngine) {
                AppSettings.SEARCH_GOOGLE -> "Google"
                AppSettings.SEARCH_BING -> "Bing"
                else -> "DuckDuckGo"
            }
        )
    }

    private fun bindAdb() {
        adbEnableSwitch.isChecked = draft.adbEnabled
        adbHostInput.setText(draft.safeAdbHost)
        adbPortInput.setText(draft.safeAdbPort.toString())
        adbStatus.setText(
            if (draft.adbEnabled) R.string.adb_status_idle else R.string.adb_bridge_off
        )
    }

    /**
     * Tests the staged host and port without saving, so a wrong address is
     * visible before it becomes part of the settings. The socket runs off the
     * main thread and the sheet shows the real answer.
     */
    private fun testAdbConnection() {
        val port = adbPortInput.text.toString().toIntOrNull() ?: draft.safeAdbPort
        val probe = draft.copy(
            adbEnabled = adbEnableSwitch.isChecked,
            adbHost = adbHostInput.text.toString().trim(),
            adbPort = port
        )
        adbStatus.setText(R.string.adb_testing)
        adbTestExecutor.execute {
            val (message, success) = com.aura.live.adb.AdbBridge.status(probe)
            activity.runOnUiThread {
                if (!isOpen) return@runOnUiThread
                adbStatus.text = message
                adbStatus.setTextColor(
                    activity.getColor(if (success) R.color.green else R.color.text_secondary)
                )
            }
        }
    }

    private fun bindBehavior() {
        bindBehaviorStyle()
        behaviorEmotionSwitch.isChecked = draft.emotionalAwareness
        behaviorWitSwitch.isChecked = draft.dryWit
        behaviorProactiveSwitch.isChecked = draft.proactiveHelp
    }

    private fun bindBehaviorStyle() {
        val styles = listOf(
            AppSettings.STYLE_WARM,
            AppSettings.STYLE_BALANCED,
            AppSettings.STYLE_FOCUSED
        )
        behaviorPills.forEachIndexed { index, pill ->
            val active = draft.safeStyle == styles[index]
            pill.setBackgroundResource(
                if (active) R.drawable.bg_category_pill_active
                else R.drawable.bg_category_pill
            )
            pill.setTextColor(
                activity.getColor(if (active) R.color.slate else R.color.text_secondary)
            )
        }
        behaviorStyleHelp.setText(
            when (draft.safeStyle) {
                AppSettings.STYLE_WARM -> R.string.behavior_style_warm
                AppSettings.STYLE_FOCUSED -> R.string.behavior_style_focused
                else -> R.string.behavior_style_balanced
            }
        )
    }

    /**
     * Shows exactly one page. Every XML card, the two runtime cards and the
     * footer are hidden first, then the page's own pieces are made visible.
     */
    private fun showPage(page: Page) {
        currentPage = page
        pageTitle.setText(page.title)
        pageSubtitle.setText(page.subtitle)
        if (page != Page.HOME) {
            val manager = activity.getSystemService(Context.INPUT_METHOD_SERVICE)
                as? InputMethodManager
            manager?.hideSoftInputFromWindow(overlay.windowToken, 0)
            activity.currentFocus?.clearFocus()
        }
        home.visibility = View.GONE
        allCards.forEach { it.visibility = View.GONE }
        extraCards.forEach { it.visibility = View.GONE }
        newPages.visibility = View.GONE
        guideButton.visibility = View.GONE
        appVersion.visibility = View.GONE
        searchInput.visibility = if (page == Page.HOME) View.VISIBLE else View.GONE
        when (page) {
            Page.HOME -> {
                bindHome()
                home.visibility = View.VISIBLE
            }
            Page.IDENTITY -> reveal(nameCard, voiceCard, assistantCard)
            Page.BEHAVIOUR -> reveal(behaviorCard)
            Page.INTERFACE -> revealExtra(interfaceCard)
            Page.WAKE -> reveal(wakeCard)
            Page.WAKE_WORD -> reveal(wakeWordCard)
            Page.PRIVACY -> reveal(keyCard)
            Page.MEMORY -> reveal(memoriesCard)
            Page.BROWSER -> reveal(webCard)
            Page.SCREEN -> {
                reveal(accessCard)
                revealExtra(screenCard)
            }
            Page.DEVICE -> reveal(deviceScanCard)
            Page.WIFI -> revealExtra(wifiCard)
            Page.ADB -> reveal(adbCard)
            Page.WIRELESS -> {
                revealExtra(wirelessCard)
                refreshWirelessAsync()
            }
            Page.OWNER -> {
                revealExtra(ownerCard)
                refreshOwnerAsync()
            }
            Page.CURSOR -> {
                revealExtra(cursorCard)
                bindCursor()
            }
            Page.TASKS -> {
                revealExtra(tasksCard)
                bindTasks()
            }
            Page.HISTORY -> {
                revealExtra(historyCard)
                bindHistory()
            }
            Page.ADVANCED -> {
                reveal(logsCard)
                guideButton.visibility = View.VISIBLE
                appVersion.visibility = View.VISIBLE
            }
            Page.ABOUT -> revealExtra(aboutCard)
        }
        scroll.scrollTo(0, 0)
        if (isOpen) {
            scroll.alpha = 0f
            scroll.translationY = Ui.dp(activity, 8f).toFloat()
            scroll.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(150L)
                .start()
        }
    }

    private fun reveal(vararg cards: View) {
        cards.forEach { it.visibility = View.VISIBLE }
    }

    private fun revealExtra(card: View) {
        newPages.visibility = View.VISIBLE
        card.visibility = View.VISIBLE
    }

    /**
     * The hardware Back button and the sheet's back arrow both leave one page
     * at a time. Returns true when the press was consumed by the settings.
     */
    fun handleBack(): Boolean {
        if (!isOpen) return false
        if (currentPage != Page.HOME) {
            showPage(Page.HOME)
            return true
        }
        return false
    }

    /** Back from the hub applies the staged settings, like the Save button. */
    fun dismissSaving() {
        saveAndClose()
    }

    // ---------------------------------------------------------------------
    // Home hub
    // ---------------------------------------------------------------------

    private fun bindHome() {
        home.removeAllViews()
        val stats = memory.stats()
        val accessibility = MaxAccessibility.isEnabled(activity)
        val wakeEnabled = WakeWordStore.enabled(activity)
        val wake = WakeManager.settings(activity)
        val extras = listOf(
            draft.emotionalAwareness,
            draft.dryWit,
            draft.proactiveHelp
        ).count { it }
        val taskCounts = runCatching { taskStore.counts() }.getOrDefault(TaskCounts())
        val groups = listOf(
            HubGroup(
                R.string.settings_home_group_assistant,
                listOf(
                    HubRow(
                        R.drawable.ic_voice,
                        ACCENT_BLUE,
                        R.string.menu_identity,
                        activity.getString(
                            R.string.home_summary_identity,
                            draft.safeName,
                            VoiceCatalog.find(draft.voice).name
                        ),
                        "name voice assistant role wake",
                        { showPage(Page.IDENTITY) }
                    ),
                    HubRow(
                        R.drawable.ic_spark,
                        ACCENT_INDIGO,
                        R.string.menu_behaviour,
                        activity.getString(
                            R.string.home_summary_behaviour,
                            styleLabel(),
                            extras
                        ),
                        "tone warm balanced focused emotion wit proactive help style",
                        { showPage(Page.BEHAVIOUR) }
                    ),
                    HubRow(
                        R.drawable.ic_settings,
                        ACCENT_CYAN,
                        R.string.menu_interface,
                        activity.getString(
                            R.string.home_summary_interface,
                            onOff(draft.haptics),
                            draft.safeChatScale,
                            activity.getString(
                                if (draft.secureWindow) R.string.home_summary_interface_hidden
                                else R.string.home_summary_interface_visible
                            )
                        ),
                        "haptics text size scale secure window privacy preview",
                        { showPage(Page.INTERFACE) }
                    )
                )
            ),
            HubGroup(
                R.string.settings_home_group_wake,
                listOf(
                    HubRow(
                        R.drawable.ic_refresh,
                        ACCENT_AMBER,
                        R.string.menu_wake,
                        activity.getString(
                            R.string.home_summary_wake,
                            onOff(wake.screenWake),
                            onOff(wake.dailyEnabled)
                        ),
                        "wake screen cpu alarm boot battery timer clock",
                        { showPage(Page.WAKE) }
                    ),
                    HubRow(
                        R.drawable.ic_mic,
                        ACCENT_GREEN,
                        R.string.menu_wake_word,
                        if (wakeEnabled) {
                            activity.getString(
                                R.string.home_summary_wake_word_on,
                                WakeWordStore.phrase(activity)
                            )
                        } else {
                            activity.getString(R.string.home_summary_wake_word_off)
                        },
                        "wake word phrase voice clap sensitivity learning microphone",
                        { showPage(Page.WAKE_WORD) }
                    )
                )
            ),
            HubGroup(
                R.string.settings_home_group_privacy,
                listOf(
                    HubRow(
                        R.drawable.ic_key,
                        ACCENT_RED,
                        R.string.menu_privacy,
                        activity.getString(
                            if (draft.hasKey) R.string.home_summary_key_set
                            else R.string.home_summary_key_missing
                        ),
                        "api key gemini password secret token clear",
                        { showPage(Page.PRIVACY) }
                    ),
                    HubRow(
                        R.drawable.ic_shield,
                        ACCENT_VIOLET,
                        R.string.menu_memory,
                        activity.getString(
                            R.string.home_summary_memory,
                            stats.notes,
                            stats.links,
                            stats.tags
                        ),
                        "memory vault notes markdown tags links export clear",
                        { showPage(Page.MEMORY) }
                    )
                )
            ),
            HubGroup(
                R.string.settings_home_group_agent,
                listOf(
                    HubRow(
                        R.drawable.ic_eye,
                        ACCENT_AMBER,
                        R.string.menu_cursor,
                        if (draft.cursorEnabled) {
                            activity.getString(
                                R.string.home_summary_cursor_on,
                                draft.safeCursorSize,
                                draft.safeCursorLingerMs
                            )
                        } else {
                            activity.getString(R.string.home_summary_cursor_off)
                        },
                        "cursor mouse pointer overlay arrow size scale linger ripple tap visual",
                        { showPage(Page.CURSOR) }
                    ),
                    HubRow(
                        R.drawable.ic_check,
                        ACCENT_BLUE,
                        R.string.menu_tasks,
                        activity.getString(
                            R.string.home_summary_tasks,
                            onOff(draft.planningEnabled),
                            taskCounts.open,
                            taskCounts.closed
                        ),
                        "plans tasks todo checklist steps progress planning actions limit steps mission missions autonomous long running",
                        { showPage(Page.TASKS) }
                    ),
                    HubRow(
                        R.drawable.ic_shield,
                        ACCENT_GREEN,
                        R.string.menu_history,
                        activity.getString(
                            R.string.home_summary_history,
                            savedChatCount,
                            draft.safeHistoryContext
                        ),
                        "history chat transcript context clear data api key reset tasks",
                        { showPage(Page.HISTORY) }
                    )
                )
            ),
            HubGroup(
                R.string.settings_home_group_web,
                listOf(
                    HubRow(
                        R.drawable.ic_globe,
                        ACCENT_CYAN,
                        R.string.menu_browser,
                        activity.getString(
                            R.string.home_summary_browser,
                            engineLabel(),
                            draft.safeBrowserZoom
                        ),
                        "browser web search engine google bing duckduckgo zoom wide layout",
                        { showPage(Page.BROWSER) }
                    )
                )
            ),
            HubGroup(
                R.string.settings_home_group_device,
                listOf(
                    HubRow(
                        R.drawable.ic_eye,
                        ACCENT_AMBER,
                        R.string.menu_screen,
                        if (draft.screenControl) {
                            activity.getString(
                                R.string.home_summary_screen_on,
                                draft.safeScreenMaxElements,
                                draft.safeScreenSettleMs
                            )
                        } else {
                            activity.getString(R.string.home_summary_screen_off)
                        },
                        "screen control accessibility look tap swipe gesture settle elements guide",
                        { showPage(Page.SCREEN) }
                    ),
                    HubRow(
                        R.drawable.ic_model,
                        ACCENT_BLUE,
                        R.string.menu_device,
                        runCatching { DeviceEnvironment.ensure(activity) }.getOrNull()
                            ?.let { DeviceEnvironment.shortLine(it) }
                            ?: activity.getString(R.string.guide_value_unavailable),
                        "device android environment scan phone model battery network permissions apps",
                        { showPage(Page.DEVICE) }
                    ),
                    HubRow(
                        R.drawable.ic_shield,
                        ACCENT_GREEN,
                        R.string.menu_wifi,
                        wifiHomeSummary(),
                        "wifi safe free network scan connect open risky",
                        { showPage(Page.WIFI) }
                    ),
                    HubRow(
                        R.drawable.ic_external,
                        ACCENT_INDIGO,
                        R.string.menu_adb,
                        if (draft.adbEnabled) {
                            activity.getString(
                                R.string.home_summary_adb_on,
                                draft.safeAdbHost,
                                draft.safeAdbPort
                            )
                        } else {
                            activity.getString(R.string.home_summary_adb_off)
                        },
                        "adb bridge shell server host port debugging command",
                        { showPage(Page.ADB) }
                    ),
                    HubRow(
                        R.drawable.ic_refresh,
                        ACCENT_CYAN,
                        R.string.menu_wireless,
                        wirelessHomeSummary(),
                        "wireless adb debugging keep alive timer discover loopback",
                        { showPage(Page.WIRELESS) }
                    ),
                    HubRow(
                        R.drawable.ic_shield,
                        ACCENT_VIOLET,
                        R.string.menu_owner,
                        ownerHomeSummary(),
                        "device owner profile dhizuku permission grant",
                        { showPage(Page.OWNER) }
                    )
                )
            ),
            HubGroup(
                R.string.settings_home_group_system,
                listOf(
                    HubRow(
                        R.drawable.ic_copy,
                        ACCENT_GREEN,
                        R.string.menu_advanced,
                        activity.getString(R.string.home_summary_logs, Logs.tail(200).size),
                        "logs diagnostics debug copy clear guide version build",
                        { showPage(Page.ADVANCED) }
                    ),
                    HubRow(
                        R.drawable.ic_check,
                        ACCENT_CYAN,
                        R.string.menu_guide,
                        activity.getString(R.string.home_summary_guide),
                        "guide help settings reference all values documentation",
                        { onOpenGuide() }
                    ),
                    HubRow(
                        R.drawable.ic_info,
                        ACCENT_VIOLET,
                        R.string.menu_about,
                        activity.getString(R.string.home_summary_about),
                        "about version build update device limits",
                        { showPage(Page.ABOUT) }
                    )
                )
            )
        )

        val tokens = searchQuery.lowercase(Locale.US)
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        if (tokens.isEmpty()) {
            addHomeChips(accessibility, wakeEnabled, stats.notes)
        }
        var shown = 0
        for (group in groups) {
            val label = activity.getString(group.labelRes)
            val rows = group.rows.filter { row ->
                if (tokens.isEmpty()) return@filter true
                val haystack = buildString {
                    append(activity.getString(row.titleRes)).append(' ')
                    append(row.summary).append(' ')
                    append(row.keywords).append(' ')
                    append(label)
                }.lowercase(Locale.US)
                tokens.all { it in haystack }
            }
            if (rows.isEmpty()) continue
            addHomeGroup(group.labelRes)
            rows.forEach { addHomeRow(it) }
            shown += rows.size
        }
        if (shown == 0) {
            val empty = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(
                    Ui.dp(activity, 16f),
                    Ui.dp(activity, 40f),
                    Ui.dp(activity, 16f),
                    Ui.dp(activity, 24f)
                )
            }
            empty.addView(labelText(R.string.settings_search_empty_title))
            val body = bodyText(R.string.settings_search_empty_body)
            body.gravity = Gravity.CENTER_HORIZONTAL
            body.setPadding(0, Ui.dp(activity, 6f), 0, 0)
            empty.addView(body)
            home.addView(empty)
        }
    }

    private fun addHomeChips(accessibility: Boolean, wake: Boolean, notes: Int) {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Ui.dp(activity, 2f) }
        }
        val chips = listOf(
            Triple(
                R.string.home_quick_access,
                activity.getString(
                    if (accessibility) R.string.home_quick_on
                    else R.string.home_quick_off
                ),
                ACCENT_BLUE to { showPage(Page.SCREEN) }
            ),
            Triple(
                R.string.home_quick_wake,
                activity.getString(
                    if (wake) R.string.home_quick_on
                    else R.string.home_quick_off
                ),
                ACCENT_GREEN to { showPage(Page.WAKE_WORD) }
            ),
            Triple(
                R.string.home_quick_memory,
                notes.toString(),
                ACCENT_VIOLET to { showPage(Page.MEMORY) }
            )
        )
        chips.forEachIndexed { index, (labelRes, value, spec) ->
            val (accent, open) = spec
            val chip = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(
                    Ui.dp(activity, 12f),
                    Ui.dp(activity, 9f),
                    Ui.dp(activity, 12f),
                    Ui.dp(activity, 9f)
                )
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    if (index > 0) marginStart = Ui.dp(activity, 8f)
                }
            }
            Clay.apply(chip, pale(accent), 18f, 4f)
            Clay.press(chip)
            chip.setOnClickListener { open() }
            val label = TextView(activity).apply {
                text = activity.getString(labelRes).uppercase(Locale.US)
                setTextColor(activity.getColor(R.color.text_muted))
                textSize = 8.5f
                letterSpacing = 0.1f
                tag = "weight:800"
            }
            Typefaces.apply(label)
            chip.addView(label)
            val valueText = TextView(activity).apply {
                text = value
                setTextColor(activity.getColor(R.color.slate))
                textSize = 14f
                tag = "weight:800"
                setPadding(0, Ui.dp(activity, 1f), 0, 0)
            }
            Typefaces.apply(valueText)
            chip.addView(valueText)
            row.addView(chip)
        }
        home.addView(row)
    }

    private fun addHomeGroup(labelRes: Int) {
        val label = TextView(activity).apply {
            text = activity.getString(labelRes).uppercase(Locale.US)
            setTextColor(activity.getColor(R.color.text_muted))
            textSize = 9.5f
            letterSpacing = 0.14f
            tag = "weight:800"
            setPadding(
                Ui.dp(activity, 6f),
                Ui.dp(activity, 18f),
                0,
                Ui.dp(activity, 2f)
            )
        }
        Typefaces.apply(label)
        home.addView(label)
    }

    private fun addHomeRow(spec: HubRow) {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(
                Ui.dp(activity, 12f),
                Ui.dp(activity, 10f),
                Ui.dp(activity, 10f),
                Ui.dp(activity, 10f)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Ui.dp(activity, 7f) }
        }
        Clay.apply(row, Color.parseColor("#FCFDFF"), 22f, 6f)
        Clay.press(row)
        row.setOnClickListener { spec.open() }

        val tile = android.widget.FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                Ui.dp(activity, 40f),
                Ui.dp(activity, 40f)
            )
        }
        Clay.apply(tile, pale(spec.accent), 14f, 4f)
        tile.addView(ImageView(activity).apply {
            setImageResource(spec.iconRes)
            imageTintList = android.content.res.ColorStateList.valueOf(spec.accent)
            layoutParams = android.widget.FrameLayout.LayoutParams(
                Ui.dp(activity, 20f),
                Ui.dp(activity, 20f),
                Gravity.CENTER
            )
        })
        row.addView(tile)

        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(activity, 12f), 0, Ui.dp(activity, 6f), 0)
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        }
        val title = TextView(activity).apply {
            setText(spec.titleRes)
            setTextColor(activity.getColor(R.color.slate))
            textSize = 13.5f
            tag = "weight:700"
        }
        Typefaces.apply(title)
        column.addView(title)
        val sub = TextView(activity).apply {
            text = spec.summary
            setTextColor(activity.getColor(R.color.text_secondary))
            textSize = 10.5f
            tag = "weight:500"
            maxLines = 2
            setLineSpacing(0f, 1.1f)
            setPadding(0, Ui.dp(activity, 1f), 0, 0)
        }
        Typefaces.apply(sub)
        column.addView(sub)
        row.addView(column)

        row.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_chevron)
            imageTintList = android.content.res.ColorStateList.valueOf(
                activity.getColor(R.color.text_muted)
            )
            layoutParams = LinearLayout.LayoutParams(
                Ui.dp(activity, 14f),
                Ui.dp(activity, 14f)
            )
        })
        home.addView(row)
    }

    private fun onOff(value: Boolean): String = activity.getString(
        if (value) R.string.home_quick_on else R.string.home_quick_off
    )

    private fun styleLabel(): String = activity.getString(
        when (draft.safeStyle) {
            AppSettings.STYLE_WARM -> R.string.behavior_warm
            AppSettings.STYLE_FOCUSED -> R.string.behavior_focused
            else -> R.string.behavior_balanced
        }
    )

    private fun engineLabel(): String = when (draft.safeSearchEngine) {
        AppSettings.SEARCH_GOOGLE -> "Google"
        AppSettings.SEARCH_BING -> "Bing"
        else -> "DuckDuckGo"
    }

    // ---------------------------------------------------------------------
    // Interface, screen-control and about pages
    // ---------------------------------------------------------------------

    private fun buildExtraCards() {
        interfaceCard = buildPageCard()
        fillInterfaceCard(interfaceCard)
        screenCard = buildPageCard()
        fillScreenCard(screenCard)
        aboutCard = buildPageCard()
        fillAboutCard(aboutCard)
        wifiCard = buildPageCard()
        fillWifiCard(wifiCard)
        wirelessCard = buildPageCard()
        fillWirelessCard(wirelessCard)
        ownerCard = buildPageCard()
        fillOwnerCard(ownerCard)
        cursorCard = buildPageCard()
        fillCursorCard(cursorCard)
        tasksCard = buildPageCard()
        fillTasksCard(tasksCard)
        historyCard = buildPageCard()
        fillHistoryCard(historyCard)
        extraCards.add(interfaceCard)
        extraCards.add(screenCard)
        extraCards.add(aboutCard)
        extraCards.add(wifiCard)
        extraCards.add(wirelessCard)
        extraCards.add(ownerCard)
        extraCards.add(cursorCard)
        extraCards.add(tasksCard)
        extraCards.add(historyCard)
        extraCards.forEach {
            it.visibility = View.GONE
            newPages.addView(it)
        }
    }

    private fun buildPageCard(): LinearLayout {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                Ui.dp(activity, 18f),
                Ui.dp(activity, 16f),
                Ui.dp(activity, 18f),
                Ui.dp(activity, 16f)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Ui.dp(activity, 12f) }
        }
        Clay.apply(card, Color.parseColor("#FBFBFF"), 28f, 7f)
        return card
    }

    private fun labelText(res: Int): TextView = TextView(activity).apply {
        setText(res)
        setTextColor(activity.getColor(R.color.slate))
        textSize = 12.5f
        tag = "weight:700"
    }.also { Typefaces.apply(it) }

    private fun bodyText(res: Int, size: Float = 10.5f): TextView = TextView(activity).apply {
        setText(res)
        setTextColor(activity.getColor(R.color.text_secondary))
        textSize = size
        tag = "weight:500"
        setLineSpacing(0f, 1.12f)
    }.also { Typefaces.apply(it) }

    private fun cardSection(res: Int): TextView = TextView(activity).apply {
        text = activity.getString(res).uppercase(Locale.US)
        setTextColor(activity.getColor(R.color.text_muted))
        textSize = 8.5f
        letterSpacing = 0.14f
        tag = "weight:800"
        setPadding(0, Ui.dp(activity, 15f), 0, Ui.dp(activity, 1f))
    }.also { Typefaces.apply(it) }

    private fun addSwitchRow(
        card: LinearLayout,
        labelRes: Int,
        helpRes: Int,
        control: Switch
    ) {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ui.dp(activity, 7f), 0, 0)
        }
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        }
        column.addView(labelText(labelRes))
        column.addView(bodyText(helpRes))
        row.addView(column)
        row.addView(control)
        card.addView(row)
    }

    private fun addSliderHead(card: LinearLayout, labelRes: Int, value: TextView): LinearLayout {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ui.dp(activity, 12f), 0, 0)
        }
        val label = labelText(labelRes)
        label.layoutParams = LinearLayout.LayoutParams(
            0,
            LinearLayout.LayoutParams.WRAP_CONTENT,
            1f
        )
        row.addView(label)
        value.setTextColor(activity.getColor(R.color.slate))
        value.textSize = 11.5f
        value.tag = "weight:800"
        Typefaces.apply(value)
        row.addView(value)
        card.addView(row)
        return row
    }

    private fun fillInterfaceCard(card: LinearLayout) {
        card.addView(cardSection(R.string.interface_section_look))

        interfaceHapticsSwitch = Switch(activity)
        addSwitchRow(
            card,
            R.string.interface_haptics,
            R.string.interface_haptics_help,
            interfaceHapticsSwitch
        )
        interfaceHapticsSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingInterface) return@setOnCheckedChangeListener
            draft = draft.copy(haptics = checked)
        }

        interfaceScaleValue = TextView(activity)
        addSliderHead(card, R.string.interface_chat_scale, interfaceScaleValue)
        card.addView(bodyText(R.string.interface_chat_scale_help, 10f))
        interfaceScaleSeek = SeekBar(activity).apply {
            min = 85
            max = 130
            setPadding(0, Ui.dp(activity, 4f), 0, 0)
        }
        card.addView(interfaceScaleSeek)
        interfaceScaleSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    interfaceScaleValue.text =
                        activity.getString(R.string.percent_value, progress)
                    if (bindingInterface || !fromUser) return
                    draft = draft.copy(chatScale = progress)
                }

                override fun onStartTrackingTouch(bar: SeekBar?) = Unit

                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
            }
        )

        card.addView(cardSection(R.string.interface_section_privacy))
        interfaceSecureSwitch = Switch(activity)
        addSwitchRow(
            card,
            R.string.interface_secure,
            R.string.interface_secure_help,
            interfaceSecureSwitch
        )
        interfaceSecureSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingInterface) return@setOnCheckedChangeListener
            draft = draft.copy(secureWindow = checked)
        }

        card.addView(noteText(R.string.interface_note, false))
    }

    private fun fillScreenCard(card: LinearLayout) {
        screenMasterSwitch = Switch(activity)
        addSwitchRow(
            card,
            R.string.screen_master,
            R.string.screen_master_help,
            screenMasterSwitch
        )
        screenMasterSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingScreen) return@setOnCheckedChangeListener
            draft = draft.copy(screenControl = checked)
            screenOffNote.visibility = if (checked) View.GONE else View.VISIBLE
        }

        screenDirectOpenSwitch = Switch(activity)
        addSwitchRow(
            card,
            R.string.screen_direct_open,
            R.string.screen_direct_open_help,
            screenDirectOpenSwitch
        )
        screenDirectOpenSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingScreen) return@setOnCheckedChangeListener
            draft = draft.copy(directAppOpen = checked)
        }

        card.addView(cardSection(R.string.screen_section_timing))

        screenSettleValue = TextView(activity)
        addSliderHead(card, R.string.screen_settle, screenSettleValue)
        card.addView(bodyText(R.string.screen_settle_help, 10f))
        screenSettleSeek = SeekBar(activity).apply {
            min = 250
            max = 1200
        }
        card.addView(screenSettleSeek)
        screenSettleSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    screenSettleValue.text = activity.getString(R.string.ms_value, progress)
                    if (bindingScreen || !fromUser) return
                    draft = draft.copy(screenSettleMs = progress)
                }

                override fun onStartTrackingTouch(bar: SeekBar?) = Unit

                override fun onStopTrackingTouch(bar: SeekBar?) {
                    if (bindingScreen || bar == null) return
                    val snapped = ((bar.progress + 25) / 50) * 50
                    bar.progress = snapped
                    draft = draft.copy(screenSettleMs = snapped)
                }
            }
        )

        screenMaxValue = TextView(activity)
        addSliderHead(card, R.string.screen_max, screenMaxValue)
        card.addView(bodyText(R.string.screen_max_help, 10f))
        screenMaxSeek = SeekBar(activity).apply {
            min = 25
            max = 100
        }
        card.addView(screenMaxSeek)
        screenMaxSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    screenMaxValue.text =
                        activity.getString(R.string.elements_value, progress)
                    if (bindingScreen || !fromUser) return
                    draft = draft.copy(screenMaxElements = progress)
                }

                override fun onStartTrackingTouch(bar: SeekBar?) = Unit

                override fun onStopTrackingTouch(bar: SeekBar?) {
                    if (bindingScreen || bar == null) return
                    val snapped = ((bar.progress + 2) / 5) * 5
                    bar.progress = snapped
                    draft = draft.copy(screenMaxElements = snapped)
                }
            }
        )

        screenOffNote = noteText(R.string.screen_off_note, true)
        card.addView(screenOffNote)
        card.addView(noteText(R.string.screen_note, false))
    }

    private fun fillWifiCard(card: LinearLayout) {
        wifiMasterSwitch = Switch(activity)
        addSwitchRow(
            card,
            R.string.wifi_master,
            R.string.wifi_master_help,
            wifiMasterSwitch
        )
        wifiMasterSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingWifi) return@setOnCheckedChangeListener
            prefs.setFreeWifiOn(checked)
            if (checked) {
                SafeWifiManager.sync(activity)
                if (SafeWifiManager.missingPermissions(activity).isNotEmpty()) {
                    requestWifiPermissions()
                }
            } else {
                SafeWifiManager.sync(activity)
            }
            bindWifi()
        }

        card.addView(cardSection(R.string.wifi_section_status))
        wifiStatusText = TextView(activity).apply {
            setTextColor(activity.getColor(R.color.slate))
            textSize = 11.5f
            tag = "weight:600"
            setLineSpacing(0f, 1.12f)
            setPadding(0, Ui.dp(activity, 6f), 0, 0)
        }.also { Typefaces.apply(it) }
        card.addView(wifiStatusText)

        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, Ui.dp(activity, 10f), 0, 0)
        }
        val actionScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(actions)
        }
        card.addView(actionScroll)

        wifiScanButton = wifiButton(R.string.wifi_scan_now, "#E7F3FF") {
            if (!prefs.freeWifiOn()) {
                Ui.showToast(activity, R.string.wifi_scan_disabled)
                return@wifiButton
            }
            if (SafeWifiManager.missingPermissions(activity).isNotEmpty()) {
                SafeWifiManager.sync(activity)
                requestWifiPermissions()
                return@wifiButton
            }
            SafeWifiManager.scanNow(activity)
        }
        actions.addView(wifiScanButton)

        wifiStopButton = wifiButton(R.string.wifi_stop, "#FFF1F3") {
            SafeWifiManager.stop(activity)
        }
        actions.addView(wifiStopButton)

        wifiGrantButton = wifiButton(R.string.wifi_grant, "#EEF4FF") {
            if (SafeWifiManager.missingPermissions(activity).isEmpty()) {
                Ui.showToast(activity, R.string.wifi_permission_granted)
                SafeWifiManager.sync(activity)
                bindWifi()
            } else {
                requestWifiPermissions()
            }
        }
        actions.addView(wifiGrantButton)

        wifiWifiSettingsButton = wifiButton(R.string.wifi_open_settings, "#F1F5FF") {
            runCatching {
                activity.startActivity(SafeWifiManager.openWifiSettingsIntent(activity))
            }
        }
        actions.addView(wifiWifiSettingsButton)

        wifiLocationSettingsButton = wifiButton(R.string.wifi_open_location, "#F1F5FF") {
            runCatching {
                activity.startActivity(SafeWifiManager.openLocationSettingsIntent(activity))
            }
        }
        actions.addView(wifiLocationSettingsButton)

        card.addView(cardSection(R.string.wifi_section_results))
        wifiResultsList = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        card.addView(wifiResultsList)
        card.addView(noteText(R.string.wifi_android_note, false))
        card.addView(noteText(R.string.wifi_limits, true))
    }

    // ---------------------------------------------------------------------
    // Wireless ADB and Device Owner / Dhizuku pages
    // ---------------------------------------------------------------------

    private fun fillWirelessCard(card: LinearLayout) {
        card.addView(bodyText(R.string.wireless_intro))

        card.addView(cardSection(R.string.wireless_section_status))
        wirelessStatusText = TextView(activity).apply {
            setTextColor(activity.getColor(R.color.slate))
            textSize = 11.5f
            tag = "weight:600"
            setLineSpacing(0f, 1.16f)
            setPadding(0, Ui.dp(activity, 6f), 0, 0)
        }.also { Typefaces.apply(it) }
        card.addView(wirelessStatusText)

        addButtonRow(
            card,
            listOf(
                wifiButton(R.string.wireless_refresh, "#EEF4FF") { refreshWirelessAsync() },
                wifiButton(R.string.wireless_on, "#EAF9F2") {
                    runWirelessAction { WirelessAdb.turnOn(it) }
                },
                wifiButton(R.string.wireless_off, "#FFF1F3") {
                    runWirelessAction { WirelessAdb.turnOff(it) }
                },
                wifiButton(R.string.wireless_discover, "#E7F3FF") {
                    runWirelessAction { ctx ->
                        val result = WirelessAdbDiscovery.discover(ctx)
                        result.message to result.success
                    }
                }
            )
        )

        card.addView(cardSection(R.string.wireless_section_auto))
        wirelessKeepAliveSwitch = Switch(activity)
        addSwitchRow(
            card,
            R.string.wireless_keepalive,
            R.string.wireless_keepalive_help,
            wirelessKeepAliveSwitch
        )
        wirelessKeepAliveSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingWireless) return@setOnCheckedChangeListener
            runWirelessAction { WirelessAdb.setKeepAlive(it, checked) }
        }
        addButtonRow(
            card,
            listOf(
                wifiButton(R.string.wireless_trust, "#EAF9F2") {
                    runWirelessAction { WirelessAdb.trustCurrentNetwork(it) }
                },
                wifiButton(R.string.wireless_forget_all, "#FFF1F3") {
                    runWirelessAction { WirelessAdb.forgetTrustedNetwork(it, null) }
                }
            )
        )

        card.addView(cardSection(R.string.wireless_section_timer))
        addButtonRow(
            card,
            listOf(
                wifiButton(R.string.wireless_timer_15, "#E7F3FF") {
                    runWirelessAction { WirelessAdb.startTimer(it, 15) }
                },
                wifiButton(R.string.wireless_timer_60, "#E7F3FF") {
                    runWirelessAction { WirelessAdb.startTimer(it, 60) }
                },
                wifiButton(R.string.wireless_timer_360, "#E7F3FF") {
                    runWirelessAction { WirelessAdb.startTimer(it, 360) }
                },
                wifiButton(R.string.wireless_timer_cancel, "#F1F5FF") {
                    runWirelessAction { WirelessAdb.stopTimer(it) }
                }
            )
        )

        card.addView(noteText(R.string.wireless_note_permission, false))
        card.addView(noteText(R.string.wireless_note_limits, true))
    }

    private fun fillOwnerCard(card: LinearLayout) {
        card.addView(bodyText(R.string.owner_intro))

        card.addView(cardSection(R.string.owner_section_status))
        ownerStatusText = TextView(activity).apply {
            setTextColor(activity.getColor(R.color.slate))
            textSize = 11.5f
            tag = "weight:600"
            setLineSpacing(0f, 1.16f)
            setPadding(0, Ui.dp(activity, 6f), 0, 0)
        }.also { Typefaces.apply(it) }
        card.addView(ownerStatusText)

        addButtonRow(
            card,
            listOf(
                wifiButton(R.string.owner_refresh, "#EEF4FF") { refreshOwnerAsync() },
                wifiButton(R.string.owner_request, "#EAF9F2") { requestDhizukuPermission() },
                wifiButton(R.string.owner_connect, "#E7F3FF") {
                    runPrivilegedAction({ ctx ->
                        val (service, message) = DhizukuBridge.connectUserService(ctx)
                        message to (service != null)
                    }) {
                        refreshOwnerAsync()
                    }
                }
            )
        )

        card.addView(cardSection(R.string.owner_section_grant))
        val grantButtons = DhizukuBridge.permissionTokens.map { (token, _) ->
            val label = activity.getString(
                R.string.owner_grant_button,
                permissionLabel(token)
            )
            actionButton(label, "#F1F5FF") {
                runPrivilegedAction({ ctx -> DhizukuBridge.grantPermission(ctx, token) }) {
                    refreshOwnerAsync()
                    if (currentPage == Page.HOME) bindHome()
                }
            }
        }
        addButtonRow(card, grantButtons)

        card.addView(noteText(R.string.owner_note_permission, false))
        card.addView(noteText(R.string.owner_note_limits, true))
    }

    private fun fillCursorCard(card: LinearLayout) {
        cursorStatusText = TextView(activity).apply {
            setTextColor(activity.getColor(R.color.slate))
            textSize = 11.5f
            tag = "weight:600"
            setLineSpacing(0f, 1.16f)
        }.also { Typefaces.apply(it) }
        card.addView(cursorStatusText)

        card.addView(cardSection(R.string.cursor_section_pointer))
        cursorEnabledSwitch = Switch(activity)
        addSwitchRow(
            card,
            R.string.cursor_enabled,
            R.string.cursor_enabled_help,
            cursorEnabledSwitch
        )
        cursorEnabledSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingCursor) return@setOnCheckedChangeListener
            draft = draft.copy(cursorEnabled = checked)
            updateCursorPreview()
        }

        cursorSizeValue = TextView(activity)
        addSliderHead(card, R.string.cursor_size, cursorSizeValue)
        card.addView(bodyText(R.string.cursor_size_help, 10f))
        cursorSizeSeek = SeekBar(activity).apply {
            min = 60
            max = 140
        }
        card.addView(cursorSizeSeek)
        cursorSizeSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    cursorSizeValue.text =
                        activity.getString(R.string.cursor_size_value, progress)
                    if (bindingCursor || !fromUser) return
                    draft = draft.copy(cursorSize = progress)
                    updateCursorPreview()
                }

                override fun onStartTrackingTouch(bar: SeekBar?) = Unit

                override fun onStopTrackingTouch(bar: SeekBar?) {
                    if (bindingCursor || bar == null) return
                    val snapped = ((bar.progress + 2) / 5) * 5
                    bar.progress = snapped.coerceIn(60, 140)
                    draft = draft.copy(cursorSize = bar.progress)
                    updateCursorPreview()
                }
            }
        )

        cursorLingerValue = TextView(activity)
        addSliderHead(card, R.string.cursor_linger, cursorLingerValue)
        card.addView(bodyText(R.string.cursor_linger_help, 10f))
        cursorLingerSeek = SeekBar(activity).apply {
            min = 600
            max = 4000
        }
        card.addView(cursorLingerSeek)
        cursorLingerSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    cursorLingerValue.text =
                        activity.getString(R.string.cursor_linger_value, progress)
                    if (bindingCursor || !fromUser) return
                    draft = draft.copy(cursorLingerMs = progress)
                    updateCursorPreview()
                }

                override fun onStartTrackingTouch(bar: SeekBar?) = Unit

                override fun onStopTrackingTouch(bar: SeekBar?) {
                    if (bindingCursor || bar == null) return
                    val snapped = (((bar.progress + 50) / 100) * 100).coerceIn(600, 4000)
                    bar.progress = snapped
                    draft = draft.copy(cursorLingerMs = snapped)
                    updateCursorPreview()
                }
            }
        )

        cursorRippleSwitch = Switch(activity)
        addSwitchRow(
            card,
            R.string.cursor_ripple,
            R.string.cursor_ripple_help,
            cursorRippleSwitch
        )
        cursorRippleSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingCursor) return@setOnCheckedChangeListener
            draft = draft.copy(cursorRipple = checked)
            updateCursorPreview()
        }
        card.addView(noteText(R.string.cursor_note, false))
        updateCursorPreview()
    }

    private fun updateCursorPreview() {
        if (!::cursorStatusText.isInitialized) return
        cursorStatusText.text = when {
            !MaxAccessibility.isEnabled(activity) ->
                activity.getString(R.string.cursor_status_accessibility_off)
            !draft.cursorEnabled ->
                activity.getString(R.string.cursor_status_off)
            else -> activity.getString(
                R.string.cursor_status_on,
                draft.safeCursorSize,
                draft.safeCursorLingerMs,
                onOff(draft.cursorRipple)
            )
        }
    }

    private fun fillTasksCard(card: LinearLayout) {
        card.addView(cardSection(R.string.tasks_section_planning))
        tasksPlanningSwitch = Switch(activity)
        addSwitchRow(
            card,
            R.string.tasks_planning,
            R.string.tasks_planning_help,
            tasksPlanningSwitch
        )
        tasksPlanningSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingTasks) return@setOnCheckedChangeListener
            draft = draft.copy(planningEnabled = checked)
        }

        card.addView(cardSection(R.string.tasks_section_missions))
        tasksMissionsSwitch = Switch(activity)
        addSwitchRow(
            card,
            R.string.tasks_missions,
            R.string.tasks_missions_help,
            tasksMissionsSwitch
        )
        tasksMissionsSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingTasks) return@setOnCheckedChangeListener
            draft = draft.copy(missionsEnabled = checked)
        }

        tasksMissionMinutesValue = TextView(activity)
        addSliderHead(card, R.string.tasks_mission_minutes, tasksMissionMinutesValue)
        card.addView(bodyText(R.string.tasks_mission_minutes_help, 10f))
        tasksMissionMinutesSeek = SeekBar(activity).apply {
            min = MissionPolicy.MIN_MINUTES
            max = MissionPolicy.MAX_MINUTES
        }
        card.addView(tasksMissionMinutesSeek)
        tasksMissionMinutesSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    tasksMissionMinutesValue.text = activity.getString(
                        R.string.tasks_mission_minutes_value,
                        MissionPolicy.clampMinutes(progress)
                    )
                    if (bindingTasks || !fromUser) return
                    draft = draft.copy(
                        missionDefaultMinutes = MissionPolicy.clampMinutes(progress)
                    )
                }

                override fun onStartTrackingTouch(bar: SeekBar?) = Unit

                override fun onStopTrackingTouch(bar: SeekBar?) {
                    if (bindingTasks || bar == null) return
                    val snapped = MissionPolicy.clampMinutes(
                        ((bar.progress + 2) / 5) * 5
                    )
                    bar.progress = snapped
                    draft = draft.copy(missionDefaultMinutes = snapped)
                }
            }
        )

        tasksMaxValue = TextView(activity)
        addSliderHead(card, R.string.tasks_max_actions, tasksMaxValue)
        card.addView(bodyText(R.string.tasks_max_actions_help, 10f))
        tasksMaxSeek = SeekBar(activity).apply {
            min = 5
            max = 100
        }
        card.addView(tasksMaxSeek)
        tasksMaxSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    tasksMaxValue.text =
                        activity.getString(R.string.tasks_actions_value, progress)
                    if (bindingTasks || !fromUser) return
                    draft = draft.copy(maxActionsPerRequest = progress)
                }

                override fun onStartTrackingTouch(bar: SeekBar?) = Unit

                override fun onStopTrackingTouch(bar: SeekBar?) {
                    if (bindingTasks || bar == null) return
                    val snapped = (((bar.progress + 2) / 5) * 5).coerceIn(5, 100)
                    bar.progress = snapped
                    draft = draft.copy(maxActionsPerRequest = snapped)
                }
            }
        )

        card.addView(cardSection(R.string.tasks_section_status))
        tasksStatusText = TextView(activity).apply {
            setTextColor(activity.getColor(R.color.slate))
            textSize = 11.5f
            tag = "weight:600"
            setLineSpacing(0f, 1.14f)
        }.also { Typefaces.apply(it) }
        card.addView(tasksStatusText)
        tasksEmptyText = bodyText(R.string.tasks_empty)
        tasksEmptyText.setPadding(0, Ui.dp(activity, 8f), 0, 0)
        card.addView(tasksEmptyText)
        tasksList = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        card.addView(tasksList)
        addButtonRow(
            card,
            listOf(
                actionButton(activity.getString(R.string.tasks_refresh), "#EEF4FF") {
                    bindTasks()
                },
                actionButton(activity.getString(R.string.tasks_delete_finished), "#FFF1F3") {
                    confirmDeleteFinishedTasks()
                },
                actionButton(activity.getString(R.string.tasks_clear_all), "#FFF1F3") {
                    confirmClearTasks()
                }
            )
        )
        card.addView(noteText(R.string.tasks_note, false))
    }

    private fun fillHistoryCard(card: LinearLayout) {
        card.addView(cardSection(R.string.history_section_context))
        historyContextValue = TextView(activity)
        addSliderHead(card, R.string.history_context, historyContextValue)
        card.addView(bodyText(R.string.history_context_help, 10f))
        historyContextSeek = SeekBar(activity).apply {
            min = 0
            max = 30
        }
        card.addView(historyContextSeek)
        historyContextSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    historyContextValue.text = if (progress <= 0) {
                        activity.getString(R.string.history_context_off)
                    } else {
                        activity.getString(R.string.history_context_value, progress)
                    }
                    if (bindingHistory || !fromUser) return
                    draft = draft.copy(historyContext = progress)
                }

                override fun onStartTrackingTouch(bar: SeekBar?) = Unit

                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
            }
        )

        card.addView(cardSection(R.string.history_section_storage))
        historyStatusText = bodyText(R.string.history_count_value, 11.5f).apply {
            text = activity.getString(R.string.history_count_value, savedChatCount)
            setLineSpacing(0f, 1.16f)
        }
        card.addView(historyStatusText)
        historyKeyStatusText = bodyText(R.string.history_key_missing, 11.5f).apply {
            setPadding(0, Ui.dp(activity, 4f), 0, 0)
        }
        card.addView(historyKeyStatusText)
        historyTasksStatusText = bodyText(R.string.history_tasks_value, 11.5f).apply {
            text = activity.getString(R.string.history_tasks_value, 0, 0)
            setPadding(0, Ui.dp(activity, 4f), 0, 0)
        }
        card.addView(historyTasksStatusText)

        card.addView(cardSection(R.string.history_section_actions))
        addButtonRow(
            card,
            listOf(
                actionButton(activity.getString(R.string.history_clear_chat), "#FFF1F3") {
                    confirmClearChat()
                },
                actionButton(activity.getString(R.string.history_clear_key), "#FFF1F3") {
                    confirmClearKey()
                },
                actionButton(activity.getString(R.string.history_tasks_manage), "#EEF4FF") {
                    showPage(Page.TASKS)
                }
            )
        )
        card.addView(noteText(R.string.history_note, false))
    }

    private fun permissionLabel(token: String): String = activity.getString(
        when (token) {
            "notifications" -> R.string.owner_perm_notifications
            "microphone" -> R.string.owner_perm_microphone
            "fine_location" -> R.string.owner_perm_fine_location
            "coarse_location" -> R.string.owner_perm_coarse_location
            "contacts" -> R.string.owner_perm_contacts
            else -> R.string.owner_perm_other
        }
    )

    private fun addButtonRow(card: LinearLayout, buttons: List<Button>) {
        if (buttons.isEmpty()) return
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, Ui.dp(activity, 10f), 0, 0)
        }
        buttons.forEach { row.addView(it) }
        card.addView(HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        })
    }

    private fun actionButton(text: CharSequence, colorHex: String, onClick: () -> Unit): Button {
        val button = Button(activity).apply {
            setText(text)
            isAllCaps = false
            textSize = 10.5f
            tag = "weight:700"
            setTextColor(activity.getColor(R.color.slate))
            minHeight = 0
            minimumHeight = 0
            setPadding(
                Ui.dp(activity, 14f),
                Ui.dp(activity, 8f),
                Ui.dp(activity, 14f),
                Ui.dp(activity, 8f)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = Ui.dp(activity, 8f) }
            setOnClickListener { onClick() }
        }
        Typefaces.apply(button)
        Clay.apply(button, Color.parseColor(colorHex), 18f, 4f)
        Clay.press(button)
        return button
    }

    private fun runPrivilegedAction(
        action: (Context) -> Pair<String, Boolean>,
        after: (() -> Unit)? = null
    ) {
        val ctx = activity.applicationContext
        privilegedExecutor.execute {
            val (message, _) = runCatching { action(ctx) }.getOrElse { error ->
                "Action failed: ${error.message ?: "unknown error"}" to false
            }
            activity.runOnUiThread {
                if (isOpen) Ui.showToast(activity, message)
                after?.invoke()
            }
        }
    }

    private fun runWirelessAction(action: (Context) -> Pair<String, Boolean>) {
        runPrivilegedAction({ ctx ->
            val result = action(ctx)
            runCatching { MaxGuardService.reconcileRunning(ctx) }
            result
        }) {
            refreshWirelessAsync()
            if (isOpen && currentPage == Page.HOME) bindHome()
        }
    }

    private fun refreshWirelessAsync() {
        if (!::wirelessStatusText.isInitialized) return
        val ctx = activity.applicationContext
        privilegedExecutor.execute {
            val text = runCatching { WirelessAdb.statusText(ctx) }.getOrElse { error ->
                "Wireless status unavailable: ${error.message ?: "unknown error"}"
            }
            val keepAlive = runCatching { WirelessAdb.keepAliveEnabled(ctx) }
                .getOrDefault(false)
            activity.runOnUiThread {
                if (!::wirelessStatusText.isInitialized) return@runOnUiThread
                wirelessStatusText.text = text
                bindingWireless = true
                try {
                    wirelessKeepAliveSwitch.isChecked = keepAlive
                } finally {
                    bindingWireless = false
                }
            }
        }
    }

    private fun refreshOwnerAsync() {
        if (!::ownerStatusText.isInitialized) return
        val ctx = activity.applicationContext
        privilegedExecutor.execute {
            val text = runCatching { DhizukuBridge.statusText(ctx) }.getOrElse { error ->
                "Owner status unavailable: ${error.message ?: "unknown error"}"
            }
            activity.runOnUiThread {
                if (!::ownerStatusText.isInitialized) return@runOnUiThread
                ownerStatusText.text = text
            }
        }
    }

    private fun requestDhizukuPermission() {
        val (message, success) = DhizukuBridge.requestPermission(activity) { granted ->
            activity.runOnUiThread {
                if (isOpen) {
                    Ui.showToast(
                        activity,
                        if (granted) R.string.owner_permission_granted_toast
                        else R.string.owner_permission_denied_toast
                    )
                    refreshOwnerAsync()
                    if (currentPage == Page.HOME) bindHome()
                }
            }
        }
        if (!success) Ui.showToast(activity, message)
    }

    private fun wirelessHomeSummary(): String {
        val keep = onOff(WirelessAdb.keepAliveEnabled(activity))
        val timer = onOff(WirelessAdb.timerActive(activity))
        val system = WirelessAdb.readSystemEnabled(activity)
        return activity.getString(
            when (system) {
                true -> R.string.home_summary_wireless_on
                false -> R.string.home_summary_wireless_off
                else -> R.string.home_summary_wireless_unknown
            },
            keep,
            timer
        )
    }

    private fun ownerHomeSummary(): String {
        val owner = DhizukuBridge.findOwner(activity)
            ?: return activity.getString(R.string.home_summary_owner_none)
        val kind = activity.getString(
            if (owner.isDeviceOwner) R.string.owner_kind_device
            else R.string.owner_kind_profile
        )
        val installed = activity.getString(
            if (DhizukuBridge.isDhizukuInstalled(activity)) R.string.owner_dhizuku_installed
            else R.string.owner_dhizuku_missing
        )
        return activity.getString(
            R.string.home_summary_owner_active,
            owner.packageName,
            kind,
            installed
        )
    }

    private fun wifiButton(textRes: Int, colorHex: String, onClick: () -> Unit): Button {
        val button = Button(activity).apply {
            setText(textRes)
            isAllCaps = false
            textSize = 10.5f
            tag = "weight:700"
            setTextColor(activity.getColor(R.color.slate))
            minHeight = 0
            minimumHeight = 0
            setPadding(
                Ui.dp(activity, 14f),
                Ui.dp(activity, 8f),
                Ui.dp(activity, 14f),
                Ui.dp(activity, 8f)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = Ui.dp(activity, 8f) }
            setOnClickListener { onClick() }
        }
        Typefaces.apply(button)
        Clay.apply(button, Color.parseColor(colorHex), 18f, 4f)
        Clay.press(button)
        return button
    }

    private fun bindWifi() {
        if (!::wifiMasterSwitch.isInitialized) return
        bindingWifi = true
        try {
            wifiMasterSwitch.isChecked = prefs.freeWifiOn()
        } finally {
            bindingWifi = false
        }
        renderWifi(SafeWifiManager.state())
    }

    private fun renderWifi(state: SafeWifiManager.UiState) {
        if (!::wifiMasterSwitch.isInitialized) return
        val on = prefs.freeWifiOn()
        if (wifiMasterSwitch.isChecked != on) {
            bindingWifi = true
            try {
                wifiMasterSwitch.isChecked = on
            } finally {
                bindingWifi = false
            }
        }
        wifiStatusText.text = state.status
        val missing = SafeWifiManager.missingPermissions(activity)
        wifiGrantButton.visibility = if (
            on && (missing.isNotEmpty() || state.stage == SafeWifiManager.Stage.NEEDS_PERMISSION)
        ) View.VISIBLE else View.GONE
        wifiStopButton.visibility = if (
            on && state.stage in setOf(
                SafeWifiManager.Stage.READY,
                SafeWifiManager.Stage.SCANNING,
                SafeWifiManager.Stage.CONNECTING,
                SafeWifiManager.Stage.CHECKING,
                SafeWifiManager.Stage.CONNECTED
            )
        ) View.VISIBLE else View.GONE
        wifiLocationSettingsButton.visibility = if (
            on && !SafeWifiManager.locationEnabled(activity)
        ) View.VISIBLE else View.GONE
        wifiScanButton.isEnabled = on
        wifiScanButton.alpha = if (on) 1f else 0.55f
        renderWifiRows(state)
    }

    private fun renderWifiRows(state: SafeWifiManager.UiState) {
        wifiResultsList.removeAllViews()
        if (state.rows.isEmpty()) {
            wifiResultsList.addView(TextView(activity).apply {
                setText(R.string.wifi_no_results)
                setTextColor(activity.getColor(R.color.text_secondary))
                textSize = 10.5f
                tag = "weight:500"
                setLineSpacing(0f, 1.12f)
                setPadding(0, Ui.dp(activity, 6f), 0, 0)
            }.also { Typefaces.apply(it) })
            return
        }
        for (row in state.rows) {
            val block = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, Ui.dp(activity, 10f), 0, 0)
            }
            val header = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val name = TextView(activity).apply {
                text = row.ssid
                setTextColor(activity.getColor(R.color.slate))
                textSize = 12f
                tag = "weight:700"
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            }
            Typefaces.apply(name)
            header.addView(name)
            val verdict = TextView(activity).apply {
                setText(verdictLabel(row.verdict))
                setTextColor(activity.getColor(verdictColor(row.verdict)))
                textSize = 8.5f
                letterSpacing = 0.08f
                tag = "weight:800"
                setPadding(Ui.dp(activity, 8f), 0, 0, 0)
            }
            Typefaces.apply(verdict)
            header.addView(verdict)
            block.addView(header)

            val meta = TextView(activity).apply {
                text = activity.getString(
                    R.string.wifi_row_meta,
                    row.securityLabel,
                    row.signalDbm,
                    row.bssid
                )
                setTextColor(activity.getColor(R.color.text_muted))
                textSize = 9.5f
                tag = "weight:500"
            }
            Typefaces.apply(meta)
            block.addView(meta)

            if (row.reasons.isNotEmpty()) {
                val reasons = TextView(activity).apply {
                    text = row.reasons.joinToString("\n") { "• $it" }
                    setTextColor(activity.getColor(R.color.red))
                    textSize = 10f
                    tag = "weight:500"
                    setLineSpacing(0f, 1.12f)
                    setPadding(0, Ui.dp(activity, 4f), 0, 0)
                }
                Typefaces.apply(reasons)
                block.addView(reasons)
            }
            if (row.warnings.isNotEmpty()) {
                val warnings = TextView(activity).apply {
                    text = row.warnings.joinToString("\n") { "• $it" }
                    setTextColor(activity.getColor(R.color.text_secondary))
                    textSize = 10f
                    tag = "weight:500"
                    setLineSpacing(0f, 1.12f)
                    setPadding(0, Ui.dp(activity, 4f), 0, 0)
                }
                Typefaces.apply(warnings)
                block.addView(warnings)
            }
            if (row.note.isNotBlank()) {
                val note = TextView(activity).apply {
                    text = row.note
                    setTextColor(activity.getColor(R.color.text_muted))
                    textSize = 9.5f
                    tag = "weight:500"
                    setPadding(0, Ui.dp(activity, 3f), 0, 0)
                }
                Typefaces.apply(note)
                block.addView(note)
            }
            wifiResultsList.addView(block)
        }
    }

    private fun verdictLabel(verdict: WifiVerdict): Int = when (verdict) {
        WifiVerdict.SAFE -> R.string.wifi_verdict_pass
        WifiVerdict.REJECTED -> R.string.wifi_verdict_reject
        WifiVerdict.CHECKING -> R.string.wifi_verdict_checking
        WifiVerdict.CONNECTED -> R.string.wifi_verdict_connected
    }

    private fun verdictColor(verdict: WifiVerdict): Int = when (verdict) {
        WifiVerdict.SAFE -> R.color.green
        WifiVerdict.REJECTED -> R.color.red
        WifiVerdict.CHECKING -> R.color.amber
        WifiVerdict.CONNECTED -> R.color.blue
    }

    private fun requestWifiPermissions() {
        val missing = SafeWifiManager.missingPermissions(activity)
        if (missing.isEmpty()) {
            SafeWifiManager.sync(activity)
            bindWifi()
            return
        }
        activity.requestPermissions(
            missing.toTypedArray(),
            REQUEST_WIFI_PERMISSIONS
        )
    }

    fun onWifiPermissionResult() {
        val missing = SafeWifiManager.missingPermissions(activity)
        if (missing.isEmpty()) {
            Ui.showToast(activity, R.string.wifi_permission_granted)
            SafeWifiManager.sync(activity)
        } else {
            Ui.showToast(activity, R.string.wifi_permission_denied)
            val permanentlyDenied = missing.any { permission ->
                !activity.shouldShowRequestPermissionRationale(permission)
            }
            if (permanentlyDenied) {
                AlertDialog.Builder(activity, R.style.Dialog_Aura)
                    .setTitle(R.string.wifi_permission_title)
                    .setMessage(R.string.wifi_permission_settings_hint)
                    .setPositiveButton(R.string.open_settings) { _, _ -> openAppInfo() }
                    .setNegativeButton(R.string.not_now, null)
                    .show()
            }
        }
        if (isOpen) {
            bindWifi()
            bindHome()
        }
    }

    private fun wifiHomeSummary(): String {
        if (!prefs.freeWifiOn()) {
            return activity.getString(R.string.home_summary_wifi_off)
        }
        val stage = when (SafeWifiManager.state().stage) {
            SafeWifiManager.Stage.OFF -> R.string.wifi_stage_off
            SafeWifiManager.Stage.NEEDS_PERMISSION -> R.string.wifi_stage_needs_permission
            SafeWifiManager.Stage.NEEDS_LOCATION -> R.string.wifi_stage_needs_location
            SafeWifiManager.Stage.NEEDS_WIFI -> R.string.wifi_stage_needs_wifi
            SafeWifiManager.Stage.READY -> R.string.wifi_stage_ready
            SafeWifiManager.Stage.SCANNING -> R.string.wifi_stage_scanning
            SafeWifiManager.Stage.CONNECTING -> R.string.wifi_stage_connecting
            SafeWifiManager.Stage.CHECKING -> R.string.wifi_stage_checking
            SafeWifiManager.Stage.CONNECTED -> R.string.wifi_stage_connected
            SafeWifiManager.Stage.NO_SAFE -> R.string.wifi_stage_no_safe
            SafeWifiManager.Stage.ERROR -> R.string.wifi_stage_error
        }
        return activity.getString(
            R.string.home_summary_wifi_on,
            activity.getString(stage)
        )
    }

    private fun fillAboutCard(card: LinearLayout) {
        val name = TextView(activity).apply {
            text = "MAX"
            setTextColor(activity.getColor(R.color.slate))
            textSize = 20f
            tag = "weight:800"
        }
        Typefaces.apply(name)
        card.addView(name)
        val version = TextView(activity).apply {
            text = "Version ${versionName()} · build ${versionCode()}"
            setTextColor(activity.getColor(R.color.text_secondary))
            textSize = 10.5f
            tag = "weight:600"
        }
        Typefaces.apply(version)
        card.addView(version)

        addAboutRow(card, R.string.about_version, versionName())
        addAboutRow(card, R.string.about_build, versionCode().toString())
        addAboutRow(
            card,
            R.string.about_android,
            "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        )
        addAboutRow(
            card,
            R.string.about_device,
            "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        )
        card.addView(bodyText(R.string.about_body, 10.5f).also {
            it.setPadding(0, Ui.dp(activity, 12f), 0, 0)
        })
    }

    private fun addAboutRow(card: LinearLayout, labelRes: Int, value: String) {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ui.dp(activity, 7f), 0, 0)
        }
        val label = TextView(activity).apply {
            setText(labelRes)
            setTextColor(activity.getColor(R.color.text_secondary))
            textSize = 11f
            tag = "weight:500"
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        }
        Typefaces.apply(label)
        row.addView(label)
        val valueText = TextView(activity).apply {
            text = value
            setTextColor(activity.getColor(R.color.slate))
            textSize = 11.5f
            tag = "weight:700"
        }
        Typefaces.apply(valueText)
        row.addView(valueText)
        card.addView(row)
    }

    private fun noteText(res: Int, warning: Boolean): TextView =
        TextView(activity).apply {
            setText(res)
            setTextColor(
                activity.getColor(if (warning) R.color.amber else R.color.text_muted)
            )
            textSize = 9.5f
            tag = "weight:500"
            setLineSpacing(0f, 1.12f)
            setPadding(0, Ui.dp(activity, 10f), 0, 0)
        }.also { Typefaces.apply(it) }

    private fun bindInterface() {
        bindingInterface = true
        try {
            interfaceHapticsSwitch.isChecked = draft.haptics
            interfaceScaleSeek.progress = draft.safeChatScale
            interfaceScaleValue.text =
                activity.getString(R.string.percent_value, draft.safeChatScale)
            interfaceSecureSwitch.isChecked = draft.secureWindow
        } finally {
            bindingInterface = false
        }
    }

    private fun bindScreen() {
        bindingScreen = true
        try {
            screenMasterSwitch.isChecked = draft.screenControl
            screenDirectOpenSwitch.isChecked = draft.directAppOpen
            screenSettleSeek.progress = draft.safeScreenSettleMs
            screenSettleValue.text =
                activity.getString(R.string.ms_value, draft.safeScreenSettleMs)
            screenMaxSeek.progress = draft.safeScreenMaxElements
            screenMaxValue.text =
                activity.getString(R.string.elements_value, draft.safeScreenMaxElements)
            screenOffNote.visibility =
                if (draft.screenControl) View.GONE else View.VISIBLE
        } finally {
            bindingScreen = false
        }
    }

    private fun bindCursor() {
        if (!::cursorEnabledSwitch.isInitialized) return
        bindingCursor = true
        try {
            cursorEnabledSwitch.isChecked = draft.cursorEnabled
            cursorSizeSeek.progress = draft.safeCursorSize
            cursorSizeValue.text =
                activity.getString(R.string.cursor_size_value, draft.safeCursorSize)
            cursorLingerSeek.progress = draft.safeCursorLingerMs
            cursorLingerValue.text =
                activity.getString(R.string.cursor_linger_value, draft.safeCursorLingerMs)
            cursorRippleSwitch.isChecked = draft.cursorRipple
        } finally {
            bindingCursor = false
        }
        updateCursorPreview()
    }

    private fun bindTasks() {
        if (!::tasksList.isInitialized) return
        bindingTasks = true
        try {
            tasksPlanningSwitch.isChecked = draft.planningEnabled
            tasksMissionsSwitch.isChecked = draft.missionsEnabled
            tasksMissionMinutesSeek.progress = draft.safeMissionDefaultMinutes
            tasksMissionMinutesValue.text = activity.getString(
                R.string.tasks_mission_minutes_value,
                draft.safeMissionDefaultMinutes
            )
            tasksMaxSeek.progress = draft.safeMaxActionsPerRequest
            tasksMaxValue.text =
                activity.getString(R.string.tasks_actions_value, draft.safeMaxActionsPerRequest)
        } finally {
            bindingTasks = false
        }
        val counts = runCatching { taskStore.counts() }.getOrDefault(TaskCounts())
        tasksStatusText.text = activity.getString(
            R.string.tasks_status_value,
            counts.active,
            counts.paused,
            counts.done,
            counts.cancelled
        )
        val tasks = runCatching {
            taskStore.list(includeClosed = true, limit = 20)
        }.getOrDefault(emptyList())
        tasksEmptyText.visibility = if (tasks.isEmpty()) View.VISIBLE else View.GONE
        tasksList.removeAllViews()
        for (task in tasks) {
            tasksList.addView(taskRow(task))
        }
    }

    private fun taskRow(task: TaskRecord): View {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, Ui.dp(activity, 8f), 0, Ui.dp(activity, 8f))
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titles = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        }
        val title = TextView(activity).apply {
            text = activity.getString(
                R.string.tasks_row_title,
                task.id,
                task.title,
                task.status
            )
            setTextColor(activity.getColor(R.color.slate))
            textSize = 12.5f
            tag = "weight:700"
            setLineSpacing(0f, 1.1f)
        }
        Typefaces.apply(title)
        titles.addView(title)
        if (task.goal.isNotBlank()) {
            val goal = TextView(activity).apply {
                text = task.goal
                setTextColor(activity.getColor(R.color.text_secondary))
                textSize = 10.5f
                tag = "weight:500"
                setLineSpacing(0f, 1.12f)
                setPadding(0, Ui.dp(activity, 2f), 0, 0)
            }
            Typefaces.apply(goal)
            titles.addView(goal)
        }
        val progress = TextView(activity).apply {
            text = activity.getString(
                R.string.tasks_progress,
                task.completedSteps,
                task.steps.size
            )
            setTextColor(activity.getColor(R.color.text_muted))
            textSize = 9.5f
            tag = "weight:600"
            setPadding(0, Ui.dp(activity, 2f), 0, 0)
        }
        Typefaces.apply(progress)
        titles.addView(progress)
        if (task.mission) {
            val budget = MissionPolicy.actionBudget(task.missionMinutes)
            val now = System.currentTimeMillis()
            val remaining = MissionPolicy.remainingMinutes(task, now)
            val missionText = if (task.status == TaskStatus.ACTIVE && remaining > 0) {
                activity.getString(
                    R.string.tasks_row_mission_active,
                    remaining,
                    task.missionMinutes,
                    task.missionActions,
                    budget
                )
            } else {
                activity.getString(
                    R.string.tasks_row_mission_inactive,
                    task.missionMinutes,
                    task.missionActions,
                    budget
                )
            }
            val missionView = TextView(activity).apply {
                text = missionText
                setTextColor(activity.getColor(R.color.slate))
                textSize = 9.5f
                tag = "weight:700"
                setLineSpacing(0f, 1.12f)
                setPadding(0, Ui.dp(activity, 2f), 0, 0)
            }
            Typefaces.apply(missionView)
            titles.addView(missionView)
        }
        header.addView(titles)
        val remove = actionButton(activity.getString(R.string.delete), "#FFF1F3") {
            confirmDeleteTask(task)
        }
        header.addView(remove)
        container.addView(header)

        val steps = task.steps.take(12)
        for (step in steps) {
            val line = buildString {
                append(step.position).append(". [").append(step.status).append("] ")
                append(step.title)
                if (step.note.isNotBlank()) append(" — ").append(step.note)
            }
            val color = when (step.status) {
                TaskStatus.STEP_DONE -> R.color.green
                TaskStatus.STEP_BLOCKED -> R.color.amber
                TaskStatus.STEP_ACTIVE -> R.color.slate
                TaskStatus.STEP_SKIPPED -> R.color.text_muted
                else -> R.color.text_secondary
            }
            val stepView = TextView(activity).apply {
                text = line
                setTextColor(activity.getColor(color))
                textSize = 10.5f
                tag = "weight:500"
                setLineSpacing(0f, 1.12f)
                setPadding(Ui.dp(activity, 4f), Ui.dp(activity, 2f), 0, 0)
            }
            Typefaces.apply(stepView)
            container.addView(stepView)
        }
        if (task.steps.size > steps.size) {
            val more = TextView(activity).apply {
                text = activity.getString(
                    R.string.tasks_more_steps,
                    task.steps.size - steps.size
                )
                setTextColor(activity.getColor(R.color.text_muted))
                textSize = 9.5f
                tag = "weight:500"
                setPadding(Ui.dp(activity, 4f), Ui.dp(activity, 2f), 0, 0)
            }
            Typefaces.apply(more)
            container.addView(more)
        }
        return container
    }

    private fun confirmDeleteTask(task: TaskRecord) {
        AlertDialog.Builder(activity, R.style.Dialog_Aura)
            .setTitle(activity.getString(R.string.tasks_delete_confirm_title, task.id))
            .setMessage(R.string.tasks_delete_confirm_body)
            .setPositiveButton(R.string.delete) { _, _ ->
                val removed = runCatching { taskStore.delete(task.id) }.getOrDefault(false)
                if (removed) Ui.showToast(activity, R.string.tasks_deleted_toast)
                bindTasks()
                if (isOpen && currentPage == Page.HOME) bindHome()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmDeleteFinishedTasks() {
        val closed = runCatching { taskStore.counts() }.getOrDefault(TaskCounts()).closed
        if (closed <= 0) {
            Ui.showToast(activity, R.string.tasks_none_finished)
            return
        }
        AlertDialog.Builder(activity, R.style.Dialog_Aura)
            .setTitle(R.string.tasks_delete_finished_confirm_title)
            .setMessage(activity.getString(R.string.tasks_delete_finished_confirm_body, closed))
            .setPositiveButton(R.string.delete) { _, _ ->
                val removed = runCatching { taskStore.deleteClosed() }.getOrDefault(0)
                Ui.showToast(
                    activity,
                    activity.getString(R.string.tasks_finished_deleted_toast, removed)
                )
                bindTasks()
                if (isOpen && currentPage == Page.HOME) bindHome()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmClearTasks() {
        val total = runCatching { taskStore.counts() }.getOrDefault(TaskCounts()).total
        if (total <= 0) {
            Ui.showToast(activity, R.string.tasks_none_toast)
            return
        }
        AlertDialog.Builder(activity, R.style.Dialog_Aura)
            .setTitle(R.string.tasks_clear_confirm_title)
            .setMessage(R.string.tasks_clear_confirm_body)
            .setPositiveButton(R.string.tasks_confirm_clear) { _, _ ->
                val removed = runCatching { taskStore.clear() }.getOrDefault(0)
                Ui.showToast(
                    activity,
                    activity.getString(R.string.tasks_cleared_toast, removed)
                )
                bindTasks()
                if (isOpen && currentPage == Page.HOME) bindHome()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun bindHistory() {
        if (!::historyContextSeek.isInitialized) return
        bindingHistory = true
        try {
            historyContextSeek.progress = draft.safeHistoryContext
            historyContextValue.text = if (draft.safeHistoryContext <= 0) {
                activity.getString(R.string.history_context_off)
            } else {
                activity.getString(
                    R.string.history_context_value,
                    draft.safeHistoryContext
                )
            }
        } finally {
            bindingHistory = false
        }
        updateHistoryTexts()
        refreshChatCount()
    }

    private fun updateHistoryTexts() {
        if (!::historyStatusText.isInitialized) return
        historyStatusText.text =
            activity.getString(R.string.history_count_value, savedChatCount)
        historyKeyStatusText.text = activity.getString(
            if (draft.hasKey) R.string.history_key_set
            else R.string.history_key_missing
        )
        val counts = runCatching { taskStore.counts() }.getOrDefault(TaskCounts())
        historyTasksStatusText.text = activity.getString(
            R.string.history_tasks_value,
            counts.open,
            counts.closed
        )
    }

    private fun refreshChatCount() {
        chatRepository.count { count ->
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                savedChatCount = count
                updateHistoryTexts()
                if (isOpen && currentPage == Page.HOME) bindHome()
            }
        }
    }

    private fun confirmClearChat() {
        AlertDialog.Builder(activity, R.style.Dialog_Aura)
            .setTitle(R.string.history_clear_chat_confirm_title)
            .setMessage(R.string.history_clear_chat_confirm_body)
            .setPositiveButton(R.string.history_clear_chat_positive) { _, _ ->
                chatRepository.clear {
                    onHistoryCleared()
                    savedChatCount = 0
                    Ui.showToast(activity, R.string.history_clear_chat_toast)
                    updateHistoryTexts()
                    if (isOpen && currentPage == Page.HOME) bindHome()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmClearKey() {
        if (draft.apiKey.isBlank()) {
            Ui.showToast(activity, R.string.history_clear_key_none)
            return
        }
        AlertDialog.Builder(activity, R.style.Dialog_Aura)
            .setTitle(R.string.history_clear_key_confirm_title)
            .setMessage(R.string.history_clear_key_confirm_body)
            .setPositiveButton(R.string.history_clear_key_positive) { _, _ ->
                prefs.clearApiKey()
                draft = draft.copy(apiKey = "")
                keyInput.setText("")
                revealed = false
                applyReveal()
                updateHistoryTexts()
                if (isOpen && currentPage == Page.HOME) bindHome()
                Ui.showToast(activity, R.string.history_clear_key_toast)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun setupBrowserDisplay() {
        webZoomSeek.min = 70
        webZoomSeek.max = 160
        webZoomSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    webZoomValue.text =
                        activity.getString(R.string.percent_value, progress)
                    if (bindingWeb || !fromUser) return
                    draft = draft.copy(browserZoom = progress)
                }

                override fun onStartTrackingTouch(bar: SeekBar?) = Unit

                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
            }
        )
        webWideSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingWeb) return@setOnCheckedChangeListener
            draft = draft.copy(browserWide = checked)
        }
    }

    private fun bindBrowserDisplay() {
        bindingWeb = true
        try {
            webZoomSeek.progress = draft.safeBrowserZoom
            webZoomValue.text = activity.getString(R.string.percent_value, draft.safeBrowserZoom)
            webWideSwitch.isChecked = draft.browserWide
        } finally {
            bindingWeb = false
        }
    }

    private fun versionCode(): Long = runCatching {
        val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }.getOrDefault(0L)

    private fun pale(color: Int): Int = Color.rgb(
        (Color.red(color) + (255 - Color.red(color)) * 0.86f).toInt(),
        (Color.green(color) + (255 - Color.green(color)) * 0.86f).toInt(),
        (Color.blue(color) + (255 - Color.blue(color)) * 0.86f).toInt()
    )

    fun open(focusKey: Boolean = false) {
        prefs.invalidate()
        draft = prefs.load()
        revealed = false
        searchQuery = ""
        if (searchInput.text.isNotEmpty()) searchInput.setText("")
        bind()
        SafeWifiManager.observe { state ->
            if (isOpen) renderWifi(state)
        }
        showPage(if (focusKey) Page.PRIVACY else Page.HOME)
        animator.show()
        if (focusKey) {
            keyInput.postDelayed({
                keyInput.requestFocus()
                keyInput.setSelection(keyInput.text.length)
                val manager = activity.getSystemService(Context.INPUT_METHOD_SERVICE)
                    as? InputMethodManager
                manager?.showSoftInput(keyInput, InputMethodManager.SHOW_IMPLICIT)
            }, 320L)
        }
    }

    fun close() {
        if (wakeEnrolling) cancelEnrollment()
        SafeWifiManager.observe(null)
        Ui.hideKeyboard(activity)
        animator.hide()
    }

    /**
     * The screen is going away. Release an in-flight enrollment immediately so
     * the microphone and the process-wide enrollment flag cannot be left
     * behind when the activity is destroyed in the background.
     */
    fun release() {
        if (wakeEnrolling) cancelEnrollment()
        SafeWifiManager.observe(null)
        adbTestExecutor.shutdownNow()
        privilegedExecutor.shutdownNow()
    }

    /** Called when the activity resumes or Wi-Fi permissions return. */
    fun refreshWifi() {
        if (!isOpen) return
        bindWifi()
        if (currentPage == Page.HOME) bindHome()
    }

    /** Called when the activity resumes or a wireless setting returns. */
    fun refreshWireless() {
        if (!isOpen) return
        refreshWirelessAsync()
        if (currentPage == Page.HOME) bindHome()
    }

    /** Called after Dhizuku's permission prompt returns. */
    fun refreshOwner() {
        if (!isOpen) return
        if (currentPage == Page.OWNER) refreshOwnerAsync()
        if (currentPage == Page.HOME) bindHome()
    }

    /** Called when the activity comes back from system Accessibility settings. */
    fun refreshAccessibility() {
        if (!isOpen) return
        bindAccessibility()
        if (currentPage == Page.CURSOR) {
            bindCursor()
            updateCursorPreview()
        }
        bindLogs()
        bindHome()
    }

    /** Called when the activity resumes or a wake permission returns. */
    fun refreshWake() {
        if (!isOpen) return
        bindWake()
        bindWakeWord()
        bindHome()
    }

    /** Called after the assistant picker returns. */
    fun refreshAssistant() {
        if (!isOpen) return
        bindAssistant()
        bindHome()
    }

    /** Called after a task tool changes stored plans while the sheet is open. */
    fun refreshTasks() {
        if (!isOpen) return
        bindTasks()
        if (currentPage == Page.HOME) bindHome()
        if (currentPage == Page.HISTORY) updateHistoryTexts()
    }

    private fun bindWake() {
        bindingWake = true
        try {
            val settings = WakeManager.settings(activity)
            wakeScreenSwitch.isChecked = settings.screenWake
            wakeScreenStatus.setText(
                if (settings.screenWake) R.string.wake_screen_on else R.string.wake_screen_off
            )
            wakeCpuSwitch.isChecked = settings.cpuWakeLock
            wakeCpuStatus.setText(
                if (settings.cpuWakeLock) R.string.wake_cpu_on else R.string.wake_cpu_off
            )
            wakeAlarmSwitch.isChecked = settings.dailyEnabled
            wakeBootSwitch.isChecked = settings.bootRestore
            wakeBootStatus.setText(
                if (settings.bootRestore) R.string.wake_boot_on else R.string.wake_boot_off
            )
            wakeTimeLabel.text = String.format(
                Locale.US,
                "%02d:%02d",
                settings.dailyHour,
                settings.dailyMinute
            )
            val nextAt = WakeManager.nextAlarmAt(activity)
            wakeAlarmStatus.setText(
                when {
                    !settings.dailyEnabled -> activity.getString(R.string.wake_alarm_none)
                    !WakeManager.canScheduleExact(activity) ->
                        activity.getString(R.string.wake_alarm_permission)
                    nextAt > 0L -> activity.getString(
                        R.string.wake_alarm_next,
                        SimpleDateFormat("EEE d MMM, h:mm a", Locale.ENGLISH).format(Date(nextAt))
                    )
                    else -> activity.getString(R.string.wake_alarm_on)
                }
            )
            wakeBatteryStatus.setText(
                if (WakeManager.batteryUnrestricted(activity)) {
                    R.string.wake_battery_unrestricted
                } else {
                    R.string.wake_battery_optimized
                }
            )

            when (WakeManager.firstMissingCapability(activity)) {
                WakeManager.CAP_EXACT -> {
                    wakeFixButton.visibility = View.VISIBLE
                    wakeFixButton.setText(R.string.wake_fix_exact)
                }
                WakeManager.CAP_NOTIFICATIONS -> {
                    wakeFixButton.visibility = View.VISIBLE
                    wakeFixButton.setText(R.string.wake_fix_notifications)
                }
                WakeManager.CAP_FULL_SCREEN -> {
                    wakeFixButton.visibility = View.VISIBLE
                    wakeFixButton.setText(R.string.wake_fix_fullscreen)
                }
                WakeManager.CAP_BATTERY -> {
                    wakeFixButton.visibility = View.VISIBLE
                    wakeFixButton.setText(R.string.wake_fix_battery)
                }
                else -> wakeFixButton.visibility = View.GONE
            }
            wakeTimeRow.visibility = if (settings.dailyEnabled) View.VISIBLE else View.GONE
        } finally {
            bindingWake = false
        }
    }

    private fun bindWakeWord() {
        bindingWakeWord = true
        try {
            val enabled = WakeWordStore.enabled(activity)
            val profile = WakeWordStore.profile(activity)
            val ready = profile.ready
            val phrase = profile.phrase
            wakeWordSwitch.isChecked = enabled
            wakeWordSwitch.isEnabled = !wakeEnrolling
            val clapMode = WakeWordStore.clapWake(activity)
            wakeWordClapSwitch.isChecked = clapMode
            wakeWordClapSwitch.isEnabled = !wakeEnrolling
            wakeWordClapHelp.setText(
                if (clapMode) R.string.wake_word_clap_help
                else R.string.wake_word_clap_help_off
            )
            wakeWordVoiceButton.isEnabled = !wakeEnrolling
            wakeWordVoiceButton.setText(
                if (ready) R.string.wake_word_rerecord else R.string.wake_word_record
            )
            wakeWordVoiceStatus.text = when {
                wakeEnrolling -> activity.getString(R.string.wake_word_status_recording)
                ready -> activity.getString(
                    R.string.wake_word_voice_ready,
                    profile.positives.size,
                    if (profile.positives.size == 1) "" else "s"
                )
                else -> activity.getString(R.string.wake_word_voice_missing, phrase)
            }
            wakeWordSensitivity.progress =
                (profile.sensitivity * 100f).roundToInt().coerceIn(0, 100)
            wakeWordSensitivityValue.text =
                String.format(Locale.US, "%.2f", profile.sensitivity)
            wakeWordStatus.text = when {
                wakeEnrolling -> activity.getString(R.string.wake_word_status_recording)
                enabled && WakeWordController.listeningNow && clapMode &&
                    !WakeWordController.armedNow ->
                    activity.getString(R.string.wake_word_status_clap, phrase)
                enabled && WakeWordController.listeningNow && clapMode ->
                    activity.getString(R.string.wake_word_status_armed, phrase)
                enabled && WakeWordController.listeningNow ->
                    activity.getString(R.string.wake_word_status_on, phrase)
                enabled && WakeWordController.sessionActive ->
                    activity.getString(R.string.wake_word_status_session)
                enabled && !ready ->
                    activity.getString(R.string.wake_word_status_missing)
                enabled -> activity.getString(R.string.wake_word_status_starting)
                ready -> activity.getString(R.string.wake_word_status_ready)
                else -> activity.getString(R.string.wake_word_status_off)
            }
            wakeWordStatus.setTextColor(
                activity.getColor(
                    if (enabled && ready) R.color.green else R.color.text_secondary
                )
            )
            wakeWordLearningStatus.text = activity.getString(
                R.string.wake_word_status_learning,
                profile.learningSummary()
            )
            bindWakeWordTemplates(profile)
        } finally {
            bindingWakeWord = false
        }
    }

    private fun bindWakeWordTemplates(profile: WakeProfile) {
        wakeWordVariantList.removeAllViews()
        val rows = ArrayList<Pair<String, WakeTemplate>>()
        profile.positives.forEachIndexed { index, template ->
            rows.add(
                activity.getString(
                    R.string.wake_word_sample_line,
                    index + 1,
                    template.durationMs / 1000f,
                    if (template.tentative) {
                        activity.getString(R.string.wake_word_sample_auto)
                    } else {
                        ""
                    }
                ) to template
            )
        }
        profile.negatives.forEachIndexed { index, template ->
            rows.add(
                activity.getString(
                    R.string.wake_word_negative_line,
                    index + 1,
                    template.durationMs / 1000f
                ) to template
            )
        }
        wakeWordVariantsEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        for ((labelText, template) in rows) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, Ui.dp(activity, 5f), 0, Ui.dp(activity, 5f))
            }
            val label = TextView(activity).apply {
                text = labelText
                setTextColor(activity.getColor(R.color.text_primary))
                textSize = 12f
                tag = "weight:500"
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            }
            Typefaces.apply(label)
            row.addView(label)

            val remove = Button(activity).apply {
                text = activity.getString(R.string.wake_word_remove)
                textSize = 10f
                isAllCaps = false
                setTextColor(activity.getColor(R.color.red))
                minHeight = 0
                minimumHeight = 0
                setPadding(Ui.dp(activity, 8f), 0, Ui.dp(activity, 8f), 0)
                background = null
            }
            remove.setOnClickListener {
                WakeWordStore.removeTemplate(activity, template.id)
                if (!WakeWordStore.hasVoice(activity)) {
                    WakeWordController.setEnabled(activity, false)
                } else if (WakeWordStore.enabled(activity) &&
                    !WakeWordController.sessionActive &&
                    !wakeEnrolling
                ) {
                    WakeWordController.restartListening(activity)
                }
                bindWakeWord()
            }
            row.addView(remove)
            wakeWordVariantList.addView(row)
        }
    }

    private fun requestWakeWordEnable() {
        pendingWakeEnable = true
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            activity.requestPermissions(
                arrayOf(Manifest.permission.RECORD_AUDIO),
                REQUEST_WAKE_WORD_MIC
            )
            return
        }
        if (needsNotificationPermission()) {
            requestWakeWordNotifications()
            return
        }
        showWakeWordDisclosure()
    }

    private fun continueWakeWordEnable() {
        if (!pendingWakeEnable) return
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            cancelWakeWordEnable(R.string.wake_word_mic_needed)
            return
        }
        if (needsNotificationPermission()) {
            cancelWakeWordEnable(R.string.wake_word_notif_needed)
            return
        }
        showWakeWordDisclosure()
    }

    private fun needsNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 33) return !WakeManager.notificationsAllowed(activity)
        return activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED ||
            !WakeManager.notificationsAllowed(activity)
    }

    private fun requestWakeWordNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            activity.requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_WAKE_WORD_NOTIFICATIONS
            )
        } else {
            openWakeSystem(WakeManager.notificationSettingsIntent(activity))
            cancelWakeWordEnable(R.string.wake_word_notif_needed)
        }
    }

    private fun showWakeWordDisclosure() {
        val phrase = WakeWordStore.phrase(activity)
        AlertDialog.Builder(activity, R.style.Dialog_Aura)
            .setTitle(R.string.wake_word_disclosure_title)
            .setMessage(activity.getString(R.string.wake_word_disclosure_message, phrase))
            .setPositiveButton(R.string.wake_word_disclosure_agree) { _, _ ->
                beginWakeWordSetup()
            }
            .setNegativeButton(R.string.not_now) { _, _ ->
                cancelWakeWordEnable(null)
            }
            .setOnCancelListener { cancelWakeWordEnable(null) }
            .show()
    }

    private fun beginWakeWordSetup() {
        if (WakeWordStore.hasVoice(activity)) {
            enableWakeWordNow()
        } else {
            startEnrollment(enableAfter = true)
        }
    }

    private fun enableWakeWordNow() {
        pendingWakeEnable = false
        if (!WakeWordStore.hasVoice(activity)) {
            setWakeWordSwitch(false)
            Ui.showToast(activity, R.string.wake_word_status_missing)
            bindWakeWord()
            return
        }
        WakeWordStore.setEnabled(activity, true)
        val started = WakeWordController.start(activity)
        if (!started && !WakeWordController.isRunning()) {
            WakeWordStore.setEnabled(activity, false)
            setWakeWordSwitch(false)
            Ui.showToast(activity, R.string.wake_word_start_failed)
        } else {
            Ui.showToast(activity, R.string.wake_word_enabled)
        }
        bindWakeWord()
    }

    private fun disableWakeWord() {
        pendingWakeEnable = false
        pendingVoiceRecord = false
        WakeWordController.setEnabled(activity, false)
        bindWakeWord()
    }

    private fun cancelWakeWordEnable(message: Int?) {
        pendingWakeEnable = false
        wakeEnableAfterEnrollment = false
        WakeWordStore.setEnabled(activity, false)
        setWakeWordSwitch(false)
        if (message != null) Ui.showToast(activity, message)
        bindWakeWord()
    }

    private fun setWakeWordSwitch(checked: Boolean) {
        bindingWakeWord = true
        wakeWordSwitch.isChecked = checked
        bindingWakeWord = false
    }

    private fun requestWakeWordVoice() {
        if (wakeEnrolling) return
        pendingVoiceRecord = true
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            activity.requestPermissions(
                arrayOf(Manifest.permission.RECORD_AUDIO),
                REQUEST_WAKE_WORD_MIC
            )
            return
        }
        pendingVoiceRecord = false
        startEnrollment(enableAfter = false)
    }

    private fun startEnrollment(enableAfter: Boolean) {
        if (wakeEnrolling) return
        if (!WakeWordController.beginEnrollment()) {
            if (pendingWakeEnable || enableAfter) {
                cancelWakeWordEnable(R.string.wake_word_record_busy)
            } else {
                Ui.showToast(activity, R.string.wake_word_record_busy)
            }
            return
        }
        wakeEnrolling = true
        wakeEnableAfterEnrollment = enableAfter
        val phrase = WakeWordStore.phrase(activity)
        val status = TextView(activity).apply {
            setTextColor(activity.getColor(R.color.slate))
            textSize = 13f
            tag = "weight:600"
            text = activity.getString(R.string.wake_word_record_waiting, phrase, 1, 3)
            setPadding(
                Ui.dp(activity, 20f),
                Ui.dp(activity, 12f),
                Ui.dp(activity, 20f),
                Ui.dp(activity, 6f)
            )
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(status)
        }
        val meter = ProgressBar(
            activity,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = 0
            isIndeterminate = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                Ui.dp(activity, 6f)
            ).apply {
                setMargins(
                    Ui.dp(activity, 20f),
                    Ui.dp(activity, 2f),
                    Ui.dp(activity, 20f),
                    Ui.dp(activity, 8f)
                )
            }
        }
        container.addView(meter)
        val dialog = AlertDialog.Builder(activity, R.style.Dialog_Aura)
            .setTitle(R.string.wake_word_record_title)
            .setMessage(activity.getString(R.string.wake_word_record_help, phrase))
            .setView(container)
            .setNegativeButton(R.string.wake_word_record_cancel) { _, _ ->
                cancelEnrollment()
            }
            .setOnCancelListener { cancelEnrollment() }
            .create()
        wakeEnrollDialog = dialog
        dialog.show()

        val session = WakeEnrollmentSession(
            activity,
            onProgress = { collected, target ->
                activity.runOnUiThread {
                    if (!wakeEnrolling) return@runOnUiThread
                    val next = (collected + 1).coerceAtMost(target)
                    status.text = activity.getString(
                        R.string.wake_word_record_waiting,
                        phrase,
                        next,
                        target
                    )
                }
            },
            onLevel = { level ->
                activity.runOnUiThread {
                    if (wakeEnrolling) {
                        meter.progress = (level * 100f).roundToInt().coerceIn(0, 100)
                    }
                }
            },
            onFinished = { samples ->
                activity.runOnUiThread { finishEnrollment(samples) }
            },
            onError = { code ->
                activity.runOnUiThread { failEnrollment(code) }
            }
        )
        wakeEnrollment = session
        session.start()
        bindWakeWord()
    }

    private fun finishEnrollment(samples: List<EnrollmentSample>) {
        if (!wakeEnrolling) return
        wakeEnrollment = null
        wakeEnrolling = false
        wakeEnrollDialog?.dismiss()
        wakeEnrollDialog = null
        val installed = runCatching {
            WakeWordStore.installEnrollment(activity, samples)
        }.isSuccess
        WakeWordController.endEnrollment(activity)
        if (!installed) {
            Ui.showToast(activity, R.string.wake_word_record_failed)
            bindWakeWord()
            return
        }
        val enable = wakeEnableAfterEnrollment
        wakeEnableAfterEnrollment = false
        if (enable) {
            enableWakeWordNow()
        } else {
            Ui.showToast(
                activity,
                activity.getString(
                    R.string.wake_word_record_saved,
                    WakeWordStore.phrase(activity)
                )
            )
            bindWakeWord()
        }
    }

    private fun failEnrollment(code: String) {
        if (!wakeEnrolling) return
        wakeEnrollment = null
        wakeEnrolling = false
        wakeEnrollDialog?.dismiss()
        wakeEnrollDialog = null
        WakeWordController.endEnrollment(activity)
        Logs.add("wake", "enrollment error shown: $code")
        val message = activity.getString(
            enrollmentErrorText(code),
            WakeWordStore.phrase(activity)
        )
        if (wakeEnableAfterEnrollment) {
            wakeEnableAfterEnrollment = false
            pendingWakeEnable = false
            WakeWordStore.setEnabled(activity, false)
            setWakeWordSwitch(false)
        }
        Ui.showToast(activity, message)
        bindWakeWord()
    }

    private fun cancelEnrollment() {
        if (!wakeEnrolling) return
        wakeEnrollment?.cancel()
        wakeEnrollment = null
        wakeEnrolling = false
        wakeEnrollDialog?.dismiss()
        wakeEnrollDialog = null
        WakeWordController.endEnrollment(activity)
        if (wakeEnableAfterEnrollment) {
            wakeEnableAfterEnrollment = false
            pendingWakeEnable = false
            setWakeWordSwitch(false)
        }
        bindWakeWord()
    }

    private fun enrollmentErrorText(code: String): Int = when (code) {
        "mic" -> R.string.wake_word_record_busy
        "busy" -> R.string.wake_word_record_busy
        else -> R.string.wake_word_record_failed
    }

    fun onWakeWordPermissionResult(requestCode: Int, granted: Boolean) {
        if (requestCode != REQUEST_WAKE_WORD_MIC &&
            requestCode != REQUEST_WAKE_WORD_NOTIFICATIONS
        ) {
            return
        }
        if (requestCode == REQUEST_WAKE_WORD_MIC && pendingVoiceRecord) {
            pendingVoiceRecord = false
            if (granted) {
                startEnrollment(enableAfter = false)
            } else {
                Ui.showToast(activity, R.string.wake_word_record_mic)
                bindWakeWord()
            }
            return
        }
        if (!pendingWakeEnable) return
        if (!granted) {
            val message = if (requestCode == REQUEST_WAKE_WORD_MIC) {
                R.string.wake_word_mic_needed
            } else {
                R.string.wake_word_notif_needed
            }
            cancelWakeWordEnable(message)
            return
        }
        continueWakeWordEnable()
    }

    private fun chooseWakeTime() {
        val settings = WakeManager.settings(activity)
        TimePickerDialog(
            activity,
            R.style.Dialog_Aura,
            { _, hour, minute ->
                WakeManager.setDailyTime(activity, hour, minute)
                if (WakeManager.settings(activity).dailyEnabled) {
                    WakeManager.scheduleDaily(activity)
                }
                bindWake()
                onWakeChanged()
            },
            settings.dailyHour,
            settings.dailyMinute,
            true
        ).show()
    }

    private fun fixWakeCapability() {
        when (WakeManager.firstMissingCapability(activity)) {
            WakeManager.CAP_EXACT -> openWakeSystem(
                WakeManager.exactAlarmSettingsIntent(activity)
            )
            WakeManager.CAP_NOTIFICATIONS -> requestWakeNotifications()
            WakeManager.CAP_FULL_SCREEN -> openWakeSystem(
                WakeManager.fullScreenSettingsIntent(activity)
            )
            WakeManager.CAP_BATTERY -> showBatteryDisclosure()
            else -> Ui.showToast(activity, R.string.wake_fix_none)
        }
    }

    private fun requestWakeNotifications() {
        val needsRuntime = Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        if (!needsRuntime) {
            openWakeSystem(WakeManager.notificationSettingsIntent(activity))
            return
        }
        AlertDialog.Builder(activity, R.style.Dialog_Aura)
            .setTitle(R.string.wake_title)
            .setMessage(R.string.wake_notif_permission_rationale)
            .setPositiveButton(R.string.open_settings) { _, _ ->
                activity.requestPermissions(
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQUEST_WAKE_NOTIFICATIONS
                )
            }
            .setNegativeButton(R.string.not_now, null)
            .show()
    }

    private fun showBatteryDisclosure() {
        AlertDialog.Builder(activity, R.style.Dialog_Aura)
            .setTitle(R.string.wake_battery_disclosure_title)
            .setMessage(R.string.wake_battery_disclosure_message)
            .setPositiveButton(R.string.wake_battery_disclosure_agree) { _, _ ->
                openWakeSystem(
                    WakeManager.batteryRequestIntent(activity),
                    WakeManager.batterySettingsIntent()
                )
            }
            .setNegativeButton(R.string.not_now, null)
            .show()
    }

    private fun runWakeTest() {
        when {
            !WakeManager.canScheduleExact(activity) -> {
                Ui.showToast(activity, R.string.wake_test_failed)
                openWakeSystem(WakeManager.exactAlarmSettingsIntent(activity))
            }
            !WakeManager.notificationsAllowed(activity) -> {
                Ui.showToast(activity, R.string.wake_test_notifications_blocked)
                requestWakeNotifications()
            }
            WakeManager.testWake(activity, 15) -> {
                Ui.showToast(
                    activity,
                    activity.getString(R.string.wake_test_scheduled, 15)
                )
            }
            else -> Ui.showToast(activity, R.string.wake_test_failed)
        }
        bindWake()
    }

    private fun openWakeSystem(intent: Intent, fallback: Intent? = null) {
        runCatching { activity.startActivity(intent) }.onFailure {
            if (fallback != null) {
                runCatching { activity.startActivity(fallback) }
            }
        }
    }

    private fun bind() {
        nameInput.setText(draft.safeName)
        nameInput.setSelection(nameInput.text.length)
        keyInput.setText(draft.apiKey)
        applyReveal()
        voiceName.text = VoiceCatalog.find(draft.voice).name
        bindBehavior()
        bindSearchEngine()
        bindAdb()
        bindMemories()
        bindAccessibility()
        bindAssistant()
        bindWake()
        bindWakeWord()
        bindDeviceScan()
        bindLogs()
        bindInterface()
        bindScreen()
        bindWifi()
        bindBrowserDisplay()
        bindCursor()
        bindTasks()
        bindHistory()
        bindHome()
        appVersion.text = "MAX ${versionName()}"
    }

    private fun bindMemories() {
        memoryList.removeAllViews()
        val entries = memory.all()
        val stats = memory.stats()
        memoryVaultStatus.text = activity.getString(
            R.string.memory_vault_status,
            stats.notes,
            stats.links,
            stats.tags
        )
        memoriesEmpty.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        for (entry in entries) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, Ui.dp(activity, 6f), 0, Ui.dp(activity, 6f))
            }
            val column = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            val title = TextView(activity).apply {
                text = "[[${entry.title.ifBlank { entry.text.take(40) }}]]"
                setTextColor(activity.getColor(R.color.text_primary))
                textSize = 12.5f
                tag = "weight:700"
                setLineSpacing(0f, 1.1f)
            }
            Typefaces.apply(title)
            column.addView(title)
            val snippet = TextView(activity).apply {
                this.text = entry.text.replace(Regex("\\s+"), " ").take(110)
                setTextColor(activity.getColor(R.color.text_secondary))
                textSize = 10.5f
                tag = "weight:500"
                setLineSpacing(0f, 1.12f)
                setPadding(0, Ui.dp(activity, 2f), 0, 0)
            }
            Typefaces.apply(snippet)
            column.addView(snippet)

            val metaBits = ArrayList<String>()
            metaBits += entry.tags.joinToString(" ") { "#$it" }
            if (entry.links.isNotEmpty()) metaBits += "${entry.links.size} links"
            if (metaBits.isNotEmpty()) {
                val meta = TextView(activity).apply {
                    text = metaBits.joinToString(" · ")
                    setTextColor(activity.getColor(R.color.text_muted))
                    textSize = 9.5f
                    tag = "weight:600"
                    setPadding(0, Ui.dp(activity, 2f), 0, 0)
                }
                Typefaces.apply(meta)
                column.addView(meta)
            }
            row.addView(column)
            val openNote = {
                showNote(entry.title.ifBlank { entry.text })
            }
            column.setOnClickListener { openNote() }
            row.setOnClickListener { openNote() }

            val remove = ImageButton(activity).apply {
                setImageResource(R.drawable.ic_trash)
                imageTintList = android.content.res.ColorStateList.valueOf(
                    activity.getColor(R.color.red)
                )
                background = null
                contentDescription = activity.getString(R.string.delete)
                setPadding(
                    Ui.dp(activity, 8f),
                    Ui.dp(activity, 8f),
                    Ui.dp(activity, 8f),
                    Ui.dp(activity, 8f)
                )
                layoutParams = LinearLayout.LayoutParams(
                    Ui.dp(activity, 34f),
                    Ui.dp(activity, 34f)
                )
            }
            remove.setOnClickListener {
                if (entry.noteId.isNotBlank()) {
                    memory.deleteNote(entry.noteId)
                } else {
                    memory.remove(entry.text)
                }
                bindMemories()
                bindLogs()
                bindHome()
            }
            row.addView(remove)
            memoryList.addView(row)
        }
    }

    /**
     * A read-only note view. The same text the voice tool returns, so the
     * Settings browser and the assistant never disagree about a note.
     */
    private fun showNote(title: String) {
        val body = memory.readResult(title)
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(body)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /**
     * Writes the vault as one markdown file. Android 10+ goes through
     * MediaStore so the file lands in Downloads without a storage permission;
     * older releases use the app's external documents folder.
     */
    private fun exportVault() {
        val entries = memory.all()
        if (entries.isEmpty()) {
            Ui.showToast(activity, R.string.memory_none)
            return
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        val fileName = "MAX-memory-$stamp.md"
        val body = buildString {
            appendLine("# MAX memory vault")
            appendLine()
            appendLine("Exported $stamp from MAX. ${entries.size} notes.")
            for (entry in entries) {
                appendLine()
                appendLine("## [[${entry.title.ifBlank { "Untitled" }}]]")
                if (entry.tags.isNotEmpty()) {
                    appendLine("Tags: " + entry.tags.joinToString(" ") { "#$it" })
                }
                if (entry.links.isNotEmpty()) {
                    appendLine(
                        "Links: " + entry.links.joinToString(", ") { "[[$it]]" }
                    )
                }
                appendLine()
                appendLine(entry.text)
            }
        }
        val result = runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                writeExportToDownloads(fileName, body)
            } else {
                val base = activity.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
                    ?: activity.filesDir
                val dir = File(base, "MAX")
                if (!dir.exists() && !dir.mkdirs()) error("mkdir failed")
                val file = File(dir, fileName)
                FileOutputStream(file).use { it.write(body.toByteArray()) }
                file.absolutePath
            }
        }
        result.onSuccess { path ->
            Ui.showToast(activity, activity.getString(R.string.memory_exported, path))
        }.onFailure { error ->
            Ui.showToast(
                activity,
                activity.getString(
                    R.string.memory_export_failed,
                    error.javaClass.simpleName
                )
            )
        }
    }

    private fun writeExportToDownloads(fileName: String, body: String): String {
        val resolver = activity.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/markdown")
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/MAX"
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("insert failed")
        resolver.openOutputStream(uri)?.use { it.write(body.toByteArray()) }
            ?: error("open failed")
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return "Downloads/MAX/$fileName"
    }

    private fun confirmClearMemories() {
        val entries = memory.all()
        if (entries.isEmpty()) {
            Ui.showToast(activity, R.string.memory_none)
            return
        }
        AlertDialog.Builder(activity, R.style.Dialog_Aura)
            .setTitle(R.string.memory_clear_title)
            .setMessage(
                activity.getString(R.string.memory_clear_message, entries.size)
            )
            .setPositiveButton(R.string.memory_clear_confirm) { _, _ ->
                for (entry in entries) {
                    if (entry.noteId.isNotBlank()) {
                        memory.deleteNote(entry.noteId)
                    } else {
                        memory.remove(entry.text)
                    }
                }
                bindMemories()
                bindLogs()
                bindHome()
                Ui.showToast(activity, R.string.memory_cleared)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun copyLogs() {
        val lines = Logs.tail(200)
        if (lines.isEmpty()) {
            Ui.showToast(activity, R.string.logs_empty_copy)
            return
        }
        val manager = activity.getSystemService(Context.CLIPBOARD_SERVICE)
            as? ClipboardManager
        manager?.setPrimaryClip(
            ClipData.newPlainText("MAX logs", lines.joinToString("\n"))
        )
        Ui.showToast(
            activity,
            activity.getString(R.string.logs_copied, lines.size)
        )
    }

    private fun clearLogs() {
        Logs.clear()
        bindLogs()
        bindHome()
        Ui.showToast(activity, R.string.logs_cleared)
    }

    private fun bindAssistant() {        val held = assistantHeld()
        val roleAvailable = assistantRoleAvailable()
        assistantStatus.setText(
            when {
                held -> R.string.assistant_status_selected
                !roleAvailable -> R.string.assistant_status_unavailable
                else -> R.string.assistant_status_not_selected
            }
        )
        assistantStatus.setTextColor(
            activity.getColor(if (held) R.color.green else R.color.text_secondary)
        )
        assistantButton.setText(
            if (held) R.string.assistant_change else R.string.assistant_choose
        )
    }

    private fun assistantRoleAvailable(): Boolean {
        if (Build.VERSION.SDK_INT < 29) return true
        return runCatching {
            activity.getSystemService(RoleManager::class.java)
                ?.isRoleAvailable(RoleManager.ROLE_ASSISTANT) == true
        }.getOrDefault(false)
    }

    private fun assistantHeld(): Boolean = runCatching {
        val component = ComponentName(activity, MaxVoiceInteractionService::class.java)
        if (Build.VERSION.SDK_INT >= 29) {
            val manager = activity.getSystemService(RoleManager::class.java)
            if (manager != null && manager.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
                return@runCatching manager.isRoleHeld(RoleManager.ROLE_ASSISTANT)
            }
        }
        VoiceInteractionService.isActiveService(activity, component)
    }.getOrDefault(false)

    /**
     * Asks Android for the assistant role. Some OEM builds ignore the role
     * request and show no dialog, so a failed or unlaunchable request falls
     * back to the system assistant settings screen.
     */
    private fun requestAssistantRole() {
        if (Build.VERSION.SDK_INT >= 29) {
            val manager = activity.getSystemService(RoleManager::class.java)
            if (manager != null && manager.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
                val request = runCatching {
                    manager.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)
                }.getOrNull()
                if (request != null) {
                    val opened = runCatching {
                        activity.startActivityForResult(request, REQUEST_ASSISTANT_ROLE)
                    }.isSuccess
                    if (opened) return
                }
                Ui.showToast(activity, R.string.assistant_picker_failed)
            }
        }
        openAssistantSettings()
    }

    private fun openAssistantSettings() {
        val candidates = listOf(
            Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (intent in candidates) {
            val opened = runCatching {
                activity.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
            if (opened) return
        }
        Ui.showToast(activity, R.string.assistant_settings_failed)
    }

    private fun bindAccessibility() {
        val enabled = MaxAccessibility.isEnabled(activity)
        if (enabled) MaxGuardService.markAccessibilitySeen(activity)
        accessibilityStatus.setText(
            if (enabled) R.string.accessibility_on else R.string.accessibility_off
        )
        accessibilityStatus.setTextColor(
            activity.getColor(if (enabled) R.color.green else R.color.red)
        )
        accessibilityButton.setText(
            if (enabled) R.string.accessibility_button_open else R.string.accessibility_enable
        )
        val canAutoRecover = WirelessAdb.canWrite(activity)
        accessibilityAutoStatus.setText(
            when {
                canAutoRecover && (enabled || MaxGuardService.hasSeenAccessibility(activity)) ->
                    R.string.accessibility_auto_ready
                canAutoRecover -> R.string.accessibility_auto_armed
                else -> R.string.accessibility_auto_manual
            }
        )

        val keepAlive = MaxGuardService.isEnabled(activity)
        bindingAccessibility = true
        keepAliveSwitch.isChecked = keepAlive
        bindingAccessibility = false
        keepAliveStatus.setText(
            if (keepAlive) {
                R.string.accessibility_keep_alive_on
            } else {
                R.string.accessibility_keep_alive_off
            }
        )
        if (keepAlive) MaxGuardService.start(activity)
    }

    /**
     * Opens the manufacturer's autostart screen when it exists. OriginOS,
     * MIUI, EMUI and ColorOS each hide this behind a different activity.
     */
    private fun openOemSettings() {
        val maker = Build.MANUFACTURER.lowercase(Locale.US)
        val candidates = when {
            maker.contains("vivo") || maker.contains("iqoo") -> listOf(
                ComponentName(
                    "com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
                ),
                ComponentName(
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"
                ),
                ComponentName(
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"
                )
            )
            maker.contains("xiaomi") || maker.contains("redmi") ||
                maker.contains("poco") -> listOf(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity"
                )
            )
            maker.contains("huawei") || maker.contains("honor") -> listOf(
                ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                )
            )
            maker.contains("oppo") || maker.contains("realme") ||
                maker.contains("oneplus") -> listOf(
                ComponentName(
                    "com.coloros.safecenter",
                    "com.coloros.safecenter.permission.startup.StartupAppListActivity"
                ),
                ComponentName(
                    "com.oneplus.security",
                    "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"
                )
            )
            maker.contains("samsung") -> listOf(
                ComponentName(
                    "com.samsung.android.lool",
                    "com.samsung.android.lool.activity.BatteryActivity"
                )
            )
            else -> emptyList()
        }

        for (component in candidates) {
            val opened = runCatching {
                activity.startActivity(
                    Intent().setComponent(component)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.isSuccess
            if (opened) return
        }
        openWakeSystem(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${activity.packageName}")
            )
        )
    }

    private fun openAppInfo() {
        openWakeSystem(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${activity.packageName}")
            )
        )
    }

    private fun bindDeviceScan() {
        val profile = runCatching { DeviceEnvironment.ensure(activity) }.getOrNull()
        deviceScanSummary.text = if (profile != null) {
            DeviceEnvironment.shortLine(profile)
        } else {
            activity.getString(R.string.guide_value_unavailable)
        }
    }

    private fun showDeviceScan() {
        val profile = runCatching { DeviceEnvironment.rescan(activity) }.getOrNull()
        if (profile == null) {
            deviceScanSummary.setText(R.string.guide_value_unavailable)
            return
        }
        deviceScanSummary.text = DeviceEnvironment.shortLine(profile)
        AlertDialog.Builder(activity, R.style.Dialog_Aura)
            .setTitle(R.string.device_scan_dialog_title)
            .setMessage(DeviceEnvironment.report(profile))
            .setPositiveButton(R.string.device_scan_close, null)
            .show()
    }

    private fun bindLogs() {
        val lines = Logs.tail(80)
        logsText.text = if (lines.isEmpty()) {
            activity.getString(R.string.logs_empty)
        } else {
            lines.joinToString("\n")
        }
    }

    private fun toggleReveal() {
        revealed = !revealed
        val position = keyInput.selectionEnd.coerceAtLeast(0)
        applyReveal()
        keyInput.setSelection(position.coerceAtMost(keyInput.text.length))
    }

    private fun applyReveal() {
        val visible = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        val hidden = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        keyInput.inputType = if (revealed) visible else hidden
        keyInput.transformationMethod = if (revealed) null else Last4Mask()
        keyInput.setSelection(keyInput.text.length)
        toggleKey.setImageResource(if (revealed) R.drawable.ic_eye_off else R.drawable.ic_eye)
        toggleKey.contentDescription = activity.getString(
            if (revealed) R.string.hide else R.string.show
        )
    }

    private fun chooseVoice() {
        val voices = VoiceCatalog.voices
        val labels = voices.map { it.label }.toTypedArray()
        val checked = voices.indexOfFirst {
            it.name.equals(draft.voice, ignoreCase = true)
        }.coerceAtLeast(0)
        AlertDialog.Builder(activity, R.style.Dialog_Aura)
            .setTitle(R.string.choose_voice)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                draft = draft.copy(voice = voices[which].name)
                voiceName.text = voices[which].name
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun openAccessibilitySettings() {
        if (MaxAccessibility.isEnabled(activity)) {
            launchAccessibilitySettings()
            return
        }
        val canDirect = WirelessAdb.canWrite(activity)
        AlertDialog.Builder(activity, R.style.Dialog_Aura)
            .setTitle(R.string.accessibility_disclosure_title)
            .setMessage(R.string.accessibility_disclosure_message)
            .setPositiveButton(
                if (canDirect) R.string.accessibility_enable else R.string.accessibility_disclosure_agree
            ) { _, _ ->
                if (canDirect && MaxGuardService.enableAccessibility(activity)) {
                    Ui.showToast(activity, R.string.accessibility_enabled_now)
                    bindAccessibility()
                    bindHome()
                    bindLogs()
                    updateCursorPreview()
                    // The service binds a moment after the secure setting changes.
                    activity.window.decorView.postDelayed({
                        if (isOpen) refreshAccessibility()
                    }, 1200L)
                } else {
                    if (canDirect) {
                        Ui.showToast(activity, R.string.accessibility_enable_failed)
                    }
                    launchAccessibilitySettings()
                }
            }
            .setNegativeButton(R.string.not_now, null)
            .show()
    }

    private fun launchAccessibilitySettings() {
        runCatching {
            activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }

    private fun saveAndClose() {
        if (wakeEnrolling) cancelEnrollment()
        val updated = draft.copy(
            assistantName = nameInput.text.toString().trim(),
            apiKey = keyInput.text.toString().trim(),
            adbEnabled = adbEnableSwitch.isChecked,
            adbHost = adbHostInput.text.toString().trim(),
            adbPort = adbPortInput.text.toString().toIntOrNull() ?: draft.safeAdbPort
        )
        prefs.save(updated)
        draft = prefs.load()
        onSaved(draft)
        if (draft.apiKey.isNotBlank() && draft.apiKey.length < 20) {
            Ui.showToast(activity, R.string.api_key_short)
        } else {
            Ui.showToast(activity, R.string.saved)
        }
        close()
    }

    private fun versionName(): String = runCatching {
        activity.packageManager.getPackageInfo(activity.packageName, 0).versionName
    }.getOrNull() ?: "1.7.0"

    companion object {
        const val REQUEST_WAKE_NOTIFICATIONS = 43
        const val REQUEST_ASSISTANT_ROLE = 44
        const val REQUEST_WAKE_WORD_MIC = 45
        const val REQUEST_WAKE_WORD_NOTIFICATIONS = 46
        const val REQUEST_WIFI_PERMISSIONS = 47
    }

    /**
     * Masks everything except the final four characters, so the field proves
     * which key is stored without exposing it.
     */
    private class Last4Mask : PasswordTransformationMethod() {
        override fun getTransformation(
            source: CharSequence,
            view: View
        ): CharSequence {
            if (source.length <= 4) return source
            return "•".repeat(source.length - 4) +
                source.subSequence(source.length - 4, source.length)
        }
    }
}
