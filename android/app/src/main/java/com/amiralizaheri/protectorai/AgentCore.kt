package com.amiralizaheri.protectorai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

data class AgentResult(
    val runId: String,
    val answer: String,
    val cards: List<ToolCardRecord>,
    val needsApproval: String? = null,
)

data class ResearchHit(val title: String, val url: String, val snippet: String)

object DiffUtil {
    fun unified(path: String, before: String?, after: String?): String {
        val oldLines = before?.lines().orEmpty()
        val newLines = after?.lines().orEmpty()
        val out = mutableListOf("--- $path (قبل)", "+++ $path (بعد)")
        val max = maxOf(oldLines.size, newLines.size)
        for (i in 0 until max) {
            val old = oldLines.getOrNull(i)
            val new = newLines.getOrNull(i)
            when {
                old == new && old != null -> out += "  $old"
                old != null && new != null -> { out += "- $old"; out += "+ $new" }
                old != null -> out += "- $old"
                new != null -> out += "+ $new"
            }
        }
        return out.joinToString("\n")
    }
}

class WorkspaceTools(
    context: Context,
    private val database: ProtectorDatabase,
) {
    val root: File = File(context.filesDir, "workspace").apply { mkdirs() }

    fun resolve(relativePath: String): File {
        val clean = relativePath.trim().replace('\\', '/').trimStart('/')
        require(clean.isNotBlank() && !clean.contains("..")) { "مسیر باید داخل workspace اپ باشد." }
        val file = File(root, clean).canonicalFile
        require(file.path == root.canonicalFile.path || file.path.startsWith(root.canonicalFile.path + File.separator)) {
            "دسترسی بیرون از workspace اپ مجاز نیست."
        }
        return file
    }

    fun list(relativePath: String = "."): String {
        val dir = if (relativePath == "." || relativePath.isBlank()) root else resolve(relativePath)
        require(dir.exists() && dir.isDirectory) { "پوشه پیدا نشد." }
        val items = dir.listFiles().orEmpty().sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
        if (items.isEmpty()) return "workspace خالیه."
        return items.joinToString("\n") { file ->
            val rel = file.relativeTo(root).path
            if (file.isDirectory) "پوشه: $rel" else "فایل: $rel (${file.length()} بایت)"
        }
    }

    fun read(relativePath: String): String {
        val file = resolve(relativePath)
        require(file.exists() && file.isFile) { "فایل پیدا نشد." }
        require(file.length() <= 1_000_000) { "فایل واسه خواندن داخل اپ بزرگه." }
        return file.readText(Charsets.UTF_8)
    }

    fun write(relativePath: String, content: String, approved: Boolean): ChangeRecord {
        require(approved) { "نوشتن فایل تأیید تو را می‌خواد." }
        require(MemoryPolicy.sensitivity(content) != MemorySensitivity.SECRET) {
            "متن دارای راز داخل workspace نوشته نمی‌شود؛ راز فقط در حافظهٔ امن کوچک می‌ماند."
        }
        val file = resolve(relativePath)
        val before = if (file.exists()) file.readText(Charsets.UTF_8) else null
        file.parentFile?.mkdirs()
        file.writeText(content, Charsets.UTF_8)
        val change = database.addChange(relativePath, before, content, DiffUtil.unified(relativePath, before, content))
        database.recordApproval("نوشتن فایل", relativePath, "تأیید شد")
        return change
    }

    fun edit(relativePath: String, oldText: String, newText: String, approved: Boolean): ChangeRecord {
        val current = read(relativePath)
        require(oldText.isNotEmpty() && current.contains(oldText)) { "متن قبلی در فایل پیدا نشد." }
        return write(relativePath, current.replaceFirst(oldText, newText), approved)
    }

    fun delete(relativePath: String, approved: Boolean): ChangeRecord {
        require(approved) { "حذف فایل تأیید جدا می‌خواد." }
        val file = resolve(relativePath)
        require(file.exists() && file.isFile) { "فایل پیدا نشد." }
        val before = file.readText(Charsets.UTF_8)
        require(file.delete()) { "حذف فایل کامل نشد." }
        val change = database.addChange(relativePath, before, null, DiffUtil.unified(relativePath, before, null))
        database.recordApproval("حذف فایل", relativePath, "تأیید شد")
        return change
    }

    fun search(query: String): String {
        val needle = MemoryPolicy.normalize(query)
        val hits = mutableListOf<String>()
        root.walkTopDown().filter { it.isFile && it.length() <= 1_000_000 }.forEach { file ->
            runCatching {
                file.readLines(Charsets.UTF_8).forEachIndexed { index, line ->
                    if (MemoryPolicy.normalize(line).contains(needle)) {
                        hits += "${file.relativeTo(root).path}:${index + 1}: ${line.trim().take(240)}"
                    }
                }
            }
        }
        return if (hits.isEmpty()) "در workspace چیزی پیدا نشد." else hits.take(100).joinToString("\n")
    }

    fun undo(change: ChangeRecord, approved: Boolean): String {
        require(approved) { "برگرداندن تغییر تأیید تو را می‌خواد." }
        val file = resolve(change.path)
        if (change.beforeText == null) {
            if (file.exists()) file.delete()
        } else {
            file.parentFile?.mkdirs()
            file.writeText(change.beforeText, Charsets.UTF_8)
        }
        database.markChangeUndone(change.id)
        database.recordApproval("برگرداندن تغییر", change.path, "تأیید شد")
        return "تغییر ${change.path} برگردانده شد."
    }

    fun snapshot(label: String): String {
        val entries = root.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(root).path }.map { file ->
            val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                .joinToString("") { "%02x".format(it) }
            "${file.relativeTo(root).path} $hash"
        }.toList()
        val manifest = entries.joinToString("\n")
        val id = MessageDigest.getInstance("SHA-256").digest(manifest.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(12)
        val snapshotFile = resolve(".protector/snapshots/$id.txt")
        snapshotFile.parentFile?.mkdirs()
        snapshotFile.writeText("برچسب: $label\n$manifest", Charsets.UTF_8)
        return "نقطهٔ برگشت داخلی ساخته شد: $id\n$manifest"
    }

    fun safeCommand(command: String): String {
        val parts = command.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        require(parts.isNotEmpty()) { "فرمان خالیه." }
        return when (parts[0].lowercase()) {
            "pwd" -> root.absolutePath
            "ls" -> list(parts.getOrNull(1) ?: ".")
            "cat" -> read(parts.getOrNull(1) ?: throw IllegalArgumentException("نام فایل را بنویس."))
            "grep", "search" -> search(parts.drop(1).joinToString(" "))
            "wc" -> {
                val text = read(parts.getOrNull(1) ?: throw IllegalArgumentException("نام فایل را بنویس."))
                "خط: ${text.lines().size}، نویسه: ${text.length}"
            }
            "test", "check" -> {
                val files = root.walkTopDown().count { it.isFile }
                "بررسی workspace: $files فایل خوانا پیدا شد. تست Build واقعی باید در محیط توسعه یا GitHub Actions اجرا شود؛ شل کامل لینوکس و Gradle روی گوشی در این نسخه نیست."
            }
            "git" -> when (parts.getOrNull(1)?.lowercase()) {
                "status" -> "Git واقعی روی گوشی وصل نیست.\n" + list(".")
                "diff" -> database.changes().take(5).joinToString("\n\n") { it.diff }
                    .ifBlank { "تغییر ثبت‌شده‌ای نیست." }
                else -> "فقط git status و git diff داخلی پشتیبانی می‌شود؛ Push واقعی از GitHub جداگانه انجام می‌شود."
            }
            else -> throw IllegalArgumentException(
                "این فرمان در شل امن داخلی مجاز نیست. فرمان‌های مجاز: pwd، ls، cat، grep، wc، test، git status و git diff."
            )
        }
    }
}

class ResearchClient(
    private val endpoint: String = "https://html.duckduckgo.com/html/?q=",
    private val fetch: (String) -> String = ::fetchText,
) {
    fun search(query: String, deep: Boolean = false): List<ResearchHit> {
        val url = if (endpoint.contains("{query}")) {
            endpoint.replace("{query}", URLEncoder.encode(query, "UTF-8"))
        } else endpoint + URLEncoder.encode(query, "UTF-8")
        val html = fetch(url)
        val hits = parseSearchHtml(html).take(if (deep) 8 else 5)
        if (!deep) return hits
        return hits.map { hit ->
            val pageText = runCatching { htmlToText(fetch(hit.url)).take(1200) }.getOrDefault(hit.snippet)
            hit.copy(snippet = pageText.ifBlank { hit.snippet })
        }
    }

    fun claimCheck(claim: String, hits: List<ResearchHit>): String {
        val words = MemoryPolicy.normalize(claim).split(' ').filter { it.length >= 4 }.toSet()
        if (words.isEmpty() || hits.isEmpty()) return "واسه بررسی ادعا منبع کافی نیست."
        val supported = hits.count { hit ->
            val text = MemoryPolicy.normalize(hit.title + " " + hit.snippet)
            words.count { text.contains(it) } >= maxOf(1, words.size / 3)
        }
        return when {
            supported >= 2 -> "ادعا در چند منبع پشتیبانی متنی دارد؛ باز هم منبع اصلی را ببین."
            supported == 1 -> "ادعا فقط در یک منبع پشتیبانی روشن دارد و لرزان حساب می‌شود."
            else -> "در منبع‌های پیدا‌شده پشتیبانی روشنی واسه ادعا نیست."
        }
    }

    companion object {
        fun parseSearchHtml(html: String): List<ResearchHit> {
            val linkRegex = Regex(
                """<a[^>]+class="[^"]*result__a[^"]*"[^>]+href="([^"]+)"[^>]*>(.*?)</a>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            )
            val snippetRegex = Regex(
                """<a[^>]+class="[^"]*result__snippet[^"]*"[^>]*>(.*?)</a>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            )
            val snippets = snippetRegex.findAll(html).map { htmlToText(it.groupValues[1]) }.toList()
            return linkRegex.findAll(html).mapIndexed { index, match ->
                ResearchHit(
                    title = htmlToText(match.groupValues[2]),
                    url = cleanDuckUrl(decodeHtml(match.groupValues[1])),
                    snippet = snippets.getOrNull(index).orEmpty(),
                )
            }.filter { it.title.isNotBlank() && it.url.startsWith("http") }.toList()
        }

        fun htmlToText(html: String): String = decodeHtml(
            html.replace(Regex("(?is)<script.*?</script>|<style.*?</style>"), " ")
                .replace(Regex("(?s)<[^>]+>"), " ")
        ).replace(Regex("\\s+"), " ").trim()

        private fun decodeHtml(text: String): String = text
            .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ")

        private fun cleanDuckUrl(url: String): String {
            val marker = "uddg="
            if (!url.contains(marker)) return if (url.startsWith("//")) "https:$url" else url
            val encoded = url.substringAfter(marker).substringBefore('&')
            return runCatching { java.net.URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(url)
        }

        fun fetchText(url: String): String {
            require(url.startsWith("https://") || url.startsWith("http://127.0.0.1") || url.startsWith("http://localhost")) {
                "نشانی پژوهش باید HTTPS باشد."
            }
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 20_000
            connection.readTimeout = 45_000
            connection.setRequestProperty("User-Agent", "ProtectorAI/0.2")
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { reader -> reader.readText() }
            }.orEmpty()
            connection.disconnect()
            if (status !in 200..299) throw IllegalStateException("سرویس پژوهش خطا داد: $status")
            return body.take(2_000_000)
        }
    }
}

object ExtensionValidator {
    fun validate(type: String, name: String, endpoint: String, manifest: String): String {
        require(type in setOf("مهارت", "افزونه", "MCP")) { "نوع باید مهارت، افزونه یا MCP باشد." }
        require(name.isNotBlank()) { "نام افزونه خالیه." }
        require(MemoryPolicy.sensitivity(manifest) != MemorySensitivity.SECRET) {
            "مانیفست نباید راز داشته باشد؛ فقط مرجع حافظهٔ امن کوچک را بنویس."
        }
        if (type == "MCP") {
            require(endpoint.startsWith("https://") || endpoint.startsWith("http://127.0.0.1") || endpoint.startsWith("http://localhost")) {
                "نشانی MCP باید HTTPS باشد."
            }
        }
        if (manifest.isNotBlank()) {
            val parsed = runCatching { JSONObject(manifest) }.getOrNull()
                ?: throw IllegalArgumentException("مانیفست باید JSON معتبر باشد.")
            val forbidden = listOf("command", "exec", "shell", "script")
            require(forbidden.none { parsed.has(it) }) {
                "اجرای کد دلخواه افزونه خودکار مجاز نیست؛ فرمان اجرایی را از مانیفست حذف کن."
            }
        }
        return "اعتبارسنجی شد؛ فعال‌سازی تأیید تو را می‌خواد و کد نامطمئن خودکار اجرا نمی‌شود."
    }
}

class McpHttpClient(
    private val post: (String, String) -> HttpResult = { url, body ->
        UrlConnectionTransport().post(url, mapOf("Content-Type" to "application/json"), body)
    },
) {
    fun initialize(endpoint: String): String = call(endpoint, "initialize", JSONObject()
        .put("protocolVersion", "2025-03-26")
        .put("capabilities", JSONObject())
        .put("clientInfo", JSONObject().put("name", "Protector AI").put("version", "0.2")))

    fun listTools(endpoint: String): String = call(endpoint, "tools/list", JSONObject())

    fun callTool(endpoint: String, toolName: String, argumentsJson: String, approved: Boolean): String {
        require(approved) { "فراخوانی ابزار MCP تأیید تو را می‌خواد." }
        val arguments = if (argumentsJson.isBlank()) JSONObject() else JSONObject(argumentsJson)
        return call(endpoint, "tools/call", JSONObject().put("name", toolName).put("arguments", arguments))
    }

    private fun call(endpoint: String, method: String, params: JSONObject): String {
        require(endpoint.startsWith("https://") || endpoint.startsWith("http://127.0.0.1") || endpoint.startsWith("http://localhost")) {
            "نشانی MCP باید HTTPS باشد."
        }
        val body = JSONObject()
            .put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", params).toString()
        val result = post(endpoint, body)
        if (result.status !in 200..299) throw IllegalStateException("MCP خطا داد: ${result.status}")
        val root = JSONObject(result.body)
        root.optJSONObject("error")?.let { throw IllegalStateException("MCP خطا داد: ${it.optString("message")}") }
        return root.optJSONObject("result")?.toString(2) ?: root.toString(2)
    }
}

class AgentEngine(
    context: Context,
    private val database: ProtectorDatabase,
    private val researchEndpoint: String = "https://html.duckduckgo.com/html/?q=",
) {
    val workspace = WorkspaceTools(context, database)

    fun run(mode: String, goal: String, privateMode: Boolean, approved: Boolean = false): AgentResult {
        val run = database.startRun(mode, goal, privateMode)
        val cards = mutableListOf<ToolCardRecord>()
        fun card(tool: String, title: String, detail: String, status: String = "موفق") {
            cards += database.addToolCard(run.id, tool, title, detail, status, privateMode)
        }
        return try {
            val clean = goal.trim()
            val lower = clean.lowercase()
            val answer: String
            var approval: String? = null
            when {
                clean.startsWith("پژوهش:") || lower.startsWith("research:") -> {
                    val query = clean.substringAfter(':').trim()
                    val client = ResearchClient(researchEndpoint)
                    val hits = client.search(query, deep = clean.contains("عمیق"))
                    val check = client.claimCheck(query, hits)
                    hits.forEach { hit ->
                        database.addResearchSource(run.id, hit.title, hit.url, hit.snippet, check, privateMode)
                        card("پژوهش وب", hit.title, "${hit.url}\n${hit.snippet.take(800)}")
                    }
                    if (!privateMode) {
                        database.addMemory(
                            "پژوهش دربارهٔ «$query» انجام شد. $check منبع‌ها: " +
                                hits.joinToString("؛ ") { it.url },
                            MemoryKind.PROJECT, "پژوهش وب Protector AI", false,
                        )
                    }
                    answer = buildString {
                        append("پژوهش تموم شد. $check\n")
                        hits.forEachIndexed { index, hit ->
                            append("\n${index + 1}. ${hit.title}\n${hit.url}\n${hit.snippet.take(500)}\n")
                        }
                        if (hits.isEmpty()) append("منبعی پیدا نشد.")
                    }
                }
                clean.startsWith("فهرست فایل") || lower == "ls" -> {
                    answer = workspace.list(".")
                    card("فایل", "فهرست workspace", answer)
                }
                clean.startsWith("بخوان:") || lower.startsWith("cat ") -> {
                    val path = clean.substringAfter(if (clean.startsWith("بخوان:")) ':' else ' ').trim()
                    answer = workspace.read(path)
                    card("فایل", "خواندن $path", answer.take(2000))
                }
                clean.startsWith("بنویس:") -> {
                    val rest = clean.removePrefix("بنویس:").trim()
                    val path = rest.substringBefore('\n').trim()
                    val content = rest.substringAfter('\n', "")
                    if (!approved) {
                        approval = "نوشتن فایل $path تأیید تو را می‌خواد."
                        answer = approval
                        card("تأیید", "در انتظار تأیید نوشتن", approval, "نیازمند تأیید")
                    } else {
                        val change = workspace.write(path, content, true)
                        answer = "فایل $path نوشته شد.\n${change.diff}"
                        card("فایل", "نوشتن $path", change.diff)
                        if (!privateMode) database.addMemory("فایل $path در workspace Protector AI نوشته شد.", MemoryKind.CODE, "ایجنت Code", false)
                    }
                }
                clean.startsWith("جست‌وجوی کد:") || clean.startsWith("جستجوی کد:") -> {
                    val query = clean.substringAfter(':').trim()
                    answer = workspace.search(query)
                    card("جست‌وجوی کد", query, answer)
                }
                clean.startsWith("فرمان:") -> {
                    val command = clean.removePrefix("فرمان:").trim()
                    answer = workspace.safeCommand(command)
                    card("شل امن داخلی", command, answer)
                }
                clean.startsWith("زیرایجنت:") -> {
                    val subGoal = clean.removePrefix("زیرایجنت:").trim()
                    val item = database.enqueue("زیرایجنت: ${subGoal.take(80)}", subGoal)
                    answer = "زیرایجنت در صف ماندگار گذاشته شد و وضعیتش «${item.status}» است. اجرای موازی واقعی روی گوشی انجام نمی‌شود؛ صف به ترتیب اجرا می‌شود."
                    card("زیرایجنت", item.title, answer)
                }
                clean.startsWith("مرورگر:") -> {
                    val url = clean.removePrefix("مرورگر:").trim()
                    val text = ResearchClient.htmlToText(ResearchClient.fetchText(url)).take(6000)
                    answer = text
                    card("مرورگر خواندنی", url, text.take(2000))
                    if (!privateMode) database.addMemory("صفحهٔ $url خوانده شد: ${text.take(500)}", MemoryKind.PROJECT, "مرورگر خواندنی Protector AI", false)
                }
                else -> {
                    val memories = if (privateMode) emptyList() else database.relevantMemories(clean)
                    answer = buildString {
                        append("هدف در بخش $mode ثبت شد. واسه اجرای ابزاری روشن بگو: «فهرست فایل‌ها»، «بخوان: نام فایل»، «بنویس: نام فایل» و متن در خط بعد، «جست‌وجوی کد: عبارت»، «فرمان: ls»، «پژوهش: موضوع» یا «زیرایجنت: کار».")
                        if (memories.isNotEmpty()) {
                            append("\n\nحافظه‌های مرتبط:\n")
                            memories.forEach { append("- ${it.text}\n") }
                        }
                        append("\n\nمرز واقعی: شل کامل لینوکس، Gradle روی گوشی، کنترل کلیکی مرورگر و اجرای کد دلخواه افزونه در این نسخه نیست؛ ابزار امن workspace، پژوهش خواندنی، صف، diff و undo واقعی‌اند.")
                    }
                    card("برنامه‌ریزی", "هدف $mode", answer)
                }
            }
            database.finishRun(run.id, if (approval == null) "تموم شد" else "نیازمند تأیید", answer, privateMode)
            if (!privateMode && approval == null) {
                database.addMemory("اجرای $mode با هدف «${goal.take(300)}» تموم شد.", MemoryKind.CODE, "ایجنت Protector AI", false)
            }
            AgentResult(run.id, answer, cards, approval)
        } catch (error: Exception) {
            val message = error.message ?: "اجرای ایجنت کامل نشد."
            card("خطا", "اجرای ایجنت", message, "ناموفق")
            database.finishRun(run.id, "ناموفق", message, privateMode)
            AgentResult(run.id, message, cards)
        }
    }

    fun processNextQueued(privateMode: Boolean = false): String {
        val item = database.nextQueued() ?: return "صف خالیه."
        database.updateQueue(item.id, "در حال اجرا", incrementAttempt = true)
        val result = run("Code", item.payload, privateMode, approved = false)
        database.updateQueue(item.id, if (result.needsApproval == null) "تموم شد" else "نیازمند ادامه")
        return "${item.title}\n${result.answer}"
    }
}
