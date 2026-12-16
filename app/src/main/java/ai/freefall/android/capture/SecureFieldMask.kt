package ai.freefall.android.capture

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import ai.freefall.android.control.FreefallAccessibilityService
import ai.freefall.android.control.Mapping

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
        val root = ax.rootInActiveWindow
            ?: return Verdict.Hold("Active window unavailable to Accessibility")

        val passwordRects = mutableListOf<Rect>()
        collectPasswordRects(root, mapping, passwordRects)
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
            val tl = mapping.toShot(screenRect.left.toDouble(), screenRect.top.toDouble())
            val br = mapping.toShot(screenRect.right.toDouble(), screenRect.bottom.toDouble())
            if (tl != null && br != null) {
                out.add(Rect(tl.first - 2, tl.second - 2, br.first + 2, br.second + 2))
            }
        }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collectPasswordRects(it, mapping, out) }
        }
    }
}
