package com.aura.live.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.aura.live.live.LiveConfig
import com.aura.live.live.VoiceCatalog
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object Defaults {
    const val NAME = "MAX"
}

data class AppSettings(
    val apiKey: String = "",
    val model: String = LiveConfig.DEFAULT_MODEL,
    val voice: String = VoiceCatalog.DEFAULT,
    val languageCode: String = "",
    val assistantName: String = Defaults.NAME,
    val behaviorStyle: String = STYLE_BALANCED,
    val emotionalAwareness: Boolean = true,
    val dryWit: Boolean = true,
    val proactiveHelp: Boolean = true,
    val searchEngine: String = SEARCH_DUCKDUCKGO,
    val adbEnabled: Boolean = false,
    val adbHost: String = DEFAULT_ADB_HOST,
    val adbPort: Int = DEFAULT_ADB_PORT,
    val haptics: Boolean = true,
    val secureWindow: Boolean = false,
    val chatScale: Int = 100,
    val screenControl: Boolean = true,
    val screenSettleMs: Int = 550,
    val screenMaxElements: Int = 70,
    val directAppOpen: Boolean = true,
    val browserZoom: Int = 100,
    val browserWide: Boolean = false,
    val cursorEnabled: Boolean = true,
    val cursorSize: Int = 100,
    val cursorLingerMs: Int = DEFAULT_CURSOR_LINGER_MS,
    val cursorRipple: Boolean = true,
    val maxActionsPerRequest: Int = DEFAULT_MAX_ACTIONS,
    val historyContext: Int = DEFAULT_HISTORY_CONTEXT,
    val planningEnabled: Boolean = true,
    val missionsEnabled: Boolean = true,
    val missionDefaultMinutes: Int = DEFAULT_MISSION_MINUTES
) {
    val hasKey: Boolean get() = apiKey.isNotBlank()
    val safeName: String get() = assistantName.trim().ifBlank { Defaults.NAME }
    val safeStyle: String
        get() = behaviorStyle.takeIf { it in STYLES } ?: STYLE_BALANCED
    val safeSearchEngine: String
        get() = searchEngine.takeIf { it in SEARCH_ENGINES } ?: SEARCH_DUCKDUCKGO
    val safeAdbHost: String
        get() = adbHost.trim()
            .removePrefix("tcp://")
            .trim()
            .ifBlank { DEFAULT_ADB_HOST }
    val safeAdbPort: Int
        get() = adbPort.takeIf { it in 1..65535 } ?: DEFAULT_ADB_PORT
    val safeChatScale: Int get() = chatScale.coerceIn(85, 130)
    val safeScreenSettleMs: Int get() = screenSettleMs.coerceIn(250, 1200)
    val safeScreenMaxElements: Int get() = screenMaxElements.coerceIn(25, 100)
    val safeBrowserZoom: Int get() = browserZoom.coerceIn(70, 160)
    val safeCursorSize: Int get() = cursorSize.coerceIn(60, 140)
    val safeCursorLingerMs: Int get() = cursorLingerMs.coerceIn(600, 4000)
    val safeMaxActionsPerRequest: Int get() = maxActionsPerRequest.coerceIn(5, 100)
    val safeHistoryContext: Int get() = historyContext.coerceIn(0, 30)
    val safeMissionDefaultMinutes: Int get() = missionDefaultMinutes.coerceIn(5, 60)

    companion object {
        const val DEFAULT_CURSOR_LINGER_MS = 1600
        const val DEFAULT_MAX_ACTIONS = 30
        const val DEFAULT_HISTORY_CONTEXT = 12
        const val DEFAULT_MISSION_MINUTES = 30
        const val STYLE_WARM = "warm"
        const val STYLE_BALANCED = "balanced"
        const val STYLE_FOCUSED = "focused"
        val STYLES = setOf(STYLE_WARM, STYLE_BALANCED, STYLE_FOCUSED)

        const val SEARCH_DUCKDUCKGO = "duckduckgo"
        const val SEARCH_GOOGLE = "google"
        const val SEARCH_BING = "bing"
        val SEARCH_ENGINES = setOf(SEARCH_DUCKDUCKGO, SEARCH_GOOGLE, SEARCH_BING)

        const val DEFAULT_ADB_HOST = "127.0.0.1"
        const val DEFAULT_ADB_PORT = 5037
        const val DEFAULT_SETTLE_MS = 550
        const val DEFAULT_MAX_ELEMENTS = 70
    }
}

/**
 * Settings are ordinary preferences; the API key is encrypted with a key that
 * never leaves the Android Keystore. Prefs.kt is the only writer of the key.
 */
class Prefs(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("aura_settings", Context.MODE_PRIVATE)

    @Volatile
    private var cached: AppSettings? = null

    fun load(): AppSettings {
        cached?.let { return it }
        val loaded = AppSettings(
            apiKey = SecureStore.read(appContext, KEY_API),
            model = prefs.getString(PREF_MODEL, LiveConfig.DEFAULT_MODEL)
                ?.takeIf { it.isNotBlank() } ?: LiveConfig.DEFAULT_MODEL,
            voice = prefs.getString(PREF_VOICE, VoiceCatalog.DEFAULT)
                ?.takeIf { VoiceCatalog.isKnown(it) } ?: VoiceCatalog.DEFAULT,
            languageCode = prefs.getString(PREF_LANGUAGE, "").orEmpty(),
            assistantName = prefs.getString(PREF_NAME, Defaults.NAME)
                ?.trim()?.takeIf { it.isNotBlank() } ?: Defaults.NAME,
            behaviorStyle = prefs.getString(PREF_STYLE, AppSettings.STYLE_BALANCED)
                ?.takeIf { it in AppSettings.STYLES } ?: AppSettings.STYLE_BALANCED,
            emotionalAwareness = prefs.getBoolean(PREF_EMOTION, true),
            dryWit = prefs.getBoolean(PREF_WIT, true),
            proactiveHelp = prefs.getBoolean(PREF_PROACTIVE, true),
            searchEngine = prefs.getString(PREF_SEARCH, AppSettings.SEARCH_DUCKDUCKGO)
                ?.takeIf { it in AppSettings.SEARCH_ENGINES }
                ?: AppSettings.SEARCH_DUCKDUCKGO,
            adbEnabled = prefs.getBoolean(PREF_ADB_ENABLED, false),
            adbHost = prefs.getString(PREF_ADB_HOST, AppSettings.DEFAULT_ADB_HOST)
                ?.takeIf { it.isNotBlank() } ?: AppSettings.DEFAULT_ADB_HOST,
            adbPort = prefs.getInt(PREF_ADB_PORT, AppSettings.DEFAULT_ADB_PORT),
            haptics = prefs.getBoolean(PREF_HAPTICS, true),
            secureWindow = prefs.getBoolean(PREF_SECURE_WINDOW, false),
            chatScale = prefs.getInt(PREF_CHAT_SCALE, 100),
            screenControl = prefs.getBoolean(PREF_SCREEN_CONTROL, true),
            screenSettleMs = prefs.getInt(
                PREF_SCREEN_SETTLE, AppSettings.DEFAULT_SETTLE_MS
            ),
            screenMaxElements = prefs.getInt(
                PREF_SCREEN_MAX, AppSettings.DEFAULT_MAX_ELEMENTS
            ),
            directAppOpen = prefs.getBoolean(PREF_DIRECT_APP_OPEN, true),
            browserZoom = prefs.getInt(PREF_BROWSER_ZOOM, 100),
            browserWide = prefs.getBoolean(PREF_BROWSER_WIDE, false),
            cursorEnabled = cursorEnabledOn(),
            cursorSize = prefs.getInt(PREF_CURSOR_SIZE, 100).coerceIn(60, 140),
            cursorLingerMs = prefs.getInt(
                PREF_CURSOR_LINGER, AppSettings.DEFAULT_CURSOR_LINGER_MS
            ).coerceIn(600, 4000),
            cursorRipple = prefs.getBoolean(PREF_CURSOR_RIPPLE, true),
            maxActionsPerRequest = prefs.getInt(
                PREF_MAX_ACTIONS, AppSettings.DEFAULT_MAX_ACTIONS
            ).coerceIn(5, 100),
            historyContext = prefs.getInt(
                PREF_HISTORY_CONTEXT, AppSettings.DEFAULT_HISTORY_CONTEXT
            ).coerceIn(0, 30),
            planningEnabled = prefs.getBoolean(PREF_PLANNING, true),
            missionsEnabled = prefs.getBoolean(PREF_MISSIONS, true),
            missionDefaultMinutes = prefs.getInt(
                PREF_MISSION_MINUTES, AppSettings.DEFAULT_MISSION_MINUTES
            ).coerceIn(5, 60)
        )
        cached = loaded
        return loaded
    }

    fun save(settings: AppSettings) {
        val cleanName = settings.assistantName.trim().ifBlank { Defaults.NAME }
        prefs.edit()
            .putString(PREF_MODEL, settings.model)
            .putString(PREF_VOICE, settings.voice)
            .putString(PREF_LANGUAGE, settings.languageCode)
            .putString(PREF_NAME, cleanName)
            .putString(PREF_STYLE, settings.safeStyle)
            .putBoolean(PREF_EMOTION, settings.emotionalAwareness)
            .putBoolean(PREF_WIT, settings.dryWit)
            .putBoolean(PREF_PROACTIVE, settings.proactiveHelp)
            .putString(PREF_SEARCH, settings.safeSearchEngine)
            .putBoolean(PREF_ADB_ENABLED, settings.adbEnabled)
            .putString(PREF_ADB_HOST, settings.safeAdbHost)
            .putInt(PREF_ADB_PORT, settings.safeAdbPort)
            .putBoolean(PREF_HAPTICS, settings.haptics)
            .putBoolean(PREF_SECURE_WINDOW, settings.secureWindow)
            .putInt(PREF_CHAT_SCALE, settings.safeChatScale)
            .putBoolean(PREF_SCREEN_CONTROL, settings.screenControl)
            .putInt(PREF_SCREEN_SETTLE, settings.safeScreenSettleMs)
            .putInt(PREF_SCREEN_MAX, settings.safeScreenMaxElements)
            .putBoolean(PREF_DIRECT_APP_OPEN, settings.directAppOpen)
            .putInt(PREF_BROWSER_ZOOM, settings.safeBrowserZoom)
            .putBoolean(PREF_BROWSER_WIDE, settings.browserWide)
            .putBoolean(PREF_CURSOR_ENABLED, settings.cursorEnabled)
            .putInt(PREF_CURSOR_SIZE, settings.safeCursorSize)
            .putInt(PREF_CURSOR_LINGER, settings.safeCursorLingerMs)
            .putBoolean(PREF_CURSOR_RIPPLE, settings.cursorRipple)
            .putInt(PREF_MAX_ACTIONS, settings.safeMaxActionsPerRequest)
            .putInt(PREF_HISTORY_CONTEXT, settings.safeHistoryContext)
            .putBoolean(PREF_PLANNING, settings.planningEnabled)
            .putBoolean(PREF_MISSIONS, settings.missionsEnabled)
            .putInt(PREF_MISSION_MINUTES, settings.safeMissionDefaultMinutes)
            .apply()
        SecureStore.write(appContext, KEY_API, settings.apiKey.trim())
        cached = settings.copy(
            apiKey = settings.apiKey.trim(),
            assistantName = cleanName,
            adbHost = settings.safeAdbHost,
            adbPort = settings.safeAdbPort
        )
    }

    fun clearApiKey() {
        SecureStore.write(appContext, KEY_API, "")
        cached = load().copy(apiKey = "")
    }

    /** Forget the cached copy so the next load reads fresh values from disk. */
    fun invalidate() {
        cached = null
    }

    /**
     * Cheap reads for the accessibility cursor overlay. These avoid decrypting
     * the API key and are safe to call from the service on the main thread.
     */
    fun cursorEnabledOn(): Boolean {
        if (prefs.contains(PREF_CURSOR_ENABLED)) {
            return prefs.getBoolean(PREF_CURSOR_ENABLED, true)
        }
        // One-time migration from the cursor's earlier private preference.
        val legacy = appContext.getSharedPreferences("aura_cursor", Context.MODE_PRIVATE)
        return if (legacy.contains("enabled")) legacy.getBoolean("enabled", true) else true
    }

    fun setCursorEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(PREF_CURSOR_ENABLED, enabled).apply()
        cached = cached?.copy(cursorEnabled = enabled)
    }

    fun cursorSizePercent(): Int = prefs.getInt(PREF_CURSOR_SIZE, 100).coerceIn(60, 140)

    fun cursorLingerMs(): Int = prefs.getInt(
        PREF_CURSOR_LINGER, AppSettings.DEFAULT_CURSOR_LINGER_MS
    ).coerceIn(600, 4000)

    fun cursorRippleOn(): Boolean = prefs.getBoolean(PREF_CURSOR_RIPPLE, true)

    /** Live agent limits. */
    fun maxActionsPerRequest(): Int = prefs.getInt(
        PREF_MAX_ACTIONS, AppSettings.DEFAULT_MAX_ACTIONS
    ).coerceIn(5, 100)

    fun historyContextCount(): Int = prefs.getInt(
        PREF_HISTORY_CONTEXT, AppSettings.DEFAULT_HISTORY_CONTEXT
    ).coerceIn(0, 30)

    fun planningEnabledOn(): Boolean = prefs.getBoolean(PREF_PLANNING, true)

    /** Lightweight mission settings read by dispatchers and the live session. */
    fun missionsEnabledOn(): Boolean = prefs.getBoolean(PREF_MISSIONS, true)

    fun missionDefaultMinutes(): Int = prefs.getInt(
        PREF_MISSION_MINUTES, AppSettings.DEFAULT_MISSION_MINUTES
    ).coerceIn(5, 60)

    /**
     * Cheap reads for the activation scan. These deliberately do not call
     * [load], so the device scan never decrypts the API key.
     */
    fun adbBridgeOn(): Boolean = prefs.getBoolean(PREF_ADB_ENABLED, false)

    /** Safe free Wi-Fi is independent of the rest of the staged settings. */
    fun freeWifiOn(): Boolean = prefs.getBoolean(PREF_SAFE_WIFI, false)

    fun setFreeWifiOn(enabled: Boolean) {
        prefs.edit().putBoolean(PREF_SAFE_WIFI, enabled).apply()
    }

    /** Lightweight screen-control reads for the accessibility service. */
    fun screenControlOn(): Boolean = prefs.getBoolean(PREF_SCREEN_CONTROL, true)

    fun screenSettleMs(): Int = prefs.getInt(
        PREF_SCREEN_SETTLE, AppSettings.DEFAULT_SETTLE_MS
    ).coerceIn(250, 1200)

    fun screenMaxElements(): Int = prefs.getInt(
        PREF_SCREEN_MAX, AppSettings.DEFAULT_MAX_ELEMENTS
    ).coerceIn(25, 100)

    fun browserZoomPercent(): Int = prefs.getInt(PREF_BROWSER_ZOOM, 100).coerceIn(70, 160)

    fun browserWideLayout(): Boolean = prefs.getBoolean(PREF_BROWSER_WIDE, false)

    /** Lightweight gate for direct-command app opening. */
    fun directAppOpenOn(): Boolean = prefs.getBoolean(PREF_DIRECT_APP_OPEN, true)

    fun searchEngineId(): String =
        prefs.getString(PREF_SEARCH, AppSettings.SEARCH_DUCKDUCKGO)
            ?.takeIf { it in AppSettings.SEARCH_ENGINES }
            ?: AppSettings.SEARCH_DUCKDUCKGO

    private companion object {
        const val PREF_MODEL = "model"
        const val PREF_VOICE = "voice"
        const val PREF_LANGUAGE = "language"
        const val PREF_NAME = "assistant_name"
        const val PREF_STYLE = "behavior_style"
        const val PREF_EMOTION = "emotional_awareness"
        const val PREF_WIT = "dry_wit"
        const val PREF_PROACTIVE = "proactive_help"
        const val PREF_SEARCH = "search_engine"
        const val PREF_ADB_ENABLED = "adb_bridge_enabled"
        const val PREF_ADB_HOST = "adb_bridge_host"
        const val PREF_ADB_PORT = "adb_bridge_port"
        const val PREF_HAPTICS = "ui_haptics"
        const val PREF_SECURE_WINDOW = "ui_secure_window"
        const val PREF_CHAT_SCALE = "ui_chat_scale"
        const val PREF_SCREEN_CONTROL = "screen_control_enabled"
        const val PREF_SCREEN_SETTLE = "screen_settle_ms"
        const val PREF_SCREEN_MAX = "screen_max_elements"
        const val PREF_DIRECT_APP_OPEN = "direct_app_open"
        const val PREF_BROWSER_ZOOM = "browser_zoom"
        const val PREF_BROWSER_WIDE = "browser_wide_layout"
        const val PREF_SAFE_WIFI = "safe_wifi_enabled"
        const val PREF_CURSOR_ENABLED = "cursor_enabled"
        const val PREF_CURSOR_SIZE = "cursor_size_percent"
        const val PREF_CURSOR_LINGER = "cursor_linger_ms"
        const val PREF_CURSOR_RIPPLE = "cursor_ripple"
        const val PREF_MAX_ACTIONS = "agent_max_actions"
        const val PREF_HISTORY_CONTEXT = "history_context_messages"
        const val PREF_PLANNING = "planning_enabled"
        const val PREF_MISSIONS = "missions_enabled"
        const val PREF_MISSION_MINUTES = "mission_default_minutes"
        const val KEY_API = "api_key"
    }
}

/**
 * AES/GCM encryption backed by AndroidKeyStore. If a device has a broken
 * keystore provider we fall back to a private preference rather than losing the
 * user's key; the fallback is never logged.
 */
object SecureStore {

    private const val KEY_ALIAS = "aura.live.secret.v1"
    private const val PREFS = "aura_secrets"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"

    fun write(context: Context, name: String, value: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (value.isBlank()) {
            prefs.edit().remove(name).remove("$name.plain").apply()
            return
        }
        runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val cipherText = cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8))
            val iv = cipher.iv
            val blob = ByteBuffer.allocate(4 + iv.size + cipherText.size)
                .putInt(iv.size)
                .put(iv)
                .put(cipherText)
                .array()
            prefs.edit()
                .putString(name, Base64.encodeToString(blob, Base64.NO_WRAP))
                .remove("$name.plain")
                .apply()
        }.onFailure {
            prefs.edit().putString("$name.plain", value).remove(name).apply()
        }
    }

    fun read(context: Context, name: String): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val encoded = prefs.getString(name, null)
        if (!encoded.isNullOrBlank()) {
            runCatching {
                val blob = Base64.decode(encoded, Base64.NO_WRAP)
                val buffer = ByteBuffer.wrap(blob)
                val ivLength = buffer.int
                if (ivLength <= 0 || ivLength > 32 || buffer.remaining() < ivLength) {
                    return ""
                }
                val iv = ByteArray(ivLength)
                buffer.get(iv)
                val cipherText = ByteArray(buffer.remaining())
                buffer.get(cipherText)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
                return String(cipher.doFinal(cipherText), StandardCharsets.UTF_8)
            }
        }
        return prefs.getString("$name.plain", "").orEmpty()
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }
}
