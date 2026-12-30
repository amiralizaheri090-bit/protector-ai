package com.amiralizaheri.protectorai

import java.net.IDN
import java.net.InetAddress
import java.net.URI

object SecretRedactor {
    private val patterns = listOf(
        Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]{8,}"),
        Regex("(?i)\\b(api[_ -]?key|access[_ -]?token|auth[_ -]?token|refresh[_ -]?token|password|passwd|secret|private[_ -]?key|client[_ -]?secret)\\b\\s*[:=]\\s*(\\\"[^\\\"]*\\\"|'[^']*'|\\S+)"),
        Regex("(?i)(رمز عبور|رمز|پسورد|توکن|کلید مخفی|کلید API|secret key)\\s*(من|تلگرام|گیت‌هاب|github|telegram|cloudflare)?\\s*[:=]\\s*(\\\"[^\\\"]*\\\"|'[^']*'|\\S+)"),
        Regex("\\b(sk-[A-Za-z0-9_-]{16,}|ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|xox[baprs]-[A-Za-z0-9-]{10,}|AIza[A-Za-z0-9_-]{20,}|AKIA[0-9A-Z]{16})\\b"),
        Regex("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\b"),
        Regex("-----BEGIN (RSA |EC |OPENSSH )?PRIVATE KEY-----[\\s\\S]*?-----END (RSA |EC |OPENSSH )?PRIVATE KEY-----"),
        Regex("(?i)\\b[a-z][a-z0-9+.-]*://[^\\s/@:]+:[^\\s/@]+@"),
    )

    fun containsSecret(text: String): Boolean = patterns.any { it.containsMatchIn(text) }

    fun redact(text: String): String {
        var result = text
        patterns.forEach { pattern -> result = pattern.replace(result, "[راز حذف شد]") }
        return result
    }
}

object SafeUrl {
    private val blockedSuffixes = listOf(
        ".localhost", ".local", ".internal", ".home", ".lan", ".corp", ".intranet",
    )

    /**
     * فقط HTTPS عمومی. credential داخل URL، host خصوصی/محلی و redirect ناامن رد می‌شود.
     * resolveDns در مسیر واقعی شبکه روشن است؛ تست واحد قالب URL می‌تواند آن را خاموش کند.
     */
    fun validateHttps(
        rawUrl: String,
        allowQuery: Boolean = false,
        resolveDns: Boolean = true,
        trustedPublicHosts: Set<String> = emptySet(),
    ): URI {
        val clean = rawUrl.trim()
        require(clean.isNotBlank() && clean.none { it.isWhitespace() || it.isISOControl() }) {
            "نشانی معتبر نیست."
        }
        val uri = try {
            URI(clean)
        } catch (_: Exception) {
            throw IllegalArgumentException("نشانی معتبر نیست.")
        }
        require(uri.scheme.equals("https", ignoreCase = true)) { "نشانی باید HTTPS باشد." }
        require(uri.userInfo.isNullOrBlank()) { "credential داخل نشانی مجاز نیست." }
        require(uri.fragment.isNullOrBlank()) { "بخش fragment در نشانی سرویس مجاز نیست." }
        if (!allowQuery) {
            require(uri.query.isNullOrBlank()) { "query در نشانی سرویس مجاز نیست." }
        }
        val rawHost = uri.host?.trim()?.trimEnd('.')?.lowercase()
            ?: throw IllegalArgumentException("نام میزبان نشانی معتبر نیست.")
        require(rawHost.isNotBlank()) { "نام میزبان نشانی معتبر نیست." }
        val host = try {
            IDN.toASCII(rawHost).lowercase()
        } catch (_: Exception) {
            throw IllegalArgumentException("نام میزبان نشانی معتبر نیست.")
        }
        require(host != "localhost" && !host.startsWith("localhost.") && blockedSuffixes.none { host.endsWith(it) }) {
            "نشانی محلی یا خصوصی مجاز نیست."
        }
        require(!host.contains('_')) { "نام میزبان نشانی معتبر نیست." }

        val literal = parseIpLiteral(host)
        if (literal != null) {
            require(isPublicAddress(literal)) { "نشانی IP خصوصی یا محلی مجاز نیست." }
        } else {
            require(!looksLikeEncodedIp(host)) { "شکل مبهم نشانی IP مجاز نیست." }
            require(host.contains('.')) { "نام میزبان عمومی لازم است." }
            if (resolveDns) {
                val addresses = try {
                    InetAddress.getAllByName(host).toList()
                } catch (_: Exception) {
                    throw IllegalArgumentException("نام میزبان پیدا نشد.")
                }
                require(addresses.isNotEmpty() && (host in trustedPublicHosts || addresses.all { isPublicAddress(it) })) {
                    "نشانی به شبکهٔ خصوصی یا محلی اشاره می‌کند."
                }
            }
        }
        return uri
    }

    fun validateRedirect(from: URI, location: String, allowQuery: Boolean = true): URI {
        val target = from.resolve(location.trim())
        require(target.scheme.equals("https", ignoreCase = true)) {
            "redirect به نشانی ناامن مجاز نیست."
        }
        return validateHttps(target.toString(), allowQuery = allowQuery, resolveDns = true)
    }

    private fun parseIpLiteral(host: String): InetAddress? {
        val unwrapped = host.removePrefix("[").removeSuffix("]")
        val ipv4 = unwrapped.split('.')
        if (ipv4.size == 4 && ipv4.all { part ->
                part.isNotEmpty() && part.all(Char::isDigit) &&
                    (part == "0" || !part.startsWith("0")) &&
                    part.toIntOrNull() in 0..255
            }
        ) {
            return InetAddress.getByAddress(ipv4.map { it.toInt().toByte() }.toByteArray())
        }
        if (unwrapped.contains(':')) {
            return try {
                InetAddress.getByName(unwrapped)
            } catch (_: Exception) {
                throw IllegalArgumentException("نشانی IP معتبر نیست.")
            }
        }
        return null
    }

    private fun looksLikeEncodedIp(host: String): Boolean {
        if (host.all { it.isDigit() }) return true
        if (host.startsWith("0x") && host.drop(2).all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return true
        val parts = host.split('.')
        return parts.size in 1..4 && parts.all { part ->
            part.isNotEmpty() && (
                part.all(Char::isDigit) ||
                    (part.startsWith("0x") && part.drop(2).all { it.isDigit() || it.lowercaseChar() in 'a'..'f' })
                )
        }
    }

    private fun isPublicAddress(address: InetAddress): Boolean {
        if (
            address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return false
        val bytes = address.address.map { it.toInt() and 0xff }
        if (bytes.size == 4) {
            val (a, b, c) = Triple(bytes[0], bytes[1], bytes[2])
            if (a == 0 || a == 10 || a == 127) return false
            if (a == 100 && b in 64..127) return false // CGNAT
            if (a == 169 && b == 254) return false
            if (a == 172 && b in 16..31) return false
            if (a == 192 && b == 0 && c == 0) return false
            if (a == 192 && b == 0 && c == 2) return false // TEST-NET-1
            if (a == 192 && b == 88 && c == 99) return false
            if (a == 192 && b == 168) return false
            if (a == 198 && b in 18..19) return false
            if (a == 198 && b == 51 && c == 100) return false // TEST-NET-2
            if (a == 203 && b == 0 && c == 113) return false // TEST-NET-3
            if (a >= 224) return false
            return true
        }
        if (bytes.size == 16) {
            // فقط global unicast 2000::/3، به‌جز documentation 2001:db8::/32.
            if (bytes[0] !in 0x20..0x3f) return false
            if (bytes[0] == 0x20 && bytes[1] == 0x01 && bytes[2] == 0x0d && bytes[3] == 0xb8) return false
            return true
        }
        return false
    }
}
