package ai.freefall.android

import ai.freefall.android.providers.AnthropicProvider
import ai.freefall.android.providers.FailoverProvider
import ai.freefall.android.providers.GeminiProvider
import ai.freefall.android.providers.LlmProvider
import ai.freefall.android.providers.ModelCatalog
import ai.freefall.android.providers.OpenAiCompatibleProvider
import ai.freefall.android.providers.OpenAiResponsesProvider
import ai.freefall.android.providers.OpenRouterProvider
import ai.freefall.android.providers.ProviderException
import ai.freefall.android.providers.RemoteBrainWsClient
import ai.freefall.android.storage.InMemoryKeyStorage
import ai.freefall.android.storage.ProviderKind
import ai.freefall.android.storage.ProviderProfile
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real-socket HTTP/SSE integration tests for all 4 VLM providers using [MockWebServer].
 */
class ProviderSseTest {

    @Test
    fun openAiResponsesStreamsDeltasOverSse() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"type\":\"response.output_text.delta\",\"delta\":\"press #1\\n\"}\n\n" +
                        "data: {\"type\":\"response.output_text.delta\",\"delta\":\"done \\\"ok\\\"\\n\"}\n\n" +
                        "data: {\"type\":\"response.completed\"}\n\n"
                )
        )
        server.start()
        try {
            val provider = OpenAiResponsesProvider(
                apiKey = "sk-test-1234567890",
                baseUrl = server.url("/v1").toString().trimEnd('/')
            )
            val chunks = provider.stream("sys", "ctx", emptyList()).toList()
            assertEquals(listOf("press #1\n", "done \"ok\"\n"), chunks)
            val req = server.takeRequest()
            assertEquals("Bearer sk-test-1234567890", req.getHeader("Authorization"))
            assertTrue(req.path?.endsWith("/v1/responses") == true)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun anthropicStreamsTextDeltasOverSse() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"click 10 20\\n\"}}\n\n" +
                        "data: {\"type\":\"message_stop\"}\n\n"
                )
        )
        server.start()
        try {
            val provider = AnthropicProvider(
                apiKey = "sk-ant-test-123456",
                baseUrl = server.url("/v1").toString().trimEnd('/')
            )
            val chunks = provider.stream("sys", "ctx", emptyList()).toList()
            assertEquals(listOf("click 10 20\n"), chunks)
            val req = server.takeRequest()
            assertEquals("sk-ant-test-123456", req.getHeader("x-api-key"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun geminiFallsBackWhenThinkingConfigReturns400() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"error\":{\"message\":\"thinkingConfig not supported\",\"status\":\"INVALID_ARGUMENT\"}}")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"done \\\"ok\\\"\\n\"}]}}]}\n\n"
                )
        )
        server.start()
        try {
            val provider = GeminiProvider(
                apiKey = "AIzaSyTestKey1234567890123456789012345",
                model = "gemini-2.5-flash",
                baseUrl = server.url("/v1beta").toString().trimEnd('/')
            )
            val chunks = provider.stream("sys", "ctx", emptyList()).toList()
            assertEquals(listOf("done \"ok\"\n"), chunks)
            assertEquals(2, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun openRouterRedactsSecretsOnHttpError() = runBlocking {
        val server = MockWebServer()
        val secretKey = "sk-or-v1-secret1234567890"
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"error\":{\"message\":\"Invalid key $secretKey\"}}")
        )
        server.start()
        try {
            val provider = OpenRouterProvider(
                apiKey = secretKey,
                baseUrl = server.url("/api/v1").toString().trimEnd('/')
            )
            var thrown: ProviderException? = null
            try {
                provider.stream("sys", "ctx", emptyList()).toList()
            } catch (e: ProviderException) {
                thrown = e
            }
            assertTrue(thrown != null)
            val msg = thrown?.message.orEmpty()
            assertTrue(msg.contains("401"))
            assertFalse(msg.contains(secretKey))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun openAiCompatibleAndModelCatalogWorkOverMockServer() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"data\":[{\"id\":\"z-model\"},{\"id\":\"a-model\"}]}")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"done \\\"ok\\\"\\n\"}}]}\n\n" +
                        "data: [DONE]\n\n"
                )
        )
        server.start()
        try {
            val base = server.url("/zen/v1").toString().trimEnd('/')
            val models = ModelCatalog.fetchModels(ProviderKind.CUSTOM, "kilo-key", base)
            assertEquals(listOf("a-model", "z-model"), models)

            val provider = OpenAiCompatibleProvider(apiKey = "kilo-key", model = models.first(), baseUrl = base)
            val chunks = provider.stream("sys", "ctx", emptyList()).toList()
            assertEquals(listOf("done \"ok\"\n"), chunks)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun normalizeEndpointBaseHandlesDomainsAndFullPaths() {
        assertEquals(
            "https://omni.moboperator.com/v1",
            OpenAiCompatibleProvider.normalizeEndpointBase("omni.moboperator.com")
        )
        assertEquals(
            "https://omni.moboperator.com/v1",
            OpenAiCompatibleProvider.normalizeEndpointBase("https://omni.moboperator.com/v1/chat/completions")
        )
        assertEquals(
            "http://192.168.1.10:20128/v1",
            OpenAiCompatibleProvider.normalizeEndpointBase("192.168.1.10:20128")
        )
    }

    @Test
    fun failoverProviderSwitchesOnRateLimitAndPersistsHealthyIndex() = runBlocking {
        val primary = object : LlmProvider {
            override val name = "primary:429"
            override fun stream(systemPrompt: String, userContext: String, frames: List<ai.freefall.android.capture.ScreenFrame>) = flow<String> {
                throw ProviderException("HTTP 429: rate limit exceeded", statusCode = 429)
            }
        }
        val backup = object : LlmProvider {
            override val name = "backup:ok"
            override fun stream(systemPrompt: String, userContext: String, frames: List<ai.freefall.android.capture.ScreenFrame>) = flow {
                emit("done \"ok\"\n")
            }
        }
        val events = mutableListOf<String>()
        val failover = FailoverProvider(listOf(primary, backup)) { from, to, _ ->
            events.add("$from->$to")
        }
        val chunks = failover.stream("sys", "ctx", emptyList()).toList()
        assertEquals(listOf("done \"ok\"\n"), chunks)
        assertEquals(listOf("primary:429->backup:ok"), events)
        assertEquals("backup:ok", failover.name)

        val store = InMemoryKeyStorage()
        store.saveProfile(ProviderProfile(id = "p1", label = "Omni", kindId = "custom", model = "m1", baseUrl = "https://a/v1", apiKey = "k1"))
        store.saveProfile(ProviderProfile(id = "p2", label = "Gem", kindId = "gemini", model = "gemini-2.5-flash", apiKey = "k2"))
        store.setActiveProfileId("p1")
        assertTrue(store.createFailoverProvider() is FailoverProvider)

        val encoded = RemoteBrainWsClient.encodeMediaFrame(kind = 1, ts = 1.5, seq = 42, payload = byteArrayOf(9, 8, 7))
        assertEquals(16, encoded.size)
        assertEquals(1.toByte(), encoded[0])
    }
}
