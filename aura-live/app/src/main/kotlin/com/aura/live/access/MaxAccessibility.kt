package com.aura.live.access

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.view.accessibility.AccessibilityManager
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The only channel between the Activity/SessionHost and MaxAccessibilityService.
 *
 * Flags are armed immediately before a tool asks the service to act, and they
 * expire quickly. The service refuses to press anything when the matching flag
 * is absent, so accessibility can never wander around on its own.
 *
 * Two listeners may be attached at once: the visible activity (for chat chips)
 * and SessionHost (for screen control while another app is in front). System
 * completions carry their token, so each owner answers only its own call.
 */
object MaxAccessibility {

    const val WHATSAPP_PACKAGE = "com.whatsapp"
    const val YOUTUBE_PACKAGE = "com.google.android.youtube"

    const val WHATSAPP_TIMEOUT_MS = 10_000L
    const val YOUTUBE_TIMEOUT_MS = 15_000L
    const val SYSTEM_TIMEOUT_MS = 8_000L
    const val KEYBOARD_TIMEOUT_MS = 10_000L

    data class PendingWhatsApp(val name: String, val number: String)

    /** The most recent window Android reported. Used by the device scan. */
    data class ForegroundWindow(
        val packageName: String,
        val className: String,
        val title: String,
        val at: Long
    )

    /**
     * One user-requested action. The service can only run one of these after
     * [armSystem] has stored it, and it clears it as soon as it finishes.
     */
    sealed class SystemCommand {
        data class GlobalAction(val action: String) : SystemCommand()
        data class Tap(
            val xPercent: Float,
            val yPercent: Float,
            val confirm: Boolean = false
        ) : SystemCommand()
        data class LongPress(
            val xPercent: Float,
            val yPercent: Float,
            val durationMs: Long,
            val confirm: Boolean = false
        ) : SystemCommand()

        data class Swipe(
            val fromXPercent: Float,
            val fromYPercent: Float,
            val toXPercent: Float,
            val toYPercent: Float,
            val durationMs: Long
        ) : SystemCommand()

        data class Scroll(val direction: String, val times: Int) : SystemCommand()
        data class PressText(
            val text: String,
            val confirm: Boolean = false
        ) : SystemCommand()
        data class TypeText(val text: String, val field: String) : SystemCommand()
        object Screenshot : SystemCommand()

        // --- grounded screen actions (numbered elements from screen_look) ---

        /**
         * Capture the current accessibility tree. coords appends each
         * element's center as x,y percentages. visual also captures one
         * screenshot for the live session on Android 11+; grid overlays a
         * labeled 10% coordinate grid on that screenshot (requires visual).
         */
        data class Look(
            val waitMs: Long = 0L,
            val coords: Boolean = false,
            val visual: Boolean = false,
            val grid: Boolean = false,
            val hasRegion: Boolean = false,
            val regionXPercent: Float = 0f,
            val regionYPercent: Float = 0f,
            val regionWidthPercent: Float = 0f,
            val regionHeightPercent: Float = 0f
        ) : SystemCommand()

        /**
         * Press element [index], fall back to a visible [text] label, or press
         * explicit [xPercent],[yPercent] screen percentages when [hasPosition]
         * is true. Coordinates are never combined with index or text.
         */
        data class TapNode(
            val index: Int = -1,
            val text: String = "",
            val xPercent: Float = 50f,
            val yPercent: Float = 50f,
            val hasPosition: Boolean = false,
            val confirm: Boolean = false
        ) : SystemCommand()

        data class LongPressNode(
            val index: Int = -1,
            val text: String = "",
            val durationMs: Long = 700L,
            val xPercent: Float = 50f,
            val yPercent: Float = 50f,
            val hasPosition: Boolean = false,
            val confirm: Boolean = false
        ) : SystemCommand()

        /**
         * Type into a numbered or focused editable field. keyboard=true sends
         * one code point at a time like a keyboard through the Android 13+
         * accessibility InputMethod connection, with keyDelayMs between keys;
         * older Android falls back to one verified whole-text edit.
         */
        data class TypeNode(
            val index: Int,
            val text: String,
            val submit: Boolean,
            val replace: Boolean = true,
            val keyboard: Boolean = false,
            val keyDelayMs: Long = 0L
        ) : SystemCommand()

        data class ScrollNode(
            val index: Int,
            val direction: String,
            val times: Int
        ) : SystemCommand()

        /** Double-tap a numbered element or a label from the latest look. */
        data class DoubleTapNode(
            val index: Int,
            val text: String = "",
            val confirm: Boolean = false
        ) : SystemCommand()

        /** Double-tap explicit percentage coordinates. */
        data class DoubleTapAt(
            val xPercent: Float,
            val yPercent: Float,
            val confirm: Boolean = false
        ) : SystemCommand()

        /**
         * Press, move along a continued touch path and release. Coordinates
         * are percentages. holdEndMs keeps the pointer held at the end before
         * releasing; a short hold during the release lets apps recognise a
         * drag-and-drop drop.
         */
        data class Drag(
            val fromXPercent: Float,
            val fromYPercent: Float,
            val toXPercent: Float,
            val toYPercent: Float,
            val durationMs: Long = 500L,
            val holdEndMs: Long = 0L
        ) : SystemCommand()

        /** Two-finger pinch around [xPercent],[yPercent]. direction is "in" or "out". */
        data class Pinch(
            val direction: String,
            val xPercent: Float = 50f,
            val yPercent: Float = 50f,
            val durationMs: Long = 320L
        ) : SystemCommand()

        /** One explicit editing key sent to the focused non-sensitive editor. */
        data class Key(
            val key: String,
            val count: Int = 1
        ) : SystemCommand()

        /** Control MAX's own visual cursor overlay through `screen_cursor`. */
        data class Cursor(
            val action: String,
            val xPercent: Float = 0f,
            val yPercent: Float = 0f,
            val hasPosition: Boolean = false
        ) : SystemCommand()

        /**
         * One visual-only guide mark through `screen_guide`. Values are screen
         * percentages. `index` optionally anchors the mark to an element from
         * the latest screen_look. Nothing here can touch, focus or type.
         */
        data class GuideMark(
            val shape: String = "",
            val xPercent: Float = 0f,
            val yPercent: Float = 0f,
            val rPercent: Float = 0f,
            val wPercent: Float = 0f,
            val hPercent: Float = 0f,
            val x2Percent: Float = 0f,
            val y2Percent: Float = 0f,
            val number: Int = 0,
            val label: String = "",
            val keep: Boolean = false,
            val index: Int = -1
        )

        data class Guide(
            val action: String,
            val mark: GuideMark = GuideMark()
        ) : SystemCommand()
    }

    data class PendingSystem(
        val command: SystemCommand,
        val token: Long,
        val expiresAt: Long
    )

    interface Listener {
        fun onWhatsAppSent(name: String, number: String)
        fun onYouTubePlayed(title: String)
        fun onSystemActionDone(
            token: Long,
            success: Boolean,
            message: String,
            visualJpeg: ByteArray? = null
        )

        /** Accessibility service connected or went away; refresh live UI state. */
        fun onAccessibilityStateChanged() {}
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile
    var pendingWhatsApp: PendingWhatsApp? = null
        private set

    @Volatile
    private var whatsappUntil = 0L

    @Volatile
    private var youtubeUntil = 0L

    @Volatile
    var pendingSystem: PendingSystem? = null
        private set

    @Volatile
    private var systemSequence = 0L

    /**
     * Counts explicit user requests heard by the session. The runtime risky
     * action gate accepts a confirm=true call only after this count advances
     * past the warning, so a model cannot confirm its own risky action.
     */
    @Volatile
    private var userRequestSequence = 0L

    /** Written by the service on window changes, read by the device scan. */
    @Volatile
    var foregroundWindow: ForegroundWindow? = null

    /**
     * Set by the running service. Arming a flag calls this so polling starts
     * immediately, even if the target app is already in front and emits no new
     * window event.
     */
    @Volatile
    var pollStarter: (() -> Unit)? = null

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    @Synchronized
    fun armWhatsApp(name: String, number: String) {
        pendingWhatsApp = PendingWhatsApp(name, number)
        whatsappUntil = System.currentTimeMillis() + WHATSAPP_TIMEOUT_MS
        pollStarter?.invoke()
    }

    @Synchronized
    fun disarmWhatsApp() {
        whatsappUntil = 0L
        pendingWhatsApp = null
    }

    @Synchronized
    fun armYouTube() {
        youtubeUntil = System.currentTimeMillis() + YOUTUBE_TIMEOUT_MS
        pollStarter?.invoke()
    }

    @Synchronized
    fun disarmYouTube() {
        youtubeUntil = 0L
    }

    /** Stores one system command and wakes the service. Returns its token. */
    @Synchronized
    fun armSystem(command: SystemCommand, timeoutMs: Long = SYSTEM_TIMEOUT_MS): Long {
        val token = ++systemSequence
        pendingSystem = PendingSystem(
            command = command,
            token = token,
            expiresAt = System.currentTimeMillis() + timeoutMs
        )
        pollStarter?.invoke()
        return token
    }

    @Synchronized
    fun disarmSystem(token: Long? = null) {
        val pending = pendingSystem ?: return
        if (token == null || pending.token == token) pendingSystem = null
    }

    fun noteUserRequest(): Long {
        userRequestSequence++
        return userRequestSequence
    }

    fun userRequestSerial(): Long = userRequestSequence

    fun systemCommand(): PendingSystem? = pendingSystem

    fun systemActive(): Boolean {
        val pending = pendingSystem ?: return false
        return System.currentTimeMillis() < pending.expiresAt
    }

    /**
     * Called exactly once by the service after it ran or failed the command.
     * A stale token (from an earlier timeout) is ignored.
     */
    @Synchronized
    fun completeSystem(
        token: Long,
        success: Boolean,
        message: String,
        visualJpeg: ByteArray? = null
    ) {
        val pending = pendingSystem ?: return
        if (pending.token != token) return
        pendingSystem = null
        listeners.forEach { it.onSystemActionDone(token, success, message, visualJpeg) }
    }

    fun whatsAppActive(): Boolean =
        System.currentTimeMillis() < whatsappUntil && pendingWhatsApp != null

    fun youTubeActive(): Boolean = System.currentTimeMillis() < youtubeUntil

    fun onWhatsAppClicked() {
        val pending = pendingWhatsApp ?: return
        disarmWhatsApp()
        listeners.forEach { it.onWhatsAppSent(pending.name, pending.number) }
    }

    fun onYouTubeClicked(title: String) {
        disarmYouTube()
        listeners.forEach { it.onYouTubePlayed(title) }
    }

    /**
     * Lets the Activity ask the running accessibility service to reload its
     * cursor style immediately after settings are saved. Set by the service
     * while connected; null when the service is not running.
     */
    @Volatile
    var cursorSettingsRefresher: (() -> Unit)? = null

    fun refreshCursorSettings() {
        cursorSettingsRefresher?.invoke()
    }

    /** Tells attached screens that the Accessibility connection changed. */
    fun notifyStateChanged() {
        listeners.forEach { runCatching { it.onAccessibilityStateChanged() } }
    }

    fun isEnabled(context: Context): Boolean {
        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE)
            as? AccessibilityManager ?: return false
        if (!manager.isEnabled) return false
        val services = manager.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        )
        return services.any { info ->
            val service = info.resolveInfo?.serviceInfo ?: return@any false
            service.packageName == context.packageName &&
                service.name == MaxAccessibilityService::class.java.name
        }
    }
}
