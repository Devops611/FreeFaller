package ai.freefall.android.brain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.math.round

/**
 * Local-only JSONL telemetry logger (`src/freefall/telemetry.py`).
 * Appends 6-clock action timings and session events to `runs/<session>.jsonl`.
 * Never stores frame bytes, typed password text, or API keys.
 */
class TelemetryLogger(
    runsDir: File,
    private val clock: SessionClock,
    val sessionId: String = defaultSessionId(),
    val enabled: Boolean = true
) : Closeable {

    val file: File?
    private val lock = Any()
    private var writer: BufferedWriter?

    init {
        if (enabled) {
            runsDir.mkdirs()
            val target = File(runsDir, "$sessionId.jsonl")
            file = target
            writer = BufferedWriter(
                OutputStreamWriter(FileOutputStream(target, true), StandardCharsets.UTF_8)
            )
        } else {
            file = null
            writer = null
        }
    }

    fun logEvent(type: String, vararg fields: Pair<String, Any?>) {
        logEvent(type, fields.toMap())
    }

    fun logEvent(type: String, fields: Map<String, Any?>) {
        if (writer == null) return
        val tRounded = round(clock.now() * 10_000.0) / 10_000.0
        val record = buildJsonObject {
            put("t", JsonPrimitive(tRounded))
            put("type", JsonPrimitive(type))
            for ((k, v) in fields) {
                if (k == "t" || k == "type") continue
                put(k, toSafeJsonElement(v))
            }
        }
        synchronized(lock) {
            writer?.let {
                it.write(record.toString())
                it.newLine()
                it.flush()
            }
        }
    }

    fun logActionTiming(
        timing: ActionTiming,
        isPasswordField: Boolean = false,
        ok: Boolean? = null,
        via: String? = null,
        verdict: String? = null,
        error: String? = null
    ) {
        val safeCmd = if (isPasswordField) "[redacted-password]" else redactSecrets(timing.command)
        val clocks = timing.clocksMs()
        val fields = linkedMapOf<String, Any?>(
            "turn" to timing.turn,
            "index" to timing.index,
            "command" to safeCmd,
            "clocks_ms" to clocks
        )
        if (ok != null) fields["ok"] = ok
        if (via != null) fields["via"] = via
        if (verdict != null) fields["verdict"] = verdict
        if (error != null) fields["error"] = error
        logEvent("action", fields)
    }

    override fun close() {
        synchronized(lock) {
            writer?.let {
                runCatching { it.flush() }
                runCatching { it.close() }
            }
            writer = null
        }
    }

    private fun toSafeJsonElement(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is JsonElement -> value
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is ByteArray -> JsonPrimitive("<omitted-bytes:${value.size}>")
        is String -> JsonPrimitive(redactSecrets(value))
        is Map<*, *> -> buildJsonObject {
            for ((k, v) in value) {
                if (k != null) put(k.toString(), toSafeJsonElement(v))
            }
        }
        is Iterable<*> -> JsonArray(value.map { toSafeJsonElement(it) })
        is Array<*> -> JsonArray(value.map { toSafeJsonElement(it) })
        else -> JsonPrimitive(redactSecrets(value.toString()))
    }

    companion object {
        private const val REDACTED = "[redacted]"
        private val SESSION_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

        private val SECRET_PATTERNS: List<Pair<Regex, String>> = listOf(
            Regex("""\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=\-]{6,}""", RegexOption.IGNORE_CASE) to "$1 $REDACTED",
            Regex("""([?&;](?:key|api[_-]?key|apikey|access[_-]?token|token|secret)=)[^&\s"'<>]+""", RegexOption.IGNORE_CASE) to "$1$REDACTED",
            Regex("""((?:x-goog-api-key|x-api-key|api[_-]?key|access[_-]?token|authorization)"?\s*[:=]\s*"?)(?!Bearer\b|Basic\b)[^\s"',;&}]{6,}""", RegexOption.IGNORE_CASE) to "$1$REDACTED",
            Regex("""\bsk-[A-Za-z0-9_\-]{8,}""") to REDACTED,
            Regex("""\bAIza[0-9A-Za-z_\-]{30,}""") to REDACTED,
            Regex("""\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}""") to REDACTED
        )

        fun defaultSessionId(): String {
            val stamp = LocalDateTime.now().format(SESSION_TIME_FORMAT)
            val suffix = UUID.randomUUID().toString().replace("-", "").take(6)
            return "$stamp-$suffix"
        }

        fun redactSecrets(text: String): String {
            var out = text
            for ((rx, replacement) in SECRET_PATTERNS) {
                out = rx.replace(out, replacement)
            }
            return out
        }

        fun redactCommand(cmd: Command, isPasswordField: Boolean = false): String {
            if (isPasswordField && (cmd is Command.Type || cmd is Command.ElType)) {
                return when (cmd) {
                    is Command.ElType -> "type #${cmd.id} [redacted]"
                    is Command.Type -> "type [redacted]"
                    else -> cmd.raw
                }
            }
            return redactSecrets(cmd.raw)
        }
    }
}
