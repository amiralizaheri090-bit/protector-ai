package com.amiralizaheri.protectorai

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ModelProvidersTest {
    @Test
    fun cloudflarePresetUsesLargeDefaultModelAndOpenAiEndpoint() {
        val config = ModelConfig(
            provider = ModelProviderId.CLOUDFLARE,
            accountId = "account123456",
            apiKey = "cloudflare-test-token",
        )
        assertTrue(config.isConfigured)
        assertEquals(ModelProviders.CLOUDFLARE_DEFAULT_MODEL, config.effectiveModel)
        assertEquals(
            "https://api.cloudflare.com/client/v4/accounts/account123456/ai/v1",
            config.effectiveEndpoint,
        )
        assertEquals(10_000, ModelProviders.CLOUDFLARE_FREE_NEURONS_PER_DAY)

        var capturedUrl = ""
        var capturedHeaders: Map<String, String> = emptyMap()
        var capturedBody = ""
        val answer = OpenAiCompatibleModelClient { url, headers, body ->
            capturedUrl = url
            capturedHeaders = headers
            capturedBody = body
            HttpResult(200, """{"choices":[{"message":{"content":"پاسخ Cloudflare ساختگی"}}]}""")
        }.chatWithProvider(config, "سلام", emptyList())

        assertEquals("پاسخ Cloudflare ساختگی", answer.text)
        assertEquals(ModelProviderId.CLOUDFLARE, answer.provider)
        assertFalse(answer.usedFallback)
        assertEquals(
            "https://api.cloudflare.com/client/v4/accounts/account123456/ai/v1/chat/completions",
            capturedUrl,
        )
        assertEquals("Bearer cloudflare-test-token", capturedHeaders["Authorization"])
        assertEquals(
            ModelProviders.CLOUDFLARE_DEFAULT_MODEL,
            JSONObject(capturedBody).getString("model"),
        )
        assertFalse(capturedBody.contains("cloudflare-test-token"))
    }

    @Test
    fun cloudflareQuotaErrorIsClearAndFallbackRunsAutomatically() {
        val urls = mutableListOf<String>()
        val config = ModelConfig(
            provider = ModelProviderId.CLOUDFLARE,
            accountId = "account123456",
            apiKey = "cloudflare-test-token",
            fallbackEndpoint = "https://fallback.example/v1",
            fallbackModel = "fallback-model",
            fallbackApiKey = "fallback-test-key",
            allowFallback = true,
        )
        val answer = OpenAiCompatibleModelClient { url, _, _ ->
            urls += url
            if (url.contains("api.cloudflare.com")) {
                HttpResult(429, """{"error":{"message":"daily neuron quota exceeded"}}""")
            } else {
                HttpResult(200, """{"choices":[{"message":{"content":"پاسخ جایگزین"}}]}""")
            }
        }.chatWithProvider(config, "سلام", emptyList())

        assertEquals("پاسخ جایگزین", answer.text)
        assertTrue(answer.usedFallback)
        assertEquals(2, urls.size)
        assertTrue(answer.attempts.first().contains("quota"))
        assertFalse(answer.attempts.joinToString().contains("cloudflare-test-token"))
        assertFalse(answer.attempts.joinToString().contains("fallback-test-key"))
    }

    @Test
    fun cloudflareQuotaWithoutFallbackExplainsDailyLimit() {
        val config = ModelConfig(
            provider = ModelProviderId.CLOUDFLARE,
            accountId = "account123456",
            apiKey = "cloudflare-test-token",
        )
        try {
            OpenAiCompatibleModelClient { _, _, _ ->
                HttpResult(429, """{"error":{"message":"too many requests"}}""")
            }.chat(config, "سلام", emptyList())
            fail("باید خطای سهمیه داده می‌شد")
        } catch (error: ModelException) {
            assertTrue(error.message.orEmpty().contains("ده هزار Neuron"))
        }
    }

    @Test
    fun geminiPresetUsesGoogleAiStudioEndpointAndUserKeyOnlyInHeader() {
        val preset = ModelProviders.presets.single { it.id == ModelProviderId.GOOGLE_GEMINI }
        assertTrue(preset.usable)
        assertEquals(ModelProviders.GEMINI_DEFAULT_MODEL, preset.defaultModel)
        assertFalse(ModelProviders.presets.any { it.title.contains("GitHub Models") })

        var capturedUrl = ""
        var capturedHeaders: Map<String, String> = emptyMap()
        var capturedBody = ""
        val answer = OpenAiCompatibleModelClient { url, headers, body ->
            capturedUrl = url
            capturedHeaders = headers
            capturedBody = body
            HttpResult(200, """{"choices":[{"message":{"content":"پاسخ Gemini ساختگی"}}]}""")
        }.chatWithProvider(
            ModelConfig(
                provider = ModelProviderId.GOOGLE_GEMINI,
                geminiApiKey = "gemini-test-key",
            ),
            "سلام",
            emptyList(),
        )
        assertEquals("پاسخ Gemini ساختگی", answer.text)
        assertEquals(ModelProviderId.GOOGLE_GEMINI, answer.provider)
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
            capturedUrl,
        )
        assertEquals("Bearer gemini-test-key", capturedHeaders["Authorization"])
        assertEquals(ModelProviders.GEMINI_DEFAULT_MODEL, JSONObject(capturedBody).getString("model"))
        assertFalse(capturedBody.contains("gemini-test-key"))
    }

    @Test
    fun fallbackChainGoesCloudflareThenGeminiThenOpenAiCompatible() {
        val urls = mutableListOf<String>()
        val config = ModelConfig(
            provider = ModelProviderId.CLOUDFLARE,
            accountId = "account123456",
            apiKey = "cloudflare-test-token",
            geminiApiKey = "gemini-test-key",
            fallbackEndpoint = "https://openai-compatible.example/v1",
            fallbackModel = "openai-compatible-model",
            fallbackApiKey = "openai-test-key",
            allowFallback = true,
        )
        val answer = OpenAiCompatibleModelClient { url, _, _ ->
            urls += url
            when {
                url.contains("api.cloudflare.com") ->
                    HttpResult(429, """{"error":{"message":"neuron quota exceeded"}}""")
                url.contains("generativelanguage.googleapis.com") ->
                    HttpResult(500, """{"error":{"message":"temporary"}}""")
                else -> HttpResult(
                    200,
                    """{"choices":[{"message":{"content":"پاسخ OpenAI سازگار"}}]}""",
                )
            }
        }.chatWithProvider(config, "سلام", emptyList())
        assertEquals("پاسخ OpenAI سازگار", answer.text)
        assertEquals(ModelProviderId.CUSTOM, answer.provider)
        assertTrue(answer.usedFallback)
        assertEquals(3, urls.size)
        assertFalse(answer.attempts.joinToString().contains("test-key"))
        assertFalse(answer.attempts.joinToString().contains("test-token"))
    }

    @Test
    fun protectorWorkerIsDefaultReadyAndUsesChatEndpointWithSecretOnlyInHeader() {
        val config = ModelConfig(workerSecret = "worker-test-secret")
        assertEquals(ModelProviderId.PROTECTOR_WORKER, ModelProviders.presets.first().id)
        assertEquals("https://protector-ai.amiralizaheri090.workers.dev", config.effectiveEndpoint)
        assertEquals(ModelProviders.PROTECTOR_WORKER_MODEL, config.effectiveModel)
        assertTrue(config.isConfigured)
        var capturedUrl = ""; var capturedHeaders: Map<String,String> = emptyMap(); var capturedBody = ""
        val answer = OpenAiCompatibleModelClient { url, headers, body ->
            capturedUrl=url; capturedHeaders=headers; capturedBody=body
            HttpResult(200, """{"ok":true,"response":"پاسخ Worker ساختگی"}""")
        }.chatWithProvider(config, "سلام", emptyList())
        assertEquals("پاسخ Worker ساختگی", answer.text)
        assertEquals(ModelProviderId.PROTECTOR_WORKER, answer.provider)
        assertEquals("https://protector-ai.amiralizaheri090.workers.dev/chat", capturedUrl)
        assertEquals("Bearer worker-test-secret", capturedHeaders["Authorization"])
        val json=JSONObject(capturedBody)
        assertEquals(ModelProviders.PROTECTOR_WORKER_MODEL, json.getString("model"))
        assertEquals("user", json.getJSONArray("messages").getJSONObject(1).getString("role"))
        assertEquals("سلام", json.getJSONArray("messages").getJSONObject(1).getString("content"))
        assertFalse(capturedBody.contains("worker-test-secret"))
        assertFalse(answer.attempts.joinToString().contains("worker-test-secret"))
    }

    @Test
    fun protectorWorkerParsesOpenAiChoicesAndResultResponse() {
        assertEquals("الف", OpenAiCompatibleModelClient.parseWorkerResponse("""{"choices":[{"message":{"content":"الف"}}]}"""))
        assertEquals("ب", OpenAiCompatibleModelClient.parseWorkerResponse("""{"result":{"response":"ب"}}"""))
    }

    @Test
    fun protectorWorkerAuthErrorIsClearAndDoesNotLeakSecret() {
        try {
            OpenAiCompatibleModelClient { _,_,_ -> HttpResult(401, """{"error":"unauthorized"}""") }
                .chat(ModelConfig(workerSecret="worker-test-secret"), "سلام", emptyList())
            fail("باید خطای احراز هویت داده می‌شد")
        } catch (error: ModelException) {
            assertTrue(error.message.orEmpty().contains("PROTECTOR_API_KEY"))
            assertFalse(error.message.orEmpty().contains("worker-test-secret"))
        }
    }

    @Test
    fun protectorWorkerWithoutSecretExplainsOnlyManualStep() {
        assertFalse(ModelConfig().isConfigured)
        try {
            OpenAiCompatibleModelClient { _,_,_ -> HttpResult(200, "{}") }
                .chat(ModelConfig(), "سلام", emptyList())
            fail("باید نبود Secret گزارش می‌شد")
        } catch (error: ModelException) {
            assertTrue(error.message.orEmpty().contains("فقط Secret خودت"))
        }
    }
}
