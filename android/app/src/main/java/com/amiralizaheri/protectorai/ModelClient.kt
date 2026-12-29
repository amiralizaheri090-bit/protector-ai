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
    CLOUDFLARE("Cloudflare Workers AI"),
    GOOGLE_GEMINI("Google AI Studio/Gemini"),
    CUSTOM("OpenAI سازگار"),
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
    const val GEMINI_DEFAULT_MODEL = "gemini-3.5-flash-lite"
    const val GEMINI_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/openai"

    val presets = listOf(
        ModelProviderPreset(
            ModelProviderId.CLOUDFLARE,
            "Cloudflare Workers AI، ارائه‌دهندهٔ اصلی رایگان",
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
            "OpenAI سازگار",
            "حتماً نگه داشته شده؛ واسه fallback خودکار هنگام خطا یا تموم شدن سهمیه هم استفاده می‌شه.",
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
    val provider: ModelProviderId = ModelProviderId.CUSTOM,
    val accountId: String = "",
    val fallbackEndpoint: String = "",
    val fallbackModel: String = "",
    val fallbackApiKey: String = "",
    val geminiApiKey: String = "",
    val geminiModel: String = ModelProviders.GEMINI_DEFAULT_MODEL,
) {
    val effectiveEndpoint: String
        get() = when (provider) {
            ModelProviderId.CLOUDFLARE -> runCatching {
                ModelProviders.cloudflareEndpoint(accountId)
            }.getOrDefault("")
            ModelProviderId.GOOGLE_GEMINI -> ModelProviders.GEMINI_ENDPOINT
            ModelProviderId.CUSTOM -> endpoint.trim()
        }

    val effectiveModel: String
        get() = model.trim().ifBlank {
            when (provider) {
                ModelProviderId.CLOUDFLARE -> ModelProviders.CLOUDFLARE_DEFAULT_MODEL
                ModelProviderId.GOOGLE_GEMINI -> geminiModel.trim()
                    .ifBlank { ModelProviders.GEMINI_DEFAULT_MODEL }
                ModelProviderId.CUSTOM -> ""
            }.ifBlank {
                ""
            }
        }

    val isConfigured: Boolean
        get() = when (provider) {
            ModelProviderId.CLOUDFLARE ->
                accountId.isNotBlank() && apiKey.isNotBlank() && effectiveEndpoint.isNotBlank()
            ModelProviderId.GOOGLE_GEMINI -> geminiApiKey.isNotBlank() && effectiveModel.isNotBlank()
            ModelProviderId.CUSTOM -> endpoint.isNotBlank() && model.isNotBlank()
        }

    val hasFallback: Boolean
        get() = providerChain().size > 1

    fun providerConfig(id: ModelProviderId): ModelConfig = when (id) {
        ModelProviderId.CLOUDFLARE -> copy(provider = id)
        ModelProviderId.GOOGLE_GEMINI -> copy(
            provider = id,
            model = geminiModel,
            apiKey = geminiApiKey,
        )
        ModelProviderId.CUSTOM -> copy(
            provider = id,
            endpoint = fallbackEndpoint,
            model = fallbackModel,
            apiKey = fallbackApiKey,
        )
    }

    fun providerChain(): List<ModelConfig> {
        val order = listOf(provider) + ModelProviderId.entries.filter { it != provider }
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

    fun load(): ModelConfig {
        val provider = runCatching {
            ModelProviderId.valueOf(prefs.getString("provider", ModelProviderId.CLOUDFLARE.name).orEmpty())
        }.getOrDefault(ModelProviderId.CLOUDFLARE)
        val primaryKey = vaultSecret(CLOUDFLARE_TOKEN_TITLE)
            .ifBlank { decrypt(prefs.getString("api_key_encrypted", "").orEmpty()) }
        return ModelConfig(
            endpoint = prefs.getString("endpoint", "").orEmpty(),
            model = prefs.getString("model", "").orEmpty()
                .ifBlank { if (provider == ModelProviderId.CLOUDFLARE) ModelProviders.CLOUDFLARE_DEFAULT_MODEL else "" },
            apiKey = primaryKey,
            provider = provider,
            accountId = prefs.getString("cloudflare_account_id", "").orEmpty(),
            fallbackEndpoint = prefs.getString("fallback_endpoint", "").orEmpty(),
            fallbackModel = prefs.getString("fallback_model", "").orEmpty(),
            fallbackApiKey = vaultSecret(FALLBACK_KEY_TITLE)
                .ifBlank { vaultSecret(MODEL_KEY_TITLE) },
            geminiApiKey = vaultSecret(GEMINI_KEY_TITLE),
            geminiModel = prefs.getString("gemini_model", ModelProviders.GEMINI_DEFAULT_MODEL)
                .orEmpty().ifBlank { ModelProviders.GEMINI_DEFAULT_MODEL },
        )
    }

    fun save(config: ModelConfig) {
        prefs.edit()
            .putString("provider", config.provider.name)
            .putString("endpoint", config.endpoint.trim())
            .putString("model", config.effectiveModel)
            .putString("cloudflare_account_id", config.accountId.trim())
            .putString("fallback_endpoint", config.fallbackEndpoint.trim())
            .putString("fallback_model", config.fallbackModel.trim())
            .putString("gemini_model", config.geminiModel.trim()
                .ifBlank { ModelProviders.GEMINI_DEFAULT_MODEL })
            .remove("api_key_encrypted")
            .apply()
        saveVaultSecret(
            CLOUDFLARE_TOKEN_TITLE,
            "Cloudflare",
            config.apiKey,
        )
        saveVaultSecret(GEMINI_KEY_TITLE, "Google AI Studio", config.geminiApiKey)
        saveVaultSecret(FALLBACK_KEY_TITLE, "OpenAI سازگار", config.fallbackApiKey)
    }

    fun clearKey() {
        prefs.edit().remove("api_key_encrypted").apply()
        listOf(MODEL_KEY_TITLE, CLOUDFLARE_TOKEN_TITLE, GEMINI_KEY_TITLE, FALLBACK_KEY_TITLE).forEach { title ->
            vault.findByTitle(title)?.let { vault.delete(it.id, userApproved = true) }
        }
    }

    companion object {
        const val MODEL_KEY_TITLE = "کلید مدل"
        const val CLOUDFLARE_TOKEN_TITLE = "توکن Cloudflare Workers AI"
        const val GEMINI_KEY_TITLE = "کلید Google AI Studio/Gemini"
        const val FALLBACK_KEY_TITLE = "کلید OpenAI سازگار"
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
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = 30_000
        connection.readTimeout = 120_000
        connection.doOutput = true
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val status = connection.responseCode
        val stream = if (status in 200..299) connection.inputStream else connection.errorStream
        val responseBody = stream?.let {
            BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { reader -> reader.readText() }
        }.orEmpty()
        connection.disconnect()
        return HttpResult(status, responseBody)
    }
}

class ModelException(message: String) : Exception(message)

class OpenAiCompatibleModelClient(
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
                lastError = error
                attempts += "${providerConfig.provider.persianName}: ${error.message.orEmpty()}"
            }
        }
        throw ModelException(
            "همهٔ ارائه‌دهنده‌های تنظیم‌شده خطا دادن. " +
                attempts.joinToString("؛ ") +
                (lastError?.message?.let { " آخرین خطا: $it" } ?: "")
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
                    ModelProviderId.CLOUDFLARE ->
                        "Cloudflare Workers AI هنوز وصل نیست؛ Account ID و توکن خودت رو توی کارت امن تنظیمات مدل وارد کن."
                    ModelProviderId.GOOGLE_GEMINI ->
                        "Google AI Studio/Gemini هنوز وصل نیست؛ API key خودت رو توی کارت امن تنظیمات مدل وارد کن."
                    ModelProviderId.CUSTOM ->
                    "مدل واقعی هنوز تنظیم نشده؛ نشانی سرویس و نام مدل رو توی تنظیمات مدل وارد کن."
                }
            )
        }
        val url = chatCompletionsUrl(config.effectiveEndpoint)
        val headers = mutableMapOf("Content-Type" to "application/json; charset=utf-8")
        if (config.apiKey.isNotBlank()) headers["Authorization"] = "Bearer ${config.apiKey.trim()}"
        val result = try {
            transport.post(url, headers, requestBody(config.effectiveModel, userText, memories))
        } catch (error: Exception) {
            throw ModelException("اتصال به مدل کامل نشد؛ اینترنت و نشانی سرویس رو بررسی کن. (${error.javaClass.simpleName})")
        }
        if (result.status !in 200..299) {
            val detail = runCatching {
                JSONObject(result.body).optJSONObject("error")?.optString("message").orEmpty()
            }.getOrDefault("")
            if (config.provider == ModelProviderId.CLOUDFLARE && isQuotaError(result.status, detail, result.body)) {
                throw ModelException(
                    "سهمیهٔ رایگان روزانهٔ Cloudflare Workers AI تموم شده؛ " +
                        "ده هزار Neuron روزانه‌ست و بعد از بازنشانی روزانه دوباره می‌شه استفاده کرد."
                )
            }
            throw ModelException(
                "سرویس مدل خطا داد (کد ${result.status})" +
                    if (detail.isBlank()) "." else ": $detail"
            )
        }
        return ModelAnswer(
            text = parseResponse(result.body),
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
        fun chatCompletionsUrl(endpoint: String): String {
            val clean = endpoint.trim().trimEnd('/')
            require(clean.startsWith("https://") || clean.startsWith("http://127.0.0.1") || clean.startsWith("http://localhost")) {
                "نشانی سرویس باید HTTPS باشد."
            }
            return if (clean.endsWith("/chat/completions")) clean else "$clean/chat/completions"
        }

        fun requestBody(model: String, userText: String, memories: List<MemoryRecord>): String {
            val memoryText = memories
                .filter { it.status == MemoryStatus.ACTIVE && it.sensitivity != MemorySensitivity.SECRET }
                .joinToString("\n") { record ->
                    val label = when (record.kind) {
                        MemoryKind.CODE -> "حافظهٔ کد"
                        MemoryKind.PROJECT -> "حافظهٔ پروژه"
                        MemoryKind.PREFERENCE -> "ترجیح کاربر"
                        MemoryKind.FACT -> "خاطرهٔ فعال"
                        MemoryKind.CONVERSATION -> "گفت‌وگو"
                    }
                    "- [$label] ${record.text}"
                }
            val system = buildString {
                append("تو Protector AI هستی؛ فارسی، خودمانی، دقیق و دسترس‌پذیر جواب بده. ")
                append("حافظهٔ زیر فقط وقتی مرتبطه استفاده بشه و چیزی رو حدس نزن. ")
                append("حافظهٔ کد واسه تصمیم‌ها، خطاها و وضعیت پروژه‌ست؛ هیچ رمز یا کلیدی نباید ذخیره یا تکرار بشه.")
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
