package com.amiralizaheri.protectorai

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class ModelProviderId(val persianName: String) {
    PROTECTOR_WORKER("Worker Protector AI"),
    CLOUDFLARE("Cloudflare Workers AI"),
    GOOGLE_GEMINI("Google AI Studio/Gemini"),
    CUSTOM("API سفارشی سازگار با OpenAI"),
}

data class ModelProviderPreset(
    val id: ModelProviderId,
    val title: String,
    val status: String,
    val defaultModel: String,
    val usable: Boolean,
)

object ModelProviders {
    const val CLOUDFLARE_DEFAULT_MODEL = "@cf/meta/llama-3.3-70b-instruct-fp8-fast"
    const val CLOUDFLARE_FREE_NEURONS_PER_DAY = 10_000
    const val GEMINI_DEFAULT_MODEL = "gemini-4-hydrogen"
    const val GEMINI_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/openai"
    const val PROTECTOR_WORKER_ENDPOINT = "https://protector-ai.amiralizaheri090.workers.dev"
    const val PROTECTOR_WORKER_MODEL = CLOUDFLARE_DEFAULT_MODEL

    val presets = listOf(
        ModelProviderPreset(
            ModelProviderId.PROTECTOR_WORKER,
            "Worker Protector AI، ارائه‌دهندهٔ پیش‌فرض آماده",
            "نشانی و مدل از قبل آماده‌اند؛ فقط Secret خودت را در کارت امن حافظهٔ امن کوچک وارد کن.",
            PROTECTOR_WORKER_MODEL,
            true,
        ),
        ModelProviderPreset(
            ModelProviderId.CLOUDFLARE,
            "Cloudflare Workers AI مستقیم",
            "فعال با Account ID و توکن خودت؛ سهمیهٔ رایگان روزانه ده هزار Neuron داره.",
            CLOUDFLARE_DEFAULT_MODEL,
            true,
        ),
        ModelProviderPreset(
            ModelProviderId.GOOGLE_GEMINI,
            "Google AI Studio/Gemini، ارائه‌دهندهٔ دوم",
            "با API key خودت فعال می‌شه؛ کلید فقط در حافظهٔ امن کوچک می‌مونه.",
            GEMINI_DEFAULT_MODEL,
            true,
        ),
        ModelProviderPreset(
            ModelProviderId.CUSTOM,
            "API سفارشی سازگار با OpenAI",
            "نشانی endpoint، نام مدل و کلید API سفارشی خودت را وارد کن؛ کلید فقط در حافظهٔ امن کوچک می‌ماند و واسه fallback خودکار هم استفاده می‌شه.",
            "",
            true,
        ),
    )

    fun cloudflareEndpoint(accountId: String): String {
        val clean = accountId.trim()
        require(clean.matches(Regex("[A-Za-z0-9_-]{8,128}"))) {
            "Account ID کلادفلر رو درست وارد کن."
        }
        return "https://api.cloudflare.com/client/v4/accounts/$clean/ai/v1"
    }
}

data class ModelConfig(
    val endpoint: String = "",
    val model: String = "",
    val apiKey: String = "",
    val provider: ModelProviderId = ModelProviderId.PROTECTOR_WORKER,
    val accountId: String = "",
    val fallbackEndpoint: String = "",
    val fallbackModel: String = "",
    val fallbackApiKey: String = "",
    val geminiApiKey: String = "",
    val geminiModel: String = ModelProviders.GEMINI_DEFAULT_MODEL,
    val workerEndpoint: String = ModelProviders.PROTECTOR_WORKER_ENDPOINT,
    val workerModel: String = ModelProviders.PROTECTOR_WORKER_MODEL,
    val workerSecret: String = "",
    val configuredProviders: Set<ModelProviderId> = emptySet(),
    val allowFallback: Boolean = false,
    val allowSensitiveMemories: Boolean = false,
) {
    val effectiveEndpoint: String
        get() = when (provider) {
            ModelProviderId.PROTECTOR_WORKER -> workerEndpoint.trim().trimEnd('/')
                .ifBlank { ModelProviders.PROTECTOR_WORKER_ENDPOINT }
            ModelProviderId.CLOUDFLARE -> runCatching {
                ModelProviders.cloudflareEndpoint(accountId)
            }.getOrDefault("")
            ModelProviderId.GOOGLE_GEMINI -> ModelProviders.GEMINI_ENDPOINT
            ModelProviderId.CUSTOM -> endpoint.trim()
        }

    val effectiveModel: String
        get() = if (provider == ModelProviderId.PROTECTOR_WORKER) {
            workerModel.trim().ifBlank { ModelProviders.PROTECTOR_WORKER_MODEL }
        } else model.trim().ifBlank {
            when (provider) {
                ModelProviderId.PROTECTOR_WORKER -> workerModel.trim()
                    .ifBlank { ModelProviders.PROTECTOR_WORKER_MODEL }
                ModelProviderId.CLOUDFLARE -> ModelProviders.CLOUDFLARE_DEFAULT_MODEL
                ModelProviderId.GOOGLE_GEMINI -> geminiModel.trim()
                    .ifBlank { ModelProviders.GEMINI_DEFAULT_MODEL }
                ModelProviderId.CUSTOM -> fallbackModel.trim()
            }.ifBlank {
                ""
            }
        }

    val isConfigured: Boolean
        get() = when (provider) {
            ModelProviderId.PROTECTOR_WORKER ->
                effectiveEndpoint.isNotBlank() && effectiveModel.isNotBlank() &&
                    (workerSecret.isNotBlank() || provider in configuredProviders)
            ModelProviderId.CLOUDFLARE ->
                accountId.isNotBlank() && effectiveEndpoint.isNotBlank() &&
                    (apiKey.isNotBlank() || provider in configuredProviders)
            ModelProviderId.GOOGLE_GEMINI -> effectiveModel.isNotBlank() &&
                (geminiApiKey.isNotBlank() || provider in configuredProviders)
            ModelProviderId.CUSTOM -> fallbackEndpoint.ifBlank { endpoint }.isNotBlank() &&
                fallbackModel.ifBlank { model }.isNotBlank()
        }

    val hasFallback: Boolean
        get() = providerChain().size > 1

    fun providerConfig(id: ModelProviderId): ModelConfig = when (id) {
        ModelProviderId.PROTECTOR_WORKER -> copy(provider = id, apiKey = workerSecret)
        ModelProviderId.CLOUDFLARE -> copy(provider = id)
        ModelProviderId.GOOGLE_GEMINI -> copy(
            provider = id,
            model = geminiModel,
            apiKey = geminiApiKey,
        )
        ModelProviderId.CUSTOM -> copy(
            provider = id,
            endpoint = fallbackEndpoint.ifBlank { endpoint },
            model = fallbackModel.ifBlank { model },
            apiKey = fallbackApiKey.ifBlank { apiKey },
        )
    }

    fun providerChain(): List<ModelConfig> {
        val order = if (allowFallback) {
            listOf(provider) + ModelProviderId.entries.filter { it != provider }
        } else listOf(provider)
        return order.map { providerConfig(it) }.filter { it.isConfigured }
    }

    fun asFallbackConfig(): ModelConfig = providerChain().drop(1).firstOrNull()
        ?: providerConfig(ModelProviderId.CUSTOM)
}

data class ModelAnswer(
    val text: String,
    val provider: ModelProviderId,
    val model: String,
    val usedFallback: Boolean = false,
    val attempts: List<String> = emptyList(),
)

class ModelSettings(context: Context) {
    private val prefs = context.getSharedPreferences("model-settings", Context.MODE_PRIVATE)
    private val vault = SecureVaultDatabase(context)

    private fun vaultSecret(title: String): String {
        val entry = vault.findByTitle(title) ?: return ""
        return runCatching {
            vault.useInternally(entry.id, "اتصال داخلی به سرویس مدل", userApproved = true)
        }.getOrDefault("")
    }

    private fun saveVaultSecret(title: String, service: String, value: String) {
        val clean = value.trim()
        if (clean.isBlank()) return
        vault.findByTitle(title)?.let { vault.delete(it.id, userApproved = true) }
        vault.add(title, "توکن", clean, service = service, username = "")
    }

    fun credentialFor(provider: ModelProviderId): String = when (provider) {
        ModelProviderId.PROTECTOR_WORKER -> vaultSecret(WORKER_SECRET_TITLE)
        ModelProviderId.CLOUDFLARE -> vaultSecret(CLOUDFLARE_TOKEN_TITLE)
            .ifBlank { decrypt(prefs.getString("api_key_encrypted", "").orEmpty()) }
        ModelProviderId.GOOGLE_GEMINI -> vaultSecret(GEMINI_KEY_TITLE)
        ModelProviderId.CUSTOM -> vaultSecret(FALLBACK_KEY_TITLE).ifBlank { vaultSecret(MODEL_KEY_TITLE) }
    }

    /** بارگذاری تنظیمات بدون رمزگشایی هیچ کلیدی؛ فقط وجودشان از فرادادهٔ خزانه معلوم می‌شود. */
    fun load(): ModelConfig {
        val provider = runCatching {
            ModelProviderId.valueOf(prefs.getString("provider", ModelProviderId.PROTECTOR_WORKER.name).orEmpty())
        }.getOrDefault(ModelProviderId.PROTECTOR_WORKER)
        val configured = buildSet {
            if (vault.findByTitle(WORKER_SECRET_TITLE) != null) add(ModelProviderId.PROTECTOR_WORKER)
            if (vault.findByTitle(CLOUDFLARE_TOKEN_TITLE) != null || prefs.getString("api_key_encrypted", "").orEmpty().isNotBlank()) add(ModelProviderId.CLOUDFLARE)
            if (vault.findByTitle(GEMINI_KEY_TITLE) != null) add(ModelProviderId.GOOGLE_GEMINI)
            if (vault.findByTitle(FALLBACK_KEY_TITLE) != null || vault.findByTitle(MODEL_KEY_TITLE) != null) add(ModelProviderId.CUSTOM)
        }
        return ModelConfig(
            endpoint = prefs.getString("endpoint", "").orEmpty(),
            model = prefs.getString("model", "").orEmpty()
                .ifBlank { if (provider == ModelProviderId.CLOUDFLARE) ModelProviders.CLOUDFLARE_DEFAULT_MODEL else "" },
            apiKey = "",
            provider = provider,
            accountId = prefs.getString("cloudflare_account_id", "").orEmpty(),
            fallbackEndpoint = prefs.getString("fallback_endpoint", "").orEmpty(),
            fallbackModel = prefs.getString("fallback_model", "").orEmpty(),
            fallbackApiKey = "",
            geminiApiKey = "",
            geminiModel = prefs.getString("gemini_model", ModelProviders.GEMINI_DEFAULT_MODEL)
                .orEmpty().ifBlank { ModelProviders.GEMINI_DEFAULT_MODEL },
            workerEndpoint = prefs.getString("worker_endpoint", ModelProviders.PROTECTOR_WORKER_ENDPOINT)
                .orEmpty().ifBlank { ModelProviders.PROTECTOR_WORKER_ENDPOINT },
            workerModel = prefs.getString("worker_model", ModelProviders.PROTECTOR_WORKER_MODEL)
                .orEmpty().ifBlank { ModelProviders.PROTECTOR_WORKER_MODEL },
            workerSecret = "",
            configuredProviders = configured,
            allowFallback = prefs.getBoolean("allow_fallback", false),
            allowSensitiveMemories = prefs.getBoolean("allow_sensitive_memories", false),
        )
    }

    fun save(config: ModelConfig): ModelConfig {
        val committed = prefs.edit()
            .putString("provider", config.provider.name)
            .putString("endpoint", config.endpoint.trim())
            .putString("model", config.effectiveModel)
            .putString("cloudflare_account_id", config.accountId.trim())
            .putString("fallback_endpoint", config.fallbackEndpoint.trim())
            .putString("fallback_model", config.fallbackModel.trim())
            .putString("gemini_model", config.geminiModel.trim()
                .ifBlank { ModelProviders.GEMINI_DEFAULT_MODEL })
            .putString("worker_endpoint", config.workerEndpoint.trim().trimEnd('/')
                .ifBlank { ModelProviders.PROTECTOR_WORKER_ENDPOINT })
            .putString("worker_model", config.workerModel.trim()
                .ifBlank { ModelProviders.PROTECTOR_WORKER_MODEL })
            .putBoolean("allow_fallback", config.allowFallback)
            .putBoolean("allow_sensitive_memories", config.allowSensitiveMemories)
            .commit()
        check(committed) { "ذخیرهٔ تنظیمات مدل روی گوشی کامل نشد؛ چیزی ذخیره‌شده اعلام نمی‌شود." }
        saveVaultSecret(WORKER_SECRET_TITLE, "Protector AI Worker", config.workerSecret)
        saveVaultSecret(
            CLOUDFLARE_TOKEN_TITLE,
            "Cloudflare",
            config.apiKey,
        )
        saveVaultSecret(GEMINI_KEY_TITLE, "Google AI Studio", config.geminiApiKey)
        saveVaultSecret(FALLBACK_KEY_TITLE, "API سفارشی سازگار با OpenAI", config.fallbackApiKey)
        val reloaded = load()
        check(
            reloaded.provider == config.provider &&
                reloaded.accountId == config.accountId.trim() &&
                reloaded.fallbackEndpoint == config.fallbackEndpoint.trim() &&
                reloaded.fallbackModel == config.fallbackModel.trim() &&
                reloaded.geminiModel == config.geminiModel.trim().ifBlank { ModelProviders.GEMINI_DEFAULT_MODEL } &&
                reloaded.workerEndpoint == config.workerEndpoint.trim().trimEnd('/').ifBlank { ModelProviders.PROTECTOR_WORKER_ENDPOINT } &&
                reloaded.workerModel == config.workerModel.trim().ifBlank { ModelProviders.PROTECTOR_WORKER_MODEL } &&
                reloaded.allowFallback == config.allowFallback &&
                reloaded.allowSensitiveMemories == config.allowSensitiveMemories
        ) { "تنظیمات مدل پس از ذخیره دوباره خوانده شد ولی یکی نبود؛ ذخیره تأیید نشد." }
        if (config.workerSecret.isNotBlank()) {
            check(ModelProviderId.PROTECTOR_WORKER in reloaded.configuredProviders) {
                "Secret مربوط به Worker پس از ذخیره در حافظهٔ امن کوچک پیدا نشد."
            }
        }
        if (config.apiKey.isNotBlank()) {
            check(ModelProviderId.CLOUDFLARE in reloaded.configuredProviders) {
                "توکن Cloudflare پس از ذخیره در حافظهٔ امن کوچک پیدا نشد."
            }
        }
        if (config.geminiApiKey.isNotBlank()) {
            check(ModelProviderId.GOOGLE_GEMINI in reloaded.configuredProviders) {
                "کلید Gemini پس از ذخیره در حافظهٔ امن کوچک پیدا نشد."
            }
        }
        if (config.fallbackApiKey.isNotBlank()) {
            check(ModelProviderId.CUSTOM in reloaded.configuredProviders) {
                "کلید API سفارشی پس از ذخیره در حافظهٔ امن کوچک پیدا نشد."
            }
        }
        return reloaded
    }

    fun clearKey() {
        prefs.edit().remove("api_key_encrypted").apply()
        listOf(MODEL_KEY_TITLE, WORKER_SECRET_TITLE, CLOUDFLARE_TOKEN_TITLE, GEMINI_KEY_TITLE, FALLBACK_KEY_TITLE).forEach { title ->
            vault.findByTitle(title)?.let { vault.delete(it.id, userApproved = true) }
        }
    }

    companion object {
        const val MODEL_KEY_TITLE = "کلید مدل"
        const val WORKER_SECRET_TITLE = "Secret مربوط به Worker Protector AI"
        const val CLOUDFLARE_TOKEN_TITLE = "توکن Cloudflare Workers AI"
        const val GEMINI_KEY_TITLE = "کلید Google AI Studio/Gemini"
        const val FALLBACK_KEY_TITLE = "کلید API سفارشی سازگار با OpenAI"
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry("protector-model-key", null) as? KeyStore.SecretKeyEntry)?.let {
            return it.secretKey
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    "protector-model-key",
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
        }.generateKey()
    }

    private fun decrypt(value: String): String {
        if (value.isBlank() || !value.contains(':')) return ""
        return try {
            val (ivText, encryptedText) = value.split(':', limit = 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, secretKey(),
                GCMParameterSpec(128, Base64.decode(ivText, Base64.NO_WRAP)),
            )
            String(cipher.doFinal(Base64.decode(encryptedText, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }
}

data class HttpResult(val status: Int, val body: String)

fun interface ModelTransport {
    fun post(url: String, headers: Map<String, String>, body: String): HttpResult
}

class UrlConnectionTransport : ModelTransport {
    override fun post(url: String, headers: Map<String, String>, body: String): HttpResult {
        val uri = SafeUrl.validateHttps(url, allowQuery = false, resolveDns = true)
        val connection = uri.toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.connectTimeout = 30_000
            connection.readTimeout = 120_000
            connection.doOutput = true
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            if (status in 300..399) {
                throw ModelException("سرویس مدل redirect داد؛ واسه امنیت credential به مقصد دیگری فرستاده نشد.", status, "redirect")
            }
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val responseBody = stream?.use { input ->
                val buffer = ByteArray(8192)
                val out = java.io.ByteArrayOutputStream()
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    require(out.size() + read <= 2_000_000) { "پاسخ سرویس مدل بیش از حد بزرگ است." }
                    out.write(buffer, 0, read)
                }
                out.toString(Charsets.UTF_8.name())
            }.orEmpty()
            return HttpResult(status, responseBody)
        } finally {
            connection.disconnect()
        }
    }
}

class ModelException(message: String, val statusCode: Int? = null, val category: String = "model") : Exception(message)

class OpenAiCompatibleModelClient(
    private val credentialResolver: (ModelProviderId) -> String = { "" },
    private val transport: ModelTransport = UrlConnectionTransport(),
) {
    fun chat(config: ModelConfig, userText: String, memories: List<MemoryRecord>): String =
        chatWithProvider(config, userText, memories).text

    fun chatWithProvider(
        config: ModelConfig,
        userText: String,
        memories: List<MemoryRecord>,
    ): ModelAnswer {
        val chain = config.providerChain()
        if (chain.isEmpty()) {
            // chatOnce gives the precise Persian setup message for the selected provider.
            return chatOnce(config, userText, memories)
        }
        val attempts = mutableListOf<String>()
        var lastError: ModelException? = null
        chain.forEachIndexed { index, providerConfig ->
            try {
                val answer = chatOnce(providerConfig, userText, memories)
                attempts += "${providerConfig.provider.persianName}: موفق" +
                    if (index > 0) " با fallback" else ""
                return answer.copy(usedFallback = index > 0, attempts = attempts)
            } catch (error: ModelException) {
                if (chain.size == 1) throw error
                lastError = error
                attempts += "${providerConfig.provider.persianName}: خطای ${error.category}"
            }
        }
        throw ModelException(
            "ارائه‌دهندهٔ تنظیم‌شده خطا داد. " + attempts.joinToString("؛ "),
            lastError?.statusCode,
            lastError?.category ?: "model",
        )
    }

    private fun chatOnce(
        config: ModelConfig,
        userText: String,
        memories: List<MemoryRecord>,
    ): ModelAnswer {
        if (!config.isConfigured) {
            throw ModelException(
                when (config.provider) {
                    ModelProviderId.PROTECTOR_WORKER ->
                        "Worker Protector AI آماده است؛ فقط Secret خودت را در کارت امن تنظیمات مدل وارد کن."
                    ModelProviderId.CLOUDFLARE ->
                        "Cloudflare Workers AI هنوز وصل نیست؛ Account ID و توکن خودت رو توی کارت امن تنظیمات مدل وارد کن."
                    ModelProviderId.GOOGLE_GEMINI ->
                        "Google AI Studio/Gemini هنوز وصل نیست؛ API key خودت رو توی کارت امن تنظیمات مدل وارد کن."
                    ModelProviderId.CUSTOM ->
                    "مدل واقعی هنوز تنظیم نشده؛ نشانی سرویس و نام مدل رو توی تنظیمات مدل وارد کن."
                }
            )
        }
        val url = if (config.provider == ModelProviderId.PROTECTOR_WORKER) workerChatUrl(config.effectiveEndpoint) else chatCompletionsUrl(config.effectiveEndpoint)
        val headers = mutableMapOf("Content-Type" to "application/json; charset=utf-8")
        val credential = (if (config.provider == ModelProviderId.PROTECTOR_WORKER) config.workerSecret else config.apiKey).ifBlank { credentialResolver(config.provider) }
        if (credential.isNotBlank()) headers["Authorization"] = "Bearer ${credential.trim()}"
        val result = try {
            transport.post(url, headers, requestBody(config.effectiveModel, userText, memories, config.allowSensitiveMemories))
        } catch (error: Exception) {
            throw ModelException("اتصال به مدل کامل نشد؛ اینترنت و نشانی سرویس رو بررسی کن. (${error.javaClass.simpleName})")
        }
        if (result.status !in 200..299) {
            if (config.provider == ModelProviderId.PROTECTOR_WORKER && result.status in listOf(401, 403)) {
                throw ModelException("Secret مربوط به Worker Protector AI پذیرفته نشد؛ همان مقداری را در کارت امن وارد کن که در Cloudflare با نام PROTECTOR_API_KEY ذخیره کرده‌ای.", result.status, "auth")
            }
            if (config.provider == ModelProviderId.CLOUDFLARE && isQuotaError(result.status, "", result.body)) {
                throw ModelException(
                    "سهمیهٔ رایگان روزانهٔ Cloudflare Workers AI تموم شده؛ ده هزار Neuron روزانه‌ست و بعد از بازنشانی روزانه دوباره می‌شه استفاده کرد.",
                    result.status,
                    "quota",
                )
            }
            val category = when (result.status) {
                401, 403 -> "auth"
                429 -> "quota"
                in 500..599 -> "server"
                else -> "http"
            }
            throw ModelException("سرویس مدل خطا داد (کد ${result.status})؛ متن خطای سرور ذخیره نمی‌شود.", result.status, category)
        }
        return ModelAnswer(
            text = if (config.provider == ModelProviderId.PROTECTOR_WORKER) parseWorkerResponse(result.body) else parseResponse(result.body),
            provider = config.provider,
            model = config.effectiveModel,
        )
    }

    private fun isQuotaError(status: Int, detail: String, body: String): Boolean {
        val text = "$detail $body".lowercase()
        return status == 429 || listOf(
            "quota", "neuron", "rate limit", "too many requests", "daily limit", "exceeded",
        ).any { text.contains(it) }
    }

    companion object {
        fun workerChatUrl(endpoint: String): String {
            val clean = endpoint.trim().trimEnd('/')
            SafeUrl.validateHttps(clean, allowQuery = false, resolveDns = false)
            return if (clean.endsWith("/chat")) clean else "$clean/chat"
        }

        fun parseWorkerResponse(body: String): String {
            val root = try { JSONObject(body) } catch (_: Exception) {
                throw ModelException("پاسخ Worker Protector AI قابل خواندن نبود.")
            }
            val choices = root.optJSONArray("choices")?.optJSONObject(0)
            val candidates = listOf(
                choices?.optJSONObject("message")?.optString("content").orEmpty(),
                choices?.optString("text").orEmpty(),
                root.optString("response"), root.optString("text"),
                root.optString("answer"), root.optString("content"),
                root.optJSONObject("result")?.optString("response").orEmpty(),
                root.optJSONObject("result")?.optString("text").orEmpty(),
            )
            return candidates.firstOrNull { it.isNotBlank() }?.trim()
                ?: throw ModelException("Worker Protector AI پاسخ خالی برگرداند.")
        }

        fun chatCompletionsUrl(endpoint: String): String {
            val clean = endpoint.trim().trimEnd('/')
            SafeUrl.validateHttps(clean, allowQuery = false, resolveDns = false)
            return if (clean.endsWith("/chat/completions")) clean else "$clean/chat/completions"
        }

        fun requestBody(model: String, userText: String, memories: List<MemoryRecord>, allowSensitiveMemories: Boolean = false): String {
            val memoryText = memories
                .filter { it.status == MemoryStatus.ACTIVE && (it.sensitivity == MemorySensitivity.LOW || (allowSensitiveMemories && it.sensitivity == MemorySensitivity.SENSITIVE)) }
                .joinToString("\n") { record ->
                    val label = when (record.kind) {
                        MemoryKind.CODE -> "حافظهٔ کد، قانون یا نکتهٔ کد"
                        MemoryKind.PROJECT -> "حافظهٔ پروژه"
                        MemoryKind.PREFERENCE -> "ترجیح کاربر"
                        MemoryKind.FACT -> "حافظهٔ اصلی یا بلندمدت"
                        MemoryKind.CONVERSATION -> "گفت‌وگو"
                    }
                    "- [$label] ${record.text}"
                }
            val system = buildString {
                append("تو Protector AI هستی؛ فارسی، خودمانی، دقیق و دسترس‌پذیر جواب بده. ")
                append("حافظهٔ زیر فقط وقتی مرتبطه استفاده بشه و چیزی رو حدس نزن. ")
                append("حافظهٔ کد قانون‌های واقعی کد و تصمیم‌های پروژه‌ست و باید در کار کد رعایت بشه. حافظهٔ اصلی یا بلندمدت واسه شناخت کاربر و ترجیح‌هاست. مقدار رازهای حافظهٔ امن کوچک هرگز به مدل داده نمی‌شود و فقط ابزار داخلی با تأیید از آن استفاده می‌کند؛ هیچ رمز یا کلیدی نباید ذخیره یا تکرار بشه.")
                if (memoryText.isNotBlank()) append("\n\nحافظه‌های فعال مرتبط:\n").append(memoryText)
            }
            return JSONObject()
                .put("model", model.trim())
                .put(
                    "messages", JSONArray()
                        .put(JSONObject().put("role", "system").put("content", system))
                        .put(JSONObject().put("role", "user").put("content", userText))
                )
                .put("temperature", 0.7)
                .toString()
        }

        fun parseResponse(body: String): String {
            val root = try {
                JSONObject(body)
            } catch (_: Exception) {
                throw ModelException("پاسخ سرویس مدل قابل خواندن نبود.")
            }
            val content = root.optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content")
                .orEmpty()
                .trim()
            if (content.isBlank()) throw ModelException("مدل پاسخ خالی برگردوند.")
            return content
        }
    }
}
