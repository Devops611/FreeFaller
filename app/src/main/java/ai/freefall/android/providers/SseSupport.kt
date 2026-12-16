package ai.freefall.android.providers

import ai.freefall.android.capture.ScreenFrame
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ProviderException(
    message: String,
    val statusCode: Int? = null,
    cause: Throwable? = null
) : RuntimeException(SseSupport.redactSecrets(message), cause)

/**
 * Shared OkHttp SSE + JSON + Base64 helper for all VLM provider adapters.
 * Pure-JVM (uses `java.util.Base64`, available on Android API 26+ and standard JVM).
 */
internal object SseSupport {
    val json: Json = Json { ignoreUnknownKeys = true }

    val defaultClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private const val ERROR_LIMIT = 200
    private const val REDACTED = "[redacted]"

    private val SECRET_PATTERNS: List<Pair<Regex, String>> = listOf(
        Regex("""\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=\-]{6,}""", RegexOption.IGNORE_CASE) to "$1 $REDACTED",
        Regex("""([?&;](?:key|api[_-]?key|apikey|access[_-]?token|token|secret)=)[^&\s"'<>]+""", RegexOption.IGNORE_CASE) to "$1$REDACTED",
        Regex("""((?:x-goog-api-key|x-api-key|api[_-]?key|access[_-]?token|authorization)"?\s*[:=]\s*"?)(?!Bearer\b|Basic\b)[^\s"',;&}]{6,}""", RegexOption.IGNORE_CASE) to "$1$REDACTED",
        Regex("""\bsk-[A-Za-z0-9_\-]{8,}""") to REDACTED,
        Regex("""\bAIza[0-9A-Za-z_\-]{30,}""") to REDACTED,
        Regex("""\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}""") to REDACTED
    )

    fun encodeJpegBase64(frame: ScreenFrame): String =
        Base64.getEncoder().encodeToString(frame.jpeg)

    fun jpegDataUrl(frame: ScreenFrame): String =
        "data:image/jpeg;base64,${encodeJpegBase64(frame)}"

    fun redactSecrets(text: String): String {
        var out = text
        for ((pattern, replacement) in SECRET_PATTERNS) {
            out = pattern.replace(out, replacement)
        }
        return out
    }

    fun extractErrorDetail(rawBody: String?): String {
        if (rawBody.isNullOrBlank()) return ""
        val extracted = runCatching {
            val root = json.parseToJsonElement(rawBody).jsonObject
            val errEl = root["error"] ?: root
            val errObj = when {
                errEl is JsonObject -> errEl
                else -> runCatching { errEl.jsonArray.firstOrNull()?.jsonObject }.getOrNull()
            }
            if (errObj != null) {
                val msg = errObj["message"]?.jsonPrimitive?.contentOrNull
                    ?: errObj["type"]?.jsonPrimitive?.contentOrNull
                    ?: errObj["status"]?.jsonPrimitive?.contentOrNull
                    ?: errObj.toString()
                val code = errObj["code"]?.jsonPrimitive?.contentOrNull
                    ?: errObj["status"]?.jsonPrimitive?.contentOrNull
                if (!code.isNullOrBlank() && code !in msg) "$msg ($code)" else msg
            } else {
                errEl.toString()
            }
        }.getOrElse { rawBody }
        return redactSecrets(extracted).trim().take(ERROR_LIMIT)
    }

    fun parseJsonObject(raw: String, providerLabel: String): JsonObject {
        return try {
            json.parseToJsonElement(raw).jsonObject
        } catch (e: Exception) {
            throw ProviderException("$providerLabel sent invalid JSON in SSE stream", cause = e)
        }
    }

    interface SseSink {
        fun emit(text: String)
        fun finish()
    }

    fun streamSse(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        payload: JsonObject,
        providerName: String,
        requireApiKey: String,
        onEvent: (data: String, sink: SseSink) -> Unit
    ): Flow<String> {
        if (requireApiKey.isBlank()) {
            return flow { throw ProviderException("Missing API key for $providerName") }
        }

        return callbackFlow {
            val completed = AtomicBoolean(false)
            val reqBuilder = Request.Builder()
                .url(url)
                .header("Accept", "text/event-stream")
                .header("Content-Type", "application/json")
            headers.forEach { (k, v) -> reqBuilder.header(k, v) }

            val request = reqBuilder
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()

            var eventSourceRef: EventSource? = null

            val sink = object : SseSink {
                override fun emit(text: String) {
                    if (text.isNotEmpty() && !completed.get()) {
                        trySend(text)
                    }
                }

                override fun finish() {
                    if (completed.compareAndSet(false, true)) {
                        eventSourceRef?.cancel()
                        close()
                    }
                }
            }

            val listener = object : EventSourceListener() {
                override fun onEvent(
                    eventSource: EventSource,
                    id: String?,
                    type: String?,
                    data: String
                ) {
                    if (completed.get()) return
                    try {
                        onEvent(data, sink)
                    } catch (e: ProviderException) {
                        if (completed.compareAndSet(false, true)) {
                            eventSource.cancel()
                            close(e)
                        }
                    } catch (e: Throwable) {
                        if (completed.compareAndSet(false, true)) {
                            eventSource.cancel()
                            close(ProviderException(e.message ?: "SSE parse failure", cause = e))
                        }
                    }
                }

                override fun onClosed(eventSource: EventSource) {
                    if (completed.compareAndSet(false, true)) {
                        close()
                    }
                }

                override fun onFailure(
                    eventSource: EventSource,
                    t: Throwable?,
                    response: Response?
                ) {
                    if (!completed.compareAndSet(false, true)) return
                    val code = response?.code
                    val host = runCatching { request.url.host }.getOrElse { "provider" }
                    val detail = extractErrorDetail(runCatching { response?.body?.string() }.getOrNull())
                    val msg = if (code != null) {
                        val base = "HTTP $code from $host"
                        when {
                            detail.isNotEmpty() -> "$base: $detail"
                            !t?.message.isNullOrBlank() -> "$base: ${t?.message}"
                            else -> base
                        }
                    } else {
                        t?.message?.takeIf { it.isNotBlank() } ?: "SSE connection failed ($host)"
                    }
                    close(ProviderException(msg, statusCode = code, cause = t))
                }
            }

            val es = EventSources.createFactory(client).newEventSource(request, listener)
            eventSourceRef = es

            awaitClose {
                completed.set(true)
                es.cancel()
            }
        }.buffer(Channel.UNLIMITED)
    }
}
