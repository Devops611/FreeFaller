package ai.freefall.android.brain

/**
 * Freefall line-command AST and incremental parser (`src/freefall/commands.py`).
 * One command per line; parsed as soon as its newline arrives while streaming.
 */
sealed interface Command {
    val raw: String
    val isMutating: Boolean
    val isGuideSafe: Boolean

    data class Click(
        override val raw: String,
        val x: Int,
        val y: Int,
        val button: String = "left",
        val count: Int = 1
    ) : Command {
        override val isMutating: Boolean = true
        override val isGuideSafe: Boolean = false
    }

    data class Drag(
        override val raw: String,
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int
    ) : Command {
        override val isMutating: Boolean = true
        override val isGuideSafe: Boolean = false
    }

    data class Scroll(
        override val raw: String,
        val x: Int,
        val y: Int,
        val dx: Int,
        val dy: Int
    ) : Command {
        override val isMutating: Boolean = true
        override val isGuideSafe: Boolean = false
    }

    data class Type(override val raw: String, val text: String) : Command {
        override val isMutating: Boolean = true
        override val isGuideSafe: Boolean = false
    }

    data class Press(override val raw: String, val keys: List<String>) : Command {
        override val isMutating: Boolean = true
        override val isGuideSafe: Boolean = false
    }

    data class ElPress(override val raw: String, val id: Int) : Command {
        override val isMutating: Boolean = true
        override val isGuideSafe: Boolean = false
    }

    data class ElType(override val raw: String, val id: Int, val text: String) : Command {
        override val isMutating: Boolean = true
        override val isGuideSafe: Boolean = false
    }

    data class ElFocus(override val raw: String, val id: Int) : Command {
        override val isMutating: Boolean = false
        override val isGuideSafe: Boolean = false
    }

    data class LongClick(
        override val raw: String,
        val x: Int,
        val y: Int
    ) : Command {
        override val isMutating: Boolean = true
        override val isGuideSafe: Boolean = false
    }

    data class ElLongPress(override val raw: String, val id: Int) : Command {
        override val isMutating: Boolean = true
        override val isGuideSafe: Boolean = false
    }

    data class ElScroll(
        override val raw: String,
        val id: Int,
        val forward: Boolean = true
    ) : Command {
        override val isMutating: Boolean = true
        override val isGuideSafe: Boolean = false
    }

    data class Open(override val raw: String, val target: String) : Command {
        override val isMutating: Boolean = true
        override val isGuideSafe: Boolean = false
    }

    data class OpenUri(override val raw: String, val uri: String) : Command {
        override val isMutating: Boolean = true
        override val isGuideSafe: Boolean = false
    }

    data class OpenSettings(override val raw: String, val section: String) : Command {
        override val isMutating: Boolean = true
        override val isGuideSafe: Boolean = false
    }

    data class Media(override val raw: String, val action: String) : Command {
        override val isMutating: Boolean = true
        override val isGuideSafe: Boolean = false
    }

    data class CopyText(override val raw: String, val text: String) : Command {
        override val isMutating: Boolean = false
        override val isGuideSafe: Boolean = false
    }

    data class ElPaste(override val raw: String, val id: Int) : Command {
        override val isMutating: Boolean = true
        override val isGuideSafe: Boolean = false
    }

    data class Wait(override val raw: String, val ms: Int) : Command {
        override val isMutating: Boolean = false
        override val isGuideSafe: Boolean = true
    }

    data class Say(override val raw: String, val text: String) : Command {
        override val isMutating: Boolean = false
        override val isGuideSafe: Boolean = true
    }

    data class Done(override val raw: String, val summary: String) : Command {
        override val isMutating: Boolean = false
        override val isGuideSafe: Boolean = true
    }

    data class Point(override val raw: String, val x: Int, val y: Int, val label: String?) : Command {
        override val isMutating: Boolean = false
        override val isGuideSafe: Boolean = true
    }
}

sealed interface ParseResult {
    data class Parsed(val command: Command) : ParseResult
    data class Rejected(val raw: String, val reason: String) : ParseResult
    data class Prose(val raw: String) : ParseResult
}

class LineParser(
    private val width: Int,
    private val height: Int,
    private val validElementIds: Set<Int> = emptySet(),
    private val norm1000: Boolean = false
) {
    private val buffer = StringBuilder()

    fun feed(chunk: String): List<ParseResult> {
        buffer.append(chunk)
        val out = mutableListOf<ParseResult>()
        while (true) {
            val nl = buffer.indexOf('\n')
            if (nl < 0) break
            val line = buffer.substring(0, nl).trim()
            buffer.delete(0, nl + 1)
            if (line.isNotEmpty()) {
                parseLine(line)?.let(out::add)
            }
        }
        return out
    }

    fun finish(): List<ParseResult> {
        val tail = buffer.toString().trim()
        buffer.clear()
        if (tail.isEmpty()) return emptyList()
        return listOfNotNull(parseLine(tail))
    }

    fun parseLine(rawLine: String): ParseResult? {
        val clean = rawLine
            .trim()
            .replaceFirst(Regex("""^\d+[.)]\s*"""), "")
            .removePrefix("- ")
            .removePrefix("* ")
            .trim()
            .trim('`')
            .replace('\u201C', '"')
            .replace('\u201D', '"')
        if (clean.isEmpty() || clean.startsWith("```")) return null

        ToolCallParser.tryParseJsonLine(
            rawLine = clean,
            width = width,
            height = height,
            validElementIds = validElementIds,
            norm1000 = norm1000
        )?.let { return it }

        val parts = tokenize(clean)
        if (parts.isEmpty()) return null
        val verb = parts[0].lowercase()

        return when (verb) {
            "click", "tap", "double", "doubleclick" -> {
                val first = parts.getOrNull(1)
                if (first != null && first.startsWith("#")) {
                    val id = first.drop(1).toIntOrNull() ?: return ParseResult.Rejected(rawLine, "bad element id")
                    if (validElementIds.isNotEmpty() && id !in validElementIds) {
                        return ParseResult.Rejected(rawLine, "element #$id not in table")
                    }
                    return ParseResult.Parsed(Command.ElPress(rawLine, id))
                }
                val x = first?.toIntOrNull()
                val y = parts.getOrNull(2)?.toIntOrNull()
                if (x == null || y == null) {
                    ParseResult.Rejected(rawLine, "expected X Y")
                } else {
                    val count = if (verb.startsWith("double")) 2 else 1
                    val maxX = if (norm1000) 1000 else (width - 1).coerceAtLeast(0)
                    val maxY = if (norm1000) 1000 else (height - 1).coerceAtLeast(0)
                    ParseResult.Parsed(Command.Click(rawLine, x.coerceIn(0, maxX), y.coerceIn(0, maxY), count = count))
                }
            }
            "long_click", "longclick", "long_press", "longpress", "el_long_press" -> {
                val first = parts.getOrNull(1)
                if (first != null && first.startsWith("#")) {
                    val id = first.drop(1).toIntOrNull() ?: return ParseResult.Rejected(rawLine, "bad element id")
                    if (validElementIds.isNotEmpty() && id !in validElementIds) {
                        return ParseResult.Rejected(rawLine, "element #$id not in table")
                    }
                    return ParseResult.Parsed(Command.ElLongPress(rawLine, id))
                }
                val x = first?.toIntOrNull()
                val y = parts.getOrNull(2)?.toIntOrNull()
                if (x == null || y == null) {
                    ParseResult.Rejected(rawLine, "expected X Y or #N")
                } else {
                    val maxX = if (norm1000) 1000 else (width - 1).coerceAtLeast(0)
                    val maxY = if (norm1000) 1000 else (height - 1).coerceAtLeast(0)
                    ParseResult.Parsed(Command.LongClick(rawLine, x.coerceIn(0, maxX), y.coerceIn(0, maxY)))
                }
            }
            "drag", "swipe" -> {
                val coords = (1..4).mapNotNull { parts.getOrNull(it)?.toIntOrNull() }
                if (coords.size != 4) {
                    ParseResult.Rejected(rawLine, "expected X1 Y1 X2 Y2")
                } else {
                    ParseResult.Parsed(Command.Drag(rawLine, coords[0], coords[1], coords[2], coords[3]))
                }
            }
            "scroll", "el_scroll" -> {
                val first = parts.getOrNull(1)
                if (first != null && first.startsWith("#")) {
                    val id = first.drop(1).toIntOrNull() ?: return ParseResult.Rejected(rawLine, "bad element id")
                    if (validElementIds.isNotEmpty() && id !in validElementIds) {
                        return ParseResult.Rejected(rawLine, "element #$id not in table")
                    }
                    val dir = parts.getOrNull(2)?.lowercase() ?: "forward"
                    val forward = dir !in setOf("backward", "back", "up", "prev", "left")
                    return ParseResult.Parsed(Command.ElScroll(rawLine, id, forward = forward))
                }
                val coords = (1..4).mapNotNull { parts.getOrNull(it)?.toIntOrNull() }
                if (coords.size != 4) {
                    ParseResult.Rejected(rawLine, "expected X Y DX DY or #N forward|backward")
                } else {
                    ParseResult.Parsed(Command.Scroll(rawLine, coords[0], coords[1], coords[2], coords[3]))
                }
            }
            "press", "focus" -> {
                val arg = parts.getOrNull(1) ?: return ParseResult.Rejected(rawLine, "missing target")
                if (arg.startsWith("#")) {
                    val id = arg.drop(1).toIntOrNull() ?: return ParseResult.Rejected(rawLine, "bad element id")
                    if (validElementIds.isNotEmpty() && id !in validElementIds) {
                        return ParseResult.Rejected(rawLine, "element #$id not in table")
                    }
                    val cmd = if (verb == "focus") Command.ElFocus(rawLine, id) else Command.ElPress(rawLine, id)
                    ParseResult.Parsed(cmd)
                } else {
                    if (verb == "focus") return ParseResult.Rejected(rawLine, "focus requires #N")
                    ParseResult.Parsed(Command.Press(rawLine, arg.split("+").map { it.trim().lowercase() }))
                }
            }
            "type" -> {
                val first = parts.getOrNull(1) ?: return ParseResult.Rejected(rawLine, "missing text")
                if (first.startsWith("#")) {
                    val id = first.drop(1).toIntOrNull() ?: return ParseResult.Rejected(rawLine, "bad element id")
                    if (validElementIds.isNotEmpty() && id !in validElementIds) {
                        return ParseResult.Rejected(rawLine, "element #$id not in table")
                    }
                    val text = parts.getOrNull(2) ?: return ParseResult.Rejected(rawLine, "missing text")
                    ParseResult.Parsed(Command.ElType(rawLine, id, text))
                } else {
                    ParseResult.Parsed(Command.Type(rawLine, first))
                }
            }
            "open" -> {
                val target = parts.getOrNull(1) ?: return ParseResult.Rejected(rawLine, "missing app name")
                ParseResult.Parsed(Command.Open(rawLine, target))
            }
            "open_uri", "uri" -> {
                val uri = parts.getOrNull(1)?.trim().orEmpty()
                if (uri.isEmpty()) {
                    ParseResult.Rejected(rawLine, "missing uri")
                } else {
                    ParseResult.Parsed(Command.OpenUri(rawLine, uri))
                }
            }
            "open_settings", "settings" -> {
                val section = parts.getOrNull(1)?.trim()?.lowercase().orEmpty().ifEmpty { "main" }
                ParseResult.Parsed(Command.OpenSettings(rawLine, section))
            }
            "wait" -> {
                val ms = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(50, 10_000)
                    ?: return ParseResult.Rejected(rawLine, "expected MS")
                ParseResult.Parsed(Command.Wait(rawLine, ms))
            }
            "say" -> ParseResult.Parsed(Command.Say(rawLine, parts.getOrNull(1).orEmpty()))
            "done" -> ParseResult.Parsed(Command.Done(rawLine, parts.getOrNull(1).orEmpty()))
            "point" -> {
                val x = parts.getOrNull(1)?.toIntOrNull()
                val y = parts.getOrNull(2)?.toIntOrNull()
                if (x == null || y == null) {
                    ParseResult.Rejected(rawLine, "expected X Y")
                } else {
                    ParseResult.Parsed(Command.Point(rawLine, x, y, parts.getOrNull(3)))
                }
            }
            "back", "home", "recents", "notifications", "quick_settings" ->
                ParseResult.Parsed(Command.Press(rawLine, listOf(verb)))
            "media" -> {
                val act = parts.getOrNull(1)?.trim()?.lowercase().orEmpty()
                if (act !in setOf("play", "pause", "toggle", "next", "prev", "previous")) {
                    ParseResult.Rejected(rawLine, "expected play|pause|next|prev")
                } else {
                    ParseResult.Parsed(Command.Media(rawLine, act))
                }
            }
            "copy", "clipboard" -> {
                val text = parts.getOrNull(1) ?: return ParseResult.Rejected(rawLine, "missing text")
                ParseResult.Parsed(Command.CopyText(rawLine, text))
            }
            "paste", "el_paste" -> {
                val arg = parts.getOrNull(1) ?: return ParseResult.Rejected(rawLine, "missing #N")
                if (!arg.startsWith("#")) return ParseResult.Rejected(rawLine, "paste requires #N")
                val id = arg.drop(1).toIntOrNull() ?: return ParseResult.Rejected(rawLine, "bad element id")
                if (validElementIds.isNotEmpty() && id !in validElementIds) {
                    return ParseResult.Rejected(rawLine, "element #$id not in table")
                }
                ParseResult.Parsed(Command.ElPaste(rawLine, id))
            }
            else -> ParseResult.Prose(rawLine)
        }
    }

    private fun tokenize(line: String): List<String> {
        val tokens = mutableListOf<String>()
        var i = 0
        while (i < line.length) {
            while (i < line.length && (line[i].isWhitespace() || line[i] == ',' || line[i] == '(' || line[i] == ')')) i++
            if (i >= line.length) break
            if (line[i] == '"') {
                i++
                val sb = StringBuilder()
                while (i < line.length && line[i] != '"') {
                    if (line[i] == '\\' && i + 1 < line.length) {
                        i++
                        sb.append(
                            when (line[i]) {
                                'n' -> '\n'
                                't' -> '\t'
                                else -> line[i]
                            }
                        )
                    } else {
                        sb.append(line[i])
                    }
                    i++
                }
                if (i < line.length && line[i] == '"') i++
                tokens.add(sb.toString())
            } else {
                val start = i
                while (i < line.length && !line[i].isWhitespace() && line[i] != ',' && line[i] != '(' && line[i] != ')') i++
                tokens.add(line.substring(start, i))
            }
        }
        return tokens
    }
}
