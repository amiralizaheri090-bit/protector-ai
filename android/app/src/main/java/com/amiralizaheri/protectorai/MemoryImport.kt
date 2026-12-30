package com.amiralizaheri.protectorai

import org.json.JSONArray
import org.json.JSONObject

enum class MemoryImportTarget(val persianName: String) {
    MAIN("حافظهٔ اصلی یا بلندمدت"),
    CODE("حافظهٔ کد"),
    SECURE("حافظهٔ امن کوچک"),
}

/**
 * قالب‌های Import حافظهٔ اصلی و کد:
 * - متن یا Markdown: هر خط غیرخالی یک مورد؛ تیترهای Markdown و نشانهٔ فهرست برداشته می‌شوند.
 * - JSON: آرایهٔ رشته‌ها، یا شیء دارای memories/items/rules، یا آرایهٔ شیءهای دارای text/content/rule.
 * حافظهٔ امن از این مسیر plaintext نمی‌گیرد و فقط پشتیبان رمزنگاری‌شده یا کارت امن دارد.
 */
object MemoryImportParser {
    const val MAX_BYTES = 2_000_000

    fun parse(content: String, target: MemoryImportTarget): List<String> {
        require(target != MemoryImportTarget.SECURE) {
            "حافظهٔ امن Import متنی نمی‌گیرد؛ فقط پشتیبان رمزنگاری‌شده یا کارت امن."
        }
        require(content.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) {
            "فایل Import Memory بیش از دو مگابایت است."
        }
        val clean = content.trim().trim('\uFEFF')
        require(clean.isNotBlank()) { "فایل Import Memory خالی است." }
        val entries = if (clean.startsWith("{") || clean.startsWith("[")) {
            parseJson(clean)
        } else {
            parseText(clean)
        }
        require(entries.isNotEmpty()) { "در فایل Import Memory مورد قابل خواندنی پیدا نشد." }
        require(entries.size <= 5000) { "فایل Import Memory بیش از پنج هزار مورد دارد." }
        return entries
    }

    private fun parseText(content: String): List<String> = content.lineSequence()
        .filterNot { it.trimStart().startsWith("#") }
        .map { line ->
            line.trim()
                .removePrefix("#").trim()
                .removePrefix("##").trim()
                .removePrefix("###").trim()
                .removePrefix("- ").trim()
                .removePrefix("* ").trim()
                .removePrefix("• ").trim()
        }
        .filter { it.length >= 2 && !it.startsWith("```") }
        .toList()

    private fun parseJson(content: String): List<String> {
        val array: JSONArray = if (content.startsWith("[")) {
            JSONArray(content)
        } else {
            val root = JSONObject(content)
            when {
                root.has("memories") -> root.getJSONArray("memories")
                root.has("items") -> root.getJSONArray("items")
                root.has("rules") -> root.getJSONArray("rules")
                root.has("codeRules") -> root.getJSONArray("codeRules")
                root.has("text") -> JSONArray().put(root)
                else -> throw IllegalArgumentException(
                    "در JSON باید memories یا items یا rules یا text باشد."
                )
            }
        }
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.opt(i)
                val text = when (item) {
                    is String -> item
                    is JSONObject -> listOf("text", "content", "rule", "memory", "value")
                        .firstNotNullOfOrNull { key -> item.optString(key).trim().ifBlank { null } }
                        .orEmpty()
                    else -> ""
                }.trim()
                if (text.length >= 2) add(text)
            }
        }
    }
}
