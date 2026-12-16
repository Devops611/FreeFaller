package ai.freefall.android.overlay

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import ai.freefall.android.safety.KillSwitch

/**
 * Floating `TYPE_ACCESSIBILITY_OVERLAY` Stop/Status pill.
 */
class OverlayController(
    private val service: AccessibilityService,
    private val killSwitch: KillSwitch
) {
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var pillView: LinearLayout? = null

    fun show() {
        if (pillView != null) return
        val container = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.argb(215, 24, 24, 28))
            setPadding(24, 12, 24, 12)
        }
        val stopBtn = Button(service).apply {
            text = "STOP Freefall"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(200, 40, 40))
            setOnClickListener { killSwitch.trigger("Overlay Stop button") }
        }
        container.addView(stopBtn)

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
        wm.addView(container, params)
        pillView = container
    }

    fun hide() {
        pillView?.let { runCatching { wm.removeView(it) } }
        pillView = null
    }
}
