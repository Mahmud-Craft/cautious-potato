package com.aura.live.wake

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import com.aura.live.MainActivity
import com.aura.live.R
import com.aura.live.data.Logs
import com.aura.live.wake.offline.ClapGate
import com.aura.live.wake.offline.FrameAssembler
import com.aura.live.wake.offline.OfflineWakeEngine
import com.aura.live.wake.offline.WakeAudio

/**
 * Always-on wake word built entirely from local DSP.
 *
 * The service opens one 16 kHz AudioRecord stream and feeds 20 ms frames to
 * the offline engine. When the engine accepts an utterance, the service
 * releases the microphone, tries to open MAX, and leaves a notification with
 * a "Not me" action so a wrong wake becomes a local negative sample.
 *
 * It is a microphone foreground service, so Android shows an ongoing
 * notification and the user can stop it at any time. It is not a system
 * hotword: Android does not expose one to a sideloaded app on Android 12+.
 */
class MaxWakeWordService : Service() {

    companion object {
        const val ACTION_NOT_ME = "com.aura.live.wake.NOT_ME"

        private const val CHANNEL_ONGOING = "max_wake_word"
        private const val CHANNEL_ALERT = "max_wake_word_alert"
        private const val ONGOING_ID = 2201
        private const val ALERT_ID = 2203
        private const val RETRY_MS = 4_000L
        private const val DETECT_RESUME_MS = 9_000L
        private const val STALL_MS = 6_000L
        private const val MAX_RETRIES = 3
        private const val DETECTION_TTL_MS = 45_000L
        /** How long two claps keep the voice matcher awake. */
        private const val ARM_MS = 8_000L
    }

    private data class Detection(
        val frames: Array<FloatArray>,
        val durationMs: Int,
        val at: Long
    )

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var listening = false

    private var record: android.media.AudioRecord? = null
    private var thread: Thread? = null
    private var engine: OfflineWakeEngine? = null
    private var clapGate: ClapGate? = null
    private var retries = 0
    private var engineGeneration = 0
    private var lastDetection: Detection? = null
    private var sessionStartedAt = 0L

    @Volatile
    private var lastAudioAt = 0L

    /**
     * True while the full voice matcher is running. In clap mode this is only
     * true for [ARM_MS] after two claps; the rest of the time the capture
     * thread feeds the much cheaper [ClapGate].
     */
    @Volatile
    private var armed = false

    private val disarm = Runnable {
        if (!listening) return@Runnable
        armed = false
        engine?.reset()
        clapGate?.reset()
        WakeWordController.onArmedChanged(false)
        updateNotification(paused = false)
        Logs.add("wake", "clap window expired")
    }

    /**
     * A vendor microphone can stop delivering samples while the service still
     * believes it is recording. The watchdog restarts the stream instead of
     * leaving the notification saying "listening" forever.
     */
    private val stallCheck = object : Runnable {
        override fun run() {
            if (!listening) return
            val now = SystemClock.elapsedRealtime()
            if (lastAudioAt > 0L && now - lastAudioAt > STALL_MS) {
                Logs.add("wake", "microphone stream stalled")
                onCaptureFailed(engineGeneration)
                return
            }
            handler.postDelayed(this, STALL_MS)
        }
    }

    private val resumeAfterDetection = Runnable {
        if (!WakeWordController.sessionActive &&
            !WakeWordController.pausedForSession &&
            !WakeWordController.enrollmentActive
        ) {
            startListening()
        }
    }

    override fun onCreate() {
        super.onCreate()
        WakeWordController.onServiceCreated(this)
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_NOT_ME) {
            if (WakeWordStore.enabled(this)) {
                try {
                    startInForeground()
                } catch (_: Exception) {
                    WakeWordStore.setEnabled(this, false)
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
            onNotMe()
            if (!WakeWordStore.enabled(this)) stopSelf()
            return START_NOT_STICKY
        }
        if (!WakeWordStore.enabled(this)) {
            stopListening()
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            startInForeground()
        } catch (error: Exception) {
            // Android 14+ can refuse a microphone foreground service when it
            // is started from the background. Stop honestly; the user can
            // resume MAX from the app.
            Logs.add("wake", "microphone foreground start refused")
            WakeWordStore.setEnabled(this, false)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == WakeWordController.ACTION_STOP) {
            WakeWordStore.setEnabled(this, false)
            stopListening()
            stopSelf()
            return START_NOT_STICKY
        }
        retries = 0
        startListening()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        stopListening()
        WakeWordController.onServiceDestroyed(this)
        super.onDestroy()
    }

    @Synchronized
    fun pauseListening() {
        stopListening()
        val detection = lastDetection
        if (detection != null &&
            System.currentTimeMillis() - detection.at <= DETECTION_TTL_MS
        ) {
            // The detection led to a real session. The utterance is only
            // added to the voice profile when the session ends, so a false
            // wake that is closed immediately does not become a template.
            WakeWordStore.resolvePending(this, accepted = true)
            sessionStartedAt = System.currentTimeMillis()
        } else {
            sessionStartedAt = 0L
        }
        updateNotification(paused = true)
    }

    /**
     * Called by the controller when a live session ends. A session that lasted
     * a couple of seconds means the wake was genuine; only then is the
     * utterance adapted into the local voice profile.
     */
    @Synchronized
    fun confirmSession() {
        val detection = lastDetection
        val started = sessionStartedAt
        sessionStartedAt = 0L
        if (detection != null &&
            started > 0L &&
            System.currentTimeMillis() - started >= 2_500L
        ) {
            WakeWordStore.adaptAccepted(this, detection.frames, detection.durationMs)
        }
        lastDetection = null
    }

    /** Settings is taking the microphone; do not count this as any outcome. */
    @Synchronized
    fun pauseForEnrollment() {
        handler.removeCallbacks(resumeAfterDetection)
        stopListening()
        lastDetection = null
        sessionStartedAt = 0L
        updateNotification(paused = true)
    }

    @Synchronized
    fun restartListening() {
        if (!WakeWordStore.enabled(this)) return
        stopListening()
        startListening()
    }

    /** Called from Settings when the user opens the card after a false wake. */
    fun acknowledgeFalseTrigger() = onNotMe()

    @Synchronized
    private fun startListening() {
        if (listening) return
        if (WakeWordController.sessionActive ||
            WakeWordController.pausedForSession ||
            WakeWordController.enrollmentActive
        ) {
            updateNotification(paused = true)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            postAlert(
                getString(R.string.wake_word_mic_title),
                getString(R.string.wake_word_mic_text)
            )
            updateNotification(paused = true, problem = true)
            return
        }

        val profile = WakeWordStore.profile(this)
        if (!profile.ready) {
            postAlert(
                getString(R.string.wake_word_missing_title),
                getString(R.string.wake_word_missing_text)
            )
            updateNotification(paused = true, problem = true)
            return
        }

        val capture = WakeAudio.openStarted()
        if (capture == null) {
            Logs.add("wake", "microphone unavailable")
            scheduleRetry()
            return
        }

        val generation = ++engineGeneration
        val wakeEngine = OfflineWakeEngine(
            profile,
            object : OfflineWakeEngine.Callbacks {
                override fun onDetected(
                    confidence: Float,
                    distance: Float,
                    frames: Array<FloatArray>,
                    durationMs: Int
                ) {
                    handler.post {
                        onDetected(generation, confidence, frames, durationMs)
                    }
                }

                override fun onRejected(
                    reason: String,
                    nearMiss: Boolean,
                    distance: Float,
                    frames: Array<FloatArray>,
                    durationMs: Int
                ) {
                    if (!nearMiss) return
                    handler.post {
                        if (generation != engineGeneration || !listening) return@post
                        if (WakeWordController.sessionActive ||
                            WakeWordController.pausedForSession
                        ) return@post
                        val adapted = WakeWordStore.adaptNearMiss(
                            this@MaxWakeWordService,
                            frames,
                            durationMs,
                            distance
                        )
                        if (adapted) {
                            Logs.add("wake", "restarting with the adapted sample")
                            restartListening()
                        }
                    }
                }
            }
        )

        try {
            capture.startRecording()
            if (capture.recordingState != android.media.AudioRecord.RECORDSTATE_RECORDING) {
                capture.release()
                Logs.add("wake", "microphone did not start")
                scheduleRetry()
                return
            }
        } catch (error: Throwable) {
            runCatching { capture.release() }
            Logs.add("wake", "microphone start failed: ${error.javaClass.simpleName}")
            scheduleRetry()
            return
        }

        engine = wakeEngine
        record = capture
        listening = true
        retries = 0
        lastAudioAt = SystemClock.elapsedRealtime()
        // Build the gate only after the microphone really started, so a failed
        // start never leaves the controller claiming an armed matcher.
        val gate = ClapGate(320, object : ClapGate.Listener {
            override fun onDoubleClap() {
                handler.post { this@MaxWakeWordService.onDoubleClap(generation) }
            }
        })
        clapGate = gate
        // Continuous mode keeps the matcher running; clap mode starts it only
        // after the gate reports two claps.
        armed = !WakeWordStore.clapWake(this)
        WakeWordController.onArmedChanged(armed)
        thread = Thread({
            // Read 60 ms at a time instead of 20 ms. The assembler still feeds
            // exact 20 ms frames to the engine, but the capture thread wakes
            // up a third as often, which is a measurable battery saving on a
            // service that runs for hours.
            val buffer = ShortArray(WakeAudio.FRAME_SAMPLES * 3)
            val assembler = FrameAssembler()
            // Allocate the frame callback once, not once per read.
            val onFrame: (ShortArray, Int) -> Unit = { frame, length ->
                if (armed) {
                    wakeEngine.feed(frame, length)
                } else {
                    gate.push(frame, length)
                }
            }
            try {
                while (listening && generation == engineGeneration) {
                    val read = capture.read(buffer, 0, buffer.size)
                    if (read < 0) {
                        handler.post { onCaptureFailed(generation) }
                        break
                    }
                    if (read > 0) {
                        lastAudioAt = SystemClock.elapsedRealtime()
                        try {
                            assembler.push(buffer, read, onFrame)
                        } catch (_: Throwable) {
                            Logs.add("wake", "one audio frame could not be processed")
                        }
                    } else {
                        // A zero read is not an error, but do not spin.
                        try {
                            Thread.sleep(5L)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            } finally {
                runCatching { capture.stop() }
                runCatching { capture.release() }
                if (record === capture) record = null
            }
        }, "max-wake-capture").apply {
            priority = Thread.NORM_PRIORITY
            start()
        }
        handler.removeCallbacks(stallCheck)
        handler.postDelayed(stallCheck, STALL_MS)
        WakeWordController.onListeningChanged(true)
        updateNotification(paused = false)
        Logs.add("wake", "offline engine listening")
    }

    @Synchronized
    private fun stopListening() {
        handler.removeCallbacks(stallCheck)
        handler.removeCallbacks(disarm)
        if (armed) {
            armed = false
            WakeWordController.onArmedChanged(false)
        }
        clapGate = null
        engineGeneration += 1
        val wasListening = listening
        listening = false
        engine = null
        val active = record
        record = null
        runCatching { active?.stop() }
        val worker = thread
        thread = null
        if (worker != null && worker !== Thread.currentThread()) {
            runCatching { worker.join(300) }
        }
        if (wasListening) WakeWordController.onListeningChanged(false)
    }

    /**
     * Two claps open a short window in which the full matcher runs. When the
     * window expires the service goes back to the near-free clap gate. This is
     * what keeps an all-day wake word from draining the battery: the DTW only
     * runs for the eight seconds the user actually asked for.
     */
    private fun onDoubleClap(generation: Int) {
        if (generation != engineGeneration || !listening) return
        if (WakeWordController.sessionActive || WakeWordController.pausedForSession) {
            return
        }
        handler.removeCallbacks(disarm)
        armed = true
        engine?.reset()
        WakeWordController.onArmedChanged(true)
        updateNotification(paused = false)
        runCatching {
            val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            vibrator?.vibrate(
                VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE)
            )
        }
        Logs.add("wake", "double clap, listening for the wake word")
        handler.postDelayed(disarm, ARM_MS)
    }

    private fun onDetected(
        generation: Int,
        confidence: Float,
        frames: Array<FloatArray>,
        durationMs: Int
    ) {
        if (generation != engineGeneration || !listening) return
        if (WakeWordController.sessionActive || WakeWordController.pausedForSession) {
            return
        }
        handler.removeCallbacks(resumeAfterDetection)
        // A second detection before any session means the earlier one was
        // probably a false accept. Resolve it before marking the new one.
        WakeWordStore.resolvePending(this, accepted = false, maxAgeMs = 6_000L)
        lastDetection = Detection(frames, durationMs, System.currentTimeMillis())
        sessionStartedAt = 0L
        WakeWordStore.markPending(this)
        stopListening()
        updateNotification(paused = true, heard = true)

        runCatching {
            val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            vibrator?.vibrate(
                VibrationEffect.createOneShot(28, VibrationEffect.DEFAULT_AMPLITUDE)
            )
        }
        Logs.add("wake", "wake word accepted (confidence ${"%.2f".format(confidence)})")
        launchMax()
        handler.postDelayed(resumeAfterDetection, DETECT_RESUME_MS)
    }

    private fun onCaptureFailed(generation: Int) {
        if (generation != engineGeneration) return
        stopListening()
        Logs.add("wake", "microphone read failed")
        scheduleRetry()
    }

    private fun onNotMe() {
        handler.removeCallbacks(resumeAfterDetection)
        val detection = lastDetection
        lastDetection = null
        sessionStartedAt = 0L
        if (detection != null) {
            WakeWordStore.addNegative(this, detection.frames, detection.durationMs)
        } else {
            WakeWordStore.recordFalseAccept(this)
        }
        WakeWordStore.resolvePending(this, accepted = false, maxAgeMs = 0L)
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                ?.cancel(ALERT_ID)
        }
        Logs.add("wake", "false trigger reported by the user")
        if (WakeWordStore.enabled(this) &&
            !WakeWordController.sessionActive &&
            !WakeWordController.pausedForSession &&
            !WakeWordController.enrollmentActive
        ) {
            startListening()
        } else {
            updateNotification(paused = true)
        }
    }

    /**
     * Background activity starts are restricted on Android 10+. MAX tries the
     * direct route and always leaves a notification, so a blocked start is
     * visible instead of silent.
     */
    private fun launchMax() {
        val open = PendingIntent.getActivity(
            this,
            222,
            contentIntent(),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val started = runCatching {
            startActivity(
                contentIntent().addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            )
        }.isSuccess

        val notMe = notMeAction()
        val builder = Notification.Builder(this, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_spark)
            .setContentTitle(getString(R.string.wake_word_heard_title))
            .setContentText(
                getString(
                    if (started) {
                        R.string.wake_word_heard_text
                    } else {
                        R.string.wake_word_heard_tap
                    }
                )
            )
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setTimeoutAfter(30_000L)
            .addAction(0, getString(R.string.wake_word_not_me), notMe)

        if (WakeManager.fullScreenAllowed(this)) {
            runCatching { builder.setFullScreenIntent(open, true) }
        }
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                ?.notify(ALERT_ID, builder.build())
        }
    }

    private fun notMeAction(): PendingIntent = PendingIntent.getService(
        this,
        226,
        Intent(this, MaxWakeWordService::class.java).setAction(ACTION_NOT_ME),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun contentIntent(): Intent = Intent(this, MainActivity::class.java).apply {
        putExtra(WakeWordController.EXTRA_WAKE_WORD, true)
        putExtra(WakeManager.EXTRA_WAKE, true)
    }

    private fun scheduleRetry() {
        if (retries >= MAX_RETRIES) {
            postAlert(
                getString(R.string.wake_word_busy_title),
                getString(R.string.wake_word_busy_text)
            )
            updateNotification(paused = true, problem = true)
            return
        }
        retries += 1
        handler.postDelayed({
            if (WakeWordStore.enabled(this) &&
                !WakeWordController.sessionActive &&
                !WakeWordController.pausedForSession &&
                !WakeWordController.enrollmentActive
            ) {
                startListening()
            }
        }, RETRY_MS)
    }

    private fun startInForeground() {
        val notification = buildNotification(paused = false)
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(
                ONGOING_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(ONGOING_ID, notification)
        }
    }

    private fun updateNotification(
        paused: Boolean,
        heard: Boolean = false,
        problem: Boolean = false
    ) {
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                ?.notify(ONGOING_ID, buildNotification(paused, heard, problem))
        }
    }

    private fun buildNotification(
        paused: Boolean,
        heard: Boolean = false,
        problem: Boolean = false
    ): Notification {
        val open = PendingIntent.getActivity(
            this,
            223,
            contentIntent().addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this,
            224,
            Intent(this, MaxWakeWordService::class.java)
                .setAction(WakeWordController.ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = when {
            problem -> getString(R.string.wake_word_notif_problem)
            heard -> getString(R.string.wake_word_notif_heard)
            paused -> getString(R.string.wake_word_notif_paused)
            armed -> getString(R.string.wake_word_notif_armed, WakeWordStore.phrase(this))
            WakeWordStore.clapWake(this) ->
                getString(R.string.wake_word_notif_clap, WakeWordStore.phrase(this))
            else -> getString(R.string.wake_word_notif_text, WakeWordStore.phrase(this))
        }
        return Notification.Builder(this, CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(R.string.wake_word_notif_title))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(0, getString(R.string.wake_word_stop), stop)
            .apply {
                if (heard) {
                    addAction(0, getString(R.string.wake_word_not_me), notMeAction())
                }
                if (Build.VERSION.SDK_INT >= 31) {
                    setForegroundServiceBehavior(
                        Notification.FOREGROUND_SERVICE_IMMEDIATE
                    )
                }
            }
            .build()
    }

    private fun postAlert(title: String, text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE)
            as? NotificationManager ?: return
        val open = PendingIntent.getActivity(
            this,
            225,
            contentIntent().addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_spark)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_ERROR)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
        runCatching { manager.notify(ALERT_ID, notification) }
    }

    private fun createChannels() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE)
            as? NotificationManager ?: return
        val ongoing = NotificationChannel(
            CHANNEL_ONGOING,
            getString(R.string.wake_word_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.wake_word_channel_desc)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        val alert = NotificationChannel(
            CHANNEL_ALERT,
            getString(R.string.wake_word_channel_alert),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.wake_word_channel_alert_desc)
            setShowBadge(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(ongoing)
        manager.createNotificationChannel(alert)
    }
}
