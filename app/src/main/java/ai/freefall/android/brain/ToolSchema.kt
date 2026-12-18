package ai.freefall.android.brain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * `@Serializable` structured tool schema for MobOperator device actions.
 * Allows LLMs emitting JSON action objects to be validated with `kotlinx.serialization`
 * and converted directly into [Command] AST nodes.
 */
@Serializable
sealed interface ToolAction {
    @Serializable
    @SerialName("click")
    data class Click(val x: Int, val y: Int, val button: String = "left", val count: Int = 1) : ToolAction

    @Serializable
    @SerialName("long_click")
    data class LongClick(val x: Int, val y: Int) : ToolAction

    @Serializable
    @SerialName("drag")
    data class Drag(val x1: Int, val y1: Int, val x2: Int, val y2: Int) : ToolAction

    @Serializable
    @SerialName("scroll")
    data class Scroll(val x: Int, val y: Int, val dx: Int, val dy: Int) : ToolAction

    @Serializable
    @SerialName("type")
    data class Type(val text: String) : ToolAction

    @Serializable
    @SerialName("press")
    data class Press(val keys: List<String>) : ToolAction

    @Serializable
    @SerialName("el_press")
    data class ElPress(val id: Int) : ToolAction

    @Serializable
    @SerialName("el_long_press")
    data class ElLongPress(val id: Int) : ToolAction

    @Serializable
    @SerialName("el_scroll")
    data class ElScroll(val id: Int, val forward: Boolean = true) : ToolAction

    @Serializable
    @SerialName("el_type")
    data class ElType(val id: Int, val text: String) : ToolAction

    @Serializable
    @SerialName("el_focus")
    data class ElFocus(val id: Int) : ToolAction

    @Serializable
    @SerialName("open")
    data class Open(val target: String) : ToolAction

    @Serializable
    @SerialName("open_uri")
    data class OpenUri(val uri: String) : ToolAction

    @Serializable
    @SerialName("open_settings")
    data class OpenSettings(val section: String = "main") : ToolAction

    @Serializable
    @SerialName("wait")
    data class Wait(val ms: Int) : ToolAction

    @Serializable
    @SerialName("say")
    data class Say(val text: String) : ToolAction

    @Serializable
    @SerialName("done")
    data class Done(val summary: String) : ToolAction

    @Serializable
    @SerialName("point")
    data class Point(val x: Int, val y: Int, val label: String? = null) : ToolAction

    @Serializable
    @SerialName("media")
    data class Media(val action: String) : ToolAction

    @Serializable
    @SerialName("copy")
    data class CopyText(val text: String) : ToolAction

    @Serializable
    @SerialName("el_paste")
    data class ElPaste(val id: Int) : ToolAction
}

object ToolCallParser {
    private val json = Json {
        ignoreUnknownKeys = true
        classDiscriminator = "action"
        coerceInputValues = true
    }

    fun tryParseJsonLine(
        rawLine: String,
        width: Int,
        height: Int,
        validElementIds: Set<Int>,
        norm1000: Boolean
    ): ParseResult? {
        val trimmed = rawLine.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
        val action = runCatching { json.decodeFromString<ToolAction>(trimmed) }
            .getOrElse { e -> return ParseResult.Rejected(rawLine, "invalid tool json: ${e.message ?: "decode error"}") }

        val maxX = if (norm1000) 1000 else (width - 1).coerceAtLeast(0)
        val maxY = if (norm1000) 1000 else (height - 1).coerceAtLeast(0)

        fun validateId(id: Int): ParseResult.Rejected? =
            if (validElementIds.isNotEmpty() && id !in validElementIds) {
                ParseResult.Rejected(rawLine, "element #$id not in table")
            } else null

        val cmd: Command = when (action) {
            is ToolAction.Click -> Command.Click(rawLine, action.x.coerceIn(0, maxX), action.y.coerceIn(0, maxY), action.button, action.count.coerceIn(1, 3))
            is ToolAction.LongClick -> Command.LongClick(rawLine, action.x.coerceIn(0, maxX), action.y.coerceIn(0, maxY))
            is ToolAction.Drag -> Command.Drag(rawLine, action.x1, action.y1, action.x2, action.y2)
            is ToolAction.Scroll -> Command.Scroll(rawLine, action.x, action.y, action.dx, action.dy)
            is ToolAction.Type -> Command.Type(rawLine, action.text)
            is ToolAction.Press -> {
                if (action.keys.isEmpty()) return ParseResult.Rejected(rawLine, "empty keys")
                Command.Press(rawLine, action.keys.map { it.trim().lowercase() })
            }
            is ToolAction.ElPress -> validateId(action.id)?.let { return it } ?: Command.ElPress(rawLine, action.id)
            is ToolAction.ElLongPress -> validateId(action.id)?.let { return it } ?: Command.ElLongPress(rawLine, action.id)
            is ToolAction.ElScroll -> validateId(action.id)?.let { return it } ?: Command.ElScroll(rawLine, action.id, action.forward)
            is ToolAction.ElType -> validateId(action.id)?.let { return it } ?: Command.ElType(rawLine, action.id, action.text)
            is ToolAction.ElFocus -> validateId(action.id)?.let { return it } ?: Command.ElFocus(rawLine, action.id)
            is ToolAction.Open -> {
                if (action.target.isBlank()) return ParseResult.Rejected(rawLine, "missing app name")
                Command.Open(rawLine, action.target.trim())
            }
            is ToolAction.OpenUri -> {
                if (action.uri.isBlank()) return ParseResult.Rejected(rawLine, "missing uri")
                Command.OpenUri(rawLine, action.uri.trim())
            }
            is ToolAction.OpenSettings -> Command.OpenSettings(rawLine, action.section.trim().lowercase().ifEmpty { "main" })
            is ToolAction.Wait -> Command.Wait(rawLine, action.ms.coerceIn(50, 10_000))
            is ToolAction.Say -> Command.Say(rawLine, action.text)
            is ToolAction.Done -> Command.Done(rawLine, action.summary)
            is ToolAction.Point -> Command.Point(rawLine, action.x.coerceIn(0, maxX), action.y.coerceIn(0, maxY), action.label)
            is ToolAction.Media -> Command.Media(rawLine, action.action.trim().lowercase())
            is ToolAction.CopyText -> Command.CopyText(rawLine, action.text)
            is ToolAction.ElPaste -> validateId(action.id)?.let { return it } ?: Command.ElPaste(rawLine, action.id)
        }
        return ParseResult.Parsed(cmd)
    }
}
