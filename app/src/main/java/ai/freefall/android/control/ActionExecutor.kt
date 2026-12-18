package ai.freefall.android.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Path
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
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
                if (snap.node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                    ExecResult(true, "ax-press")
                } else {
                    dispatchTap(snap.bounds.centerX().toFloat(), snap.bounds.centerY().toFloat())
                }
            }
            is Command.ElLongPress -> execElement(cmd.id, table) { snap ->
                if (snap.node?.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) == true) {
                    ExecResult(true, "ax-long-press")
                } else {
                    dispatchLongPress(snap.bounds.centerX().toFloat(), snap.bounds.centerY().toFloat())
                }
            }
            is Command.ElScroll -> execElement(cmd.id, table) { snap ->
                val action = if (cmd.forward) {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                if (snap.node?.performAction(action) == true) {
                    ExecResult(true, if (cmd.forward) "ax-scroll-fwd" else "ax-scroll-back")
                } else {
                    val cx = snap.bounds.centerX().toFloat()
                    val cy = snap.bounds.centerY().toFloat()
                    val delta = (snap.bounds.height() * 0.35f).coerceAtLeast(120f)
                    val y2 = if (cmd.forward) (cy - delta).coerceAtLeast(0f) else cy + delta
                    dispatchSwipe(cx, cy, cx, y2, durationMs = 260L)
                }
            }
            is Command.ElFocus -> execElement(cmd.id, table) { snap ->
                val ok = snap.node?.performAction(AccessibilityNodeInfo.ACTION_FOCUS) == true
                ExecResult(ok, "ax-focus", if (ok) null else "ax_focus_failed")
            }
            is Command.ElType -> execElement(cmd.id, table) { snap ->
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, cmd.text)
                }
                val ok = snap.node?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) == true
                ExecResult(ok, "ax-value", if (ok) null else "ax_set_text_failed")
            }
            is Command.Click -> {
                val m = mapping ?: return ExecResult(false, "none", "no_frame_mapping")
                val (gx, gy) = m.toGlobal(cmd.x.toDouble(), cmd.y.toDouble())
                dispatchTap(gx, gy)
            }
            is Command.LongClick -> {
                val m = mapping ?: return ExecResult(false, "none", "no_frame_mapping")
                val (gx, gy) = m.toGlobal(cmd.x.toDouble(), cmd.y.toDouble())
                dispatchLongPress(gx, gy)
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
                    "notifications" -> ExecResult(service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS), "ax-global")
                    "quick_settings" -> ExecResult(service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS), "ax-global")
                    else -> ExecResult(false, "none", "unsupported key chord on Android without custom IME")
                }
            }
            is Command.Media -> execMedia(cmd.action)
            is Command.CopyText -> execCopy(cmd.text)
            is Command.ElPaste -> execElement(cmd.id, table) { snap ->
                snap.node?.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                val ok = snap.node?.performAction(AccessibilityNodeInfo.ACTION_PASTE) == true
                ExecResult(ok, "ax-paste", if (ok) null else "ax_paste_failed")
            }
            is Command.Say, is Command.Done, is Command.Wait, is Command.Point -> ExecResult(true, "noop")
            is Command.Open -> execOpen(cmd.target)
            is Command.OpenUri -> execOpenUri(cmd.uri)
            is Command.OpenSettings -> execOpenSettings(cmd.section)
            is Command.Type -> execTypeFocused(cmd.text)
        }
    }

    private fun execMedia(action: String): ExecResult {
        val keyCode = when (action.lowercase()) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "prev", "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> return ExecResult(false, "media", "unsupported_media_action: $action")
        }
        val am = service.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return ExecResult(false, "media", "audio_manager_unavailable")
        return runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            ExecResult(true, "media-$action")
        }.getOrElse { e ->
            ExecResult(false, "media", e.message ?: "media_dispatch_failed")
        }
    }

    private fun execCopy(text: String): ExecResult {
        val cm = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return ExecResult(false, "clipboard", "clipboard_unavailable")
        return runCatching {
            cm.setPrimaryClip(ClipData.newPlainText("MobOperator", text))
            ExecResult(true, "clipboard-copy")
        }.getOrElse { e ->
            ExecResult(false, "clipboard", e.message ?: "clipboard_copy_failed")
        }
    }

    private fun execOpen(rawTarget: String): ExecResult {
        val target = rawTarget.trim()
        if (target.isEmpty()) {
            return ExecResult(false, "open", "empty_target")
        }
        val pm = service.packageManager
        val directIntent = pm.getLaunchIntentForPackage(target)
        val launchIntent = if (directIntent != null) {
            directIntent
        } else {
            val activities = queryLauncherActivitiesCompat(pm)
            val launchableCandidates = activities.mapNotNull { ri ->
                val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                val label = ri.loadLabel(pm).toString().trim()
                pkg to label
            }
            val resolvedPkg = resolveLaunchablePackage(target, launchableCandidates)
                ?: return ExecResult(false, "open", "app_not_found: $target")
            pm.getLaunchIntentForPackage(resolvedPkg)
                ?: return ExecResult(false, "open", "no_launch_intent: $resolvedPkg")
        }

        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            service.startActivity(launchIntent)
            ExecResult(true, "open")
        }.getOrElse { e ->
            ExecResult(false, "open", e.message ?: "launch_failed")
        }
    }

    private fun execOpenUri(rawUri: String): ExecResult {
        val uriText = rawUri.trim()
        if (uriText.isEmpty()) return ExecResult(false, "open-uri", "empty_uri")
        val uri = runCatching { Uri.parse(uriText) }.getOrNull()
            ?: return ExecResult(false, "open-uri", "invalid_uri")
        if (uri.scheme.isNullOrBlank()) {
            return ExecResult(false, "open-uri", "missing_uri_scheme")
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            service.startActivity(intent)
            ExecResult(true, "open-uri")
        }.getOrElse { e ->
            ExecResult(false, "open-uri", e.message ?: "open_uri_failed")
        }
    }

    private fun execOpenSettings(section: String): ExecResult {
        val action = resolveSettingsAction(section)
        val intent = if (action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
            Intent(action, Uri.fromParts("package", service.packageName, null))
        } else {
            Intent(action)
        }.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            service.startActivity(intent)
            ExecResult(true, "open-settings")
        }.getOrElse { e ->
            ExecResult(false, "open-settings", e.message ?: "open_settings_failed")
        }
    }

    @Suppress("DEPRECATION")
    private fun queryLauncherActivitiesCompat(pm: PackageManager): List<ResolveInfo> {
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            pm.queryIntentActivities(launcherIntent, 0)
        }
    }

    private fun execTypeFocused(text: String): ExecResult {
        val root = service.rootInActiveWindow
            ?: return ExecResult(false, "ax-type", "no_active_window")
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return ExecResult(false, "ax-type", "no_focused_input")
        if (!focused.isEditable) {
            return ExecResult(false, "ax-type", "focused_node_not_editable")
        }
        if (!focused.isEnabled) {
            return ExecResult(false, "ax-type", "focused_node_disabled")
        }
        if (focused.isPassword) {
            return ExecResult(false, "ax-type", "refused: focused field is a password field")
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        return ExecResult(ok, "ax-type", if (ok) null else "ax_set_text_failed")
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

    private suspend fun dispatchLongPress(x: Float, y: Float): ExecResult {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 620L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), "gesture-long-press")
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

    companion object {
        /**
         * Resolves a target app name or package name against `(packageName, label)` pairs.
         * Priority: exact package name -> exact label (case-insensitive) -> partial label/package.
         */
        fun resolveLaunchablePackage(
            target: String,
            candidates: List<Pair<String, String>>
        ): String? {
            val q = target.trim()
            if (q.isEmpty()) return null
            candidates.firstOrNull { (pkg, _) -> pkg.equals(q, ignoreCase = true) }
                ?.let { return it.first }
            candidates.firstOrNull { (_, label) -> label.equals(q, ignoreCase = true) }
                ?.let { return it.first }
            candidates.firstOrNull { (_, label) -> label.contains(q, ignoreCase = true) }
                ?.let { return it.first }
            candidates.firstOrNull { (pkg, _) -> pkg.contains(q, ignoreCase = true) }
                ?.let { return it.first }
            return null
        }

        fun resolveSettingsAction(section: String): String = when (section.trim().lowercase()) {
            "wifi", "wi-fi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth", "bt" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "accessibility", "ax" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "battery", "power" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "display", "screen" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound", "audio", "volume" -> Settings.ACTION_SOUND_SETTINGS
            "location", "gps" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "security", "privacy" -> Settings.ACTION_SECURITY_SETTINGS
            "apps", "applications" -> Settings.ACTION_APPLICATION_SETTINGS
            "app_details", "self" -> Settings.ACTION_APPLICATION_DETAILS_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
    }
}
