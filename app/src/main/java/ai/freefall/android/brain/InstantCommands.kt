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
            "go back", "back", "পিছনে যাও", "ব্যাক", "पीछे जाओ", "वापस जाओ" -> listOf("press back")
            "go home", "home", "হোমে যাও", "হোম", "होम जाओ", "होम" -> listOf("press home")
            "recents", "recent apps", "রিসেন্ট", "रीसेंट" -> listOf("press recents")
            "notifications", "open notifications", "show notifications", "নোটিফিকেশন", "নটিফিকেশন খোলো", "नोटिफिकेशन" ->
                listOf("press notifications")
            "quick settings", "open quick settings", "কুইক সেটিংস", "क्विक सेटिंग्स" ->
                listOf("press quick_settings")
            "open wifi", "wifi settings", "open wi-fi", "ওয়াইফাই", "ওয়াইফাই সেটিংস", "वाईफाई" ->
                listOf("open_settings wifi")
            "open bluetooth", "bluetooth settings", "ব্লুটুথ", "ব্লুটুথ সেটিংস", "ब्लूटूथ" ->
                listOf("open_settings bluetooth")
            "play music", "pause music", "play pause", "গান চালাও", "গান থামাও", "गाना चलाओ" ->
                listOf("media toggle")
            "next song", "next track", "পরের গান", "अगला गाना" ->
                listOf("media next")
            "previous song", "prev track", "আগের গান", "पिछला गाना" ->
                listOf("media prev")
            "নিচে স্ক্রল", "নিচে যাও", "नीचे स्क्रॉल", "नीचे जाओ" ->
                listOf("scroll ${frameWidth / 2} ${frameHeight / 2} 0 -360")
            "উপরে স্ক্রল", "উপরে যাও", "ऊपर स्क्रॉल", "ऊपर जाओ" ->
                listOf("scroll ${frameWidth / 2} ${frameHeight / 2} 0 360")
            "সেটিংস খোলো", "সেটিংস ওপেন করো", "सेटिंग्स खोलो" ->
                listOf("open \"Settings\"")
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
