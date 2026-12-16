package ai.freefall.android.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import ai.freefall.android.brain.Command
import ai.freefall.android.brain.ExecutionMode
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

data class ExecResult(
    val ok: Boolean,
    val via: String,
    val error: String? = null
)

/**
 * Executes Freefall commands on Android (`Executor.swift`):
 * - `#N` element commands via `AccessibilityNodeInfo.performAction` (with `stale_target` check)
 * - Pixel commands via `AccessibilityService.dispatchGesture`
 */
class ActionExecutor(
    private val service: FreefallAccessibilityService,
    private val mode: ExecutionMode
) {
    suspend fun execute(cmd: Command, table: ElementTable?, mapping: Mapping?): ExecResult {
        if (mode == ExecutionMode.GUIDE && !cmd.isGuideSafe) {
            return ExecResult(false, "none", "guide_mode: Guide never acts")
        }
        if (mode == ExecutionMode.DRY_RUN) {
            return ExecResult(true, "dry-run")
        }

        return when (cmd) {
            is Command.ElPress -> execElement(cmd.id, table) { snap ->
                if (snap.node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    ExecResult(true, "ax-press")
                } else {
                    dispatchTap(snap.bounds.centerX().toFloat(), snap.bounds.centerY().toFloat())
                }
            }
            is Command.ElFocus -> execElement(cmd.id, table) { snap ->
                val ok = snap.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                ExecResult(ok, "ax-focus", if (ok) null else "ax_focus_failed")
            }
            is Command.ElType -> execElement(cmd.id, table) { snap ->
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, cmd.text)
                }
                val ok = snap.node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                ExecResult(ok, "ax-value", if (ok) null else "ax_set_text_failed")
            }
            is Command.Click -> {
                val m = mapping ?: return ExecResult(false, "none", "no_frame_mapping")
                val (gx, gy) = m.toGlobal(cmd.x.toDouble(), cmd.y.toDouble())
                dispatchTap(gx, gy)
            }
            is Command.Drag -> {
                val m = mapping ?: return ExecResult(false, "none", "no_frame_mapping")
                val (x1, y1) = m.toGlobal(cmd.x1.toDouble(), cmd.y1.toDouble())
                val (x2, y2) = m.toGlobal(cmd.x2.toDouble(), cmd.y2.toDouble())
                dispatchSwipe(x1, y1, x2, y2, durationMs = 280L)
            }
            is Command.Scroll -> {
                val m = mapping ?: return ExecResult(false, "none", "no_frame_mapping")
                val (x1, y1) = m.toGlobal(cmd.x.toDouble(), cmd.y.toDouble())
                val (_, dy) = m.toGlobal((cmd.x + cmd.dx).toDouble(), (cmd.y + cmd.dy).toDouble())
                dispatchSwipe(x1, y1, x1, dy, durationMs = 240L)
            }
            is Command.Press -> {
                when (cmd.keys.singleOrNull()) {
                    "back" -> ExecResult(service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK), "ax-global")
                    "home" -> ExecResult(service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME), "ax-global")
                    "recents" -> ExecResult(service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS), "ax-global")
                    else -> ExecResult(false, "none", "unsupported key chord on Android without custom IME")
                }
            }
            is Command.Say, is Command.Done, is Command.Wait, is Command.Point -> ExecResult(true, "noop")
            is Command.Open, is Command.Type -> ExecResult(false, "none", "wire to PackageManager / focused node")
        }
    }

    private suspend fun execElement(
        id: Int,
        table: ElementTable?,
        block: suspend (ElementSnapshot) -> ExecResult
    ): ExecResult {
        val snap = table?.get(id) ?: return ExecResult(false, "none", "element #$id not in table")
        if (ElementTable.isStale(snap)) return ExecResult(false, "none", "stale_target")
        if (!snap.enabled) return ExecResult(false, "none", "element_disabled")
        return block(snap)
    }

    private suspend fun dispatchTap(x: Float, y: Float): ExecResult {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 40L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), "gesture-tap")
    }

    private suspend fun dispatchSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): ExecResult {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), "gesture-swipe")
    }

    private suspend fun dispatchGesture(gesture: GestureDescription, via: String): ExecResult =
        suspendCancellableCoroutine { cont ->
            val ok = service.dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(ExecResult(true, via))
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(ExecResult(false, via, "gesture_cancelled"))
                    }
                },
                null
            )
            if (!ok && cont.isActive) {
                cont.resume(ExecResult(false, via, "dispatchGesture_rejected"))
            }
        }
}
