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

    @Volatile
    var foregroundPackage: String = ""
        private set

    @Volatile
    var foregroundClass: String = ""
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val app = application as FreefallApp
        overlay = OverlayController(this, app.killSwitch)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        val role = event.className?.toString().orEmpty()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg.isNotBlank()) {
            foregroundPackage = pkg
            if (role.isNotBlank()) foregroundClass = role.substringAfterLast('.')
        }

        val app = application as? FreefallApp ?: return
        val recorder = app.flowRecorder
        if (!recorder.isRecording) return
        val src = event.source
        val isPassword = src?.isPassword == true || event.isPassword
        val viewId = src?.viewIdResourceName.orEmpty()
        val label = (src?.text ?: src?.contentDescription ?: event.text?.firstOrNull() ?: event.contentDescription ?: "")
            .toString()
            .trim()

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED ->
                recorder.recordEvent("click", pkg, role, label, isPassword = isPassword, viewId = viewId)
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ->
                recorder.recordEvent("type", pkg, role, label, text = event.text?.joinToString(" ").orEmpty(), isPassword = isPassword, viewId = viewId)
            AccessibilityEvent.TYPE_VIEW_SCROLLED ->
                recorder.recordEvent("scroll", pkg, role, label, isPassword = isPassword, viewId = viewId)
        }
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

    fun foregroundSummary(): String? {
        val pkg = foregroundPackage.ifBlank { rootInActiveWindow?.packageName?.toString().orEmpty() }
        if (pkg.isBlank()) return null
        val appLabel = runCatching {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString().trim()
        }.getOrNull().orEmpty()
        val cls = foregroundClass
        return buildString {
            if (appLabel.isNotBlank()) append("$appLabel ($pkg)") else append(pkg)
            if (cls.isNotBlank()) append(" / $cls")
        }
    }

    companion object {
        @Volatile
        var instance: FreefallAccessibilityService? = null
            private set
    }
}
