package ai.freefall.android.brain

/**
 * Monotonic session clock and the six per-action latency clocks (in ms),
 * mirroring `src/freefall/clock.py`.
 */
class SessionClock(
    private val nanoTime: () -> Long = { System.nanoTime() }
) {
    private val t0Nano: Long = nanoTime()

    fun now(): Double = (nanoTime() - t0Nano) / 1_000_000_000.0
}

data class ActionTiming(
    val turn: Int,
    val index: Int,
    val command: String,
    var frameT: Double? = null,
    var requestT: Double? = null,
    var headersT: Double? = null,
    var lineStartT: Double? = null,
    var lineDoneT: Double? = null,
    var dispatchedT: Double? = null,
    var appResponseT: Double? = null,
    var feedbackT: Double? = null
) {
    fun clocksMs(): Map<String, Double?> {
        val headers = headersT ?: requestT
        return mapOf(
            "observation" to ms(frameT, requestT),
            "transport" to ms(requestT, headersT),
            "inference" to ms(headers, lineStartT),
            "dispatch" to ms(lineDoneT, dispatchedT),
            "app_response" to ms(dispatchedT, appResponseT),
            "feedback" to ms(appResponseT, feedbackT),
            "line" to ms(lineStartT, lineDoneT),
            "total" to ms(frameT, dispatchedT)
        )
    }

    private fun ms(a: Double?, b: Double?): Double? =
        if (a == null || b == null) null else kotlin.math.round((b - a) * 10000.0) / 10.0
}
