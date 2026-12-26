package com.aura.live.live

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import com.aura.live.MainActivity
import com.aura.live.R
import com.aura.live.data.Logs
import java.io.ByteArrayOutputStream

/**
 * User-consented, visible screen sharing for a live MAX session.
 *
 * The flow mirrors the Gemini Android app:
 *  1. The user taps Share screen inside MAX while a live session is active.
 *  2. Android shows its own MediaProjection consent dialog. MAX never starts
 *     capture without that approval, and the token is used once.
 *  3. This foreground service (type mediaProjection) shows an ongoing
 *     notification with a Stop sharing action, so the share is always
 *     visible and always cancellable.
 *  4. Frames are scaled to about 720 px wide, compressed as JPEG, and handed
 *     to [SessionHost] at most once per second. The newest frame is repeated
 *     about once per second so a static screen stays visible to Gemini.
 *  5. Sharing stops on notification Stop, the system Stop sharing chip or
 *     projection revocation, screen lock/off, task removal, or session end.
 *     It never resumes on its own.
 */
class ScreenShareService : Service() {

    companion object {
        const val ACTION_START = "com.aura.live.screen.START"
        const val ACTION_STOP = "com.aura.live.screen.STOP"
        const val EXTRA_RESULT_CODE = "com.aura.live.screen.RESULT_CODE"
        const val EXTRA_RESULT_DATA = "com.aura.live.screen.RESULT_DATA"

        private const val CHANNEL = "max_screen_share"
        private const val NOTIFICATION_ID = 2401
        private const val PENDING_STOP = 241
        private const val PENDING_OPEN = 242

        /** Starts capture with the consent result from the visible activity. */
        fun start(context: Context, resultCode: Int, resultData: Intent) {
            val intent = Intent(context, ScreenShareService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, resultData)
            ScreenShareController.markStarting()
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure {
                ScreenShareController.reportError(context, "service_start_failed")
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var capture: ScreenCapture? = null
    private var foreground = false
    private var stopping = false
    private var stopReason: String? = null

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) requestStop("screen_off")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        registerScreenReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            requestStop("notification")
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData = consentData(intent)
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            Logs.add("screen", "share start without consent")
            ScreenShareController.reportError(this, "no_consent")
            stopSelf()
            return START_NOT_STICKY
        }
        if (ScreenShareController.state != ScreenShareController.State.STARTING ||
            !SessionHost.isActive
        ) {
            Logs.add("screen", "share start skipped: no live session")
            ScreenShareController.stop(this, "no_session")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!startForegroundCompat()) {
            ScreenShareController.reportError(this, "foreground_refused")
            stopSelf()
            return START_NOT_STICKY
        }

        capture?.release()
        capture = null
        val candidate = ScreenCapture(
            context = this,
            resultCode = resultCode,
            resultData = resultData,
            onFrame = { jpeg -> SessionHost.sendScreenFrame(jpeg) },
            onStopped = { reason -> mainHandler.post { requestStop(reason) } }
        )
        if (!candidate.start()) {
            candidate.release()
            ScreenShareController.reportError(this, "capture_failed")
            stopSelf()
            return START_NOT_STICKY
        }
        capture = candidate
        ScreenShareController.markSharing()
        Logs.add("screen", "share started")
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping MAX away is an explicit stop, just like the live session.
        requestStop("task_removed")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenOffReceiver) }
        capture?.release()
        capture = null
        if (foreground) {
            foreground = false
            runCatching {
                if (Build.VERSION.SDK_INT >= 24) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
            }
        }
        if (ScreenShareController.state != ScreenShareController.State.OFF) {
            ScreenShareController.onServiceStopped(stopReason ?: "service_destroyed")
        }
        super.onDestroy()
    }

    private fun requestStop(reason: String) {
        if (stopping) return
        stopping = true
        stopReason = reason
        capture?.release()
        capture = null
        stopSelf()
    }

    private fun startForegroundCompat(): Boolean {
        val notification = buildNotification()
        return runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onSuccess {
            foreground = true
        }.onFailure {
            Logs.add("screen", "foreground start failed: ${it.javaClass.simpleName}")
        }.isSuccess
    }

    private fun registerScreenReceiver() {
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenOffReceiver, filter)
            }
        }
    }

    private fun consentData(intent: Intent?): Intent? {
        val raw = intent ?: return null
        return if (Build.VERSION.SDK_INT >= 33) {
            raw.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            raw.getParcelableExtra(EXTRA_RESULT_DATA) as? Intent
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            PENDING_OPEN,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this,
            PENDING_STOP,
            Intent(this, ScreenShareService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_screen_share)
            .setContentTitle(getString(R.string.screen_share_service_title))
            .setContentText(getString(R.string.screen_share_service_text))
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(0, getString(R.string.screen_share_service_stop), stop)
            .apply {
                if (Build.VERSION.SDK_INT >= 31) {
                    setForegroundServiceBehavior(
                        Notification.FOREGROUND_SERVICE_IMMEDIATE
                    )
                }
            }
            .build()
    }

    private fun createChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                getString(R.string.screen_share_service_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.screen_share_service_channel_desc)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
        )
    }
}

/**
 * Owns the one MediaProjection, VirtualDisplay and ImageReader for a share.
 *
 * Android 14+ allows one getMediaProjection() and one createVirtualDisplay()
 * per consent token, so every resource is created once here and released
 * exactly once. Rotation is handled by resizing the existing virtual display
 * and swapping its ImageReader surface instead of creating a second display.
 */
private class ScreenCapture(
    context: Context,
    resultCode: Int,
    resultData: Intent,
    private val onFrame: (ByteArray) -> Unit,
    private val onStopped: (String) -> Unit
) {

    private companion object {
        const val FRAME_INTERVAL_MS = 1_000L
        const val TICK_MS = 250L
        const val MAX_FRAME_WIDTH = 720
        const val JPEG_QUALITY = 68
    }

    private val appContext = context.applicationContext
    private val lock = Any()
    private val thread = HandlerThread("max-screen-share").apply { start() }
    private val handler = Handler(thread.looper)
    private val projectionManager = appContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
        as? MediaProjectionManager
    private val projection: MediaProjection? = runCatching {
        projectionManager?.getMediaProjection(resultCode, resultData)
    }.getOrNull()

    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var size: Pair<Int, Int> = currentDisplaySize(appContext)

    @Volatile
    private var released = false
    @Volatile
    private var lastJpeg: ByteArray? = null
    private var lastEncodeAt = 0L
    private var lastSendAt = 0L

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopExternally("projection_stopped")
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (released) return
            val now = SystemClock.elapsedRealtime()
            val jpeg = lastJpeg
            if (jpeg != null && now - lastSendAt >= FRAME_INTERVAL_MS) {
                lastSendAt = now
                deliver(jpeg)
            }
            handler.postDelayed(this, TICK_MS)
        }
    }

    /**
     * Creates the capture pipeline. Returns false if Android refuses the
     * projection or there is no projection token; the caller then reports the
     * failure and stops the service.
     */
    fun start(): Boolean {
        val mediaProjection = projection ?: return false
        return try {
            val (width, height) = size
            val density = appContext.resources.displayMetrics.densityDpi
            mediaProjection.registerCallback(projectionCallback, handler)
            val imageReader = ImageReader.newInstance(
                width,
                height,
                PixelFormat.RGBA_8888,
                2
            )
            reader = imageReader
            imageReader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, handler)
            val virtualDisplay = mediaProjection.createVirtualDisplay(
                "MAX screen share",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.surface,
                null,
                handler
            )
            if (virtualDisplay == null) {
                release()
                return false
            }
            display = virtualDisplay
            watchDisplaySize()
            handler.postDelayed(ticker, FRAME_INTERVAL_MS)
            true
        } catch (error: Exception) {
            Logs.add("screen", "capture start failed: ${error.javaClass.simpleName}")
            release()
            false
        }
    }

    /** Releases every resource once. Safe to call from any thread. */
    fun release() {
        synchronized(lock) {
            if (!released) {
                released = true
                cleanupLocked()
            }
        }
    }

    private fun stopExternally(reason: String) {
        synchronized(lock) {
            if (released) return
            released = true
            cleanupLocked()
        }
        runCatching { onStopped(reason) }
    }

    private fun cleanupLocked() {
        handler.removeCallbacksAndMessages(null)
        displayListener?.let { listener ->
            runCatching {
                (appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
                    ?.unregisterDisplayListener(listener)
            }
        }
        displayListener = null
        projection?.let { mediaProjection ->
            runCatching { mediaProjection.unregisterCallback(projectionCallback) }
            runCatching { display?.release() }
            runCatching { reader?.close() }
            runCatching { mediaProjection.stop() }
        }
        display = null
        reader = null
        runCatching { thread.quitSafely() }
    }

    private fun onImageAvailable(imageReader: ImageReader) {
        synchronized(lock) {
            if (released) return
            val image = runCatching { imageReader.acquireLatestImage() }.getOrNull() ?: return
            try {
                val now = SystemClock.elapsedRealtime()
                if (lastEncodeAt != 0L && now - lastEncodeAt < FRAME_INTERVAL_MS) return
                val jpeg = encode(image) ?: return
                lastEncodeAt = now
                lastJpeg = jpeg
                lastSendAt = now
                deliverLocked(jpeg)
            } catch (error: Exception) {
                // A single bad frame is skipped; the next one is handled normally.
            } finally {
                runCatching { image.close() }
            }
        }
    }

    private fun deliver(jpeg: ByteArray) {
        synchronized(lock) {
            if (!released) deliverLocked(jpeg)
        }
    }

    private fun deliverLocked(jpeg: ByteArray) {
        runCatching { onFrame(jpeg) }
    }

    private fun encode(image: Image): ByteArray? {
        val plane = image.planes.firstOrNull() ?: return null
        val width = image.width
        val height = image.height
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (width <= 0 || height <= 0 || pixelStride <= 0) return null
        val paddedWidth = width + (rowStride - pixelStride * width) / pixelStride
        if (paddedWidth <= 0) return null
        val raw = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
        var cropped: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            plane.buffer.rewind()
            raw.copyPixelsFromBuffer(plane.buffer)
            val frame = if (paddedWidth != width) {
                Bitmap.createBitmap(raw, 0, 0, width, height).also { cropped = it }
            } else {
                raw
            }
            val target = if (width > MAX_FRAME_WIDTH) {
                val targetHeight = (height * MAX_FRAME_WIDTH / width).coerceAtLeast(1)
                Bitmap.createScaledBitmap(frame, MAX_FRAME_WIDTH, targetHeight, true)
                    .also { scaled = it }
            } else {
                frame
            }
            val out = ByteArrayOutputStream(64 * 1024)
            if (!target.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) return null
            return out.toByteArray()
        } finally {
            scaled?.let { if (!it.isRecycled) it.recycle() }
            cropped?.let { if (!it.isRecycled) it.recycle() }
            if (!raw.isRecycled) raw.recycle()
        }
    }

    private fun watchDisplaySize() {
        val manager = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY) return
                handler.post { resizeIfNeeded() }
            }
        }
        displayListener = listener
        runCatching { manager.registerDisplayListener(listener, handler) }
    }

    private fun resizeIfNeeded() {
        synchronized(lock) {
            if (released) return
            val next = currentDisplaySize(appContext)
            if (next == size) return
            val virtualDisplay = display ?: return
            val (width, height) = next
            val density = appContext.resources.displayMetrics.densityDpi
            var nextReader: ImageReader? = null
            runCatching {
                nextReader = ImageReader.newInstance(
                    width,
                    height,
                    PixelFormat.RGBA_8888,
                    2
                )
                nextReader?.setOnImageAvailableListener({ r -> onImageAvailable(r) }, handler)
                virtualDisplay.resize(width, height, density)
                virtualDisplay.surface = nextReader?.surface
                val old = reader
                reader = nextReader
                nextReader = null
                size = next
                runCatching { old?.close() }
                Logs.add("screen", "capture resized ${width}x$height")
            }.onFailure {
                runCatching { nextReader?.close() }
                Logs.add("screen", "capture resize failed")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun currentDisplaySize(context: Context): Pair<Int, Int> {
        val manager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = manager?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            val metrics = DisplayMetrics()
            runCatching { display.getRealMetrics(metrics) }
            if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                return metrics.widthPixels to metrics.heightPixels
            }
        }
        val fallback = context.resources.displayMetrics
        return fallback.widthPixels.coerceAtLeast(1) to fallback.heightPixels.coerceAtLeast(1)
    }
}
