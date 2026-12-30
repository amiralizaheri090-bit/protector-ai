package com.amiralizaheri.protectorai

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection

/**
 * اتصال سه‌لایهٔ GitHub با ترتیب اجباری: اول افزونه، بعد کانکتور، بعد اتصال
 * عمیق با توکن. هر لایه وضعیت و تست واقعی خودش را دارد و قطع شدن یکی، بقیه را
 * خراب نمی‌کند؛ هسته فقط یک مسیر اصلی انتخاب می‌کند و نتیجه را بررسی می‌کند.
 * مقدار توکن فقط در حافظهٔ امن کوچک است و هنگام تست داخلی خوانده می‌شود؛ در
 * چت، مدل، گزارش، کد یا گیت نمی‌آید.
 */
object GitHubLayerOrder {
    fun canEnableConnector(pluginEnabled: Boolean): Boolean = pluginEnabled
    fun canEnableDeep(pluginEnabled: Boolean, connectorEnabled: Boolean): Boolean =
        pluginEnabled && connectorEnabled

    fun validate(state: AppSettingsState) {
        require(!state.githubConnectorEnabled || state.githubPluginEnabled) {
            "اول افزونهٔ GitHub را فعال کن، بعد کانکتور را."
        }
        require(!state.githubDeepEnabled || (state.githubPluginEnabled && state.githubConnectorEnabled)) {
            "اتصال عمیق GitHub بعد از افزونه و کانکتور فعال می‌شود."
        }
        require(state.githubRepo.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) {
            "نام ریپوی GitHub باید به شکل صاحب/ریپو باشد."
        }
    }
}

const val GITHUB_DEEP_TOKEN_TITLE = "توکن عمیق GitHub"

data class GitHubLayerResult(val ok: Boolean, val message: String)

class GitHubLayersClient(
    context: Context,
    private val transport: (String, Map<String, String>) -> HttpResult = ::getGitHub,
) {
    private val vault = SecureVaultDatabase(context)

    /** لایهٔ یک، افزونه: دسترسی سطحی خواندنی به API عمومی GitHub، بدون توکن. */
    fun testPlugin(repo: String): GitHubLayerResult {
        val result = transport("https://api.github.com/repos/$repo", baseHeaders())
        return when (result.status) {
            in 200..299 -> {
                val name = runCatching { JSONObject(result.body).optString("full_name") }
                    .getOrDefault(repo)
                GitHubLayerResult(true, "افزونهٔ GitHub وصل شد؛ ریپوی $name خوانده شد.")
            }
            404 -> GitHubLayerResult(false, "افزونهٔ GitHub به API رسید ولی ریپو پیدا نشد یا خصوصی است.")
            403 -> GitHubLayerResult(false, "افزونهٔ GitHub به سقف درخواست عمومی رسید؛ کمی بعد دوباره تست کن.")
            else -> GitHubLayerResult(false, "افزونهٔ GitHub پاسخ ${result.status} گرفت؛ اتصال تأیید نشد.")
        }
    }

    /** لایهٔ دو، کانکتور: هویت حساب با توکن حافظهٔ امن کوچک، استفادهٔ داخلی. */
    fun testConnector(userApproved: Boolean): GitHubLayerResult {
        require(userApproved) { "تست کانکتور GitHub تأیید تو را می‌خواد." }
        val token = deepToken("تست داخلی کانکتور GitHub")
            ?: return GitHubLayerResult(false, "توکن GitHub در حافظهٔ امن کوچک نیست؛ اول در کارت امن ذخیره‌اش کن.")
        val result = transport(
            "https://api.github.com/user",
            baseHeaders() + ("Authorization" to "Bearer $token"),
        )
        return when (result.status) {
            in 200..299 -> {
                val login = runCatching { JSONObject(result.body).optString("login") }.getOrDefault("")
                GitHubLayerResult(true, "کانکتور GitHub وصل شد؛ حساب $login تأیید شد.")
            }
            401 -> GitHubLayerResult(false, "کانکتور GitHub رد شد؛ توکن معتبر نیست یا منقضی شده است.")
            403 -> GitHubLayerResult(false, "کانکتور GitHub اجازه نگرفت؛ دسترسی توکن را بررسی کن.")
            else -> GitHubLayerResult(false, "کانکتور GitHub پاسخ ${result.status} گرفت؛ اتصال تأیید نشد.")
        }
    }

    /**
     * لایهٔ سه، اتصال عمیق: دسترسی نوشتن و Workflow روی ریپو با توکن خود کاربر.
     * اگر GitHub اجازهٔ Workflow نداد، صادقانه گفته می‌شود و مسیر مرورگر پیشنهاد
     * می‌شود؛ موفقیت الکی اعلام نمی‌شود.
     */
    fun testDeep(repo: String, userApproved: Boolean): GitHubLayerResult {
        require(userApproved) { "تست اتصال عمیق GitHub تأیید تو را می‌خواد." }
        val token = deepToken("تست داخلی اتصال عمیق GitHub")
            ?: return GitHubLayerResult(false, "توکن عمیق GitHub در حافظهٔ امن کوچک نیست؛ اول در کارت امن ذخیره‌اش کن.")
        val headers = baseHeaders() + ("Authorization" to "Bearer $token")
        val repoResult = transport("https://api.github.com/repos/$repo", headers)
        if (repoResult.status !in 200..299) {
            return GitHubLayerResult(
                false,
                "اتصال عمیق به ریپو نرسید؛ پاسخ ${repoResult.status}. دسترسی توکن به همین ریپو را بررسی کن.",
            )
        }
        val permissions = runCatching {
            JSONObject(repoResult.body).optJSONObject("permissions")
        }.getOrNull()
        val canPush = permissions?.optBoolean("push") == true ||
            permissions?.optBoolean("admin") == true
        if (!canPush) {
            return GitHubLayerResult(
                false,
                "توکن فقط خواندنی است و دسترسی نوشتن روی ریپو ندارد؛ اتصال عمیق کامل نیست.",
            )
        }
        val actions = transport(
            "https://api.github.com/repos/$repo/actions/permissions",
            headers,
        )
        return if (actions.status in 200..299) {
            GitHubLayerResult(
                true,
                "اتصال عمیق GitHub وصل شد؛ دسترسی نوشتن و بررسی Workflow روی ریپو تأیید شد.",
            )
        } else {
            GitHubLayerResult(
                false,
                "دسترسی نوشتن هست ولی GitHub اجازهٔ Workflow نداد؛ پاسخ ${actions.status}. " +
                    "در این حالت فایل Workflow از مرورگر گذاشته می‌شود و بقیهٔ کارها با همین اتصال ادامه پیدا می‌کند.",
            )
        }
    }

    private fun deepToken(purpose: String): String? {
        val entry = vault.findByTitle(GITHUB_DEEP_TOKEN_TITLE) ?: return null
        return vault.useInternally(entry.id, purpose, userApproved = true).trim()
            .takeIf { it.isNotBlank() }
    }

    private fun baseHeaders(): Map<String, String> = mapOf(
        "Accept" to "application/vnd.github+json",
        "X-GitHub-Api-Version" to "2022-11-28",
    )

    companion object {
        private fun getGitHub(url: String, headers: Map<String, String>): HttpResult {
            val uri = SafeUrl.validateHttps(
                url,
                allowQuery = false,
                resolveDns = true,
                trustedPublicHosts = setOf("api.github.com"),
            )
            require(uri.host.lowercase() == "api.github.com") { "مقصد GitHub معتبر نیست." }
            val connection = uri.toURL().openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.requestMethod = "GET"
                connection.connectTimeout = 20_000
                connection.readTimeout = 30_000
                headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
                val status = connection.responseCode
                if (status in 300..399) {
                    throw IllegalStateException("GitHub redirect داد؛ واسه امنیت credential به مقصد دیگری فرستاده نشد.")
                }
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.use { input ->
                    val buffer = ByteArray(8192)
                    val out = ByteArrayOutputStream()
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        require(out.size() + read <= 1_000_000) { "پاسخ GitHub بیش از حد بزرگ است." }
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
}
