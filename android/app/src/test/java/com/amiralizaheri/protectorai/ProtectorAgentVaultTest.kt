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
import java.util.Base64

private class TestCipher : SecretCipher {
    override fun encrypt(plainText: String, aad: String): String =
        "test:" + aad.hashCode() + ":" + Base64.getEncoder().encodeToString(plainText.reversed().toByteArray(Charsets.UTF_8))

    override fun decrypt(cipherText: String, aad: String): String {
        val parts = cipherText.removePrefix("test:").split(':', limit = 2)
        require(parts.size == 2 && parts[0].toInt() == aad.hashCode()) { "AAD mismatch" }
        return String(Base64.getDecoder().decode(parts[1]), Charsets.UTF_8).reversed()
    }
}

class SecretIntentTest {
    @Test
    fun realSecretOpensSecureCardButExampleAndCodeDoNot() {
        assertTrue(SecretIntent.shouldOpenSecureCard("این رمز منه"))
        assertTrue(SecretIntent.shouldOpenSecureCard("توکن GitHub رو ذخیره کن"))
        assertTrue(SecretIntent.shouldOpenSecureCard("Secret Key من رو نگه دار"))
        assertFalse(SecretIntent.shouldOpenSecureCard("مثال ساختگی: کد تأیید من دو هزار و نهصده"))
        assertFalse(SecretIntent.shouldOpenSecureCard("کد تأیید من دو هزار و نهصده"))
        assertFalse(SecretIntent.shouldOpenSecureCard("کد پایتون import os"))
        assertEquals("Secret Key", SecretIntent.suggestedType("Secret Key من"))
        assertEquals("GitHub", SecretIntent.suggestedService("توکن GitHub"))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class SecureVaultTest {
    @Before
    fun cleanState() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.deleteDatabase("protector-ai.db")
        context.deleteDatabase("protector-secure-vault.db")
        File(context.filesDir, "workspace").deleteRecursively()
    }

    @Test
    fun vaultPersistsEncryptedAndMetadataNeverContainsSecret() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val secret = "real-secret-value-for-test"
        val vault = SecureVaultDatabase(context, TestCipher())
        val entry = vault.add("GitHub", "توکن", secret, service = "GitHub", username = "amir")
        assertEquals(secret, vault.useInternally(entry.id, "تست اتصال GitHub", userApproved = true))
        assertFalse(vault.entries().toString().contains(secret))
        assertFalse(vault.auditTrail().toString().contains(secret))
        val dbFile = context.getDatabasePath("protector-secure-vault.db")
        assertFalse(String(dbFile.readBytes(), Charsets.ISO_8859_1).contains(secret))
        vault.close()

        val reopened = SecureVaultDatabase(context, TestCipher())
        val found = reopened.findByTitle("GitHub")!!
        assertEquals("amir", found.username)
        assertEquals(secret, reopened.useInternally(found.id, "بازیابی پس از باز شدن دوباره", true))
        val backup = reopened.exportEncryptedBackup()
        assertFalse(backup.contains(secret))
        assertTrue(reopened.delete(found.id, userApproved = true))
        assertEquals(1, reopened.importEncryptedBackup(backup, userApproved = true))
        assertEquals(secret, reopened.useInternally(reopened.entries().single().id, "تست پشتیبان", true))
    }

    @Test
    fun vaultRequiresApprovalAndSecretNeverEntersNormalMemory() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val vault = SecureVaultDatabase(context, TestCipher())
        val entry = vault.add("Telegram", "توکن", "telegram-secret", service = "Telegram")
        try {
            vault.useInternally(entry.id, "بدون تأیید", userApproved = false)
            fail("باید تأیید لازم باشد")
        } catch (_: IllegalArgumentException) {
        }
        val database = ProtectorDatabase(context)
        val decision = database.recordExchange("این رمز منه: telegram-secret", "ذخیره شد", false)
        assertFalse(decision.storedMessage)
        assertEquals(0, database.messageCount())
        assertTrue(database.memories(MemoryStatus.ACTIVE).none { it.text.contains("telegram-secret") })
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class AgentMemoryTest {
    @Before
    fun cleanState() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.deleteDatabase("protector-ai.db")
        context.deleteDatabase("protector-secure-vault.db")
        File(context.filesDir, "workspace").deleteRecursively()
    }

    @Test
    fun workspaceWriteDiffUndoAndConfinementAreReal() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val database = ProtectorDatabase(context)
        val tools = WorkspaceTools(context, database)
        val change = tools.write("notes/test.txt", "سلام\nدنیا", approved = true)
        assertEquals("سلام\nدنیا", tools.read("notes/test.txt"))
        assertTrue(change.diff.contains("+ سلام"))
        assertTrue(tools.search("دنیا").contains("notes/test.txt"))
        assertTrue(tools.safeCommand("ls notes").contains("test.txt"))
        tools.undo(change, approved = true)
        assertFalse(File(tools.root, "notes/test.txt").exists())
        try {
            tools.read("../outside.txt")
            fail("مسیر بیرون از workspace باید رد شود")
        } catch (_: IllegalArgumentException) {
        }
        try {
            tools.safeCommand("rm -rf /")
            fail("فرمان خطرناک باید رد شود")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun foldersTriggersRelationsMultiSelectAndQueuePersistInMemory() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val database = ProtectorDatabase(context)
        database.recordExchange("یادت باشه پروژهٔ Protector AI حافظهٔ کد دارد", "ثبت شد", false)
        database.recordExchange("یادت باشه Build اندروید موفق شد", "ثبت شد", false)
        val memories = database.memories(MemoryStatus.ACTIVE)
        assertEquals(2, memories.size)
        val folder = database.createFolder("پروژه", "آبی")
        assertEquals(2, database.moveMemories(memories.map { it.id }, folder.id))
        assertTrue(database.memories(MemoryStatus.ACTIVE).all { it.folderId == folder.id })
        val first = memories.first()
        assertTrue(database.updateMemoryShape(first.id, folder.id, "کلیدواژهٔ خاص", triggerOnly = true))
        assertTrue(database.relevantMemories("پروژه چیست؟").none { it.id == first.id })
        assertTrue(database.relevantMemories("کلیدواژهٔ خاص پروژه").any { it.id == first.id })
        database.addRelation(memories[0].id, memories[1].id, "مرتبط با")
        assertTrue(database.relationMapText().contains("مرتبط با"))
        val queued = database.enqueue("کار تست", "فهرست فایل‌ها")
        assertEquals(queued.id, database.nextQueued()?.id)
        val engine = AgentEngine(context, database)
        assertTrue(engine.processNextQueued().contains("workspace"))
        assertEquals("تموم شد", database.queue().single().status)
        assertEquals(2, database.deleteMemories(memories.map { it.id }))
    }

    @Test
    fun extensionValidationAndMcpUseApproval() {
        assertTrue(
            ExtensionValidator.validate("MCP", "تست", "https://example.com/mcp", "{}")
                .contains("اعتبارسنجی")
        )
        try {
            ExtensionValidator.validate("افزونه", "بد", "", """{"command":"rm"}""")
            fail("کد دلخواه باید رد شود")
        } catch (_: IllegalArgumentException) {
        }
        var body = ""
        val client = McpHttpClient { _, requestBody ->
            body = requestBody
            HttpResult(200, """{"jsonrpc":"2.0","id":1,"result":{"tools":[]}}""")
        }
        assertTrue(client.listTools("https://example.com/mcp").contains("tools"))
        assertTrue(body.contains("tools"))
        try {
            client.callTool("https://example.com/mcp", "danger", "{}", approved = false)
            fail("MCP بدون تأیید باید رد شود")
        } catch (_: IllegalArgumentException) {
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class ResearchAndTokenUseTest {
    @Before
    fun cleanState() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.deleteDatabase("protector-ai.db")
        context.deleteDatabase("protector-secure-vault.db")
        File(context.filesDir, "workspace").deleteRecursively()
    }

    @Test
    fun researchParserAndClaimCheckUseSources() {
        val html = """
            <a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fa">Protector AI memory</a>
            <a class="result__snippet">Protector AI memory is user controlled.</a>
            <a class="result__a" href="https://example.org/b">Android memory</a>
            <a class="result__snippet">Android memory and Protector AI.</a>
        """.trimIndent()
        val hits = ResearchClient.parseSearchHtml(html)
        assertEquals(2, hits.size)
        assertEquals("https://example.com/a", hits[0].url)
        assertTrue(ResearchClient().claimCheck("Protector AI memory", hits).contains("چند منبع"))
    }

    @Test
    fun tokenFromVaultIsUsedInternallyWithFakeServerButNotSentToModelMemory() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val vault = SecureVaultDatabase(context, TestCipher())
        val entry = vault.add("GitHub", "توکن", "token-for-fake-server", service = "GitHub")
        val token = vault.useInternally(entry.id, "درخواست داخلی GitHub", userApproved = true)
        var authorization = ""
        val client = OpenAiCompatibleModelClient { _, headers, body ->
            authorization = headers["Authorization"].orEmpty()
            assertFalse(body.contains("token-for-fake-server"))
            HttpResult(200, """{"choices":[{"message":{"content":"پاسخ"}}]}""")
        }
        val answer = client.chat(
            ModelConfig("https://example.com/v1", "test", token, provider = ModelProviderId.CUSTOM),
            "سلام",
            listOf(
                MemoryRecord(
                    "1", "حافظهٔ کد پروژه", MemoryKind.CODE, MemoryStatus.ACTIVE,
                    MemorySensitivity.LOW, "تست", 1,
                )
            ),
        )
        assertEquals("پاسخ", answer)
        assertEquals("Bearer token-for-fake-server", authorization)
    }
}
