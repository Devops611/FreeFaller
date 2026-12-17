package ai.freefall.android.providers

import ai.freefall.android.capture.ScreenFrame
import ai.freefall.android.control.ElementTable
import ai.freefall.android.control.Mapping
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * WebSocket client speaking Freefall Protocol v1 (`ws://.../v1/session`)
 * for connecting MobOperator Android to a remote/PC `freefall serve` Brain.
 */
class RemoteBrainWsClient(
    private val wsUrl: String,
    private val client: OkHttpClient = SseSupport.defaultClient,
    private val onCommandLines: (List<String>) -> Unit = {},
    private val onSay: (String) -> Unit = {},
    private val onError: (String) -> Unit = {}
) {
    private var ws: WebSocket? = null
    private var sessionId: String? = null
    private val json = Json { ignoreUnknownKeys = true }

    fun connect(mode: String = "background", targetApp: String? = null): CompletableDeferred<Boolean> {
        val connected = CompletableDeferred<Boolean>()
        val req = Request.Builder().url(wsUrl.trim()).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val env = buildJsonObject {
                    put("type", "session.create")
                    put("id", UUID.randomUUID().toString())
                    put("ts", System.currentTimeMillis() / 1000.0)
                    putJsonObject("data") {
                        put("mode", mode)
                        put("platform", "android")
                        if (!targetApp.isNullOrBlank()) put("target_app", targetApp)
                        putJsonArray("capabilities") {
                            add("ax.elements")
                            add("live")
                        }
                    }
                }
                webSocket.send(env.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
                when (root["type"]?.jsonPrimitive?.contentOrNull) {
                    "session.created" -> {
                        sessionId = root["session"]?.jsonPrimitive?.contentOrNull
                        if (!connected.isCompleted) connected.complete(true)
                    }
                    "computer.commands" -> {
                        val cmds = root["data"]?.jsonObject?.get("commands")?.jsonArray
                            ?.mapNotNull { it.jsonObject["raw"]?.jsonPrimitive?.contentOrNull }
                            .orEmpty()
                        if (cmds.isNotEmpty()) onCommandLines(cmds)
                    }
                    "say" -> {
                        root["data"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull?.let(onSay)
                    }
                    "error" -> {
                        val msg = root["data"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull ?: "Brain error"
                        onError(msg)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!connected.isCompleted) connected.complete(false)
                onError(t.message ?: "WebSocket connection failed")
            }
        })
        return connected
    }

    fun sendFrame(frame: ScreenFrame, table: ElementTable?) {
        val socket = ws ?: return
        socket.send(encodeMediaFrame(kind = 1, ts = frame.timestampS, seq = frame.seq.toInt(), payload = frame.jpeg))
        val meta = buildJsonObject {
            put("type", "media.frame.meta")
            put("id", UUID.randomUUID().toString())
            put("session", sessionId)
            put("ts", frame.timestampS)
            putJsonObject("data") {
                put("seq", frame.seq)
                put("width", frame.width)
                put("height", frame.height)
                put("scale", frame.display.density)
            }
        }
        socket.send(meta.toString())
        if (table != null) {
            val mapping = Mapping(frame.width, frame.height, frame.display)
            val axEnv = buildJsonObject {
                put("type", "ax.elements")
                put("id", UUID.randomUUID().toString())
                put("session", sessionId)
                put("ts", frame.timestampS)
                putJsonObject("data") {
                    put("frame_seq", frame.seq)
                    put("width", frame.width)
                    put("height", frame.height)
                    putJsonArray("lines") {
                        table.toPromptLines(mapping).forEach { add(it) }
                    }
                }
            }
            socket.send(axEnv.toString())
        }
    }

    fun sendTask(text: String) {
        val socket = ws ?: return
        val env = buildJsonObject {
            put("type", "input.text.append")
            put("id", UUID.randomUUID().toString())
            put("session", sessionId)
            put("ts", System.currentTimeMillis() / 1000.0)
            putJsonObject("data") {
                put("text", text)
            }
        }
        socket.send(env.toString())
    }

    fun close() {
        ws?.close(1000, "client closed")
        ws = null
    }

    companion object {
        /**
         * Encodes Freefall Protocol v1 binary frame:
         * 13-byte big-endian header (`>BdI`: `kind: uint8`, `ts: float64`, `seq: uint32`) + payload.
         */
        fun encodeMediaFrame(kind: Int, ts: Double, seq: Int, payload: ByteArray): ByteString {
            val buf = ByteBuffer.allocate(13 + payload.size).order(ByteOrder.BIG_ENDIAN)
            buf.put(kind.toByte())
            buf.putDouble(ts)
            buf.putInt(seq)
            buf.put(payload)
            return buf.array().toByteString()
        }
    }
}
