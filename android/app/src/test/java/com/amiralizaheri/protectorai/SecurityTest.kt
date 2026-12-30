package com.amiralizaheri.protectorai

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

class SafeUrlSecurityTest {
    @Test
    fun ssrfAndCredentialBypassesAreRejected() {
        val blocked = listOf(
            "https://localhost.evil.example/chat",
            "https://127.0.0.1@evil.example/chat",
            "https://user:pass@example.com/chat",
            "http://example.com/chat",
            "https://127.0.0.1/chat",
            "https://10.0.0.1/chat",
            "https://192.168.1.1/chat",
            "https://169.254.169.254/latest/meta-data",
            "https://[::1]/chat",
            "https://[fe80::1]/chat",
            "https://2130706433/chat",
            "https://0x7f000001/chat",
            "https://0177.0.0.1/chat",
            "https://service.local/chat",
            "https://example.com/chat?api_key=secret",
        )
        blocked.forEach { url ->
            try {
                SafeUrl.validateHttps(url, allowQuery = false, resolveDns = false)
                fail("باید رد شود: $url")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertEquals(
            "example.com",
            SafeUrl.validateHttps("https://example.com/chat", resolveDns = false).host,
        )
    }

    @Test
    fun modelEndpointsUseSafeUrlValidation() {
        listOf(
            "https://localhost.evil.example",
            "https://127.0.0.1@evil.example",
            "http://localhost:11434/v1",
        ).forEach { endpoint ->
            try {
                OpenAiCompatibleModelClient.workerChatUrl(endpoint)
                fail("Worker endpoint باید رد شود")
            } catch (_: IllegalArgumentException) {
            }
            try {
                OpenAiCompatibleModelClient.chatCompletionsUrl(endpoint)
                fail("model endpoint باید رد شود")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun sensitiveMemoriesAndFallbackNeedSeparateOptIn() {
        val sensitive = MemoryRecord(
            "s", "خاطرهٔ حساس فعال", MemoryKind.FACT, MemoryStatus.ACTIVE,
            MemorySensitivity.SENSITIVE, "تست", 1,
        )
        val low = sensitive.copy(id = "l", text = "خاطرهٔ کم‌خطر", sensitivity = MemorySensitivity.LOW)
        val defaultBody = OpenAiCompatibleModelClient.requestBody("m", "سلام", listOf(sensitive, low))
        assertFalse(defaultBody.contains("خاطرهٔ حساس فعال"))
        assertTrue(defaultBody.contains("کم"))
        val optedIn = OpenAiCompatibleModelClient.requestBody("m", "سلام", listOf(sensitive), true)
        assertTrue(optedIn.contains("خاطرهٔ حساس فعال"))

        val config = ModelConfig(
            workerSecret = "worker-test-secret",
            geminiApiKey = "gemini-test-key",
            allowFallback = false,
        )
        assertEquals(1, config.providerChain().size)
        assertEquals(2, config.copy(allowFallback = true).providerChain().size)
    }

    @Test
    fun serverErrorDetailIsNotStoredInAttempts() {
        val client = OpenAiCompatibleModelClient(
            transport = { _, _, _ -> HttpResult(500, """{"error":{"message":"secret-server-detail"}}""") },
        )
        try {
            client.chatWithProvider(ModelConfig(workerSecret = "worker-test-secret"), "سلام", emptyList())
            fail("باید خطا بدهد")
        } catch (error: ModelException) {
            assertFalse(error.message.orEmpty().contains("secret-server-detail"))
            assertEquals(500, error.statusCode)
            assertEquals("server", error.category)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class PrivateAndSecretPersistenceSecurityTest {
    @Before
    fun cleanState() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.deleteDatabase("protector-ai.db")
        context.deleteDatabase("protector-secure-vault.db")
        File(context.filesDir, "workspace").deleteRecursively()
    }

    @Test
    fun secretIsRedactedBeforeRunCardAndExtensionAndQueueRejectIt() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val database = ProtectorDatabase(context)
        val secret = "sk-1234567890abcdefghijklmnop"
        val result = AgentEngine(context, database).run("Code", "api_key=$secret", privateMode = false)
        assertFalse(result.answer.contains(secret))
        assertFalse(database.runs().toString().contains(secret))
        assertFalse(database.toolCards(result.runId).toString().contains(secret))
        try {
            database.enqueue("کار $secret", "فهرست فایل‌ها")
            fail("صف دارای راز باید رد شود")
        } catch (_: IllegalArgumentException) {
        }
        try {
            database.saveExtension("افزونه", "تست", "توضیح $secret", "", "{}")
            fail("افزونهٔ دارای راز باید رد شود")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun privateModeCannotUseQueueSubagentHandoffOrExtensions() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val database = ProtectorDatabase(context)
        try {
            database.enqueue("کار", "فهرست فایل‌ها", privateMode = true)
            fail("صف خصوصی باید رد شود")
        } catch (_: IllegalArgumentException) {
        }
        val result = AgentEngine(context, database).run("Code", "زیرایجنت: فهرست فایل‌ها", privateMode = true)
        assertTrue(result.answer.contains("حالت خصوصی"))
        assertTrue(database.queue().isEmpty())
        assertTrue(database.runs().isEmpty())
        try {
            database.saveExtension("مهارت", "تست", "توضیح", "", "{}", privateMode = true)
            fail("افزونهٔ خصوصی باید رد شود")
        } catch (_: IllegalArgumentException) {
        }
        database.enqueue("کار عمومی", "فهرست فایل‌ها")
        assertTrue(AgentEngine(context, database).processNextQueued(privateMode = true).contains("حالت خصوصی"))
        assertEquals("در صف", database.queue().single().status)
    }
}
