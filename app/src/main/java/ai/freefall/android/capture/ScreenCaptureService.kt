package ai.freefall.android.capture

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import ai.freefall.android.FreefallApp
import ai.freefall.android.control.DisplayGeometry
import ai.freefall.android.control.Mapping
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground MediaProjection service (`Capture.swift`).
 * Downscales to maxEdge=1280, runs FrameGate + SecureFieldMask, and pushes JPEGs into FrameRing.
 */
class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private val gate = FrameGate()
    private val seq = AtomicLong(0)
    private var lastSentS = -1.0
    private var lastProcessedMs = 0L
    private var reusableBytes: ByteArray? = null
    private var reusableBitmap: Bitmap? = null
    private val reusableBaos = ByteArrayOutputStream(65536)
    private var currentDisplay: DisplayGeometry? = null
    private var screenOffRegistered = false

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                (application as FreefallApp).killSwitch.trigger("Screen turned off")
            }
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            cleanupCapture(stopProjection = false)
            stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!screenOffRegistered) {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(screenOffReceiver, filter)
            }
            screenOffRegistered = true
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundWithNotification()
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (data != null) {
            cleanupCapture(stopProjection = true)
            gate.reset()
            lastSentS = -1.0
            val mgr = getSystemService(MediaProjectionManager::class.java)
            projection = mgr.getMediaProjection(resultCode, data)
            startVirtualDisplay()
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        recreateVirtualDisplayIfNeeded()
    }

    private fun startForegroundWithNotification() {
        val channelId = "freefall_capture"
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(channelId, "Freefall Screen Capture", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif = android.app.Notification.Builder(this, channelId)
            .setContentTitle("MobOperator is watching the screen")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1001, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1001, notif)
        }
    }

    @Synchronized
    private fun startVirtualDisplay() {
        val metrics = resources.displayMetrics
        val display = DisplayGeometry(metrics.widthPixels, metrics.heightPixels, metrics.density)
        currentDisplay = display
        val (shotW, shotH) = Mapping.frameSize(display.widthPx, display.heightPx, maxEdge = 1024)

        val thread = HandlerThread("freefall.capture").apply { start() }
        captureThread = thread
        val handler = Handler(thread.looper)
        captureHandler = handler

        val reader = createImageReader(shotW, shotH, display, handler)
        imageReader = reader

        projection?.registerCallback(projectionCallback, handler)

        virtualDisplay = projection?.createVirtualDisplay(
            "FreefallCapture",
            shotW,
            shotH,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    private fun createImageReader(
        shotW: Int,
        shotH: Int,
        display: DisplayGeometry,
        handler: Handler
    ): ImageReader {
        val mapping = Mapping(shotW, shotH, display)
        val reader = ImageReader.newInstance(shotW, shotH, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val app = application as FreefallApp
                val tuning = app.powerGuard.currentTuning()
                if (tuning.pausedForHeat) {
                    ai.freefall.android.control.FreefallAccessibilityService.instance?.overlay?.updateStatus("🌡️ Cooling")
                    return@setOnImageAvailableListener
                }
                val nowMs = android.os.SystemClock.elapsedRealtime()
                if (nowMs - lastProcessedMs < tuning.captureIntervalMs) {
                    return@setOnImageAvailableListener
                }
                lastProcessedMs = nowMs

                val plane = image.planes[0]
                val buf = plane.buffer
                val needed = buf.remaining()
                val bytes = reusableBytes?.takeIf { it.size == needed } ?: ByteArray(needed).also { reusableBytes = it }
                buf.get(bytes)
                val grid = FrameGate.sampleRgba(bytes, shotW, shotH, plane.rowStride)
                val now = app.clock.now()
                val changedRect = gate.feed(grid, shotW, shotH)
                if (changedRect == null && (now - lastSentS) < 1.5) return@setOnImageAvailableListener

                val verdict = SecureFieldMask.check(mapping)
                if (verdict !is SecureFieldMask.Verdict.Mask) return@setOnImageAvailableListener

                val bmp = reusableBitmap?.takeIf { it.width == shotW && it.height == shotH && !it.isRecycled }
                    ?: Bitmap.createBitmap(shotW, shotH, Bitmap.Config.ARGB_8888).also { reusableBitmap = it }
                buf.rewind()
                bmp.copyPixelsFromBuffer(buf)
                val masked = SecureFieldMask.applyMask(bmp, verdict.rectsInFrame)
                reusableBaos.reset()
                masked.compress(Bitmap.CompressFormat.JPEG, tuning.jpegQuality, reusableBaos)
                lastSentS = now
                app.frameRing.push(
                    ScreenFrame(
                        seq = seq.incrementAndGet(),
                        jpeg = reusableBaos.toByteArray(),
                        width = shotW,
                        height = shotH,
                        timestampS = now,
                        display = display,
                        changed = changedRect != null,
                        changedRect = changedRect
                    )
                )
            } finally {
                image.close()
            }
        }, handler)
        return reader
    }

    @Synchronized
    private fun recreateVirtualDisplayIfNeeded() {
        val vd = virtualDisplay ?: return
        val handler = captureHandler ?: return
        if (projection == null) return
        val metrics = resources.displayMetrics
        val nextDisplay = DisplayGeometry(metrics.widthPixels, metrics.heightPixels, metrics.density)
        if (nextDisplay == currentDisplay) return
        currentDisplay = nextDisplay

        val (shotW, shotH) = Mapping.frameSize(nextDisplay.widthPx, nextDisplay.heightPx, maxEdge = 1024)
        val newReader = createImageReader(shotW, shotH, nextDisplay, handler)
        val oldReader = imageReader
        imageReader = newReader

        gate.reset()
        lastSentS = -1.0

        vd.resize(shotW, shotH, metrics.densityDpi)
        vd.setSurface(newReader.surface)
        oldReader?.close()
    }

    @Synchronized
    private fun cleanupCapture(stopProjection: Boolean) {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        projection?.let { proj ->
            runCatching { proj.unregisterCallback(projectionCallback) }
            if (stopProjection) {
                runCatching { proj.stop() }
            }
        }
        projection = null
        captureHandler = null
        captureThread?.quitSafely()
        captureThread = null
        currentDisplay = null
    }

    override fun onDestroy() {
        if (screenOffRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            screenOffRegistered = false
        }
        cleanupCapture(stopProjection = true)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
    }
}
