package ai.freefall.android.brain

/**
 * Deterministic pre-LLM instant commands (`src/freefall/instant.py`).
 * Returns command lines that still run through SafetyGate.
 */
object InstantCommands {
    private val OPEN_RX = Regex("""^(?:open|launch)\s+([\w .'-]{1,60})$""", RegexOption.IGNORE_CASE)
    private val SCROLL_RX = Regex("""^scroll\s+(up|down)(?:\s+(\d{1,2}))?$""", RegexOption.IGNORE_CASE)

    fun match(utterance: String, frameWidth: Int, frameHeight: Int): List<String>? {
        val clean = utterance.trim().removeSuffix(".").removeSuffix("!")
        if (clean.isEmpty()) return null

        return when (clean.lowercase()) {
            "go back", "back" -> listOf("press back")
            "go home", "home" -> listOf("press home")
            "recents", "recent apps" -> listOf("press recents")
            else -> {
                OPEN_RX.matchEntire(clean)?.let { m ->
                    val name = m.groupValues[1].trim()
                    return listOf("open \"$name\"")
                }
                SCROLL_RX.matchEntire(clean)?.let { m ->
                    val dir = m.groupValues[1].lowercase()
                    val notches = (m.groupValues[2].toIntOrNull() ?: 3).coerceIn(1, 20)
                    val dy = if (dir == "down") -notches * 120 else notches * 120
                    return listOf("scroll ${frameWidth / 2} ${frameHeight / 2} 0 $dy")
                }
                null
            }
        }
    }
}
