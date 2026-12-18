package ai.freefall.android.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import kotlin.math.cos
import kotlin.math.sin

/**
 * Close-up animated eye for the floating MobOperator HUD pill.
 * Smoothly scans left/right as if reading the screen and blinks naturally.
 */
class AnimatedEyeView(context: Context) : View(context) {
    enum class EyeState { WATCHING, ACTING }

    private var state: EyeState = EyeState.WATCHING
    private var openness: Float = 1f
    private var gazePhase: Float = 0f
    private var pulsePhase: Float = 0f

    private val handler = Handler(Looper.getMainLooper())
    private var blinkAnimator: ValueAnimator? = null
    private var gazeAnimator: ValueAnimator? = null
    private var pulseAnimator: ValueAnimator? = null
    private var blinkCount = 0

    private val scleraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(14, 23, 41)
    }
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.2f
        color = Color.rgb(0, 229, 255)
    }
    private val irisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val pupilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(5, 10, 18)
    }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(235, 255, 255, 255)
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
        color = Color.rgb(16, 185, 129)
    }

    private val gazeFrameIntervalMs = 55L
    private var lastGazeUpdateMs = 0L
    private var lastPulseUpdateMs = 0L

    private val eyePath = Path()

    private val blinkRunnable = object : Runnable {
        override fun run() {
            triggerBlink()
            val nextDelay = if (blinkCount % 4 == 0) 2400L else 3300L
            handler.postDelayed(this, nextDelay)
        }
    }

    fun setState(newState: EyeState) {
        if (state == newState) return
        state = newState
        outlinePaint.color = if (newState == EyeState.ACTING) {
            Color.rgb(16, 185, 129)
        } else {
            Color.rgb(0, 229, 255)
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startAnimations()
    }

    override fun onDetachedFromWindow() {
        stopAnimations()
        super.onDetachedFromWindow()
    }

    private fun startAnimations() {
        if (gazeAnimator == null) {
            gazeAnimator = ValueAnimator.ofFloat(0f, (Math.PI * 2).toFloat()).apply {
                duration = 5200L
                repeatCount = ValueAnimator.INFINITE
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener {
                    val now = System.currentTimeMillis()
                    if (now - lastGazeUpdateMs >= gazeFrameIntervalMs) {
                        lastGazeUpdateMs = now
                        gazePhase = it.animatedValue as Float
                        invalidate()
                    }
                }
                start()
            }
        }
        if (pulseAnimator == null) {
            pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1600L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener {
                    val now = System.currentTimeMillis()
                    if (now - lastPulseUpdateMs >= gazeFrameIntervalMs) {
                        lastPulseUpdateMs = now
                        pulsePhase = it.animatedValue as Float
                        invalidate()
                    }
                }
                start()
            }
        }
        handler.removeCallbacks(blinkRunnable)
        handler.postDelayed(blinkRunnable, 1400L)
    }

    private fun stopAnimations() {
        handler.removeCallbacks(blinkRunnable)
        blinkAnimator?.cancel()
        blinkAnimator = null
        gazeAnimator?.cancel()
        gazeAnimator = null
        pulseAnimator?.cancel()
        pulseAnimator = null
    }

    private fun triggerBlink() {
        blinkCount++
        blinkAnimator?.cancel()
        blinkAnimator = ValueAnimator.ofFloat(1f, 0.04f, 1f).apply {
            duration = 190L
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                openness = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w / 2f
        val cy = h / 2f
        val padX = 4f
        val halfW = (w - padX * 2f) / 2f
        val maxLift = (h * 0.44f) * openness.coerceIn(0.04f, 1f)

        eyePath.reset()
        eyePath.moveTo(cx - halfW, cy)
        eyePath.quadTo(cx, cy - maxLift * 1.9f, cx + halfW, cy)
        eyePath.quadTo(cx, cy + maxLift * 1.9f, cx - halfW, cy)
        eyePath.close()

        canvas.drawPath(eyePath, scleraPaint)

        canvas.save()
        canvas.clipPath(eyePath)

        val scanSpeed = if (state == EyeState.ACTING) 1.35f else 1f
        val gx = cx + sin(gazePhase * scanSpeed) * (halfW * 0.28f)
        val gy = cy + cos(gazePhase * 2f) * (h * 0.07f)
        val irisR = (h * 0.31f) * (0.95f + pulsePhase * 0.08f)

        irisPaint.shader = RadialGradient(
            gx,
            gy,
            irisR.coerceAtLeast(1f),
            intArrayOf(Color.rgb(16, 185, 129), Color.rgb(0, 229, 255), Color.rgb(10, 90, 120)),
            floatArrayOf(0.25f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(gx, gy, irisR, irisPaint)

        ringPaint.alpha = (130 + (pulsePhase * 110).toInt()).coerceIn(0, 255)
        canvas.drawCircle(gx, gy, irisR * 0.92f, ringPaint)

        val pupilR = irisR * (if (state == EyeState.ACTING) 0.42f else 0.48f)
        canvas.drawCircle(gx, gy, pupilR, pupilPaint)

        // Specular catchlight dot for a realistic close-up look
        canvas.drawCircle(gx - irisR * 0.28f, gy - irisR * 0.28f, irisR * 0.17f, highlightPaint)

        canvas.restore()
        canvas.drawPath(eyePath, outlinePaint)
    }
}

/**
 * Sleek human-like floating pointer cursor with an animated click ripple.
 */
class FloatingCursorView(context: Context) : View(context) {
    private var rippleProgress: Float = 0f
    private var rippleActive: Boolean = false
    private var rippleAnimator: ValueAnimator? = null

    private val arrowPath = Path()
    private val arrowFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val arrowStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.6f
        strokeJoin = Paint.Join.ROUND
        color = Color.rgb(11, 16, 32)
    }
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        color = Color.rgb(0, 229, 255)
    }

    fun playTapRipple() {
        rippleAnimator?.cancel()
        rippleActive = true
        rippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                rippleProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        rippleAnimator?.cancel()
        rippleAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val tipX = 12f
        val tipY = 12f

        if (rippleActive && rippleProgress < 1f) {
            val radius = 6f + rippleProgress * 22f
            ripplePaint.alpha = ((1f - rippleProgress) * 230).toInt().coerceIn(0, 255)
            canvas.drawCircle(tipX, tipY, radius, ripplePaint)
        }

        arrowFill.shader = LinearGradient(
            tipX,
            tipY,
            tipX + 26f,
            tipY + 34f,
            Color.rgb(0, 229, 255),
            Color.rgb(16, 185, 129),
            Shader.TileMode.CLAMP
        )

        arrowPath.reset()
        arrowPath.moveTo(tipX, tipY)
        arrowPath.lineTo(tipX, tipY + 34f)
        arrowPath.lineTo(tipX + 9f, tipY + 26f)
        arrowPath.lineTo(tipX + 16f, tipY + 38f)
        arrowPath.lineTo(tipX + 21f, tipY + 35f)
        arrowPath.lineTo(tipX + 14f, tipY + 23f)
        arrowPath.lineTo(tipX + 26f, tipY + 23f)
        arrowPath.close()

        canvas.drawPath(arrowPath, arrowFill)
        canvas.drawPath(arrowPath, arrowStroke)
    }
}
