package com.aura.live.operator

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.aura.live.access.MaxAccessibility
import com.aura.live.core.Prefs
import com.aura.live.data.Logs
import java.util.Locale

/**
 * Shared direct-command app launcher used by both the visible activity and
 * SessionHost. It resolves one installed app by the spoken name, enforces the
 * user's direct-app-open setting and the launch throttle, starts the app, and
 * only reports success after the accessibility service has seen that package
 * reach the foreground after this launch. If confirmation is impossible or
 * times out it reports the start as unconfirmed instead of claiming success.
 */
object AppOpener {

    const val DISABLED_MESSAGE =
        "Direct app opening is off in MAX settings. Turn it on in Settings > Screen control."

    private const val CONFIRM_TIMEOUT_MS = 3_000L
    private const val CONFIRM_POLL_MS = 150L

    private val handler = Handler(Looper.getMainLooper())

    /** Null when direct app opening is allowed; otherwise the honest refusal. */
    fun disabledReason(context: Context): String? {
        val prefs = Prefs(context.applicationContext)
        return if (prefs.directAppOpenOn()) null else DISABLED_MESSAGE
    }

    /**
     * Resolve, launch and verify one app. [onResult] is called on the main
     * thread with the result text and whether the launch was confirmed.
     */
    fun open(
        context: Context,
        spoken: String,
        onResult: (message: String, success: Boolean) -> Unit
    ) {
        val appContext = context.applicationContext
        disabledReason(appContext)?.let {
            onResult(it, false)
            return
        }
        val asked = spoken.trim()
        if (asked.isEmpty()) {
            onResult("App not found: $asked", false)
            return
        }

        val packageManager = appContext.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(main, 0)
            .mapNotNull { info ->
                val activity = info.activityInfo ?: return@mapNotNull null
                val label = runCatching {
                    info.loadLabel(packageManager).toString()
                }.getOrDefault(activity.packageName)
                AppTarget(label, activity.packageName)
            }
            .distinctBy { it.packageName }
        if (apps.isEmpty()) {
            onResult("App not found: $asked", false)
            return
        }

        val needle = normalize(asked)
        if (needle.isEmpty()) {
            onResult("App not found: $asked", false)
            return
        }
        val scored = apps.map { app ->
            val name = normalize(app.label)
            val distance = when {
                name == needle -> 0
                name.startsWith(needle) || needle.startsWith(name) -> 1
                name.contains(needle) || needle.contains(name) -> 2
                else -> levenshtein(name, needle)
            }
            app to distance
        }.sortedBy { it.second }

        val threshold = maxOf(2, minOf(3, needle.length / 3 + 1))
        val best = scored.firstOrNull()
        if (best == null || best.second > threshold) {
            val suggestions = scored.take(3).joinToString(", ") { it.first.label }
            onResult(
                if (suggestions.isBlank()) "App not found: $asked"
                else "App not found: $asked. Similar: $suggestions",
                false
            )
            return
        }

        val target = best.first
        val launch = packageManager.getLaunchIntentForPackage(target.packageName)
        if (launch == null) {
            onResult("App not found: $asked", false)
            return
        }
        AppLaunchGuard.blockReason(target.packageName)?.let {
            onResult(it, false)
            return
        }
        val launchedAt = System.currentTimeMillis()
        try {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(launch)
            AppLaunchGuard.record(target.packageName)
        } catch (error: Exception) {
            onResult("Could not open ${target.label}", false)
            return
        }
        Logs.add("tool", "open_app started ${target.packageName}")
        confirm(appContext, target.label, target.packageName, launchedAt, onResult)
    }

    /**
     * Polls the accessibility service's foreground-window observation. Success
     * requires the same package with an event timestamp at or after this
     * launch, so an older foreground event can never confirm a failed launch.
     */
    private fun confirm(
        context: Context,
        label: String,
        packageName: String,
        launchedAt: Long,
        onResult: (message: String, success: Boolean) -> Unit
    ) {
        val deadline = SystemClock.elapsedRealtime() + CONFIRM_TIMEOUT_MS
        var observed = ""
        lateinit var poll: Runnable
        poll = Runnable {
            if (!MaxAccessibility.isEnabled(context)) {
                Logs.add("tool", "open_app unconfirmed $packageName: accessibility off")
                onResult(
                    "Started $label, but accessibility is off so confirmation is " +
                        "unavailable. Check the phone screen.",
                    false
                )
                return@Runnable
            }
            val window = MaxAccessibility.foregroundWindow
            if (window != null &&
                window.packageName == packageName &&
                window.at >= launchedAt
            ) {
                Logs.add("tool", "open_app confirmed $packageName")
                onResult("opened $label (confirmed in foreground)", true)
                return@Runnable
            }
            if (window != null) observed = window.packageName
            if (SystemClock.elapsedRealtime() >= deadline) {
                val reason = if (observed.isNotBlank()) {
                    " The foreground app is $observed."
                } else {
                    ""
                }
                Logs.add("tool", "open_app unconfirmed $packageName")
                onResult(
                    "Started $label, but MAX could not confirm it reached the " +
                        "foreground.$reason Check the phone screen.",
                    false
                )
                return@Runnable
            }
            handler.postDelayed(poll, CONFIRM_POLL_MS)
        }
        handler.postDelayed(poll, CONFIRM_POLL_MS)
    }

    private data class AppTarget(val label: String, val packageName: String)

    private fun normalize(value: String): String {
        val cleaned = buildString(value.length) {
            for (char in value.lowercase(Locale.US)) {
                append(if (char.isLetterOrDigit()) char else ' ')
            }
        }
        return cleaned.replace(Regex("\\s+"), " ").trim()
    }

    private fun levenshtein(first: String, second: String): Int {
        if (first == second) return 0
        if (first.isEmpty()) return second.length
        if (second.isEmpty()) return first.length
        var previous = IntArray(second.length + 1) { it }
        var current = IntArray(second.length + 1)
        for (i in 1..first.length) {
            current[0] = i
            for (j in 1..second.length) {
                val cost = if (first[i - 1] == second[j - 1]) 0 else 1
                current[j] = minOf(
                    minOf(current[j - 1] + 1, previous[j] + 1),
                    previous[j - 1] + cost
                )
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[second.length]
    }
}
