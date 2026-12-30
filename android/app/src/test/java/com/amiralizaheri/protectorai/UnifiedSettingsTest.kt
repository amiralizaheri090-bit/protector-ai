package com.amiralizaheri.protectorai

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class UnifiedSettingsTest {
    @Test
    fun appSettingsSaveIsPersistentAndVerifiedByReload() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = AppSettingsStore(context)
        val wanted = AppSettingsState(
            themeMode = ThemeMode.DARK,
            accentColor = AccentColor.PURPLE,
            highContrast = true,
            fontScalePercent = 130,
            compactLayout = true,
            privateModeByDefault = true,
            automaticMemory = false,
            autoUpdateCheck = true,
            updateManifestUrl = "https://example.com/protector/update.json",
            updateCheckIntervalHours = 12,
            ttsRatePercent = 125,
            ttsPitchPercent = 75,
        )
        val saved = store.save(wanted)
        assertEquals(wanted, saved)
        assertEquals(wanted, AppSettingsStore(context).load())
    }

    @Test
    fun modelSettingsSaveReloadsFromStorage() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val settings = ModelSettings(context)
        val saved = settings.save(
            ModelConfig(
                provider = ModelProviderId.CUSTOM,
                fallbackEndpoint = "https://example.com/v1",
                fallbackModel = "test-model",
                allowFallback = true,
            )
        )
        assertEquals(ModelProviderId.CUSTOM, saved.provider)
        assertEquals("https://example.com/v1", saved.fallbackEndpoint)
        assertEquals("test-model", ModelSettings(context).load().fallbackModel)
        assertTrue(ModelSettings(context).load().allowFallback)
    }

    @Test
    fun importMainAndCodeMemoriesAreRealDedupedAndSecretSafe() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = ProtectorDatabase(context)
        val mainEntries = MemoryImportParser.parse(
            """
            # حافظهٔ اصلی
            - نام پروژهٔ کاربر Protector AI است
            - داروی سلامتی کاربر مهم است
            - api_key=<redacted>
            """.trimIndent(),
            MemoryImportTarget.MAIN,
        )
        val main = db.importMemories(mainEntries, MemoryKind.FACT, "Import Memory: تست")
        assertEquals(1, main.importedActive)
        assertEquals(1, main.importedProposals)
        assertEquals(1, main.rejectedSecrets)
        assertTrue(db.memories(MemoryStatus.ACTIVE).any { it.text.contains("Protector AI") })
        assertFalse(db.memories(MemoryStatus.ACTIVE).any { it.text.contains("secret-value") })

        val duplicate = db.importMemories(mainEntries, MemoryKind.FACT, "Import Memory: تست دوباره")
        assertEquals(2, duplicate.duplicates)
        assertEquals(0, duplicate.importedTotal)

        val codeEntries = MemoryImportParser.parse(
            """{"rules":["همیشه تست واقعی بگیر","قبل از Push، Lint و Build را اجرا کن"]}""",
            MemoryImportTarget.CODE,
        )
        val code = db.importMemories(codeEntries, MemoryKind.CODE, "Import Memory: حافظهٔ کد")
        assertEquals(2, code.importedActive)
        val relevant = db.relevantMemories("سلام، امروز چطوری؟", limit = 12)
        assertTrue(relevant.any { it.kind == MemoryKind.CODE && it.text.contains("تست واقعی") })

        val body = OpenAiCompatibleModelClient.requestBody("test-model", "سلام", relevant)
        assertTrue(body.contains("حافظهٔ کد، قانون یا نکتهٔ کد"))
        assertTrue(body.contains("همیشه تست واقعی بگیر"))
        assertTrue(body.contains("حافظهٔ اصلی یا بلندمدت"))
    }

    @Test
    fun secureMemoryRejectsPlaintextImport() {
        try {
            MemoryImportParser.parse("token = plaintext", MemoryImportTarget.SECURE)
            fail("حافظهٔ امن نباید Import متنی بگیرد")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun connectorIsSeparateFromExtensionsAndVerifiedAfterSave() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = ProtectorDatabase(context)
        val connector = db.saveConnector(
            name = "GitHub شخصی",
            service = "GitHub",
            endpoint = "https://api.github.com/user",
            authReference = "توکن GitHub",
            permissions = "فقط خواندن مشخصات",
        )
        assertEquals(listOf(connector), db.connectors())
        assertTrue(db.extensions().isEmpty())
        assertTrue(db.setConnectorEnabled(connector.id, true))
        assertTrue(db.connectors().single().enabled)
        assertTrue(db.updateConnectorTestResult(connector.id, "وصل شد؛ پاسخ 200 بود."))
        assertEquals("وصل شد؛ پاسخ 200 بود.", db.connectors().single().lastTestResult)
        assertTrue(db.deleteConnector(connector.id))
        assertTrue(db.connectors().isEmpty())
    }

    @Test
    fun connectorRejectsSecretValueInsteadOfVaultReference() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = ProtectorDatabase(context)
        try {
            db.saveConnector(
                name = "بد",
                service = "Example",
                endpoint = "https://example.com",
                authReference = "api_key=<redacted>",
                permissions = "خواندن",
            )
            fail("کانکتور نباید مقدار راز ذخیره کند")
        } catch (_: IllegalArgumentException) {
        }
    }
}

class UpdateCheckerTest {
    @Test
    fun updateManifestAndScheduleAreValidated() {
        val info = UpdateChecker.check(
            manifestUrl = "https://example.com/update.json",
            currentVersionCode = 2,
            transport = UpdateTransport {
                HttpResult(
                    200,
                    """{"versionCode":3,"versionName":"0.3.0","apkUrl":"https://example.com/protector.apk","notes":"نسخهٔ تازه"}""",
                )
            },
        )
        assertEquals(3L, info?.versionCode)
        assertEquals("0.3.0", info?.versionName)

        val state = AppSettingsState(
            autoUpdateCheck = true,
            updateCheckIntervalHours = 6,
            lastUpdateCheckAt = 1_000L,
        )
        assertFalse(UpdateChecker.shouldCheck(state, 1_000L + 60_000L))
        assertTrue(UpdateChecker.shouldCheck(state, 1_000L + 6L * 60L * 60L * 1000L))
        assertTrue(UpdateChecker.shouldCheck(state.copy(autoUpdateCheck = false), 1_000L, force = true))
    }

    @Test
    fun olderUpdateIsNotOffered() {
        val info = UpdateChecker.check(
            manifestUrl = "https://example.com/update.json",
            currentVersionCode = 5,
            transport = UpdateTransport {
                HttpResult(
                    200,
                    """{"versionCode":5,"versionName":"0.2.0","apkUrl":"https://example.com/protector.apk"}""",
                )
            },
        )
        assertEquals(null, info)
    }
}
