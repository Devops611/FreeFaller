package ai.freefall.android.providers

import ai.freefall.android.capture.ScreenFrame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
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
 * Streaming adapter for Google Gemini `streamGenerateContent?alt=sse`.
 * Mirrors `src/freefall/providers/gemini.py` (including low-latency `thinkingConfig`
 * and one-shot HTTP 400 fallback without `thinkingConfig`).
 */
class GeminiProvider(
    private val apiKey: String,
    model: String = DEFAULT_MODEL,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val maxOutputTokens: Int = 800,
    thinking: JsonObject? = defaultThinking(model.removePrefix("models/")),
    private val client: OkHttpClient = SseSupport.defaultClient
) : LlmProvider {

    private val normalizedModel: String = model.removePrefix("models/")
    override val name: String = "gemini:$normalizedModel"
    val coordinateSpace: String = "norm1000"

    @Volatile
    private var thinkingConfig: JsonObject? = thinking

    override fun stream(
        systemPrompt: String,
        userContext: String,
        frames: List<ScreenFrame>
    ): Flow<String> {
        if (apiKey.isBlank()) {
            return flow { throw ProviderException("Missing API key for $name") }
        }
        val url = "${baseUrl.trimEnd('/')}/models/$normalizedModel:streamGenerateContent?alt=sse"
        val headers = mapOf("x-goog-api-key" to apiKey)

        return flow {
            val activeThinking = thinkingConfig
            var yielded = false
            try {
                val payload = buildPayload(systemPrompt, userContext, frames, activeThinking)
                streamOnce(url, headers, payload).collect { chunk ->
                    yielded = true
                    emit(chunk)
                }
            } catch (e: ProviderException) {
                if (!yielded && e.statusCode == 400 && activeThinking != null) {
                    val fallbackPayload = buildPayload(systemPrompt, userContext, frames, thinking = null)
                    var fallbackYielded = false
                    streamOnce(url, headers, fallbackPayload).collect { chunk ->
                        if (chunk.isNotBlank()) fallbackYielded = true
                        emit(chunk)
                    }
                    if (fallbackYielded) {
                        thinkingConfig = null
                    }
                } else {
                    throw e
                }
            }
        }
    }

    private fun streamOnce(
        url: String,
        headers: Map<String, String>,
        payload: JsonObject
    ): Flow<String> = SseSupport.streamSse(
        client = client,
        url = url,
        headers = headers,
        payload = payload,
        providerName = name,
        requireApiKey = apiKey
    ) { data, sink ->
        parseSseEvent(data, sink)
    }

    internal fun buildPayload(
        systemPrompt: String,
        userContext: String,
        frames: List<ScreenFrame>,
        thinking: JsonObject? = thinkingConfig
    ): JsonObject = buildJsonObject {
        putJsonArray("contents") {
            addJsonObject {
                put("role", "user")
                putJsonArray("parts") {
                    for (frame in frames) {
                        addJsonObject {
                            putJsonObject("inline_data") {
                                put("mime_type", "image/jpeg")
                                put("data", SseSupport.encodeJpegBase64(frame))
                            }
                        }
                    }
                    if (userContext.isNotEmpty() || frames.isEmpty()) {
                        addJsonObject {
                            put("text", userContext)
                        }
                    }
                }
            }
        }
        putJsonObject("generationConfig") {
            put("maxOutputTokens", maxOutputTokens)
            put("temperature", 0.2)
            if (thinking != null) {
                put("thinkingConfig", thinking)
            }
        }
        if (systemPrompt.isNotBlank()) {
            putJsonObject("systemInstruction") {
                putJsonArray("parts") {
                    addJsonObject {
                        put("text", systemPrompt)
                    }
                }
            }
        }
    }

    internal fun parseSseEvent(data: String, sink: SseSupport.SseSink) {
        val trimmed = data.trim()
        if (trimmed.isEmpty()) return
        val ev = SseSupport.parseJsonObject(trimmed, name)
        if ("error" in ev) {
            val errObj = runCatching { ev["error"]?.jsonObject }.getOrNull()
            val status = errObj?.get("status")?.jsonPrimitive?.contentOrNull ?: "unknown"
            val detail = errObj?.get("message")?.jsonPrimitive?.contentOrNull
                ?.let { SseSupport.redactSecrets(it).take(200) }
                .orEmpty()
            throw ProviderException("Gemini error: $status" + if (detail.isNotEmpty()) ": $detail" else "")
        }

        val candidates = runCatching { ev["candidates"]?.jsonArray }.getOrNull() ?: return
        for (cand in candidates) {
            val parts = runCatching {
                cand.jsonObject["content"]?.jsonObject?.get("parts")?.jsonArray
            }.getOrNull() ?: continue
            for (part in parts) {
                val partObj = runCatching { part.jsonObject }.getOrNull() ?: continue
                val isThought = runCatching { partObj["thought"]?.jsonPrimitive?.booleanOrNull }.getOrNull() == true
                if (isThought) continue
                runCatching { partObj["text"]?.jsonPrimitive?.contentOrNull }.getOrNull()?.let(sink::emit)
            }
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        const val DEFAULT_MODEL = "gemini-2.5-flash"
        private val VERSION_RX = Regex("""gemini-(\d+)(?:\.(\d+))?""")

        fun defaultThinking(model: String): JsonObject? {
            val match = VERSION_RX.find(model)
            val major = match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 2
            val minor = match?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
            if (major >= 4) {
                if (listOf("live", "image", "tts", "embedding", "decision").any { it in model }) {
                    return null
                }
                return buildJsonObject { put("thinkingLevel", "low") }
            }
            if ("flash" !in model) return null
            if (major < 3) return buildJsonObject { put("thinkingBudget", 0) }
            if (major == 3 && minor >= 8) return buildJsonObject { put("thinkingLevel", "low") }
            return buildJsonObject { put("thinkingLevel", "minimal") }
        }
    }
}
