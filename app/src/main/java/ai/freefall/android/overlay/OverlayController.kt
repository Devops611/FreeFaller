package ai.freefall.android.overlay

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import ai.freefall.android.capture.ScreenCaptureService
import ai.freefall.android.safety.KillSwitch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Floating `TYPE_ACCESSIBILITY_OVERLAY` Stop/Status pill, interactive Confirm/Deny card,
 * and Guide-mode `Point` badge.
 */
class OverlayController(
    private val service: AccessibilityService,
    private val killSwitch: KillSwitch
) {
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val overlayScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var pillView: LinearLayout? = null
    private var pillStatusView: TextView? = null
    private var confirmView: LinearLayout? = null
    private var pointView: LinearLayout? = null
    private var pendingConfirm: CompletableDeferred<Boolean>? = null
    private var hidePointRunnable: Runnable? = null

    fun show(initialStatus: String = "Watching") {
        runOnMain {
            if (pillView != null) {
                pillStatusView?.text = initialStatus
                return@runOnMain
            }
            val container = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Color.argb(225, 20, 22, 28))
                setPadding(22, 10, 14, 10)
            }
            val statusTv = TextView(service).apply {
                text = initialStatus
                setTextColor(Color.rgb(130, 230, 175))
                textSize = 12f
                maxLines = 1
                setPadding(0, 0, 18, 0)
            }
            val stopBtn = Button(service).apply {
                text = "STOP"
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.rgb(200, 40, 40))
                textSize = 12f
                setPadding(20, 6, 20, 6)
                setOnClickListener {
                    killSwitch.trigger("Overlay Stop button")
                    hide()
                    runCatching {
                        service.stopService(Intent(service, ScreenCaptureService::class.java))
                    }
                    Toast.makeText(service, "MobOperator stopped", Toast.LENGTH_SHORT).show()
                }
            }
            container.addView(statusTv)
            container.addView(stopBtn)
            pillStatusView = statusTv

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = 24
                y = 120
            }
            runCatching {
                wm.addView(container, params)
                pillView = container
            }
        }
    }

    fun updateStatus(status: String) {
        runOnMain {
            if (pillView == null) {
                show(status)
            } else {
                pillStatusView?.text = status.take(42)
            }
        }
    }

    /**
     * Shows an interactive Confirm / Deny overlay card on the Main thread and suspends until
     * the user decides, the overlay is hidden, or [KillSwitch] triggers.
     */
    suspend fun confirm(commandSummary: String, reason: String): Boolean {
        if (killSwitch.stopped) return false

        val deferred = CompletableDeferred<Boolean>()
        var killWatcher: Job? = null

        withContext(Dispatchers.Main.immediate) {
            dismissConfirmLocked(result = false)
            if (killSwitch.stopped) {
                deferred.complete(false)
                return@withContext
            }

            pendingConfirm = deferred
            val card = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.argb(240, 28, 28, 34))
                setPadding(36, 28, 36, 28)
            }

            val titleView = TextView(service).apply {
                text = "Confirm Action"
                textSize = 16f
                setTextColor(Color.WHITE)
            }
            val cmdView = TextView(service).apply {
                text = commandSummary
                textSize = 14f
                setTextColor(Color.rgb(220, 230, 255))
                setPadding(0, 12, 0, 8)
            }
            val reasonView = TextView(service).apply {
                text = reason
                textSize = 12f
                setTextColor(Color.rgb(185, 185, 195))
                setPadding(0, 0, 0, 20)
            }

            val buttons = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val denyBtn = Button(service).apply {
                text = "Deny"
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.rgb(120, 48, 48))
                setOnClickListener { dismissConfirmLocked(result = false) }
            }
            val confirmBtn = Button(service).apply {
                text = "Confirm"
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.rgb(42, 130, 72))
                setOnClickListener { dismissConfirmLocked(result = true) }
            }
            buttons.addView(denyBtn)
            buttons.addView(confirmBtn)

            card.addView(titleView)
            card.addView(cmdView)
            card.addView(reasonView)
            card.addView(buttons)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER
            }

            val added = runCatching { wm.addView(card, params) }.isSuccess
            if (added) {
                confirmView = card
                killWatcher = overlayScope.launch {
                    killSwitch.stoppedFlow.first { it }
                    dismissConfirmLocked(result = false)
                }
            } else {
                pendingConfirm = null
                deferred.complete(false)
            }
        }

        return try {
            deferred.await()
        } finally {
            killWatcher?.cancel()
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                if (pendingConfirm === deferred) {
                    dismissConfirmLocked(result = false)
                }
            }
        }
    }

    /**
     * Shows a non-touchable floating Guide-mode pointer badge at screen coordinates `(x, y)`.
     */
    fun showPoint(x: Float, y: Float, label: String?, durationMs: Long = 4000L) {
        runOnMain {
            hidePointLocked()
            val badge = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundColor(Color.argb(230, 32, 108, 220))
                setPadding(20, 10, 20, 10)
            }
            val textView = TextView(service).apply {
                text = if (label.isNullOrBlank()) "● Here" else "● $label"
                textSize = 13f
                setTextColor(Color.WHITE)
            }
            badge.addView(textView)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                this.x = x.toInt().coerceAtLeast(0)
                this.y = y.toInt().coerceAtLeast(0)
            }

            if (runCatching { wm.addView(badge, params) }.isSuccess) {
                pointView = badge
                val hideTask = Runnable { hidePointLocked() }
                hidePointRunnable = hideTask
                mainHandler.postDelayed(hideTask, durationMs)
            }
        }
    }

    fun hidePoint() {
        runOnMain { hidePointLocked() }
    }

    fun hide() {
        runOnMain {
            dismissConfirmLocked(result = false)
            hidePointLocked()
            pillView?.let { runCatching { wm.removeView(it) } }
            pillView = null
            pillStatusView = null
        }
    }

    private fun dismissConfirmLocked(result: Boolean) {
        confirmView?.let { runCatching { wm.removeView(it) } }
        confirmView = null
        pendingConfirm?.complete(result)
        pendingConfirm = null
    }

    private fun hidePointLocked() {
        hidePointRunnable?.let { mainHandler.removeCallbacks(it) }
        hidePointRunnable = null
        pointView?.let { runCatching { wm.removeView(it) } }
        pointView = null
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
