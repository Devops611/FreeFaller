package ai.freefall.android.capture

/**
 * 256 x 160 luma sample grid change detector (`FrameGate.swift`).
 * Emits a changed bounding rect `[x, y, w, h]` when any sampled cell shifts by > `threshold`.
 */
class FrameGate(
    private val threshold: Int = 6
) {
    private var last: ByteArray? = null

    fun feed(grid: ByteArray, width: Int, height: Int): IntArray? {
        val prev = last
        if (prev == null || prev.size != grid.size) {
            last = grid.copyOf()
            return intArrayOf(0, 0, width, height)
        }
        var minC = Int.MAX_VALUE
        var minR = Int.MAX_VALUE
        var maxC = -1
        var maxR = -1
        for (i in grid.indices) {
            val diff = kotlin.math.abs((grid[i].toInt() and 0xFF) - (prev[i].toInt() and 0xFF))
            if (diff > threshold) {
                val r = i / COLS
                val c = i % COLS
                if (c < minC) minC = c
                if (c > maxC) maxC = c
                if (r < minR) minR = r
                if (r > maxR) maxR = r
            }
        }
        if (maxC < 0) return null
        last = grid.copyOf()
        val cw = width.toDouble() / COLS
        val rh = height.toDouble() / ROWS
        val x = (minC * cw).toInt()
        val y = (minR * rh).toInt()
        return intArrayOf(
            x,
            y,
            ((maxC + 1) * cw).toInt() - x,
            ((maxR + 1) * rh).toInt() - y
        )
    }

    fun reset() {
        last = null
    }

    companion object {
        const val COLS = 256
        const val ROWS = 160

        fun sampleRgba(rgba: ByteArray, width: Int, height: Int, rowStride: Int): ByteArray {
            val out = ByteArray(COLS * ROWS)
            val xs = IntArray(COLS) { c -> minOf(width - 1, (c * width + width / 2) / COLS) * 4 }
            for (r in 0 until ROWS) {
                val rowOff = minOf(height - 1, (r * height + height / 2) / ROWS) * rowStride
                for (c in 0 until COLS) {
                    val o = rowOff + xs[c]
                    val red = rgba[o].toInt() and 0xFF
                    val green = rgba[o + 1].toInt() and 0xFF
                    val blue = rgba[o + 2].toInt() and 0xFF
                    out[r * COLS + c] = ((blue * 29 + green * 150 + red * 77) shr 8).toByte()
                }
            }
            return out
        }
    }
}
