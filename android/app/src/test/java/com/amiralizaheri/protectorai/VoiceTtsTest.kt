package com.amiralizaheri.protectorai

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class VoiceTtsTest {
    @Test
    fun onlyDilaraAndFaridExist() {
        assertEquals(2, ProtectorVoice.entries.size)
        assertEquals("fa-IR-DilaraNeural", ProtectorVoice.DILARA.voiceId)
        assertEquals("دل‌آرا", ProtectorVoice.DILARA.persianName)
        assertEquals("زن", ProtectorVoice.DILARA.genderLabel)
        assertEquals("fa-IR-FaridNeural", ProtectorVoice.FARID.voiceId)
        assertEquals("فرید", ProtectorVoice.FARID.persianName)
        assertEquals("مرد", ProtectorVoice.FARID.genderLabel)
        assertEquals("صدای زن، دل‌آرا", ProtectorVoice.DILARA.selectionLabel)
        assertEquals("صدای مرد، فرید", ProtectorVoice.FARID.selectionLabel)
    }

    @Test
    fun voiceSelectionPersistsAndIsVerifiedByReload() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = AppSettingsStore(context)
        val saved = store.save(AppSettingsState(ttsVoice = ProtectorVoice.FARID))
        assertEquals(ProtectorVoice.FARID, saved.ttsVoice)
        assertEquals(ProtectorVoice.FARID, AppSettingsStore(context).load().ttsVoice)
        val back = store.save(AppSettingsState(ttsVoice = ProtectorVoice.DILARA))
        assertEquals(ProtectorVoice.DILARA, back.ttsVoice)
        assertEquals(ProtectorVoice.DILARA, AppSettingsStore(context).load().ttsVoice)
    }

    @Test
    fun mixedPersianEnglishTextChunksWithoutLosingWords() {
        val text = "داداشِ غیورم، پروژهٔ ویژهٔ Protector AI امروز آماده شد و ما با " +
            "Artificial Intelligence دربارهٔ آیندهٔ صدای فارسی حرف می‌زنیم؛ بعدش هم می‌گیم: " +
            "This single voice should sound natural in both Persian and English."
        val chunks = SpeechText.chunks(text)
        assertEquals(1, chunks.size)
        assertTrue(chunks[0].contains("Protector AI"))
        assertTrue(chunks[0].contains("Artificial Intelligence"))
        assertTrue(chunks[0].contains("This single voice"))

        val long = (1..40).joinToString(" ") { "جملهٔ شمارهٔ $it دربارهٔ Protector AI است." }
        val parts = SpeechText.chunks(long)
        assertTrue(parts.size > 1)
        assertTrue(parts.all { it.length <= SpeechText.MAX_CHUNK_CHARS })
        assertEquals(long.replace(Regex("\\s+"), " "), parts.joinToString(" "))
    }

    @Test
    fun markdownIsCleanedForSpeechAndCacheKeyIsStablePerVoice() {
        val cleaned = SpeechText.cleanForSpeech("## سلام **داداش** [لینک](https://example.com)")
        assertEquals("سلام داداش لینک", cleaned)
        val a = SpeechText.cacheKey(ProtectorVoice.DILARA, 100, 100, "سلام")
        val b = SpeechText.cacheKey(ProtectorVoice.DILARA, 100, 100, "سلام")
        val c = SpeechText.cacheKey(ProtectorVoice.FARID, 100, 100, "سلام")
        assertEquals(a, b)
        assertTrue(a != c)
        assertTrue(a.endsWith(".mp3"))
    }
}
