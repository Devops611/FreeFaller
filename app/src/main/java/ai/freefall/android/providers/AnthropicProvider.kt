package ai.freefall.android.providers

import ai.freefall.android.capture.ScreenFrame
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient

/**
 * Streaming adapter for the Anthropic Messages API (`/v1/messages`, SSE).
 * Mirrors `src/freefall/providers/anthropic.py`.
 */
class AnthropicProvider(
    private val apiKey: String,
    private val model: String = DEFAULT_MODEL,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val maxTokens: Int = 800,
    private val client: OkHttpClient = SseSupport.defaultClient
) : LlmProvider {

    override val name: String = "anthropic:$model"

    override fun stream(
        systemPrompt: String,
        userContext: String,
        frames: List<ScreenFrame>
    ): Flow<String> {
        val url = "${baseUrl.trimEnd('/')}/messages"
        val headers = mapOf(
            "x-api-key" to apiKey,
            "anthropic-version" to API_VERSION
        )
        val payload = buildPayload(systemPrompt, userContext, frames)
        return SseSupport.streamSse(
            client = client,
            url = url,
            headers = headers,
            payload = payload,
            providerName = name,
            requireApiKey = apiKey
        ) { data, sink ->
            parseSseEvent(data, sink)
        }
    }

    internal fun buildPayload(
        systemPrompt: String,
        userContext: String,
        frames: List<ScreenFrame>
    ): JsonObject = buildJsonObject {
        put("model", model)
        put("max_tokens", maxTokens)
        put("stream", true)
        if (systemPrompt.isNotBlank()) {
            put("system", systemPrompt)
        }
        putJsonArray("messages") {
            addJsonObject {
                put("role", "user")
                putJsonArray("content") {
                    // Images before the text of the user turn, as Anthropic recommends.
                    for (frame in frames) {
                        addJsonObject {
                            put("type", "image")
                            putJsonObject("source") {
                                put("type", "base64")
                                put("media_type", "image/jpeg")
                                put("data", SseSupport.encodeJpegBase64(frame))
                            }
                        }
                    }
                    if (userContext.isNotEmpty() || frames.isEmpty()) {
                        addJsonObject {
                            put("type", "text")
                            put("text", userContext)
                        }
                    }
                }
            }
        }
    }

    internal fun parseSseEvent(data: String, sink: SseSupport.SseSink) {
        val trimmed = data.trim()
        if (trimmed.isEmpty()) return
        val ev = SseSupport.parseJsonObject(trimmed, name)
        when (ev["type"]?.jsonPrimitive?.contentOrNull) {
            "content_block_delta" -> {
                val delta = runCatching { ev["delta"]?.jsonObject }.getOrNull()
                    ?: throw ProviderException("Anthropic sent an invalid content block delta")
                if (delta["type"]?.jsonPrimitive?.contentOrNull == "text_delta") {
                    delta["text"]?.jsonPrimitive?.contentOrNull?.let(sink::emit)
                }
            }
            "message_stop" -> sink.finish()
            "error" -> {
                val errType = runCatching {
                    ev["error"]?.jsonObject?.get("type")?.jsonPrimitive?.contentOrNull
                }.getOrNull() ?: "unknown"
                throw ProviderException("Anthropic error: $errType")
            }
        }
    }

    companion object {
        const val API_VERSION = "2023-06-01"
        const val DEFAULT_BASE_URL = "https://api.anthropic.com/v1"
        const val DEFAULT_MODEL = "claude-sonnet-4-20250514"
    }
}
