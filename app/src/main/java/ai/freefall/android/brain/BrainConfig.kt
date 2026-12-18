package ai.freefall.android.brain

enum class ExecutionMode {
    DRY_RUN,
    BACKGROUND,
    DRIVE,
    GUIDE
}

enum class PerceptionMode {
    AUTO,
    VISION_ALWAYS,
    ACCESSIBILITY_ONLY
}

data class BrainConfig(
    val mode: ExecutionMode = ExecutionMode.BACKGROUND,
    val perceptionMode: PerceptionMode = PerceptionMode.AUTO,
    val maxTurns: Int = 25,
    val maxSeconds: Double = 180.0,
    val maxEdge: Int = 1280,
    val jpegQuality: Int = 70,
    val heartbeatSeconds: Double = 1.0,
    val earlyDoneThreshold: Double? = 0.85,
    val confirmations: Boolean = true
)
