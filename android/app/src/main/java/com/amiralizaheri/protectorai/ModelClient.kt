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

data class ModelConfig(val endpoint: String = "", val model: String = "", val apiKey: String = "") {
    val isConfigured: Boolean get() = endpoint.isNotBlank() && model.isNotBlank()
}

class ModelSettings(context: Context) {
    private val prefs = context.getSharedPreferences("model-settings", Context.MODE_PRIVATE)
    private val vault = SecureVaultDatabase(context)

    fun load(): ModelConfig {
        val vaultEntry = vault.findByTitle(MODEL_KEY_TITLE)
        val key = if (vaultEntry != null) {
            runCatching {
                vault.useInternally(vaultEntry.id, "اتصال داخلی به سرویس مدل", userApproved = true)
            }.getOrDefault("")
        } else {
            decrypt(prefs.getString("api_key_encrypted", "").orEmpty())
        }
        return ModelConfig(
            endpoint = prefs.getString("endpoint", "").orEmpty(),
            model = prefs.getString("model", "").orEmpty(),
            apiKey = key,
        )
    }

    fun save(config: ModelConfig) {
        prefs.edit()
            .putString("endpoint", config.endpoint.trim())
            .putString("model", config.model.trim())
            .remove("api_key_encrypted")
            .apply()
        val key = config.apiKey.trim()
        if (key.isNotBlank()) {
            vault.findByTitle(MODEL_KEY_TITLE)?.let { vault.delete(it.id, userApproved = true) }
            vault.add(MODEL_KEY_TITLE, "کلید API", key, service = "سرویس مدل", username = "")
        }
    }

    fun clearKey() {
        prefs.edit().remove("api_key_encrypted").apply()
        vault.findByTitle(MODEL_KEY_TITLE)?.let { vault.delete(it.id, userApproved = true) }
    }

    companion object {
        const val MODEL_KEY_TITLE = "کلید مدل"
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

    private fun encrypt(value: String): String {
        if (value.isEmpty()) return ""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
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
    fun chat(config: ModelConfig, userText: String, memories: List<MemoryRecord>): String {
        if (!config.isConfigured) {
            throw ModelException("مدل واقعی هنوز تنظیم نشده؛ نشانی سرویس و نام مدل رو توی تنظیمات مدل وارد کن.")
        }
        val url = chatCompletionsUrl(config.endpoint)
        val headers = mutableMapOf("Content-Type" to "application/json; charset=utf-8")
        if (config.apiKey.isNotBlank()) headers["Authorization"] = "Bearer ${config.apiKey.trim()}"
        val result = try {
            transport.post(url, headers, requestBody(config.model, userText, memories))
        } catch (error: Exception) {
            throw ModelException("اتصال به مدل کامل نشد؛ اینترنت و نشانی سرویس رو بررسی کن. (${error.javaClass.simpleName})")
        }
        if (result.status !in 200..299) {
            val detail = runCatching {
                JSONObject(result.body).optJSONObject("error")?.optString("message").orEmpty()
            }.getOrDefault("")
            throw ModelException(
                "سرویس مدل خطا داد (کد ${result.status})" +
                    if (detail.isBlank()) "." else ": $detail"
            )
        }
        return parseResponse(result.body)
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
