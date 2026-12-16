package ai.freefall.android.providers

import ai.freefall.android.capture.ScreenFrame
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient

/**
 * Streaming adapter for OpenRouter (`/api/v1/chat/completions`, OpenAI-compatible SSE).
 * Mirrors `src/freefall/providers/openrouter.py` and `openai_compatible.py`.
 */
class OpenRouterProvider(
    private val apiKey: String,
    private val model: String = DEFAULT_MODEL,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val maxTokens: Int = 800,
    private val client: OkHttpClient = SseSupport.defaultClient
) : LlmProvider {

    override val name: String = "openrouter:$model"

    override fun stream(
        systemPrompt: String,
        userContext: String,
        frames: List<ScreenFrame>
    ): Flow<String> {
        val url = "${baseUrl.trimEnd('/')}/chat/completions"
        val headers = mapOf(
            "Authorization" to "Bearer $apiKey",
            "X-Title" to "Freefall"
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
        putJsonArray("messages") {
            if (systemPrompt.isNotBlank()) {
                addJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                }
            }
            addJsonObject {
                put("role", "user")
                if (frames.isEmpty()) {
                    put("content", userContext)
                } else {
                    putJsonArray("content") {
                        for (frame in frames) {
                            addJsonObject {
                                put("type", "image_url")
                                putJsonObject("image_url") {
                                    put("url", SseSupport.jpegDataUrl(frame))
                                }
                            }
                        }
                        if (userContext.isNotEmpty()) {
                            addJsonObject {
                                put("type", "text")
                                put("text", userContext)
                            }
                        }
                    }
                }
            }
        }
        put("stream", true)
        put("max_tokens", maxTokens)
        put("temperature", 0.2)
        putJsonObject("stream_options") { put("include_usage", true) }
        putJsonObject("reasoning") { put("enabled", false) }
        putJsonObject("usage") { put("include", true) }
    }

    internal fun parseSseEvent(data: String, sink: SseSupport.SseSink) {
        val trimmed = data.trim()
        if (trimmed.isEmpty()) return
        if (trimmed == "[DONE]") {
            sink.finish()
            return
        }
        val ev = SseSupport.parseJsonObject(trimmed, name)
        if ("error" in ev) {
            val detail = SseSupport.extractErrorDetail(ev.toString())
            throw ProviderException("openrouter error: $detail")
        }
        val choices = runCatching { ev["choices"]?.jsonArray }.getOrNull() ?: return
        for (choice in choices) {
            val text = runCatching {
                choice.jsonObject["delta"]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            if (!text.isNullOrEmpty()) {
                sink.emit(text)
            }
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://openrouter.ai/api/v1"
        const val DEFAULT_MODEL = "google/gemini-2.5-flash"
    }
}
