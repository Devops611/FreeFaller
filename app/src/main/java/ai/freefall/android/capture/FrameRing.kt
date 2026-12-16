package ai.freefall.android.capture

import ai.freefall.android.control.DisplayGeometry
import kotlinx.coroutines.CompletableDeferred
import java.util.ArrayDeque

data class ScreenFrame(
    val seq: Long,
    val jpeg: ByteArray,
    val width: Int,
    val height: Int,
    val timestampS: Double,
    val display: DisplayGeometry,
    val changed: Boolean,
    val changedRect: IntArray? = null
)

/**
 * Thread-safe bounded ring buffer of timestamped frames (`src/freefall/capture/ring.py`).
 */
class FrameRing(private val capacity: Int = 8) {
    private val frames = ArrayDeque<ScreenFrame>(capacity)
    private val lock = Any()
    private val waiters = mutableListOf<CompletableDeferred<Unit>>()
    var changes: Long = 0
        private set

    fun push(frame: ScreenFrame) {
        val toWake: List<CompletableDeferred<Unit>>
        synchronized(lock) {
            if (frames.size >= capacity) frames.removeFirst()
            frames.addLast(frame)
            if (frame.changed) changes++
            toWake = waiters.toList()
            waiters.clear()
        }
        toWake.forEach { it.complete(Unit) }
    }

    fun newest(): ScreenFrame? = synchronized(lock) { frames.lastOrNull() }

    fun latest(n: Int = 1): List<ScreenFrame> = synchronized(lock) {
        frames.toList().takeLast(n.coerceAtLeast(0))
    }

    suspend fun waitFirst(timeoutMs: Long = 5000): ScreenFrame? {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            var deferred: CompletableDeferred<Unit>? = null
            synchronized(lock) {
                frames.lastOrNull()?.let { return it }
                if (System.nanoTime() >= deadline) return null
                deferred = CompletableDeferred<Unit>().also { waiters.add(it) }
            }
            kotlinx.coroutines.withTimeoutOrNull((deadline - System.nanoTime()) / 1_000_000L) {
                deferred?.await()
            } ?: return newest()
        }
    }
}
