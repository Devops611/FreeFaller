package ai.freefall.android.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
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
import kotlin.math.sin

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
    private var pillParams: WindowManager.LayoutParams? = null
    private var eyeView: AnimatedEyeView? = null
    private var pillStatusView: TextView? = null
    private var micButton: Button? = null
    var onMicAction: (() -> Unit)? = null
    private var confirmView: LinearLayout? = null
    private var pointView: LinearLayout? = null
    private var cursorView: FloatingCursorView? = null
    private var cursorParams: WindowManager.LayoutParams? = null
    private var cursorAnimator: ValueAnimator? = null
    private var hideCursorRunnable: Runnable? = null
    private var lastCursorX: Float = 420f
    private var lastCursorY: Float = 900f
    private var pendingConfirm: CompletableDeferred<Boolean>? = null
    private var hidePointRunnable: Runnable? = null

    fun show(initialStatus: String = "") {
        runOnMain {
            if (pillView != null) {
                applyPillStatusLocked(initialStatus)
                return@runOnMain
            }
            val density = service.resources.displayMetrics.density
            val pillBg = GradientDrawable().apply {
                setColor(Color.argb(232, 18, 22, 34))
                cornerRadius = 24f * density
                setStroke((1.2f * density).toInt().coerceAtLeast(1), Color.argb(140, 0, 229, 255))
            }
            val container = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pillBg
                setPadding((12 * density).toInt(), (6 * density).toInt(), (10 * density).toInt(), (6 * density).toInt())
            }
            val eye = AnimatedEyeView(service).apply {
                layoutParams = LinearLayout.LayoutParams((44 * density).toInt(), (28 * density).toInt()).apply {
                    marginEnd = (10 * density).toInt()
                }
            }
            val statusTv = TextView(service).apply {
                setTextColor(Color.rgb(167, 243, 208))
                textSize = 12f
                setSingleLine(true)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = (135 * density).toInt()
                setPadding(0, 0, (8 * density).toInt(), 0)
            }
            val micBg = GradientDrawable().apply {
                setColor(Color.rgb(14, 116, 144))
                cornerRadius = 16f * density
            }
            val micBtn = Button(service).apply {
                text = "🎙️"
                setTextColor(Color.WHITE)
                background = micBg
                textSize = 12f
                setSingleLine(true)
                maxLines = 1
                minHeight = 0
                minimumHeight = 0
                minWidth = 0
                minimumWidth = 0
                setPadding((10 * density).toInt(), (5 * density).toInt(), (10 * density).toInt(), (5 * density).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * density).toInt() }
                setOnClickListener {
                    onMicAction?.invoke()
                }
            }
            val stopBg = GradientDrawable().apply {
                setColor(Color.rgb(210, 42, 42))
                cornerRadius = 16f * density
            }
            val stopBtn = Button(service).apply {
                text = "STOP"
                setTextColor(Color.WHITE)
                background = stopBg
                textSize = 11f
                setSingleLine(true)
                maxLines = 1
                minHeight = 0
                minimumHeight = 0
                minWidth = 0
                minimumWidth = 0
                setPadding((12 * density).toInt(), (5 * density).toInt(), (12 * density).toInt(), (5 * density).toInt())
                setOnClickListener {
                    killSwitch.trigger("Overlay Stop button")
                    hide()
                    runCatching {
                        service.stopService(Intent(service, ScreenCaptureService::class.java))
                    }
                    Toast.makeText(service, "MobOperator stopped", Toast.LENGTH_SHORT).show()
                }
            }
            container.addView(eye)
            container.addView(statusTv)
            container.addView(micBtn)
            container.addView(stopBtn)
            eyeView = eye
            pillStatusView = statusTv
            micButton = micBtn

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = (16 * density).toInt()
                y = (90 * density).toInt()
            }
            runCatching {
                wm.addView(container, params)
                pillView = container
                pillParams = params
                val touchSlop = ViewConfiguration.get(service).scaledTouchSlop
                var downRawX = 0f
                var downRawY = 0f
                var startX = 0
                var startY = 0
                var dragging = false
                val dragListener = View.OnTouchListener { _, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downRawX = ev.rawX
                            downRawY = ev.rawY
                            startX = params.x
                            startY = params.y
                            dragging = false
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = ev.rawX - downRawX
                            val dy = ev.rawY - downRawY
                            if (!dragging && (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop)) {
                                dragging = true
                            }
                            if (dragging) {
                                // Gravity.END means larger x moves left
                                params.x = (startX - dx.toInt()).coerceAtLeast(0)
                                params.y = (startY + dy.toInt()).coerceAtLeast(0)
                                runCatching { wm.updateViewLayout(container, params) }
                            }
                            true
                        }
                        else -> dragging
                    }
                }
                eye.setOnTouchListener(dragListener)
                statusTv.setOnTouchListener(dragListener)
                applyPillStatusLocked(initialStatus)
            }
        }
    }

    fun setTouchThrough(enabled: Boolean) {
        runOnMain {
            val pv = pillView ?: return@runOnMain
            val lp = pillParams ?: return@runOnMain
            pv.alpha = if (enabled) 0.25f else 1f
            lp.flags = if (enabled) {
                lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            runCatching { wm.updateViewLayout(pv, lp) }
        }
    }

    fun setMicListening(listening: Boolean) {
        runOnMain {
            val btn = micButton ?: return@runOnMain
            val density = service.resources.displayMetrics.density
            btn.text = if (listening) "🔴" else "🎙️"
            btn.background = GradientDrawable().apply {
                setColor(if (listening) Color.rgb(217, 119, 6) else Color.rgb(14, 116, 144))
                cornerRadius = 16f * density
            }
        }
    }

    fun updateStatus(status: String) {
        runOnMain {
            if (pillView == null) {
                show(status)
            } else {
                applyPillStatusLocked(status)
            }
        }
    }

    private fun applyPillStatusLocked(status: String) {
        val clean = status.trim().take(36)
        val tv = pillStatusView ?: return
        if (clean.isEmpty() || clean.equals("Watching", ignoreCase = true) || clean.equals("Ready", ignoreCase = true)) {
            tv.text = ""
            tv.visibility = View.GONE
            eyeView?.setState(AnimatedEyeView.EyeState.WATCHING)
        } else {
            tv.text = clean
            tv.visibility = View.VISIBLE
            eyeView?.setState(AnimatedEyeView.EyeState.ACTING)
        }
    }

    /**
     * Smoothly glides a visible human-like pointer cursor to `(targetX, targetY)`
     * before an action executes, then plays a tap ripple.
     */
    suspend fun animateCursorTo(
        targetX: Float,
        targetY: Float,
        clickRipple: Boolean = true,
        durationMs: Long = 260L
    ) {
        val arrived = CompletableDeferred<Unit>()
        withContext(Dispatchers.Main.immediate) {
            val density = service.resources.displayMetrics.density
            val sizePx = (48 * density).toInt()
            val tipOffset = (12f)
            val destX = (targetX - tipOffset).coerceAtLeast(0f)
            val destY = (targetY - tipOffset).coerceAtLeast(0f)

            if (cursorView == null) {
                ensureCursorViewLocked() ?: run {
                    arrived.complete(Unit)
                    return@withContext
                }
            }

            hideCursorRunnable?.let { mainHandler.removeCallbacks(it) }
            cursorAnimator?.cancel()
            val startX = lastCursorX
            val startY = lastCursorY
            val arcLift = if (kotlin.math.abs(destX - startX) + kotlin.math.abs(destY - startY) > 80f) 26f * density else 0f

            cursorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durationMs
                interpolator = DecelerateInterpolator(1.4f)
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    val curX = startX + (destX - startX) * t
                    val curY = startY + (destY - startY) * t - sin(t * Math.PI).toFloat() * arcLift
                    lastCursorX = curX
                    lastCursorY = curY
                    cursorParams?.let { lp ->
                        lp.x = curX.toInt()
                        lp.y = curY.toInt()
                        cursorView?.let { v -> runCatching { wm.updateViewLayout(v, lp) } }
                    }
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        lastCursorX = destX
                        lastCursorY = destY
                        cursorParams?.let { lp ->
                            lp.x = destX.toInt()
                            lp.y = destY.toInt()
                            cursorView?.let { v -> runCatching { wm.updateViewLayout(v, lp) } }
                        }
                        if (clickRipple) cursorView?.playTapRipple()
                        if (!arrived.isCompleted) arrived.complete(Unit)
                    }

                    override fun onAnimationCancel(animation: Animator) {
                        if (!arrived.isCompleted) arrived.complete(Unit)
                    }
                })
                start()
            }

            val hideTask = Runnable { hideCursorLocked() }
            hideCursorRunnable = hideTask
            mainHandler.postDelayed(hideTask, durationMs + 15_000L)
        }
        arrived.await()
    }

    fun showCursorIdle() {
        runOnMain {
            if (cursorView == null) {
                ensureCursorViewLocked()
            }
            hideCursorRunnable?.let { mainHandler.removeCallbacks(it) }
            val hideTask = Runnable { hideCursorLocked() }
            hideCursorRunnable = hideTask
            mainHandler.postDelayed(hideTask, 15_000L)
        }
    }

    private fun ensureCursorViewLocked(): FloatingCursorView? {
        cursorView?.let { return it }
        val density = service.resources.displayMetrics.density
        val sizePx = (48 * density).toInt()
        val tipOffset = 12f
        val dm = service.resources.displayMetrics
        if (lastCursorX <= 0f || lastCursorY <= 0f) {
            lastCursorX = (dm.widthPixels / 2f - tipOffset).coerceAtLeast(0f)
            lastCursorY = (dm.heightPixels / 2f - tipOffset).coerceAtLeast(0f)
        }
        val cv = FloatingCursorView(service)
        val lp = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = lastCursorX.toInt()
            y = lastCursorY.toInt()
        }
        return if (runCatching { wm.addView(cv, lp) }.isSuccess) {
            cursorView = cv
            cursorParams = lp
            cv
        } else null
    }

    suspend fun animateDrag(x1: Float, y1: Float, x2: Float, y2: Float) {
        animateCursorTo(x1, y1, clickRipple = false, durationMs = 180L)
        animateCursorTo(x2, y2, clickRipple = true, durationMs = 240L)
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
            hideCursorLocked()
            pillView?.let { runCatching { wm.removeView(it) } }
            pillView = null
            eyeView = null
            pillStatusView = null
        }
    }

    private fun hideCursorLocked() {
        hideCursorRunnable?.let { mainHandler.removeCallbacks(it) }
        hideCursorRunnable = null
        cursorAnimator?.cancel()
        cursorAnimator = null
        cursorView?.let { runCatching { wm.removeView(it) } }
        cursorView = null
        cursorParams = null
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
