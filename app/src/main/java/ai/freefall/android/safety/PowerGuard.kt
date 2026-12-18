package ai.freefall.android.safety

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

enum class PowerMode(val label: String) {
    ECO("Eco (Cool)"),
    BALANCED("Balanced"),
    FAST("Fast")
}

enum class ThermalState(val label: String) {
    NORMAL("Cool"),
    WARM("Warm"),
    HOT("Hot (Paused)")
}

data class CaptureTuning(
    val captureIntervalMs: Long,
    val maxEdge: Int,
    val jpegQuality: Int,
    val pausedForHeat: Boolean = false
)

data class PowerSnapshot(
    val mode: PowerMode = PowerMode.BALANCED,
    val thermal: ThermalState = ThermalState.NORMAL,
    val batteryPct: Int = 100,
    val powerSave: Boolean = false
)

/**
 * Monitors device thermal status and battery state to prevent overheating and
 * excessive battery drain during visual automation.
 */
class PowerGuard {
    private val _snapshot = MutableStateFlow(PowerSnapshot())
    val snapshot: StateFlow<PowerSnapshot> = _snapshot.asStateFlow()

    val taskActive = AtomicBoolean(false)

    @Volatile
    private var thermalListenerRegistered = false

    fun setPowerMode(mode: PowerMode) {
        _snapshot.value = _snapshot.value.copy(mode = mode)
    }

    fun attach(context: Context) {
        if (thermalListenerRegistered) return
        val appCtx = context.applicationContext
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        refreshBattery(appCtx, pm)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                pm.addThermalStatusListener(appCtx.mainExecutor) { status ->
                    val state = when {
                        status >= PowerManager.THERMAL_STATUS_SEVERE -> ThermalState.HOT
                        status >= PowerManager.THERMAL_STATUS_LIGHT -> ThermalState.WARM
                        else -> ThermalState.NORMAL
                    }
                    _snapshot.value = _snapshot.value.copy(thermal = state)
                }
                thermalListenerRegistered = true
            }
        }
    }

    fun refresh(context: Context) {
        val appCtx = context.applicationContext
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        refreshBattery(appCtx, pm)
    }

    private fun refreshBattery(context: Context, pm: PowerManager) {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } ?: 100
        val powerSave = pm.isPowerSaveMode
        _snapshot.value = _snapshot.value.copy(batteryPct = pct, powerSave = powerSave)
    }

    fun currentTuning(): CaptureTuning =
        effectiveConfig(_snapshot.value, taskActive = taskActive.get())

    companion object {
        fun effectiveConfig(snap: PowerSnapshot, taskActive: Boolean): CaptureTuning {
            if (snap.thermal == ThermalState.HOT) {
                return CaptureTuning(captureIntervalMs = 3000L, maxEdge = 720, jpegQuality = 45, pausedForHeat = true)
            }
            val forceEco = snap.thermal == ThermalState.WARM || snap.powerSave || snap.batteryPct <= 15
            val mode = if (forceEco) PowerMode.ECO else snap.mode

            return when (mode) {
                PowerMode.ECO -> CaptureTuning(
                    captureIntervalMs = if (taskActive) 850L else 2500L,
                    maxEdge = 768,
                    jpegQuality = 50
                )
                PowerMode.BALANCED -> CaptureTuning(
                    captureIntervalMs = if (taskActive) 500L else 2000L,
                    maxEdge = 960,
                    jpegQuality = 58
                )
                PowerMode.FAST -> CaptureTuning(
                    captureIntervalMs = if (taskActive) 330L else 1500L,
                    maxEdge = 1024,
                    jpegQuality = 65
                )
            }
        }
    }
}
