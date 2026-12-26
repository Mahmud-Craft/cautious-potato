package com.aura.live.operator

import android.os.SystemClock

/**
 * Process-wide throttle on app launches started by the open_app tool.
 *
 * The model gate in LiveSession already requires a fresh spoken request and
 * allows only one open_app per request. This second guard sits at the actual
 * startActivity boundary so a duplicate/looping call, a late background
 * callback, or a fast same-app retry can never make MAX flick through apps on
 * its own. Both the visible activity and the background SessionHost use it.
 */
object AppLaunchGuard {

    private const val MIN_GAP_MS = 2_500L
    private const val SAME_APP_GAP_MS = 15_000L

    private var lastLaunchAt = 0L
    private var lastPackage = ""
    private var lastPackageAt = 0L

    /** Returns a refusal reason, or null when the launch may proceed. */
    @Synchronized
    fun blockReason(packageName: String): String? {
        if (packageName.isBlank()) return "There is nothing to open."
        val now = SystemClock.elapsedRealtime()
        if (lastLaunchAt > 0L && now - lastLaunchAt < MIN_GAP_MS) {
            return "MAX just opened an app. Wait for a new request before opening another."
        }
        if (packageName == lastPackage && lastPackageAt > 0L &&
            now - lastPackageAt < SAME_APP_GAP_MS
        ) {
            return "That app was just opened."
        }
        return null
    }

    /** Records a successful launch so an immediate repeat is refused. */
    @Synchronized
    fun record(packageName: String) {
        val now = SystemClock.elapsedRealtime()
        lastLaunchAt = now
        lastPackage = packageName
        lastPackageAt = now
    }

    @Synchronized
    fun reset() {
        lastLaunchAt = 0L
        lastPackage = ""
        lastPackageAt = 0L
    }
}
