package com.amiralizaheri.protectorai

import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class VoiceTtsTest {
    @Test
    fun fourApprovedVoicesAndDeviceTtsExist() {
        assertEquals(5, ProtectorVoice.entries.size)
        assertEquals(
            listOf(
                ProtectorVoice.DILARA,
                ProtectorVoice.FARID,
                ProtectorVoice.SHAHAB,
                ProtectorVoice.MAHTAB,
                ProtectorVoice.SYSTEM_TTS,
            ),
            ProtectorVoice.entries,
        )
        assertEquals("shahab", ProtectorVoice.SHAHAB.voiceId)
        assertEquals("شهاب", ProtectorVoice.SHAHAB.persianName)
        assertEquals("مرد", ProtectorVoice.SHAHAB.genderLabel)
        assertTrue(ProtectorVoice.SHAHAB.usesAlphaApi)
        assertEquals("صدای مرد، شهاب", ProtectorVoice.SHAHAB.selectionLabel)
        assertEquals("mahtab", ProtectorVoice.MAHTAB.voiceId)
        assertEquals("مهتاب", ProtectorVoice.MAHTAB.persianName)
        assertEquals("زن", ProtectorVoice.MAHTAB.genderLabel)
        assertTrue(ProtectorVoice.MAHTAB.usesAlphaApi)
        assertEquals("صدای زن، مهتاب", ProtectorVoice.MAHTAB.selectionLabel)
        assertEquals("fa-IR-DilaraNeural", ProtectorVoice.DILARA.voiceId)
        assertEquals("دل‌آرا", ProtectorVoice.DILARA.persianName)
        assertEquals("زن", ProtectorVoice.DILARA.genderLabel)
        assertEquals("fa-IR-FaridNeural", ProtectorVoice.FARID.voiceId)
        assertEquals("فرید", ProtectorVoice.FARID.persianName)
        assertEquals("مرد", ProtectorVoice.FARID.genderLabel)
        assertEquals("صدای زن، دل‌آرا", ProtectorVoice.DILARA.selectionLabel)
        assertEquals("صدای مرد، فرید", ProtectorVoice.FARID.selectionLabel)
        assertFalse(ProtectorVoice.DILARA.usesAlphaApi)
        assertFalse(ProtectorVoice.FARID.usesAlphaApi)
        assertEquals("Charon", ProtectorVoice.SHAHAB.geminiVoiceName)
        assertEquals("Kore", ProtectorVoice.MAHTAB.geminiVoiceName)
        assertEquals(null, ProtectorVoice.DILARA.geminiVoiceName)
        assertEquals(null, ProtectorVoice.FARID.geminiVoiceName)
        assertEquals("android-system-tts", ProtectorVoice.SYSTEM_TTS.voiceId)
        assertEquals("TTS داخلی گوشی", ProtectorVoice.SYSTEM_TTS.persianName)
        assertEquals("TTS داخلی گوشی", ProtectorVoice.SYSTEM_TTS.selectionLabel)
        assertTrue(ProtectorVoice.SYSTEM_TTS.isSystemTts)
        assertFalse(ProtectorVoice.SYSTEM_TTS.usesAlphaApi)
        assertEquals(null, ProtectorVoice.SYSTEM_TTS.geminiVoiceName)
        assertFalse(ProtectorVoice.DILARA.isSystemTts)
        assertFalse(ProtectorVoice.FARID.isSystemTts)
        assertFalse(ProtectorVoice.SHAHAB.isSystemTts)
        assertFalse(ProtectorVoice.MAHTAB.isSystemTts)
        assertEquals("gemini-3.8-flash-tts", ProtectorVoicePlayer.GEMINI_TTS_MODEL)
    }

    @Test
    fun voiceSelectionPersistsAndIsVerifiedByReload() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = AppSettingsStore(context)
        val saved = store.save(AppSettingsState(ttsVoice = ProtectorVoice.FARID))
        assertEquals(ProtectorVoice.FARID, saved.ttsVoice)
        assertEquals(ProtectorVoice.FARID, AppSettingsStore(context).load().ttsVoice)
        val shahab = store.save(AppSettingsState(ttsVoice = ProtectorVoice.SHAHAB))
        assertEquals(ProtectorVoice.SHAHAB, AppSettingsStore(context).load().ttsVoice)
        val mahtab = store.save(AppSettingsState(ttsVoice = ProtectorVoice.MAHTAB))
        assertEquals(ProtectorVoice.MAHTAB, AppSettingsStore(context).load().ttsVoice)
        val systemTts = store.save(AppSettingsState(ttsVoice = ProtectorVoice.SYSTEM_TTS))
        assertEquals(ProtectorVoice.SYSTEM_TTS, systemTts.ttsVoice)
        assertEquals(ProtectorVoice.SYSTEM_TTS, AppSettingsStore(context).load().ttsVoice)
        val back = store.save(AppSettingsState(ttsVoice = ProtectorVoice.DILARA))
        assertEquals(ProtectorVoice.DILARA, back.ttsVoice)
        assertEquals(ProtectorVoice.DILARA, AppSettingsStore(context).load().ttsVoice)
    }

    @Test
    fun deviceTtsPersianLanguagePolicyIsExplicit() {
        assertEquals("fa", DeviceTtsPolicy.persianLocale.language)
        assertEquals("IR", DeviceTtsPolicy.persianLocale.country)
        assertTrue(DeviceTtsPolicy.supportsPersian(TextToSpeech.LANG_AVAILABLE))
        assertTrue(DeviceTtsPolicy.supportsPersian(TextToSpeech.LANG_COUNTRY_AVAILABLE))
        assertTrue(DeviceTtsPolicy.supportsPersian(TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE))
        assertFalse(DeviceTtsPolicy.supportsPersian(TextToSpeech.LANG_MISSING_DATA))
        assertFalse(DeviceTtsPolicy.supportsPersian(TextToSpeech.LANG_NOT_SUPPORTED))
        assertFalse(DeviceTtsPolicy.supportsPersian(TextToSpeech.ERROR))
        assertTrue(
            DeviceTtsPolicy.persianUnavailableMessage(TextToSpeech.LANG_MISSING_DATA)
                .contains("دادهٔ صدای فارسی"),
        )
        assertTrue(
            DeviceTtsPolicy.persianUnavailableMessage(TextToSpeech.LANG_NOT_SUPPORTED)
                .contains("فارسی رو پشتیبانی نمی‌کنه"),
        )
        val utteranceId = DeviceTtsPolicy.utteranceId(generation = 12, index = 3)
        assertEquals(12, DeviceTtsPolicy.generationFromUtteranceId(utteranceId))
        assertEquals(3, DeviceTtsPolicy.indexFromUtteranceId(utteranceId))
        assertEquals(null, DeviceTtsPolicy.generationFromUtteranceId("other"))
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
        assertTrue(SpeechText.cacheKey(ProtectorVoice.SHAHAB, 100, 100, "سلام").endsWith(".wav"))
    }

    @Test
    fun geminiPcmIsWrappedAsPlayableWav() {
        val pcm = ByteArray(4800) { (it % 127).toByte() }
        val wav = ProtectorVoicePlayer.wrapPcmAsWav(pcm, sampleRate = 24_000)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav.copyOfRange(0, 4), Charsets.US_ASCII))
        assertEquals("WAVE", String(wav.copyOfRange(8, 12), Charsets.US_ASCII))
        assertEquals("data", String(wav.copyOfRange(36, 40), Charsets.US_ASCII))
        assertTrue(wav.copyOfRange(44, wav.size).contentEquals(pcm))
    }
}
