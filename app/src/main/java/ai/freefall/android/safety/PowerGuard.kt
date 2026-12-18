package ai.freefall.android.safety

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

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

    @Volatile
    private var batteryReceiverRegistered = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (context == null || intent == null) return
            when (intent.action) {
                Intent.ACTION_BATTERY_CHANGED -> {
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                    val pct = computeBatteryPct(level, scale)
                    if (pct != null) {
                        _snapshot.value = _snapshot.value.copy(batteryPct = pct)
                    }
                }
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    if (pm != null) {
                        _snapshot.value = _snapshot.value.copy(powerSave = pm.isPowerSaveMode)
                    }
                }
            }
        }
    }

    fun setPowerMode(mode: PowerMode) {
        _snapshot.value = _snapshot.value.copy(mode = mode)
    }

    fun attach(context: Context) {
        val appCtx = context.applicationContext
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        refreshBattery(appCtx, pm)
        if (!batteryReceiverRegistered) {
            runCatching {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_BATTERY_CHANGED)
                    addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appCtx.registerReceiver(batteryReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    appCtx.registerReceiver(batteryReceiver, filter)
                }
                batteryReceiverRegistered = true
            }
        }
        if (!thermalListenerRegistered && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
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
        val sticky = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val stickyPct = sticky?.let {
            computeBatteryPct(
                it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
                it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            )
        }
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val propPct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
        val pct = stickyPct ?: propPct ?: _snapshot.value.batteryPct
        val powerSave = pm.isPowerSaveMode
        _snapshot.value = _snapshot.value.copy(batteryPct = pct, powerSave = powerSave)
    }

    fun currentTuning(): CaptureTuning =
        effectiveConfig(_snapshot.value, taskActive = taskActive.get())

    companion object {
        fun computeBatteryPct(level: Int, scale: Int): Int? {
            if (level < 0 || scale <= 0) return null
            return ((level * 100.0) / scale).roundToInt().coerceIn(0, 100)
        }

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
