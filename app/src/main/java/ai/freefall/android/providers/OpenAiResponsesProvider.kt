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
import okhttp3.OkHttpClient

/**
 * Streaming adapter for the OpenAI Responses API (`/v1/responses`, SSE).
 * Mirrors `src/freefall/providers/openai_responses.py`.
 */
class OpenAiResponsesProvider(
    private val apiKey: String,
    private val model: String = DEFAULT_MODEL,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val maxOutputTokens: Int = 800,
    private val client: OkHttpClient = SseSupport.defaultClient
) : LlmProvider {

    override val name: String = "openai:$model"

    override fun stream(
        systemPrompt: String,
        userContext: String,
        frames: List<ScreenFrame>
    ): Flow<String> {
        val url = "${baseUrl.trimEnd('/')}/responses"
        val headers = mapOf("Authorization" to "Bearer $apiKey")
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
        putJsonArray("input") {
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
                        if (userContext.isNotEmpty()) {
                            addJsonObject {
                                put("type", "input_text")
                                put("text", userContext)
                            }
                        }
                        for (frame in frames) {
                            addJsonObject {
                                put("type", "input_image")
                                put("image_url", SseSupport.jpegDataUrl(frame))
                            }
                        }
                    }
                }
            }
        }
        put("stream", true)
        put("store", false)
        put("max_output_tokens", maxOutputTokens)
    }

    internal fun parseSseEvent(data: String, sink: SseSupport.SseSink) {
        val trimmed = data.trim()
        if (trimmed.isEmpty()) return
        if (trimmed == "[DONE]") {
            sink.finish()
            return
        }
        val ev = SseSupport.parseJsonObject(trimmed, name)
        when (val kind = ev["type"]?.jsonPrimitive?.contentOrNull) {
            "response.output_text.delta" -> {
                ev["delta"]?.jsonPrimitive?.contentOrNull?.let(sink::emit)
            }
            "response.completed" -> sink.finish()
            "error", "response.failed", "response.incomplete", "response.refusal.done" -> {
                val errObj = runCatching {
                    ev["error"]?.jsonObject
                        ?: ev["response"]?.jsonObject?.get("error")?.jsonObject
                        ?: ev["response"]?.jsonObject?.get("incomplete_details")?.jsonObject
                }.getOrNull()
                val detail = errObj?.let { SseSupport.extractErrorDetail(it.toString()) }.orEmpty()
                throw ProviderException("OpenAI Responses: $kind" + if (detail.isNotEmpty()) ": $detail" else "")
            }
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
        const val DEFAULT_MODEL = "gpt-4.1"
    }
}
