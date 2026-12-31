package com.amiralizaheri.protectorai

import android.content.Context
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/**
 * گزینه‌های خواندن Protector AI، با انتخاب صریح کاربر:
 * دل‌آرا (زن) و فرید (مرد) از Worker، شهاب (مرد، Charon) و مهتاب
 * (زن، Kore) اول از API رسمی Gemini و اگر کلید Gemini نبود یا خطا داد،
 * از API آلفا، و TTS داخلی گوشی از موتور پیش‌فرض نصب‌شده روی همان گوشی.
 * چهار صدای اول فارسی و انگلیسی داخل همان جمله را با همان یک صدا
 * می‌خوانند؛ کیفیت و زبان TTS داخلی به موتور و دادهٔ صدای نصب‌شده روی
 * گوشی بستگی دارد.
 *
 * سنتز تازهٔ چهار صدای اول آنلاین است و از Worker خود کاربر می‌گذرد
 * (احراز هویت با همان Secret مربوط به Worker که در حافظهٔ امن کوچک است؛
 * هیچ کلیدی داخل APK نیست). فایل صوتی هر تکه روی گوشی کش می‌شود تا همان
 * متن بعداً آفلاین هم پخش شود؛ سنتز متن تازهٔ آن چهار صدا آفلاین نیست و
 * این را به کاربر شفاف می‌گوییم. TTS داخلی گوشی اینترنت، Secret یا کلید
 * نمی‌خواهد.
 */
enum class ProtectorVoice(
    val voiceId: String,
    val persianName: String,
    val genderLabel: String,
    val usesAlphaApi: Boolean = false,
    val geminiVoiceName: String? = null,
    val isSystemTts: Boolean = false,
) {
    DILARA("fa-IR-DilaraNeural", "دل‌آرا", "زن"),
    FARID("fa-IR-FaridNeural", "فرید", "مرد"),
    SHAHAB("shahab", "شهاب", "مرد", usesAlphaApi = true, geminiVoiceName = "Charon"),
    MAHTAB("mahtab", "مهتاب", "زن", usesAlphaApi = true, geminiVoiceName = "Kore"),
    SYSTEM_TTS(
        voiceId = "android-system-tts",
        persianName = "TTS داخلی گوشی",
        genderLabel = "داخلی گوشی",
        isSystemTts = true,
    );

    val selectionLabel: String
        get() = if (isSystemTts) persianName else "صدای $genderLabel، $persianName"
}

object SpeechText {
    const val MAX_CHUNK_CHARS = 700

    /** نشانه‌های مارک‌داون را برای خواندن برمی‌دارد؛ متن و لینک خوانا می‌ماند. */
    fun cleanForSpeech(raw: String): String {
        var text = raw
        text = text.replace(Regex("```[a-zA-Z0-9_-]*"), " ")
        text = text.replace(Regex("\\[([^\\]]+)]\\([^)]*\\)"), "$1")
        text = text.replace(Regex("[#>*`_~]"), " ")
        text = text.replace(Regex("(?m)^\\s*[-+•]\\s+"), "")
        text = text.replace(Regex("\\s+"), " ").trim()
        return text
    }

    /** متن را روی مرز جمله‌ها به تکه‌های قابل سنتز می‌شکند. */
    fun chunks(raw: String, maxChars: Int = MAX_CHUNK_CHARS): List<String> {
        val text = cleanForSpeech(raw)
        if (text.isBlank()) return emptyList()
        val sentences = Regex("(?<=[.!؟?؛\\n])\\s+").split(text).filter { it.isNotBlank() }
        val result = mutableListOf<String>()
        var current = StringBuilder()
        fun flush() {
            if (current.isNotBlank()) result += current.toString().trim()
            current = StringBuilder()
        }
        for (sentence in sentences) {
            if (sentence.length > maxChars) {
                flush()
                var rest = sentence
                while (rest.length > maxChars) {
                    val cut = rest.lastIndexOf(' ', maxChars).takeIf { it > maxChars / 2 }
                        ?: maxChars
                    result += rest.substring(0, cut).trim()
                    rest = rest.substring(cut).trim()
                }
                if (rest.isNotBlank()) current.append(rest)
                continue
            }
            if (current.length + sentence.length + 1 > maxChars) flush()
            if (current.isNotEmpty()) current.append(' ')
            current.append(sentence)
        }
        flush()
        return result
    }

    fun cacheKey(voice: ProtectorVoice, ratePercent: Int, pitchPercent: Int, chunk: String): String {
        val material = "v2|${voice.voiceId}|${voice.geminiVoiceName.orEmpty()}|$ratePercent|$pitchPercent|$chunk"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) } +
            if (voice.geminiVoiceName != null) ".wav" else ".mp3"
    }
}

class VoiceTtsException(message: String) : Exception(message)

object DeviceTtsPolicy {
    val persianLocale: Locale = Locale.Builder().setLanguage("fa").setRegion("IR").build()

    fun supportsPersian(languageResult: Int): Boolean =
        languageResult == TextToSpeech.LANG_AVAILABLE ||
            languageResult == TextToSpeech.LANG_COUNTRY_AVAILABLE ||
            languageResult == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE

    fun persianUnavailableMessage(languageResult: Int): String = when (languageResult) {
        TextToSpeech.LANG_MISSING_DATA ->
            "TTS داخلی گوشی آماده نشد؛ دادهٔ صدای فارسی روی موتور پیش‌فرض گوشی نصب نیست. " +
                "از تنظیمات TTS گوشی دادهٔ فارسی رو نصب کن یا یکی از چهار صدای دیگه رو انتخاب کن."
        TextToSpeech.LANG_NOT_SUPPORTED ->
            "TTS داخلی گوشی آماده نشد؛ موتور پیش‌فرض گوشی فارسی رو پشتیبانی نمی‌کنه. " +
                "موتور TTS گوشی رو عوض کن یا یکی از چهار صدای دیگه رو انتخاب کن."
        else ->
            "TTS داخلی گوشی آماده نشد؛ موتور پیش‌فرض گوشی فارسی رو قبول نکرد. " +
                "تنظیمات TTS گوشی رو بررسی کن یا یکی از چهار صدای دیگه رو انتخاب کن."
    }

    fun utteranceId(generation: Int, index: Int): String =
        "protector-device-tts-$generation-$index"

    fun generationFromUtteranceId(utteranceId: String?): Int? =
        utteranceId
            ?.removePrefix("protector-device-tts-")
            ?.substringBefore('-')
            ?.toIntOrNull()

    fun indexFromUtteranceId(utteranceId: String?): Int? =
        utteranceId
            ?.removePrefix("protector-device-tts-")
            ?.substringAfter('-', missingDelimiterValue = "")
            ?.toIntOrNull()
}

/**
 * خواندن با موتور پیش‌فرض TextToSpeech اندروید روی همان گوشی.
 *
 * سازندهٔ بدون نام موتور، موتور پیش‌فرض انتخاب‌شده در تنظیمات گوشی را
 * می‌گیرد. این مسیر اینترنت، Secret یا کلید نمی‌خواهد. فارسی صریح انتخاب
 * و نتیجه‌اش بررسی می‌شود؛ اگر دادهٔ فارسی نباشد یا موتور فارسی را
 * پشتیبانی نکند، متن با زبان دیگری خوانده نمی‌شود و خطای فارسی روشن
 * برمی‌گردد. متن بلند تکه‌تکه در صف همان موتور قرار می‌گیرد و توقف،
 * صف و پخش جاری را واقعاً متوقف می‌کند.
 */
class DeviceTtsPlayer(context: Context) {
    private data class Request(
        val generation: Int,
        val chunks: List<String>,
        val ratePercent: Int,
        val pitchPercent: Int,
        val onStatus: (String) -> Unit,
        val onFinished: () -> Unit,
        val onFailure: (String) -> Unit,
    )

    private val lock = Any()
    @Volatile private var engine: TextToSpeech? = null
    @Volatile private var ready = false
    @Volatile private var initFailed = false
    @Volatile private var shutDown = false
    @Volatile private var generation = 0
    @Volatile private var activeRequest: Request? = null
    private var pendingInitResult: Int? = null

    val isSpeaking: Boolean get() = activeRequest != null

    init {
        val created = TextToSpeech(context.applicationContext) { result ->
            handleInitResult(result)
        }
        synchronized(lock) {
            engine = created
            val pending = pendingInitResult
            pendingInitResult = null
            if (pending != null) {
                // نتیجهٔ آماده‌سازی پیش از پایان سازنده رسیده بود؛ حالا پردازشش کن.
                processInitResultLocked(pending)
            }
        }
    }

    fun speak(
        text: String,
        ratePercent: Int,
        pitchPercent: Int,
        onStatus: (String) -> Unit,
        onFinished: () -> Unit,
        onFailure: (String) -> Unit,
    ) {
        val chunks = SpeechText.chunks(text)
        if (chunks.isEmpty()) {
            onFailure("متنی واسه خواندن نیست.")
            return
        }
        val request: Request
        val shouldStart: Boolean
        val alreadyFailed: Boolean
        synchronized(lock) {
            stopLocked()
            request = Request(
                generation = ++generation,
                chunks = chunks,
                ratePercent = ratePercent,
                pitchPercent = pitchPercent,
                onStatus = onStatus,
                onFinished = onFinished,
                onFailure = onFailure,
            )
            activeRequest = request
            shouldStart = ready && !shutDown
            alreadyFailed = initFailed || shutDown
        }
        when {
            alreadyFailed -> fail(request, initFailureMessage())
            shouldStart -> start(request)
            else -> onStatus("در حال آماده‌کردن TTS داخلی گوشی…")
        }
    }

    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    fun shutdown() {
        val currentEngine: TextToSpeech?
        synchronized(lock) {
            shutDown = true
            ready = false
            stopLocked()
            currentEngine = engine
            engine = null
        }
        ignoreTtsErrors { currentEngine?.shutdown() }
    }

    private fun stopLocked() {
        generation += 1
        activeRequest = null
        ignoreTtsErrors { engine?.stop() }
    }

    private fun handleInitResult(result: Int) {
        val requestToStart: Request?
        val requestToFail: Request?
        synchronized(lock) {
            if (engine == null) {
                pendingInitResult = result
                return
            }
            val outcome = processInitResultLocked(result)
            requestToStart = outcome.first
            requestToFail = outcome.second
        }
        requestToFail?.let { fail(it, initFailureMessage()) }
        requestToStart?.let { start(it) }
    }

    /** باید داخل lock صدا زده شود؛ درخواست آمادهٔ شروع یا خطا را برمی‌گرداند. */
    private fun processInitResultLocked(result: Int): Pair<Request?, Request?> {
        if (shutDown) return null to null
        if (result != TextToSpeech.SUCCESS) {
            ready = false
            initFailed = true
            return null to activeRequest
        }
        val currentEngine = engine ?: return null to null
        currentEngine.setOnUtteranceProgressListener(progressListener)
        ready = true
        initFailed = false
        return activeRequest to null
    }

    private fun start(request: Request) {
        val currentEngine = engine
        if (currentEngine == null || shutDown) {
            fail(request, initFailureMessage())
            return
        }
        synchronized(lock) {
            if (activeRequest?.generation != request.generation) return
        }
        val languageResult = runCatching {
            currentEngine.setLanguage(DeviceTtsPolicy.persianLocale)
        }.getOrDefault(TextToSpeech.ERROR)
        if (!DeviceTtsPolicy.supportsPersian(languageResult)) {
            ignoreTtsErrors { currentEngine.stop() }
            fail(request, DeviceTtsPolicy.persianUnavailableMessage(languageResult))
            return
        }
        ignoreTtsErrors { currentEngine.setSpeechRate(request.ratePercent / 100f) }
        ignoreTtsErrors { currentEngine.setPitch(request.pitchPercent / 100f) }
        request.onStatus("خواندن با TTS داخلی گوشی شروع شد.")
        for ((index, chunk) in request.chunks.withIndex()) {
            synchronized(lock) {
                if (activeRequest?.generation != request.generation) return
            }
            val queueMode = if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val result = runCatching {
                currentEngine.speak(
                    chunk,
                    queueMode,
                    null,
                    DeviceTtsPolicy.utteranceId(request.generation, index),
                )
            }.getOrDefault(TextToSpeech.ERROR)
            if (result != TextToSpeech.SUCCESS) {
                ignoreTtsErrors { currentEngine.stop() }
                fail(
                    request,
                    "TTS داخلی گوشی متن رو قبول نکرد و خواندن شروع نشد؛ " +
                        "تنظیمات TTS گوشی رو بررسی کن یا یکی از چهار صدای دیگه رو انتخاب کن.",
                )
                return
            }
        }
    }

    private fun fail(request: Request, message: String) {
        val shouldReport = synchronized(lock) {
            if (activeRequest?.generation == request.generation) {
                activeRequest = null
                true
            } else {
                false
            }
        }
        if (shouldReport) request.onFailure(message)
    }

    private fun finish(request: Request, statusMessage: String) {
        val shouldReport = synchronized(lock) {
            if (activeRequest?.generation == request.generation) {
                activeRequest = null
                true
            } else {
                false
            }
        }
        if (shouldReport) {
            request.onStatus(statusMessage)
            request.onFinished()
        }
    }

    private fun initFailureMessage(): String =
        "TTS داخلی گوشی آماده نشد؛ موتور پیش‌فرض TTS روی گوشی در دسترس نیست. " +
            "تنظیمات TTS گوشی رو بررسی کن یا یکی از چهار صدای دیگه رو انتخاب کن."

    private inline fun ignoreTtsErrors(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            // خطای توقف یا خاموش‌کردن موتور نباید وضعیت رابط را خراب کند.
        }
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            val request = activeRequest ?: return
            if (DeviceTtsPolicy.generationFromUtteranceId(utteranceId) != request.generation) return
            if (DeviceTtsPolicy.indexFromUtteranceId(utteranceId) == request.chunks.lastIndex) {
                finish(request, "خواندن با TTS داخلی گوشی تموم شد.")
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            onError(utteranceId, TextToSpeech.ERROR)
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            val request = activeRequest ?: return
            if (DeviceTtsPolicy.generationFromUtteranceId(utteranceId) != request.generation) return
            ignoreTtsErrors { engine?.stop() }
            fail(
                request,
                "خواندن با TTS داخلی گوشی کامل نشد؛ موتور پیش‌فرض گوشی خطا داد. " +
                    "تنظیمات TTS گوشی رو بررسی کن یا یکی از چهار صدای دیگه رو انتخاب کن.",
            )
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            val request = activeRequest ?: return
            if (DeviceTtsPolicy.generationFromUtteranceId(utteranceId) != request.generation) return
            finish(request, "خواندن با TTS داخلی گوشی متوقف شد.")
        }
    }
}

/**
 * پخش‌کنندهٔ صدای دل‌آرا و فرید: تکه‌به‌تکه سنتز از Worker، کش روی گوشی،
 * پخش با MediaPlayer و توقف واقعی. وضعیت و خطا فارسی و روشن گزارش می‌شود.
 */
class ProtectorVoicePlayer(context: Context) {
    private val appContext = context.applicationContext
    private val cacheDir = File(appContext.filesDir, "tts-cache").apply { mkdirs() }
    private val worker = Executors.newSingleThreadExecutor()
    private val prefetcher = Executors.newSingleThreadExecutor()
    private val stopped = AtomicBoolean(true)
    @Volatile private var mediaPlayer: MediaPlayer? = null
    @Volatile private var playLatch: java.util.concurrent.CountDownLatch? = null
    @Volatile private var generation = 0

    val isPlaying: Boolean get() = !stopped.get()

    fun stop() {
        generation += 1
        stopped.set(true)
        runCatching { mediaPlayer?.stop() }
        playLatch?.countDown()
    }

    fun shutdown() {
        stop()
        worker.shutdownNow()
        prefetcher.shutdownNow()
    }

    /**
     * onStatus و onFailure از نخ پس‌زمینه صدا زده می‌شوند؛ صدازننده آن‌ها
     * را به نخ اصلی می‌برد. onFailure یعنی نه کش بود نه سنتز آنلاین شد.
     */
    fun speak(
        text: String,
        voice: ProtectorVoice,
        ratePercent: Int,
        pitchPercent: Int,
        workerEndpoint: String,
        secretProvider: () -> String,
        geminiKeyProvider: () -> String = { "" },
        onStatus: (String) -> Unit,
        onFinished: () -> Unit,
        onFailure: (String) -> Unit,
    ) {
        stop()
        val chunks = SpeechText.chunks(text)
        if (chunks.isEmpty()) {
            onFailure("متنی واسه خواندن نیست.")
            return
        }
        stopped.set(false)
        val myGeneration = ++generation
        worker.execute {
            var usedCacheOnly = true
            var prefetched: Future<File>? = null
            try {
                for ((index, chunk) in chunks.withIndex()) {
                    if (stopped.get() || generation != myGeneration) return@execute
                    val file = try {
                        val pending = prefetched
                        prefetched = null
                        if (pending != null) {
                            try {
                                pending.get()
                            } catch (error: java.util.concurrent.ExecutionException) {
                                throw (error.cause as? Exception) ?: error
                            }
                        }
                        else obtainChunk(chunk, voice, ratePercent, pitchPercent, workerEndpoint, secretProvider, geminiKeyProvider) { fromCache ->
                            if (!fromCache) usedCacheOnly = false
                        }
                    } catch (error: Exception) {
                        if (stopped.get() || generation != myGeneration) return@execute
                        stopped.set(true)
                        onFailure(error.message ?: "خواندن با صدای ${voice.persianName} کامل نشد.")
                        return@execute
                    }
                    // تکهٔ بعدی هم‌زمان با پخش این تکه آماده می‌شود.
                    val next = chunks.getOrNull(index + 1)
                    if (next != null) {
                        prefetched = prefetcher.submit<File> {
                            obtainChunk(next, voice, ratePercent, pitchPercent, workerEndpoint, secretProvider, geminiKeyProvider) { fromCache ->
                                if (!fromCache) usedCacheOnly = false
                            }
                        }
                    }
                    if (index == 0) {
                        onStatus(
                            if (usedCacheOnly && chunks.size == 1) {
                                "خواندن با صدای ${voice.persianName} از کش آفلاین شروع شد."
                            } else {
                                "خواندن با صدای ${voice.persianName} شروع شد."
                            }
                        )
                    }
                    if (!playAndWait(file, myGeneration)) return@execute
                }
                if (generation == myGeneration) {
                    stopped.set(true)
                    onStatus("خواندن با صدای ${voice.persianName} تموم شد.")
                    onFinished()
                }
            } catch (error: Exception) {
                if (generation == myGeneration && !stopped.get()) {
                    stopped.set(true)
                    onFailure(error.message ?: "خواندن با صدای ${voice.persianName} کامل نشد.")
                }
            }
        }
    }

    private fun obtainChunk(
        chunk: String,
        voice: ProtectorVoice,
        ratePercent: Int,
        pitchPercent: Int,
        workerEndpoint: String,
        secretProvider: () -> String,
        geminiKeyProvider: () -> String,
        onSource: (fromCache: Boolean) -> Unit,
    ): File {
        val file = File(cacheDir, SpeechText.cacheKey(voice, ratePercent, pitchPercent, chunk))
        if (file.isFile && file.length() > 0) {
            file.setLastModified(System.currentTimeMillis())
            onSource(true)
            return file
        }
        onSource(false)
        val secret = secretProvider()
        if (voice.usesAlphaApi) {
            val geminiKey = runCatching { geminiKeyProvider() }.getOrDefault("")
            if (geminiKey.isBlank() && secret.isBlank()) {
                throw VoiceTtsException(
                    "واسه صدای ${voice.persianName} اول کلید Google AI Studio/Gemini رو در کارت امن " +
                        "بخش دسترس‌پذیری و صدا وارد کن؛ کلید رو از aistudio.google.com/apikey بگیر " +
                        "و فقط همان‌جا بچسبان، نه توی چت. این متن هم هنوز توی کش آفلاین نیست."
                )
            }
            val bytes = if (geminiKey.isNotBlank()) {
                try {
                    synthesizeWithGeminiApi(chunk, voice, geminiKey)
                } catch (error: VoiceTtsException) {
                    if (secret.isBlank()) throw error
                    synthesizeWithAlphaApi(chunk, voice, secret)
                }
            } else {
                synthesizeWithAlphaApi(chunk, voice, secret)
            }
            val temp = File(cacheDir, file.name + ".tmp")
            temp.writeBytes(bytes)
            check(temp.renameTo(file)) { "کش صدا روی گوشی ذخیره نشد." }
            pruneCache()
            return file
        }
        if (secret.isBlank()) {
            throw VoiceTtsException(
                "واسه صدای ${voice.persianName} اول Secret مربوط به Worker Protector AI رو " +
                    "در کارت امن تنظیمات مدل وارد کن؛ این متن هم هنوز توی کش آفلاین نیست."
            )
        }
        val endpoint = workerEndpoint.trim().trimEnd('/')
            .ifBlank { ModelProviders.PROTECTOR_WORKER_ENDPOINT }
        SafeUrl.validateHttps(endpoint, allowQuery = false, resolveDns = true)
        val connection = java.net.URL("$endpoint/tts").openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.connectTimeout = 20_000
            connection.readTimeout = 45_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "audio/mpeg")
            connection.setRequestProperty("Authorization", "Bearer $secret")
            val payload = JSONObject()
                .put("text", chunk)
                .put("voice", voice.voiceId)
                .put("ratePercent", ratePercent)
                .put("pitchPercent", pitchPercent)
                .toString()
            connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            if (status !in 200..299) {
                val serverMessage = runCatching {
                    connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?.let { JSONObject(it).optJSONObject("error")?.optString("message") }
                }.getOrNull()
                throw VoiceTtsException(
                    when (status) {
                        401 -> "Secret مربوط به Worker قبول نشد؛ صدای ${voice.persianName} ساخته نشد و این متن توی کش آفلاین هم نیست."
                        429 -> "درخواست صدا زیاد شده؛ کمی بعد دوباره تلاش کن. این متن توی کش آفلاین نیست."
                        else -> serverMessage?.takeIf { it.isNotBlank() }
                            ?: "سرویس صدای ${voice.persianName} پاسخ معتبر نداد؛ اینترنت رو بررسی کن."
                    }
                )
            }
            val bytes = connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (out.size() + read > 4 * 1024 * 1024) {
                        throw VoiceTtsException("فایل صدای برگشتی بیش از حد بزرگ بود؛ پخش نشد.")
                    }
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
            if (bytes.isEmpty()) {
                throw VoiceTtsException("سرویس صدای ${voice.persianName} فایل خالی برگردوند؛ پخش نشد.")
            }
            val temp = File(cacheDir, file.name + ".tmp")
            temp.writeBytes(bytes)
            check(temp.renameTo(file)) { "کش صدا روی گوشی ذخیره نشد." }
            pruneCache()
            return file
        } catch (error: VoiceTtsException) {
            throw error
        } catch (error: Exception) {
            throw VoiceTtsException(
                "اتصال واسه ساخت صدای ${voice.persianName} کامل نشد و این متن توی کش آفلاین نیست؛ " +
                    "اینترنت رو بررسی کن و دوباره تلاش کن."
            )
        } finally {
            connection.disconnect()
        }
    }


    /**
     * سنتز شهاب (Charon) و مهتاب (Kore) از API رسمی Gemini:
     * مدل gemini-3.8-flash-tts، ردیف رایگان AI Studio، تشخیص خودکار زبان
     * و فارسی و انگلیسی با همان یک صدا. خروجی PCM خام ۲۴ کیلوهرتز است و
     * اینجا داخل WAV گذاشته می‌شود. کلید فقط از حافظهٔ امن کوچک می‌آید.
     */
    private fun synthesizeWithGeminiApi(chunk: String, voice: ProtectorVoice, apiKey: String): ByteArray {
        val voiceName = voice.geminiVoiceName
            ?: throw VoiceTtsException("صدای ${voice.persianName} صدای Gemini ندارد.")
        val url = "https://generativelanguage.googleapis.com/v1beta/models/" +
            "$GEMINI_TTS_MODEL:generateContent"
        val connection = java.net.URL(url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.connectTimeout = 20_000
            connection.readTimeout = 90_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("x-goog-api-key", apiKey)
            val payload = JSONObject()
                .put(
                    "contents",
                    org.json.JSONArray().put(
                        JSONObject().put(
                            "parts",
                            org.json.JSONArray().put(JSONObject().put("text", chunk)),
                        ),
                    ),
                )
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("responseModalities", org.json.JSONArray().put("AUDIO"))
                        .put(
                            "speechConfig",
                            JSONObject().put(
                                "voiceConfig",
                                JSONObject().put(
                                    "prebuiltVoiceConfig",
                                    JSONObject().put("voiceName", voiceName),
                                ),
                            ),
                        ),
                )
                .toString()
            connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                throw VoiceTtsException(
                    when (status) {
                        400 -> "Gemini درخواست صدای ${voice.persianName} رو قبول نکرد؛ ممکنه مدل یا منطقهٔ حساب اجازه نده."
                        401, 403 -> "کلید Gemini قبول نشد یا حساب اجازهٔ TTS نداره؛ صدای ${voice.persianName} ساخته نشد. ایران در مناطق مجاز رسمی Gemini نیست و ممکنه همین گیر باشد."
                        429 -> "سهمیهٔ رایگان Gemini تموم شده یا درخواست زیاد شده؛ کمی بعد دوباره تلاش کن."
                        else -> "Gemini پاسخ معتبر نداد؛ اینترنت رو بررسی کن و دوباره تلاش کن."
                    }
                )
            }
            val data = runCatching {
                JSONObject(text).getJSONArray("candidates").getJSONObject(0)
                    .getJSONObject("content").getJSONArray("parts").getJSONObject(0)
                    .getJSONObject("inlineData").getString("data")
            }.getOrNull()
            if (data.isNullOrBlank()) {
                throw VoiceTtsException("Gemini فایل صدای ${voice.persianName} رو برنگردوند؛ پخش نشد.")
            }
            val pcm = android.util.Base64.decode(data, android.util.Base64.DEFAULT)
            if (pcm.isEmpty() || pcm.size > 8 * 1024 * 1024) {
                throw VoiceTtsException("فایل صدای ${voice.persianName} معتبر نبود؛ پخش نشد.")
            }
            return wrapPcmAsWav(pcm, sampleRate = 24_000)
        } catch (error: VoiceTtsException) {
            throw error
        } catch (error: Exception) {
            throw VoiceTtsException(
                "اتصال به Gemini واسه ساخت صدای ${voice.persianName} کامل نشد و این متن توی کش آفلاین نیست؛ " +
                    "اینترنت رو بررسی کن و دوباره تلاش کن."
            )
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val GEMINI_TTS_MODEL = "gemini-3.8-flash-tts"
        const val MAX_CACHE_BYTES = 50L * 1024 * 1024
        const val MAX_CACHE_FILES = 200

        /** PCM خام شانزده‌بیتی تک‌کاناله را داخل سربرگ WAV می‌گذارد. */
        fun wrapPcmAsWav(pcm: ByteArray, sampleRate: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream(44 + pcm.size)
            fun writeAscii(value: String) = out.write(value.toByteArray(Charsets.US_ASCII))
            fun writeIntLE(value: Int) {
                out.write(value and 0xff); out.write((value shr 8) and 0xff)
                out.write((value shr 16) and 0xff); out.write((value shr 24) and 0xff)
            }
            fun writeShortLE(value: Int) {
                out.write(value and 0xff); out.write((value shr 8) and 0xff)
            }
            writeAscii("RIFF"); writeIntLE(36 + pcm.size); writeAscii("WAVE")
            writeAscii("fmt "); writeIntLE(16); writeShortLE(1); writeShortLE(1)
            writeIntLE(sampleRate); writeIntLE(sampleRate * 2); writeShortLE(2); writeShortLE(16)
            writeAscii("data"); writeIntLE(pcm.size); out.write(pcm)
            return out.toByteArray()
        }
    }

    /**
     * سنتز شهاب و مهتاب از API رسمی آلفا (api.appalpha.ir): درخواست ساخت،
     * پولینگ وضعیت و دانلود MP3. کلید فقط از حافظهٔ امن کوچک می‌آید و
     * هیچ‌جا ثبت نمی‌شود. ساخت کند است و این را شفاف به کاربر می‌گوییم.
     */
    private fun synthesizeWithAlphaApi(chunk: String, voice: ProtectorVoice, apiKey: String): ByteArray {
        fun request(url: String, method: String, body: String?): Pair<Int, String> {
            val connection = java.net.URL(url).openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.requestMethod = method
                connection.connectTimeout = 20_000
                connection.readTimeout = 60_000
                connection.setRequestProperty("Authorization", "Bearer $apiKey")
                connection.setRequestProperty("Accept", "application/json")
                if (body != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val status = connection.responseCode
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                return status to text
            } finally {
                connection.disconnect()
            }
        }
        try {
            val payload = JSONObject()
                .put("model", "alpha-tts")
                .put("text", chunk)
                .put("speaker", voice.voiceId)
                .toString()
            val (status, responseText) = request(
                "https://api.appalpha.ir/v1/generations", "POST", payload,
            )
            val response = runCatching { JSONObject(responseText) }.getOrNull()
            if (status !in 200..299 || response == null || response.has("error")) {
                val message = response?.optJSONObject("error")?.optString("message").orEmpty()
                throw VoiceTtsException(
                    when {
                        status == 401 || status == 403 ->
                            "کلید API آلفا قبول نشد؛ صدای ${voice.persianName} ساخته نشد و این متن توی کش آفلاین هم نیست."
                        message.isNotBlank() -> "آلفا گفت: $message"
                        else -> "سرویس صدای ${voice.persianName} پاسخ معتبر نداد؛ اینترنت رو بررسی کن."
                    }
                )
            }
            val pollUrl = response.optString("poll_url")
            require(pollUrl.startsWith("https://api.appalpha.ir/")) { "نشانی پیگیری آلفا معتبر نیست." }
            val deadline = System.currentTimeMillis() + 180_000
            while (System.currentTimeMillis() < deadline) {
                val (pollStatus, pollText) = request(pollUrl, "GET", null)
                val poll = runCatching { JSONObject(pollText) }.getOrNull()
                if (pollStatus in 200..299 && poll != null) {
                    when (poll.optString("status")) {
                        "ready" -> {
                            val audioUrl = poll.optJSONObject("output")?.optString("url").orEmpty()
                            require(audioUrl.startsWith("https://")) { "نشانی فایل صدای آلفا معتبر نیست." }
                            val connection = java.net.URL(audioUrl).openConnection() as HttpURLConnection
                            try {
                                connection.connectTimeout = 20_000
                                connection.readTimeout = 60_000
                                if (connection.responseCode !in 200..299) {
                                    throw VoiceTtsException("دانلود صدای ${voice.persianName} کامل نشد.")
                                }
                                val bytes = connection.inputStream.use { it.readBytes() }
                                if (bytes.isEmpty() || bytes.size > 8 * 1024 * 1024) {
                                    throw VoiceTtsException("فایل صدای ${voice.persianName} معتبر نبود؛ پخش نشد.")
                                }
                                return bytes
                            } finally {
                                connection.disconnect()
                            }
                        }
                        "failed", "error" -> {
                            val message = poll.optJSONObject("error")?.optString("message").orEmpty()
                            throw VoiceTtsException(
                                if (message.isNotBlank()) "ساخت صدای ${voice.persianName} نشد؛ آلفا گفت: $message"
                                else "ساخت صدای ${voice.persianName} در آلفا کامل نشد."
                            )
                        }
                    }
                }
                Thread.sleep(3_000)
            }
            throw VoiceTtsException(
                "ساخت صدای ${voice.persianName} خیلی طول کشید و کامل نشد؛ " +
                    "ساخت این صدا کند است، کمی بعد دوباره تلاش کن."
            )
        } catch (error: VoiceTtsException) {
            throw error
        } catch (error: Exception) {
            throw VoiceTtsException(
                "اتصال واسه ساخت صدای ${voice.persianName} کامل نشد و این متن توی کش آفلاین نیست؛ " +
                    "اینترنت رو بررسی کن و دوباره تلاش کن."
            )
        }
    }

    private fun pruneCache() {
        val files = cacheDir.listFiles { f -> f.name.endsWith(".mp3") || f.name.endsWith(".wav") }
            ?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        var count = files.size
        for (file in files) {
            if (total <= MAX_CACHE_BYTES && count <= MAX_CACHE_FILES) break
            total -= file.length()
            count -= 1
            runCatching { file.delete() }
        }
    }

    /** true یعنی پخش این تکه کامل شد؛ false یعنی توقف یا خطا. */
    private fun playAndWait(file: File, myGeneration: Int): Boolean {
        val latch = java.util.concurrent.CountDownLatch(1)
        playLatch = latch
        var failed = false
        val player = MediaPlayer()
        mediaPlayer = player
        return try {
            player.setDataSource(file.absolutePath)
            player.setOnCompletionListener { latch.countDown() }
            player.setOnErrorListener { _, _, _ ->
                failed = true
                latch.countDown()
                true
            }
            player.prepare()
            if (stopped.get() || generation != myGeneration) return false
            player.start()
            latch.await()
            !failed && !stopped.get() && generation == myGeneration
        } catch (_: Exception) {
            false
        } finally {
            runCatching { player.release() }
            if (mediaPlayer === player) mediaPlayer = null
            if (playLatch === latch) playLatch = null
        }
    }

}
