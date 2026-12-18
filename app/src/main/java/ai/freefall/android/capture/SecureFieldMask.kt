package ai.freefall.android.capture

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import ai.freefall.android.control.FreefallAccessibilityService
import ai.freefall.android.control.Mapping
import ai.freefall.android.safety.SensitiveApps

/**
 * Fail-closed password field redactor (`SecureFieldMask.swift`).
 * Holds the frame if Accessibility is unavailable, otherwise blacks out any
 * `isPassword` node bounds before JPEG encoding.
 */
object SecureFieldMask {
    sealed interface Verdict {
        data class Mask(val rectsInFrame: List<Rect>) : Verdict
        data class Hold(val reason: String) : Verdict
    }

    fun check(mapping: Mapping): Verdict {
        val ax = FreefallAccessibilityService.instance
            ?: return Verdict.Hold("AccessibilityService is not connected")

        val roots = linkedSetOf<AccessibilityNodeInfo>()
        ax.rootInActiveWindow?.let(roots::add)
        runCatching {
            ax.windows?.forEach { win ->
                win.root?.let(roots::add)
            }
        }

        val passwordRects = mutableListOf<Rect>()
        for (root in roots) {
            val pkg = root.packageName?.toString().orEmpty()
            if (SensitiveApps.isSensitivePackage(pkg)) {
                return Verdict.Hold("Sensitive app '$pkg' is active; screen capture paused for privacy")
            }
            collectPasswordRects(root, mapping, passwordRects)
        }
        return Verdict.Mask(passwordRects)
    }

    fun applyMask(bitmap: Bitmap, rects: List<Rect>): Bitmap {
        if (rects.isEmpty()) return bitmap
        val out = bitmap.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val paint = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }
        for (r in rects) {
            canvas.drawRect(r, paint)
        }
        return out
    }

    private fun collectPasswordRects(node: AccessibilityNodeInfo, mapping: Mapping, out: MutableList<Rect>) {
        if (node.isPassword) {
            val screenRect = Rect()
            node.getBoundsInScreen(screenRect)
            val maxX = mapping.display.widthPx - 1
            val maxY = mapping.display.heightPx - 1
            if (!screenRect.isEmpty && maxX >= 0 && maxY >= 0 &&
                screenRect.right > 0 && screenRect.bottom > 0 &&
                screenRect.left <= maxX && screenRect.top <= maxY
            ) {
                val left = screenRect.left.coerceIn(0, maxX).toDouble()
                val top = screenRect.top.coerceIn(0, maxY).toDouble()
                val right = (screenRect.right - 1).coerceIn(0, maxX).toDouble()
                val bottom = (screenRect.bottom - 1).coerceIn(0, maxY).toDouble()
                val tl = mapping.toShot(left, top)
                val br = mapping.toShot(right, bottom)
                if (tl != null && br != null) {
                    out.add(
                        Rect(
                            (tl.first - 2).coerceAtLeast(0),
                            (tl.second - 2).coerceAtLeast(0),
                            (br.first + 3).coerceAtMost(mapping.shotW),
                            (br.second + 3).coerceAtMost(mapping.shotH)
                        )
                    )
                }
            }
        }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collectPasswordRects(it, mapping, out) }
        }
    }
}
