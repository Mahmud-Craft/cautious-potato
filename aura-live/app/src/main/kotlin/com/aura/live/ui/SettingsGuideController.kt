package com.aura.live.ui

import android.app.Activity
import android.app.role.RoleManager
import android.content.ComponentName
import android.graphics.Color
import android.os.Build
import android.os.PowerManager
import android.service.voice.VoiceInteractionService
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.aura.live.R
import com.aura.live.access.MaxAccessibility
import com.aura.live.browser.SearchEngines
import com.aura.live.assist.MaxVoiceInteractionService
import com.aura.live.core.Mood
import com.aura.live.core.MoodStore
import com.aura.live.core.Prefs
import com.aura.live.data.Memory
import com.aura.live.device.DeviceEnvironment
import com.aura.live.keep.MaxGuardService
import com.aura.live.live.VoiceCatalog
import com.aura.live.wake.WakeManager
import com.aura.live.wake.WakeWordStore
import com.aura.live.wifi.SafeWifiManager

/**
 * A read-only page that documents every setting and feature in the current
 * build, with the value that is actually stored on this phone. It opens over
 * the settings sheet so closing it returns to the controls it describes.
 */
class SettingsGuideController(
    private val activity: Activity,
    private val overlay: View,
    private val prefs: Prefs,
    private val memory: Memory,
    private val mood: MoodStore
) {

    private val scroll: ScrollView = overlay.findViewById(R.id.guideScroll)
    private val content: LinearLayout = overlay.findViewById(R.id.guideContent)
    private val back: ImageButton = overlay.findViewById(R.id.guideBackButton)

    val isOpen: Boolean get() = overlay.visibility == View.VISIBLE

    init {
        back.setOnClickListener { close() }
    }

    fun open() {
        Ui.hideKeyboard(activity)
        refresh()
        Typefaces.apply(overlay)
        overlay.visibility = View.VISIBLE
        overlay.alpha = 0f
        overlay.translationY = Ui.dp(activity, 18f).toFloat()
        overlay.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(210L)
            .start()
        scroll.scrollTo(0, 0)
    }

    fun close() {
        if (!isOpen) return
        overlay.animate()
            .alpha(0f)
            .translationY(Ui.dp(activity, 14f).toFloat())
            .setDuration(170L)
            .withEndAction { overlay.visibility = View.GONE }
            .start()
    }

    fun refresh() {
        val settings = prefs.load()
        content.removeAllViews()

        section(R.string.guide_section_behaviour)
        card(
            row(
                activity.getString(R.string.guide_style_label),
                activity.getString(
                    when (settings.safeStyle) {
                        "warm" -> R.string.behavior_warm
                        "focused" -> R.string.behavior_focused
                        else -> R.string.behavior_balanced
                    }
                )
            ),
            row(
                activity.getString(R.string.guide_emotion_label),
                onOff(settings.emotionalAwareness)
            ),
            row(activity.getString(R.string.guide_wit_label), onOff(settings.dryWit)),
            row(
                activity.getString(R.string.guide_proactive_label),
                onOff(settings.proactiveHelp)
            ),
            row(
                activity.getString(R.string.guide_mood_label),
                moodText()
            )
        )
        note(activity.getString(R.string.behavior_help))

        section(R.string.guide_section_interface)
        card(
            row(
                activity.getString(R.string.guide_haptics_label),
                onOff(settings.haptics)
            ),
            row(
                activity.getString(R.string.guide_chat_scale_label),
                "${settings.safeChatScale}%"
            ),
            row(
                activity.getString(R.string.guide_secure_label),
                activity.getString(
                    if (settings.secureWindow) R.string.guide_preview_hidden
                    else R.string.guide_preview_visible
                )
            )
        )

        section(R.string.guide_section_voice)
        card(
            row(activity.getString(R.string.guide_name_label), settings.safeName),
            row(
                activity.getString(R.string.guide_voice_label),
                VoiceCatalog.find(settings.voice).name
            ),
            row(
                activity.getString(R.string.guide_assistant_role_label),
                onOff(assistantHeld())
            ),
            row(
                activity.getString(R.string.guide_key_label),
                activity.getString(
                    if (settings.hasKey) R.string.guide_key_set else R.string.guide_key_missing
                )
            )
        )

        section(R.string.guide_section_wake)
        val wake = WakeManager.settings(activity)
        card(
            row(
                activity.getString(R.string.guide_wake_word_label),
                onOff(WakeWordStore.enabled(activity))
            ),
            row(
                activity.getString(R.string.guide_clap_label),
                onOff(WakeWordStore.clapWake(activity))
            ),
            row(
                activity.getString(R.string.guide_sensitivity_label),
                "${(WakeWordStore.sensitivity(activity) * 100).toInt()}%"
            ),
            row(
                activity.getString(R.string.guide_screen_wake_label),
                onOff(wake.screenWake)
            ),
            row(activity.getString(R.string.guide_cpu_wake_label), onOff(wake.cpuWakeLock)),
            row(
                activity.getString(R.string.guide_alarm_label),
                if (wake.dailyEnabled) "%02d:%02d".format(wake.dailyHour, wake.dailyMinute)
                else activity.getString(R.string.guide_value_off)
            ),
            row(activity.getString(R.string.guide_boot_label), onOff(wake.bootRestore)),
            row(
                activity.getString(R.string.guide_battery_label),
                onOff(ignoringBatteryOptimisation())
            )
        )
        note(activity.getString(R.string.guide_wake_body))

        section(R.string.guide_section_privacy)
        card(
            row(
                activity.getString(R.string.guide_memories_label),
                memory.all().size.toString()
            ),
            row(
                activity.getString(R.string.guide_guard_label),
                onOff(MaxGuardService.isEnabled(activity))
            )
        )
        note(activity.getString(R.string.guide_privacy_body))

        section(R.string.guide_section_screen)
        card(
            row(
                activity.getString(R.string.guide_screen_control_label),
                onOff(settings.screenControl)
            ),
            row(
                activity.getString(R.string.guide_direct_open_label),
                onOff(settings.directAppOpen)
            ),
            row(
                activity.getString(R.string.guide_accessibility_label),
                onOff(MaxAccessibility.isEnabled(activity))
            ),
            row(
                activity.getString(R.string.guide_settle_label),
                "${settings.safeScreenSettleMs} ms"
            ),
            row(
                activity.getString(R.string.guide_max_elements_label),
                settings.safeScreenMaxElements.toString()
            ),
            row(
                activity.getString(R.string.guide_visual_label),
                activity.getString(
                    if (Build.VERSION.SDK_INT >= 30) R.string.guide_visual_on
                    else R.string.guide_visual_off
                )
            )
        )

        section(R.string.guide_section_memory)
        val vault = memory.stats()
        card(
            row(activity.getString(R.string.guide_notes_label), vault.notes.toString()),
            row(activity.getString(R.string.guide_links_label), vault.links.toString()),
            row(activity.getString(R.string.guide_tags_label), vault.tags.toString())
        )
        note(activity.getString(R.string.guide_memory_body))

        section(R.string.guide_section_browser)
        card(
            row(
                activity.getString(R.string.guide_search_engine_label),
                SearchEngines.name(settings.safeSearchEngine)
            ),
            row(
                activity.getString(R.string.guide_webview_label),
                webViewLabel()
            ),
            row(
                activity.getString(R.string.guide_browser_zoom_label),
                "${settings.safeBrowserZoom}%"
            ),
            row(
                activity.getString(R.string.guide_browser_wide_label),
                onOff(settings.browserWide)
            )
        )
        note(activity.getString(R.string.guide_browser_body))

        section(R.string.guide_section_adb)
        card(
            row(
                activity.getString(R.string.guide_adb_state_label),
                if (settings.adbEnabled) {
                    activity.getString(R.string.guide_value_on)
                } else {
                    activity.getString(R.string.guide_value_off)
                }
            ),
            row(
                activity.getString(R.string.guide_adb_server_label),
                "${settings.safeAdbHost}:${settings.safeAdbPort}"
            )
        )
        note(activity.getString(R.string.guide_adb_body))

        section(R.string.guide_section_android)
        val environment = runCatching { DeviceEnvironment.ensure(activity) }.getOrNull()
        card(
            row(
                activity.getString(R.string.guide_device_label),
                environment?.let { "${it.manufacturer} ${it.model}" }
                    ?: activity.getString(R.string.guide_value_unavailable)
            ),
            row(
                activity.getString(R.string.guide_android_label),
                environment?.let { "Android ${it.androidRelease} (SDK ${it.sdk})" }
                    ?: activity.getString(R.string.guide_value_unavailable)
            ),
            row(
                activity.getString(R.string.guide_screen_label),
                environment?.let { "${it.screenWidth}x${it.screenHeight} · ${it.densityDpi} dpi" }
                    ?: activity.getString(R.string.guide_value_unavailable)
            ),
            row(
                activity.getString(R.string.guide_apps_label),
                environment?.apps?.size?.toString()
                    ?: activity.getString(R.string.guide_value_unavailable)
            ),
            row(
                activity.getString(R.string.guide_scan_label),
                environment?.let { scanAge(it.scannedAt) }
                    ?: activity.getString(R.string.guide_value_unavailable)
            )
        )
        note(activity.getString(R.string.guide_android_body))

        section(R.string.guide_section_wifi)
        card(
            row(
                activity.getString(R.string.guide_wifi_state_label),
                onOff(prefs.freeWifiOn())
            ),
            row(
                activity.getString(R.string.guide_wifi_status_label),
                SafeWifiManager.state().status
            )
        )
        note(activity.getString(R.string.guide_wifi_body))

        section(R.string.guide_section_tools)
        note(activity.getString(R.string.guide_tools_body))

        section(R.string.guide_section_limits)
        note(activity.getString(R.string.guide_limits_body))

        card(
            row(
                activity.getString(R.string.guide_version_label),
                "MAX ${versionName()}"
            )
        )
    }

    private fun scanAge(at: Long): String {
        val minutes = ((System.currentTimeMillis() - at) / 60_000L).coerceAtLeast(0L)
        return if (minutes <= 0L) "Just now" else "$minutes min ago"
    }

    /** The Chromium engine Android actually provides to WebView on this phone. */
    private fun webViewLabel(): String = runCatching {
        val info = android.webkit.WebView.getCurrentWebViewPackage()
            ?: return activity.getString(R.string.guide_value_unavailable)
        val version = info.versionName ?: ""
        "${info.packageName} $version".trim()
    }.getOrDefault(activity.getString(R.string.guide_value_unavailable))

    private fun moodText(): String {
        val last = mood.last() ?: return activity.getString(R.string.guide_value_off)
        val ageMinutes = ((System.currentTimeMillis() - last.at) / 60_000L).coerceAtLeast(0L)
        val label = when (last.mood) {
            Mood.NEUTRAL -> return activity.getString(R.string.guide_value_off)
            Mood.WARM -> "Warm"
            Mood.PLAYFUL -> "Playful"
            Mood.CONCERNED -> "Concerned"
            Mood.FOCUSED -> "Focused"
            Mood.CELEBRATING -> "Celebrating"
            Mood.TIRED -> "Tired"
        }
        val age = if (ageMinutes <= 1) "just now" else "$ageMinutes min ago"
        return "$label · $age"
    }

    private fun onOff(on: Boolean): String = activity.getString(
        if (on) R.string.guide_value_on else R.string.guide_value_off
    )

    private fun ignoringBatteryOptimisation(): Boolean = runCatching {
        val power = activity.getSystemService(PowerManager::class.java)
        power?.isIgnoringBatteryOptimizations(activity.packageName) == true
    }.getOrDefault(false)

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

    private fun versionName(): String = runCatching {
        activity.packageManager.getPackageInfo(activity.packageName, 0).versionName
    }.getOrNull() ?: "1.7.26"

    // ------------------------------------------------------------- UI pieces

    private fun section(title: Int) {
        val accent = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                Ui.dp(activity, 26f),
                Ui.dp(activity, 3f)
            ).apply { topMargin = Ui.dp(activity, 22f); marginStart = Ui.dp(activity, 4f) }
            setBackgroundResource(R.drawable.bg_section_accent)
        }
        content.addView(accent)

        val heading = TextView(activity).apply {
            text = activity.getString(title)
            setTextColor(activity.getColor(R.color.slate))
            textSize = 12f
            letterSpacing = 0.1f
            tag = "weight:800"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Ui.dp(activity, 8f); marginStart = Ui.dp(activity, 4f) }
        }
        content.addView(heading)
    }

    private fun card(vararg rows: View): LinearLayout {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                Ui.dp(activity, 16f), Ui.dp(activity, 14f),
                Ui.dp(activity, 16f), Ui.dp(activity, 14f)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Ui.dp(activity, 10f) }
        }
        Clay.apply(card, Color.parseColor("#F8FAFF"), 26f, 6f)
        rows.forEachIndexed { index, row ->
            if (index > 0) row.setPadding(0, Ui.dp(activity, 8f), 0, 0)
            card.addView(row)
        }
        content.addView(card)
        return card
    }

    private fun row(label: String, value: String): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(TextView(activity).apply {
                text = label
                setTextColor(activity.getColor(R.color.slate))
                textSize = 12.5f
                tag = "weight:600"
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            addView(TextView(activity).apply {
                text = value
                setTextColor(activity.getColor(R.color.text_secondary))
                textSize = 12f
                gravity = android.view.Gravity.END
                tag = "weight:600"
                maxWidth = Ui.dp(activity, 190f)
            })
        }

    private fun note(text: String) {
        content.addView(TextView(activity).apply {
            this.text = text
            setTextColor(activity.getColor(R.color.text_secondary))
            textSize = 11.5f
            setLineSpacing(0f, 1.25f)
            tag = "weight:500"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = Ui.dp(activity, 8f)
                marginStart = Ui.dp(activity, 4f)
                marginEnd = Ui.dp(activity, 4f)
            }
        })
    }
}
