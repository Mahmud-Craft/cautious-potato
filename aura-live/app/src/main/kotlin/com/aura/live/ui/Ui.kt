package com.aura.live.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import com.aura.live.R
import com.aura.live.core.Mood
import com.aura.live.live.SessionState

/** Small shared helpers so controllers stay about behavior, not boilerplate. */
object Ui {

    fun dp(context: Context, value: Float): Int =
        (value * context.resources.displayMetrics.density).toInt()

    /** The orb's mood halo colour. Tone only; state colours still win. */
    fun moodColor(mood: Mood): Int = when (mood) {
        Mood.NEUTRAL -> 0xFF5B7CFA.toInt()
        Mood.WARM -> 0xFFF29FBF.toInt()
        Mood.PLAYFUL -> 0xFFE8B45A.toInt()
        Mood.CONCERNED -> 0xFF6FB7C9.toInt()
        Mood.FOCUSED -> 0xFF7C8CFF.toInt()
        Mood.CELEBRATING -> 0xFFF0C160.toInt()
        Mood.TIRED -> 0xFFA9A2D8.toInt()
    }

    fun formatDuration(totalSeconds: Long): String {
        val seconds = totalSeconds.coerceAtLeast(0)
        val minutes = seconds / 60
        val rest = seconds % 60
        return if (minutes >= 60) {
            val hours = minutes / 60
            "%d:%02d:%02d".format(hours, minutes % 60, rest)
        } else {
            "%02d:%02d".format(minutes, rest)
        }
    }

    fun statusLabel(state: SessionState): Int = when (state) {
        SessionState.IDLE -> R.string.status_ready
        SessionState.CONNECTING -> R.string.status_connecting
        SessionState.LISTENING -> R.string.status_listening
        SessionState.HEARING -> R.string.status_hearing
        SessionState.THINKING -> R.string.status_thinking
        SessionState.SPEAKING -> R.string.status_speaking
        SessionState.RECONNECTING -> R.string.status_reconnecting
        SessionState.ERROR -> R.string.status_error
    }

    fun statusDot(state: SessionState): Int = when (state) {
        SessionState.ERROR -> R.drawable.bg_dot_error
        SessionState.CONNECTING, SessionState.RECONNECTING -> R.drawable.bg_dot_amber
        SessionState.IDLE -> R.drawable.bg_dot_idle
        else -> R.drawable.bg_dot_live
    }

    fun statusColor(context: Context, state: SessionState): Int = when (state) {
        SessionState.ERROR -> context.getColor(R.color.red)
        SessionState.CONNECTING, SessionState.RECONNECTING -> context.getColor(R.color.amber)
        SessionState.IDLE -> context.getColor(R.color.text_secondary)
        else -> context.getColor(R.color.cyan)
    }

    fun showToast(context: Context, message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    fun showToast(context: Context, messageRes: Int) {
        Toast.makeText(context, messageRes, Toast.LENGTH_SHORT).show()
    }

    fun hideKeyboard(activity: Activity) {
        val view = activity.currentFocus ?: activity.window.decorView
        val manager = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        manager?.hideSoftInputFromWindow(view.windowToken, 0)
        view.clearFocus()
    }

    fun openUrl(context: Context, url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (missing: ActivityNotFoundException) {
            showToast(context, R.string.error_generic)
        }
    }

    fun setVisible(view: View, visible: Boolean) {
        view.visibility = if (visible) View.VISIBLE else View.GONE
    }
}
