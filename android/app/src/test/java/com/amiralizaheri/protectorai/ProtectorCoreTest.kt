package com.amiralizaheri.protectorai

import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class MemoryPolicyTest {
    @Test
    fun persianNormalizationFindsArabicAndDiacriticForms() {
        assertEquals(
            MemoryPolicy.normalize("مِهدی كتاب ۱۲"),
            MemoryPolicy.normalize("مهدي کتاب 12"),
        )
    }

    @Test
    fun secretsAndSensitiveTextAreClassified() {
        assertEquals(
            MemorySensitivity.SECRET,
            MemoryPolicy.sensitivity("api_key=super-secret-value"),
        )
        assertEquals(
            MemorySensitivity.SENSITIVE,
            MemoryPolicy.sensitivity("یادت باشه داروی سلامتی من مهمه"),
        )
    }

    @Test
    fun codeMemoryIsRecognizedWithoutRememberCommand() {
        val text = "در پروژهٔ Protector AI، Build اندروید با Gradle اجرا شد"
        assertEquals(MemoryKind.CODE, MemoryPolicy.kind(text))
        assertEquals(text, MemoryPolicy.candidate(text))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProtectorDatabaseTest {
    @Test
    fun privateModeStoresNothing() {
        val db = ProtectorDatabase(ApplicationProvider.getApplicationContext())
        val decision = db.recordExchange("یادت باشه رنگ مورد علاقه‌ام آبیه", "چشم", true)
        assertFalse(decision.storedMessage)
        assertEquals(0, db.messageCount())
        assertTrue(db.memories(MemoryStatus.ACTIVE).isEmpty())
    }

    @Test
    fun lowRiskCodeAndSensitiveProposalAreStoredSeparately() {
        val db = ProtectorDatabase(ApplicationProvider.getApplicationContext())
        db.recordExchange("یادت باشه اسم پروژه Protector AI است", "ثبت شد", false)
        db.recordExchange("در پروژه، تست Build اندروید موفق شد", "ثبت شد", false)
        db.recordExchange("یادت باشه داروی سلامتی من مهمه", "ثبت شد", false)

        assertEquals(2, db.memories(MemoryStatus.ACTIVE).size)
        assertEquals(1, db.memories(MemoryStatus.PROPOSAL).size)
        assertEquals(1, db.memories(MemoryStatus.ACTIVE, "بیلد").size + db.memories(MemoryStatus.ACTIVE, "Build").size)
        assertTrue(db.relevantMemories("وضعیت Build پروژه چیه؟").isNotEmpty())

        val proposal = db.memories(MemoryStatus.PROPOSAL).single()
        assertTrue(db.approve(proposal.id))
        assertEquals(3, db.memories(MemoryStatus.ACTIVE).size)
        assertTrue(db.deleteMemory(proposal.id))
        assertEquals(2, db.memories(MemoryStatus.ACTIVE).size)
    }

    @Test
    fun secretExchangeIsRejected() {
        val db = ProtectorDatabase(ApplicationProvider.getApplicationContext())
        val decision = db.recordExchange("api_key=do-not-store-this", "نباید ذخیره بشه", false)
        assertFalse(decision.storedMessage)
        assertEquals(0, db.messageCount())
    }
}

class ModelClientTest {
    @Test
    fun endpointNormalizationAndHttpsRequirement() {
        assertEquals(
            "https://example.com/v1/chat/completions",
            OpenAiCompatibleModelClient.chatCompletionsUrl("https://example.com/v1/"),
        )
        assertEquals(
            "https://example.com/v1/chat/completions",
            OpenAiCompatibleModelClient.chatCompletionsUrl("https://example.com/v1/chat/completions"),
        )
    }

    @Test
    fun fakeServerReceivesCodeMemoryButNotProposalOrSecret() {
        var capturedUrl = ""
        var capturedHeaders: Map<String, String> = emptyMap()
        var capturedBody = ""
        val client = OpenAiCompatibleModelClient { url, headers, body ->
            capturedUrl = url
            capturedHeaders = headers
            capturedBody = body
            HttpResult(
                200,
                """{"choices":[{"message":{"role":"assistant","content":"پاسخ آزمایشی مدل"}}]}""",
            )
        }
        val memories = listOf(
            MemoryRecord("1", "Build اندروید موفق شد", MemoryKind.CODE, MemoryStatus.ACTIVE, MemorySensitivity.LOW, "تست", 1),
            MemoryRecord("2", "پیشنهاد حساس", MemoryKind.FACT, MemoryStatus.PROPOSAL, MemorySensitivity.SENSITIVE, "تست", 2),
            MemoryRecord("3", "api_key=secret", MemoryKind.CODE, MemoryStatus.ACTIVE, MemorySensitivity.SECRET, "تست", 3),
        )
        val answer = client.chat(
            ModelConfig("https://example.com/v1", "test-model", "test-key"),
            "وضعیت پروژه چیه؟",
            memories,
        )
        assertEquals("پاسخ آزمایشی مدل", answer)
        assertEquals("https://example.com/v1/chat/completions", capturedUrl)
        assertEquals("Bearer test-key", capturedHeaders["Authorization"])
        val system = JSONObject(capturedBody)
            .getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(system.contains("حافظهٔ کد"))
        assertTrue(system.contains("Build اندروید موفق شد"))
        assertFalse(system.contains("پیشنهاد حساس"))
        assertFalse(system.contains("api_key=secret"))
    }

    @Test(expected = ModelException::class)
    fun emptyModelResponseIsAnError() {
        OpenAiCompatibleModelClient.parseResponse("""{"choices":[{"message":{"content":""}}]}""")
    }
}


class LocalModelServerTest {
    @Test
    fun realHttpTransportTalksToLocalFakeModelServer() {
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        var received = ""
        val thread = Thread {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                val buffer = ByteArray(65536)
                var total = 0
                while (!String(buffer, 0, total, Charsets.UTF_8).contains("\r\n\r\n")) {
                    val read = input.read(buffer, total, buffer.size - total)
                    if (read <= 0) break
                    total += read
                }
                val header = String(buffer, 0, total, Charsets.UTF_8)
                val contentLength = Regex("Content-Length: (\\d+)", RegexOption.IGNORE_CASE)
                    .find(header)?.groupValues?.get(1)?.toInt() ?: 0
                val bodyStart = header.indexOf("\r\n\r\n") + 4
                while (total - bodyStart < contentLength) {
                    val read = input.read(buffer, total, buffer.size - total)
                    if (read <= 0) break
                    total += read
                }
                received = String(buffer, 0, total, Charsets.UTF_8)
                val responseBody = """{"choices":[{"message":{"content":"پاسخ سرور ساختگی محلی"}}]}"""
                    .toByteArray(Charsets.UTF_8)
                val responseHeader = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/json; charset=utf-8\r\n" +
                    "Content-Length: ${responseBody.size}\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().use { output ->
                    output.write(responseHeader.toByteArray(Charsets.UTF_8))
                    output.write(responseBody)
                }
            }
        }
        thread.start()
        try {
            val answer = OpenAiCompatibleModelClient().chat(
                ModelConfig("http://127.0.0.1:${server.localPort}/v1", "local-test-model"),
                "سلام",
                emptyList(),
            )
            thread.join(5000)
            assertEquals("پاسخ سرور ساختگی محلی", answer)
            assertTrue(received.contains("POST /v1/chat/completions"))
            assertTrue(received.contains("local-test-model"))
        } finally {
            server.close()
        }
    }
}
