package com.amiralizaheri.protectorai

import android.content.Context
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection

/**
 * کانکتور موجودیتی جدا از افزونه و MCP است: اتصال مستقیم به یک سرویس با نشانی،
 * اجازه‌های روشن و فقط مرجع عنوان راز در حافظهٔ امن کوچک. مقدار راز فقط هنگام
 * تست/فراخوانی داخلی از خزانه خوانده می‌شود و در مدل، گزارش یا دیتابیس نمی‌آید.
 */
class ConnectorClient(
    context: Context,
    private val transport: (String, Map<String, String>) -> HttpResult = ::getWithUrlConnection,
) {
    private val vault = SecureVaultDatabase(context)

    fun test(connector: ConnectorRecord, userApproved: Boolean): String {
        require(userApproved) { "تست کانکتور تأیید تو را می‌خواد." }
        SafeUrl.validateHttps(connector.endpoint, allowQuery = false, resolveDns = false)
        val headers = mutableMapOf("Accept" to "application/json")
        if (connector.authReference.isNotBlank()) {
            val entry = vault.findByTitle(connector.authReference)
                ?: throw IllegalArgumentException(
                    "مرجع «${connector.authReference}» در حافظهٔ امن کوچک پیدا نشد؛ اول با کارت امن ذخیره‌اش کن."
                )
            val credential = vault.useInternally(
                entry.id,
                "اتصال داخلی کانکتور ${connector.name} به ${connector.service}",
                userApproved = true,
            )
            headers["Authorization"] = "Bearer ${credential.trim()}"
        }
        val result = transport(connector.endpoint, headers)
        return when (result.status) {
            in 200..299 -> "کانکتور «${connector.name}» وصل شد؛ پاسخ سرویس ${result.status} بود."
            401, 403 -> "کانکتور «${connector.name}» به سرویس رسید ولی اجازه رد شد؛ پاسخ ${result.status} بود."
            else -> "کانکتور «${connector.name}» پاسخ ${result.status} گرفت؛ اتصال کامل تأیید نشد."
        }
    }

    companion object {
        private fun getWithUrlConnection(url: String, headers: Map<String, String>): HttpResult {
            val uri = SafeUrl.validateHttps(url, allowQuery = false, resolveDns = true)
            val connection = uri.toURL().openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.requestMethod = "GET"
                connection.connectTimeout = 20_000
                connection.readTimeout = 30_000
                headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
                val status = connection.responseCode
                if (status in 300..399) {
                    throw IllegalStateException("کانکتور redirect داد؛ واسه امنیت credential به مقصد دیگری فرستاده نشد.")
                }
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.use { input ->
                    val buffer = ByteArray(8192)
                    val out = ByteArrayOutputStream()
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        require(out.size() + read <= 1_000_000) { "پاسخ کانکتور بیش از حد بزرگ است." }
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
