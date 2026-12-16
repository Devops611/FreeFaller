package ai.freefall.android.control

import kotlin.math.roundToInt

/**
 * Screenshot pixels <-> Android physical screen coordinates.
 * Mirrors `Mapping.swift` and `src/freefall/act/mapping.py`.
 */
data class DisplayGeometry(
    val widthPx: Int,
    val heightPx: Int,
    val density: Float = 1f
)

data class Mapping(
    val shotW: Int,
    val shotH: Int,
    val display: DisplayGeometry
) {
    fun toGlobal(x: Double, y: Double): Pair<Float, Float> {
        val cx = x.coerceIn(0.0, (shotW - 1).coerceAtLeast(0).toDouble())
        val cy = y.coerceIn(0.0, (shotH - 1).coerceAtLeast(0).toDouble())
        val gx = (cx + 0.5) * display.widthPx / shotW.coerceAtLeast(1)
        val gy = (cy + 0.5) * display.heightPx / shotH.coerceAtLeast(1)
        return gx.toFloat() to gy.toFloat()
    }

    fun toShot(gx: Double, gy: Double): Pair<Int, Int>? {
        if (gx < 0 || gx >= display.widthPx || gy < 0 || gy >= display.heightPx) return null
        val sx = (gx * shotW / display.widthPx.coerceAtLeast(1)).toInt()
        val sy = (gy * shotH / display.heightPx.coerceAtLeast(1)).toInt()
        return sx to sy
    }

    companion object {
        fun frameSize(widthPx: Int, heightPx: Int, maxEdge: Int = 1280): Pair<Int, Int> {
            val longEdge = maxOf(widthPx, heightPx)
            if (longEdge <= maxEdge || longEdge <= 0) return widthPx to heightPx
            val k = maxEdge.toDouble() / longEdge
            return maxOf(1, (widthPx * k).roundToInt()) to maxOf(1, (heightPx * k).roundToInt())
        }
    }
}
