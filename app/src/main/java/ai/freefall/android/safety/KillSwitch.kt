package ai.freefall.android.safety

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicReference

/**
 * Emergency stop switch (`src/freefall/safety/killswitch.py`).
 * Triggered by Overlay Stop button, screen-off broadcast, or Volume-Down double-tap.
 */
class KillSwitch(private val doubleTapWindowMs: Long = 1000L) {
    private val _stopped = MutableStateFlow(false)
    val stoppedFlow: StateFlow<Boolean> = _stopped.asStateFlow()

    private val _reason = AtomicReference<String?>(null)
    val reason: String? get() = _reason.get()
    val stopped: Boolean get() = _stopped.value

    private var lastTapMs: Long? = null

    @Synchronized
    fun onVolumeDown(nowMs: Long): Boolean {
        val prev = lastTapMs
        if (prev != null && (nowMs - prev) in 0..doubleTapWindowMs) {
            lastTapMs = null
            trigger("Volume Down pressed twice")
            return true
        }
        lastTapMs = nowMs
        return false
    }

    fun trigger(why: String) {
        if (_reason.compareAndSet(null, why)) {
            _stopped.value = true
        }
    }

    @Synchronized
    fun reset() {
        lastTapMs = null
        _reason.set(null)
        _stopped.value = false
    }
}
