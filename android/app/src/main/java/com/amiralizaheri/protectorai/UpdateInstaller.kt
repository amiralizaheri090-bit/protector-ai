package com.amiralizaheri.protectorai

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

object UpdateInstaller {
    private val trustedHosts = setOf(
        "github.com",
        "raw.githubusercontent.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
    )

    fun downloadAndVerify(context: Context, info: UpdateInfo): File {
        require(info.sha256.matches(Regex("[0-9a-f]{64}"))) {
            "کد بررسی SHA-256 نسخهٔ تازه کامل نیست؛ نصب شروع نشد."
        }
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "protector-ai-${info.versionName}.apk")
        val partial = File(dir, target.name + ".part")
        partial.delete()
        download(info.apkUrl, partial)
        val actualSha = sha256(partial)
        require(actualSha == info.sha256.lowercase()) {
            partial.delete()
            "کد بررسی APK با فایل به‌روزرسانی یکی نبود؛ نصب شروع نشد."
        }
        verifyPackage(context, partial, info)
        if (target.exists()) target.delete()
        check(partial.renameTo(target)) { "فایل به‌روزرسانی آماده نشد." }
        return target
    }

    fun installIntent(context: Context, apk: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            context.packageName + ".fileprovider",
            apk,
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()

    fun installPermissionIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:" + context.packageName),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    internal fun verifyPackage(context: Context, apk: File, info: UpdateInfo) {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        }
        val archive = context.packageManager.getPackageArchiveInfo(apk.absolutePath, flags)
            ?: error("فایل دانلودشده APK معتبر نیست؛ نصب شروع نشد.")
        require(archive.packageName == context.packageName) {
            "APK دانلودشده مال Protector AI نیست؛ نصب شروع نشد."
        }
        val archiveVersion = archive.compatLongVersionCode()
        require(archiveVersion == info.versionCode) {
            "نسخهٔ APK با فایل به‌روزرسانی یکی نیست؛ نصب شروع نشد."
        }
        val current = context.packageManager.getPackageInfo(context.packageName, flags)
        require(archiveVersion > current.compatLongVersionCode()) {
            "نسخهٔ دانلودشده تازه‌تر از نسخهٔ نصب‌شده نیست؛ نصب شروع نشد."
        }
        require(signingDigests(archive) == signingDigests(current)) {
            "امضای نسخهٔ تازه با نسخهٔ نصب‌شده یکی نیست؛ نصب شروع نشد."
        }
    }

    internal fun signingDigests(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signing = info.signingInfo ?: return emptySet()
            if (signing.hasMultipleSigners()) {
                signing.apkContentsSigners
            } else {
                signing.signingCertificateHistory
            }
        } else {
            @Suppress("DEPRECATION") info.signatures
        } ?: return emptySet()
        return signatures.map { signature ->
            MessageDigest.getInstance("SHA-256")
                .digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    internal fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun download(url: String, target: File) {
        var current = url
        repeat(6) { redirectCount ->
            val uri = SafeUrl.validateHttps(
                current,
                allowQuery = true,
                resolveDns = true,
                trustedPublicHosts = trustedHosts,
            )
            require(uri.host.lowercase() in trustedHosts) {
                "منبع دانلود به‌روزرسانی معتبر نیست؛ نصب شروع نشد."
            }
            val connection = uri.toURL().openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.requestMethod = "GET"
                connection.connectTimeout = 20_000
                connection.readTimeout = 60_000
                connection.setRequestProperty("Accept", "application/vnd.android.package-archive")
                val status = connection.responseCode
                if (status in 300..399) {
                    val location = connection.getHeaderField("Location")
                        ?: error("منبع دانلود نشانی ادامه نداد.")
                    current = URI(current).resolve(location).toString()
                    if (redirectCount == 5) error("دانلود به‌روزرسانی بیش از حد redirect شد.")
                    return@repeat
                }
                require(status in 200..299) {
                    "دانلود به‌روزرسانی کامل نشد؛ منبع پاسخ $status داد."
                }
                connection.inputStream.use { input ->
                    target.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            require(total <= 200_000_000L) {
                                "فایل به‌روزرسانی بیش از حد بزرگ است."
                            }
                            output.write(buffer, 0, read)
                        }
                    }
                }
                return
            } finally {
                connection.disconnect()
            }
        }
        error("دانلود به‌روزرسانی کامل نشد.")
    }
}
