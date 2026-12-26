package com.aura.live.live

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.aura.live.data.Logs
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Process-wide state for the user-controlled screen share.
 *
 * Capture itself lives in [ScreenShareService]. This object is the small,
 * observable bridge between the service, [SessionHost] and the visible
 * activity. It records whether a share is starting, active, or just failed,
 * switches the live session on or off for screen frames, and notifies UI
 * listeners on the main thread.
 *
 * Sharing only ever starts after the user taps the in-app Share screen control
 * and approves Android's MediaProjection consent dialog. Nothing here can
 * start capture on its own.
 */
object ScreenShareController {

    enum class State { OFF, STARTING, SHARING, ERROR }

    interface Listener {
        fun onScreenShareState(state: State)
    }

    @Volatile
    var state: State = State.OFF
        private set

    val isSharing: Boolean
        get() = state == State.STARTING || state == State.SHARING

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
        listener.onScreenShareState(state)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    internal fun markStarting() {
        update(State.STARTING)
    }

    internal fun markSharing() {
        if (state != State.STARTING) return
        update(State.SHARING)
    }

    internal fun reportError(context: Context, reason: String) {
        Logs.add("screen", "share failed: $reason")
        update(State.ERROR)
    }

    internal fun onServiceStopped(reason: String) {
        Logs.add("screen", "share stopped: $reason")
        if (state != State.OFF) update(State.OFF)
    }

    /** User or session-owner stop. Safe to call when nothing is sharing. */
    fun stop(context: Context, reason: String) {
        if (state == State.OFF) return
        Logs.add("screen", "stop requested: $reason")
        runCatching { context.stopService(Intent(context, ScreenShareService::class.java)) }
        update(State.OFF)
    }

    private fun update(next: State) {
        val changed = state != next
        state = next
        if (changed) SessionHost.setScreenShareActive(next == State.SHARING)
        mainHandler.post {
            for (listener in listeners) listener.onScreenShareState(next)
        }
    }
}
