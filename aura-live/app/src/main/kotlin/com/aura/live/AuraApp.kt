package com.aura.live

import android.app.Application
import android.content.Context
import com.aura.live.core.MoodStore
import com.aura.live.core.Prefs
import com.aura.live.data.ChatRepository
import com.aura.live.data.Memory
import com.aura.live.data.TaskStore
import com.aura.live.device.DeviceEnvironment
import com.aura.live.live.SessionHost

/**
 * Application entry point. Everything shared between screens hangs off this
 * small graph so new features can be added without touching Activity wiring.
 */
class AuraApp : Application() {

    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(applicationContext)
        SessionHost.init(applicationContext)
        DeviceEnvironment.warm(applicationContext)
    }
}

class AppGraph(context: Context) {
    val prefs: Prefs = Prefs(context)
    val chat: ChatRepository = ChatRepository(context)
    val memory: Memory = Memory(context)
    val mood: MoodStore = MoodStore(context)
    val tasks: TaskStore = TaskStore(context)
}
