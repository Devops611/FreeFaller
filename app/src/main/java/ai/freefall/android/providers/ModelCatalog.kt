package ai.freefall.android.providers

import ai.freefall.android.storage.ProviderKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Auto-detects available models from any supported provider's `/models` endpoint
 * (OpenAI, Anthropic, Gemini, OpenRouter, OpenCode, Kilo, or any OpenAI-compatible gateway).
 */
object ModelCatalog {

    suspend fun fetchModels(
        provider: ProviderKind,
        apiKey: String,
        baseUrl: String,
        client: OkHttpClient = SseSupport.defaultClient
    ): List<String> = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/')
        if (cleanBase.isEmpty()) throw ProviderException("Base URL is empty")

        val reqBuilder = Request.Builder().get()
        when (provider) {
            ProviderKind.GEMINI -> {
                if (apiKey.isBlank()) throw ProviderException("Enter a Gemini API key first")
                reqBuilder
                    .url("$cleanBase/models")
                    .header("x-goog-api-key", apiKey.trim())
            }
            ProviderKind.ANTHROPIC -> {
                if (apiKey.isBlank()) throw ProviderException("Enter an Anthropic API key first")
                reqBuilder
                    .url("$cleanBase/models")
                    .header("x-api-key", apiKey.trim())
                    .header("anthropic-version", AnthropicProvider.API_VERSION)
            }
            ProviderKind.OPENAI, ProviderKind.OPENROUTER, ProviderKind.CUSTOM -> {
                val modelsUrl = if (cleanBase.endsWith("/models")) cleanBase else "$cleanBase/models"
                reqBuilder.url(modelsUrl)
                if (apiKey.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${apiKey.trim()}")
                }
            }
        }

        val request = reqBuilder.build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val detail = SseSupport.extractErrorDetail(body)
                val host = runCatching { request.url.host }.getOrElse { "provider" }
                throw ProviderException(
                    "HTTP ${response.code} from $host" + if (detail.isNotEmpty()) ": $detail" else "",
                    statusCode = response.code
                )
            }
            parseModelsJson(provider, body)
        }
    }

    internal fun parseModelsJson(provider: ProviderKind, rawJson: String): List<String> {
        val root = runCatching { SseSupport.json.parseToJsonElement(rawJson).jsonObject }
            .getOrElse { throw ProviderException("Invalid /models JSON response") }

        val ids = linkedSetOf<String>()
        if (provider == ProviderKind.GEMINI) {
            val arr = runCatching { root["models"]?.jsonArray }.getOrNull() ?: emptyList()
            for (el in arr) {
                val name = runCatching { el.jsonObject["name"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                if (!name.isNullOrBlank()) {
                    ids.add(name.removePrefix("models/"))
                }
            }
        } else {
            val arr = runCatching { root["data"]?.jsonArray ?: root["models"]?.jsonArray }.getOrNull() ?: emptyList()
            for (el in arr) {
                val obj = runCatching { el.jsonObject }.getOrNull() ?: continue
                val id = runCatching {
                    obj["id"]?.jsonPrimitive?.contentOrNull
                        ?: obj["name"]?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                if (!id.isNullOrBlank()) {
                    ids.add(id.removePrefix("models/"))
                }
            }
        }
        return ids.toList().sorted()
    }
}
