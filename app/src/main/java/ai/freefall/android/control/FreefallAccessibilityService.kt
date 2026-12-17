package ai.freefall.android.control

import android.accessibilityservice.AccessibilityService
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import ai.freefall.android.FreefallApp
import ai.freefall.android.overlay.OverlayController

/**
 * Owns `#N` element reads, `dispatchGesture`, Volume-Down kill switch, and the
 * `TYPE_ACCESSIBILITY_OVERLAY` floating pill.
 */
class FreefallAccessibilityService : AccessibilityService() {
    var overlay: OverlayController? = null
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val app = application as FreefallApp
        overlay = OverlayController(this, app.killSwitch)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // ElementTable can be refreshed on demand or throttled here.
    }

    override fun onInterrupt() {}

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val app = application as FreefallApp
            app.killSwitch.onVolumeDown(event.eventTime)
        }
        return super.onKeyEvent(event)
    }

    override fun onDestroy() {
        overlay?.hide()
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun currentElementTable(): ElementTable {
        val roots = linkedSetOf<android.view.accessibility.AccessibilityNodeInfo>()
        rootInActiveWindow?.let(roots::add)
        runCatching {
            windows?.forEach { w ->
                if (w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION ||
                    w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM
                ) {
                    w.root?.let(roots::add)
                }
            }
        }
        return ElementTable.buildFromRoots(roots.toList())
    }

    companion object {
        @Volatile
        var instance: FreefallAccessibilityService? = null
            private set
    }
}
