package com.amiralizaheri.protectorai

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection

enum class ThemeMode(val persianName: String) {
    SYSTEM("هماهنگ با گوشی"), LIGHT("روشن"), DARK("تیره")
}

enum class AccentColor(val persianName: String) {
    BLUE("آبی"), GREEN("سبز"), PURPLE("بنفش"), ORANGE("نارنجی")
}

data class AppSettingsState(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val accentColor: AccentColor = AccentColor.BLUE,
    val highContrast: Boolean = false,
    val fontScalePercent: Int = 100,
    val compactLayout: Boolean = false,
    val reduceMotion: Boolean = false,
    val verboseStatus: Boolean = true,
    val privateModeByDefault: Boolean = false,
    val automaticMemory: Boolean = true,
    val autoUpdateCheck: Boolean = true,
    val updateManifestUrl: String = DEFAULT_UPDATE_MANIFEST_URL,
    val updateCheckIntervalHours: Int = 6,
    val lastUpdateCheckAt: Long = 0L,
    val lastUpdateResult: String = "هنوز بررسی نشده است.",
    val dismissedUpdateVersionCode: Long = 0L,
    val ttsRatePercent: Int = 100,
    val ttsPitchPercent: Int = 100,
    val ttsVoice: ProtectorVoice = ProtectorVoice.DILARA,
    val githubPluginEnabled: Boolean = false,
    val githubConnectorEnabled: Boolean = false,
    val githubDeepEnabled: Boolean = false,
    val githubRepo: String = "amiralizaheri090-bit/protector-ai",
) {
    fun validated(): AppSettingsState {
        require(fontScalePercent in 80..180) { "اندازهٔ نوشته باید بین هشتاد تا صد و هشتاد درصد باشد." }
        require(updateCheckIntervalHours in listOf(1, 6, 12, 24)) { "فاصلهٔ بررسی به‌روزرسانی معتبر نیست." }
        require(ttsRatePercent in 50..200 && ttsPitchPercent in 50..200) { "سرعت و زیر و بمی صدا معتبر نیست." }
        if (updateManifestUrl.isNotBlank()) {
            SafeUrl.validateHttps(updateManifestUrl.trim(), allowQuery = false, resolveDns = false)
        }
        require(MemoryPolicy.sensitivity(updateManifestUrl) != MemorySensitivity.SECRET) {
            "نشانی منبع به‌روزرسانی نباید راز یا توکن داشته باشد."
        }
        return copy(updateManifestUrl = updateManifestUrl.trim())
    }

    companion object {
        // منبع پیش‌فرض فقط فایل manifest عمومی است؛ کاربر می‌تواند در تنظیمات عوضش کند.
        const val DEFAULT_UPDATE_MANIFEST_URL =
            "https://raw.githubusercontent.com/amiralizaheri090-bit/protector-ai/main/update.json"
    }
}

/**
 * ذخیرهٔ تنظیمات هم‌زمان و ماندگار است: commit نتیجه را برمی‌گرداند و بعد همان
 * SharedPreferences دوباره خوانده و با مقدار خواسته‌شده مقایسه می‌شود.
 */
class AppSettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("app-settings", Context.MODE_PRIVATE)

    fun load(): AppSettingsState = AppSettingsState(
        themeMode = enumValue(prefs.getString("theme_mode", null), ThemeMode.SYSTEM),
        accentColor = enumValue(prefs.getString("accent_color", null), AccentColor.BLUE),
        highContrast = prefs.getBoolean("high_contrast", false),
        fontScalePercent = prefs.getInt("font_scale_percent", 100),
        compactLayout = prefs.getBoolean("compact_layout", false),
        reduceMotion = prefs.getBoolean("reduce_motion", false),
        verboseStatus = prefs.getBoolean("verbose_status", true),
        privateModeByDefault = prefs.getBoolean("private_mode_by_default", false),
        automaticMemory = prefs.getBoolean("automatic_memory", true),
        autoUpdateCheck = prefs.getBoolean("auto_update_check", true),
        updateManifestUrl = prefs.getString(
            "update_manifest_url", AppSettingsState.DEFAULT_UPDATE_MANIFEST_URL
        ).orEmpty(),
        updateCheckIntervalHours = prefs.getInt("update_check_interval_hours", 6),
        lastUpdateCheckAt = prefs.getLong("last_update_check_at", 0L),
        lastUpdateResult = prefs.getString("last_update_result", "هنوز بررسی نشده است.").orEmpty(),
        dismissedUpdateVersionCode = prefs.getLong("dismissed_update_version_code", 0L),
        ttsRatePercent = prefs.getInt("tts_rate_percent", 100),
        ttsPitchPercent = prefs.getInt("tts_pitch_percent", 100),
        ttsVoice = enumValue(prefs.getString("tts_voice", null), ProtectorVoice.DILARA),
        githubPluginEnabled = prefs.getBoolean("github_plugin_enabled", false),
        githubConnectorEnabled = prefs.getBoolean("github_connector_enabled", false),
        githubDeepEnabled = prefs.getBoolean("github_deep_enabled", false),
        githubRepo = prefs.getString("github_repo", "amiralizaheri090-bit/protector-ai").orEmpty(),
    )

    fun save(state: AppSettingsState): AppSettingsState {
        val clean = state.validated()
        val committed = prefs.edit()
            .putString("theme_mode", clean.themeMode.name)
            .putString("accent_color", clean.accentColor.name)
            .putBoolean("high_contrast", clean.highContrast)
            .putInt("font_scale_percent", clean.fontScalePercent)
            .putBoolean("compact_layout", clean.compactLayout)
            .putBoolean("reduce_motion", clean.reduceMotion)
            .putBoolean("verbose_status", clean.verboseStatus)
            .putBoolean("private_mode_by_default", clean.privateModeByDefault)
            .putBoolean("automatic_memory", clean.automaticMemory)
            .putBoolean("auto_update_check", clean.autoUpdateCheck)
            .putString("update_manifest_url", clean.updateManifestUrl)
            .putInt("update_check_interval_hours", clean.updateCheckIntervalHours)
            .putLong("last_update_check_at", clean.lastUpdateCheckAt)
            .putString("last_update_result", clean.lastUpdateResult)
            .putLong("dismissed_update_version_code", clean.dismissedUpdateVersionCode)
            .putInt("tts_rate_percent", clean.ttsRatePercent)
            .putInt("tts_pitch_percent", clean.ttsPitchPercent)
            .putString("tts_voice", clean.ttsVoice.name)
            .putBoolean("github_plugin_enabled", clean.githubPluginEnabled)
            .putBoolean("github_connector_enabled", clean.githubConnectorEnabled)
            .putBoolean("github_deep_enabled", clean.githubDeepEnabled)
            .putString("github_repo", clean.githubRepo)
            .commit()
        check(committed) { "ذخیرهٔ تنظیمات روی گوشی کامل نشد؛ چیزی ذخیره‌شده اعلام نمی‌شود." }
        val reloaded = load()
        check(reloaded == clean) {
            "تنظیمات پس از ذخیره دوباره خوانده شد ولی با مقدار خواسته‌شده یکی نبود؛ ذخیره تأیید نشد."
        }
        return reloaded
    }

    private inline fun <reified T : Enum<T>> enumValue(raw: String?, fallback: T): T =
        runCatching { enumValueOf<T>(raw.orEmpty()) }.getOrDefault(fallback)
}

data class UpdateInfo(
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val notes: String = "",
    val sha256: String = "",
    val added: List<String> = emptyList(),
    val remaining: List<String> = emptyList(),
    val unchanged: List<String> = emptyList(),
    val fixed: List<String> = emptyList(),
    val limitations: List<String> = emptyList(),
    val simpleExplanation: String = "",
    val technicalExplanation: String = "",
) {
    fun isNewerThan(currentVersionCode: Long): Boolean = versionCode > currentVersionCode
}

fun interface UpdateTransport {
    fun get(url: String): HttpResult
}

class UrlConnectionUpdateTransport : UpdateTransport {
    override fun get(url: String): HttpResult {
        val uri = SafeUrl.validateHttps(url, allowQuery = false, resolveDns = true, trustedPublicHosts = setOf("raw.githubusercontent.com", "github.com"))
        val connection = uri.toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = "GET"
            connection.connectTimeout = 20_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("Accept", "application/json")
            val status = connection.responseCode
            if (status in 300..399) {
                throw IllegalStateException("منبع به‌روزرسانی redirect داد؛ واسه امنیت دنبالش نرفتیم.")
            }
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { input ->
                val buffer = ByteArray(8192)
                val out = ByteArrayOutputStream()
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    require(out.size() + read <= 1_000_000) { "فایل مشخصات به‌روزرسانی بیش از حد بزرگ است." }
                    out.write(buffer, 0, read)
                }
                out.toString(Charsets.UTF_8.name())
            }.orEmpty()
            return HttpResult(status, body)
        } finally {
            connection.disconnect()
        }
    }
}

object UpdateChecker {
    fun shouldCheck(state: AppSettingsState, nowMillis: Long, force: Boolean = false): Boolean {
        if (state.updateManifestUrl.isBlank()) return false
        if (force) return true
        if (!state.autoUpdateCheck) return false
        if (state.lastUpdateCheckAt <= 0L) return true
        val intervalMillis = state.updateCheckIntervalHours.coerceAtLeast(1) * 60L * 60L * 1000L
        return nowMillis - state.lastUpdateCheckAt >= intervalMillis
    }

    fun parseManifest(body: String): UpdateInfo {
        val root = JSONObject(body)
        val versionCode = root.optLong("versionCode", 0L)
        val versionName = root.optString("versionName").trim()
        val apkUrl = root.optString("apkUrl").trim()
        val notes = root.optString("notes").trim().take(4000)
        val sha256 = root.optString("sha256").trim().lowercase()
        require(versionCode > 0L) { "در فایل به‌روزرسانی شمارهٔ نسخه درست نیست." }
        require(versionName.isNotBlank()) { "در فایل به‌روزرسانی نام نسخه نیست." }
        require(apkUrl.isNotBlank()) { "در فایل به‌روزرسانی نشانی APK نیست." }
        SafeUrl.validateHttps(apkUrl, allowQuery = false, resolveDns = false)
        require(sha256.isBlank() || sha256.matches(Regex("[0-9a-f]{64}"))) {
            "کد بررسی APK در فایل به‌روزرسانی درست نیست."
        }
        fun listField(name: String): List<String> {
            val array = root.optJSONArray(name) ?: return emptyList()
            return (0 until array.length()).mapNotNull {
                array.optString(it).trim().take(1000).takeIf { item -> item.isNotBlank() }
            }.take(30)
        }
        val added = listField("added")
        val remaining = listField("remaining")
        val unchanged = listField("unchanged")
        val fixed = listField("fixed")
        val limitations = listField("limitations")
        val simpleExplanation = root.optString("simpleExplanation").trim().take(2000)
        val technicalExplanation = root.optString("technicalExplanation").trim().take(2000)
        val allText = listOf(apkUrl, notes, simpleExplanation, technicalExplanation)
            .plus(added).plus(remaining).plus(unchanged).plus(fixed).plus(limitations)
            .joinToString(" ")
        require(MemoryPolicy.sensitivity(allText) != MemorySensitivity.SECRET) {
            "فایل به‌روزرسانی نباید راز یا توکن داشته باشد."
        }
        return UpdateInfo(
            versionCode, versionName, apkUrl, notes, sha256,
            added, remaining, unchanged, fixed, limitations,
            simpleExplanation, technicalExplanation,
        )
    }

    fun check(
        manifestUrl: String,
        currentVersionCode: Long,
        transport: UpdateTransport = UrlConnectionUpdateTransport(),
    ): UpdateInfo? {
        val cleanUrl = manifestUrl.trim()
        require(cleanUrl.isNotBlank()) { "نشانی منبع به‌روزرسانی خالی است." }
        SafeUrl.validateHttps(cleanUrl, allowQuery = false, resolveDns = false)
        val result = transport.get(cleanUrl)
        require(result.status in 200..299) {
            "بررسی به‌روزرسانی کامل نشد؛ منبع پاسخ ${result.status} داد."
        }
        val info = parseManifest(result.body)
        return info.takeIf { it.isNewerThan(currentVersionCode) }
    }
}


@Suppress("DEPRECATION")
internal fun PackageInfo.compatLongVersionCode(): Long =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) longVersionCode else versionCode.toLong()
