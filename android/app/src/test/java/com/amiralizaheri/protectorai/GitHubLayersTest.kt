package com.amiralizaheri.protectorai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GitHubLayersTest {
    @Test
    fun layerOrderIsEnforced() {
        assertFalse(GitHubLayerOrder.canEnableConnector(false))
        assertTrue(GitHubLayerOrder.canEnableConnector(true))
        assertFalse(GitHubLayerOrder.canEnableDeep(true, false))
        assertTrue(GitHubLayerOrder.canEnableDeep(true, true))
        try {
            GitHubLayerOrder.validate(AppSettingsState(githubConnectorEnabled = true))
            fail("connector without plugin must fail")
        } catch (_: IllegalArgumentException) {
        }
        GitHubLayerOrder.validate(
            AppSettingsState(
                githubPluginEnabled = true,
                githubConnectorEnabled = true,
                githubDeepEnabled = true,
            )
        )
    }

    @Test
    fun updateManifestParsesChangelogSections() {
        val info = UpdateChecker.parseManifest(
            """
            {
              "versionCode": 7,
              "versionName": "0.4.0",
              "apkUrl": "https://github.com/amiralizaheri090-bit/protector-ai/releases/download/v0.4.0/protector-ai-v0.4.0.apk",
              "notes": "یادداشت",
              "sha256": "${"a".repeat(64)}",
              "added": ["دکمهٔ به‌روزرسانی بالای منوی ناوبری"],
              "fixed": ["خطای نمونه"],
              "remaining": ["سرور کامپیوتر خصوصی"],
              "unchanged": ["دل‌آرا و فرید سر جایشان مانده‌اند"],
              "limitations": ["نصب بی‌اجازه انجام نمی‌شود"],
              "simpleExplanation": "ساده",
              "technicalExplanation": "تخصصی"
            }
            """.trimIndent()
        )
        assertEquals(listOf("دکمهٔ به‌روزرسانی بالای منوی ناوبری"), info.added)
        assertEquals(listOf("سرور کامپیوتر خصوصی"), info.remaining)
        assertEquals("ساده", info.simpleExplanation)
        assertEquals("تخصصی", info.technicalExplanation)
    }
}
