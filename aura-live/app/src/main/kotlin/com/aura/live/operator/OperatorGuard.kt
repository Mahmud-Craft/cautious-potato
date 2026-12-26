package com.aura.live.operator

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.os.PowerManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Resolves the one window MAX is allowed to read or control right now.
 *
 * Rules, checked at execution time (never only when the command was armed):
 *  - the screen must be interactive and the secure keyguard must be unlocked;
 *  - the target must be a normal application window; system windows such as
 *    notification shade, permission dialogs and installers are not read or
 *    touched;
 *  - protected packages (permission controller, package installer, System UI)
 *    are refused even when they use an application window;
 *  - MAX's own window can be observed but never receives touch or text input.
 *
 * Window selection follows the focused-window model studied in shipped
 * remote-control accessibility clients: the single window Android currently
 * reports as focused wins, even if an OEM does not also mark it active. A
 * missing focus report falls back to the active application root instead of
 * failing the whole action. Global navigation keys (Back, Home, Recents) are
 * not tied to a window and stay available whenever the screen is unlocked.
 */
object OperatorGuard {

    const val OWN_PACKAGE = "com.aura.live"

    private val protectedPackages = setOf(
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.systemui"
    )

    sealed class Target {
        data class Ok(
            val root: AccessibilityNodeInfo,
            val windowId: Int,
            val packageName: String,
            val ownApp: Boolean
        ) : Target()

        data class Blocked(val message: String) : Target()
    }

    fun isProtectedPackage(packageName: String): Boolean =
        packageName in protectedPackages

    /** Returns a reason when the screen is off or the secure keyguard is showing. */
    fun lockReason(service: AccessibilityService): String? {
        val power = runCatching {
            service.getSystemService(Context.POWER_SERVICE) as? PowerManager
        }.getOrNull()
        if (power != null && !power.isInteractive) {
            return "The screen is off. Wake the phone first."
        }
        val keyguard = runCatching {
            service.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        }.getOrNull()
        if (keyguard != null && keyguard.isKeyguardLocked) {
            return "The lock screen is showing. MAX never acts through a secure lock screen."
        }
        return null
    }

    private const val SYSTEM_WINDOW_MESSAGE =
        "The front window is a system window. MAX only reads and controls normal app windows."

    fun resolve(service: AccessibilityService, allowOwn: Boolean): Target {
        val lock = lockReason(service)
        if (lock != null) return Target.Blocked(lock)

        val windows = runCatching { service.windows }.getOrNull().orEmpty()
        val focused = windows.firstOrNull {
            it.isFocused && it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD
        }

        // A focused System UI or other system window covers the app beneath it.
        // Never read or touch the app behind such a window.
        if (focused != null &&
            focused.type != AccessibilityWindowInfo.TYPE_APPLICATION
        ) {
            return Target.Blocked(SYSTEM_WINDOW_MESSAGE)
        }

        val focusedRoot = runCatching { focused?.root }.getOrNull()
        val activeRoot = runCatching { service.rootInActiveWindow }.getOrNull()
        val root = focusedRoot ?: activeRoot
            ?: return Target.Blocked(
                "No active window is readable right now. Open the app you want MAX to work with."
            )

        val windowId = runCatching { root.windowId }.getOrDefault(-1)
        val info = windows.firstOrNull { it.id == windowId }
        if (info != null && info.type != AccessibilityWindowInfo.TYPE_APPLICATION) {
            return Target.Blocked(SYSTEM_WINDOW_MESSAGE)
        }

        val packageName = runCatching { root.packageName?.toString() }.getOrNull().orEmpty()
        if (packageName.isBlank()) {
            return Target.Blocked("The active window does not expose its app.")
        }
        if (isProtectedPackage(packageName)) {
            return Target.Blocked(
                "This is a protected system or permission window. MAX does not read or control it."
            )
        }
        if (packageName == OWN_PACKAGE && !allowOwn) {
            return Target.Blocked(
                "MAX's own window is in front. MAX does not send touch or text input into itself."
            )
        }
        return Target.Ok(
            root = root,
            windowId = windowId,
            packageName = packageName,
            ownApp = packageName == OWN_PACKAGE
        )
    }

    /**
     * Global actions are window-independent. They only require an unlocked,
     * interactive screen (locking the screen itself is always allowed), so a
     * system panel or dialog in front must not prevent Back or Home.
     */
    fun globalActionReason(service: AccessibilityService, action: String): String? {
        val name = action.trim().lowercase()
        if (name == "lock_screen") return null
        return lockReason(service)
    }

    /**
     * A saved screenshot still must not capture the lock screen or a protected
     * system/permission window. MAX's own window is allowed because the user
     * explicitly asked for the screenshot.
     */
    fun screenshotReason(service: AccessibilityService, action: String): String? {
        val name = action.trim().lowercase()
        if (name == "lock_screen") return null
        return when (val target = resolve(service, allowOwn = true)) {
            is Target.Ok -> null
            is Target.Blocked -> target.message
        }
    }

    fun keyboardOpen(service: AccessibilityService): Boolean {
        val windows = runCatching { service.windows }.getOrNull().orEmpty()
        return windows.any { window ->
            if (window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) return@any false
            val bounds = Rect()
            runCatching { window.getBoundsInScreen(bounds) }.isSuccess &&
                bounds.width() > 0 && bounds.height() > 0
        }
    }
}
