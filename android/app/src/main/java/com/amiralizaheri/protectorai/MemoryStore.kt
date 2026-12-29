package com.amiralizaheri.protectorai

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.text.Normalizer
import java.util.UUID

enum class MemoryKind { CONVERSATION, CODE, PROJECT, PREFERENCE, FACT }
enum class MemoryStatus { ACTIVE, PROPOSAL }
enum class MemorySensitivity { LOW, SENSITIVE, SECRET }

data class MemoryRecord(
    val id: String,
    val text: String,
    val kind: MemoryKind,
    val status: MemoryStatus,
    val sensitivity: MemorySensitivity,
    val reason: String,
    val createdAt: Long,
)

data class StoreDecision(
    val storedMessage: Boolean,
    val memory: MemoryRecord?,
    val message: String,
)

object MemoryPolicy {
    private val secretPatterns = listOf(
        Regex("(?i)\\b(api[_ -]?key|access[_ -]?token|auth[_ -]?token|password|passwd|secret|private[_ -]?key)\\b\\s*[:=]\\s*\\S+"),
        Regex("(?i)\\b(sk-[A-Za-z0-9_-]{16,}|ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|xox[baprs]-[A-Za-z0-9-]{10,})\\b"),
        Regex("-----BEGIN (RSA |EC |OPENSSH )?PRIVATE KEY-----"),
        Regex("(?i)(رمز|پسورد|توکن|کلید)\\s*(من|API|api)?\\s*[:=]\\s*\\S+"),
    )
    private val sensitiveWords = listOf(
        "سلامتی", "بیماری", "دارو", "پزشک", "حساب بانکی", "شماره کارت", "درآمد", "حقوقم",
        "آدرس خونه", "محل زندگی", "موقعیتم", "شماره ملی", "شناسنامه", "رابطه‌ام", "عاشق",
    )
    private val codeSignals = listOf(
        "```", "fun ", "class ", "import ", "gradle", "kotlin", "python", "stack trace",
        ".kt", ".py", ".java", ".ts", ".js", "build failed", "exception", "کامپایل", "باگ", "کد",
        "ریپازیتوری", "پروژه", "تست", "بیلد",
    )

    fun normalize(text: String): String {
        var value = Normalizer.normalize(text, Normalizer.Form.NFKC)
            .replace('ي', 'ی').replace('ك', 'ک').replace('\u200c', ' ')
            .replace(Regex("[\\u064B-\\u065F\\u0670]"), "")
            .lowercase()
        val persianDigits = "۰۱۲۳۴۵۶۷۸۹"
        val arabicDigits = "٠١٢٣٤٥٦٧٨٩"
        persianDigits.forEachIndexed { i, c -> value = value.replace(c, '0' + i) }
        arabicDigits.forEachIndexed { i, c -> value = value.replace(c, '0' + i) }
        return value.replace(Regex("\\s+"), " ").trim()
    }

    fun sensitivity(text: String): MemorySensitivity = when {
        secretPatterns.any { it.containsMatchIn(text) } -> MemorySensitivity.SECRET
        sensitiveWords.any { normalize(text).contains(normalize(it)) } -> MemorySensitivity.SENSITIVE
        else -> MemorySensitivity.LOW
    }

    fun kind(text: String): MemoryKind {
        val n = normalize(text)
        return when {
            codeSignals.any { n.contains(normalize(it)) } -> MemoryKind.CODE
            n.contains("پروژه") || n.contains("protector") -> MemoryKind.PROJECT
            n.contains("دوست دارم") || n.contains("ترجیح") || n.contains("همیشه") -> MemoryKind.PREFERENCE
            else -> MemoryKind.FACT
        }
    }

    fun candidate(text: String): String? {
        val clean = text.trim()
        if (clean.length < 4) return null
        val prefixes = listOf("یادت باشه", "یاد بگیر", "به خاطر بسپار", "ذخیره کن", "remember")
        val lower = clean.lowercase()
        for (prefix in prefixes) {
            if (lower.startsWith(prefix)) {
                return clean.drop(prefix.length).trim(' ', ':', '：', '،').ifBlank { null }
            }
        }
        // Code/project statements are useful working memory even without an explicit remember command.
        return if (kind(clean) == MemoryKind.CODE || kind(clean) == MemoryKind.PROJECT) clean else null
    }
}

class ProtectorDatabase(context: Context) : SQLiteOpenHelper(context, "protector-ai.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE messages(
                id TEXT PRIMARY KEY, role TEXT NOT NULL, text TEXT NOT NULL,
                normalized TEXT NOT NULL, created_at INTEGER NOT NULL)"""
        )
        db.execSQL(
            """CREATE TABLE memories(
                id TEXT PRIMARY KEY, text TEXT NOT NULL, normalized TEXT NOT NULL,
                kind TEXT NOT NULL, status TEXT NOT NULL, sensitivity TEXT NOT NULL,
                reason TEXT NOT NULL, created_at INTEGER NOT NULL)"""
        )
        db.execSQL("CREATE INDEX memories_status_idx ON memories(status, created_at DESC)")
        db.execSQL("CREATE INDEX memories_normalized_idx ON memories(normalized)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Version 1 is the first shipped schema; future migrations must preserve user memory.
    }

    fun recordExchange(userText: String, assistantText: String, privateMode: Boolean): StoreDecision {
        if (privateMode) return StoreDecision(false, null, "حالت خصوصی روشنه؛ هیچ پیامی ذخیره نشد.")
        val sensitivity = MemoryPolicy.sensitivity(userText)
        if (sensitivity == MemorySensitivity.SECRET) {
            return StoreDecision(false, null, "متن دارای رمز یا کلید بود؛ واسه امنیت ذخیره نشد.")
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            insertMessage(db, "user", userText)
            if (MemoryPolicy.sensitivity(assistantText) != MemorySensitivity.SECRET) {
                insertMessage(db, "assistant", assistantText)
            }
            val candidate = MemoryPolicy.candidate(userText)
            val memory = candidate?.let {
                val status = if (sensitivity == MemorySensitivity.SENSITIVE) {
                    MemoryStatus.PROPOSAL
                } else MemoryStatus.ACTIVE
                val record = MemoryRecord(
                    id = UUID.randomUUID().toString(),
                    text = it,
                    kind = MemoryPolicy.kind(it),
                    status = status,
                    sensitivity = sensitivity,
                    reason = when {
                        status == MemoryStatus.PROPOSAL -> "حساسه و پیش از فعال شدن تأیید می‌خواد."
                        MemoryPolicy.kind(it) == MemoryKind.CODE -> "حافظهٔ کد و پروژه‌ست و راز نداره."
                        else -> "کم‌خطره و از گفتهٔ مستقیم کاربر اومده."
                    },
                    createdAt = System.currentTimeMillis(),
                )
                val normalized = MemoryPolicy.normalize(it)
                val exists = db.rawQuery(
                    "SELECT id FROM memories WHERE normalized=? LIMIT 1", arrayOf(normalized)
                ).use { cursor -> cursor.moveToFirst() }
                if (!exists) {
                    db.insertOrThrow("memories", null, ContentValues().apply {
                        put("id", record.id); put("text", record.text); put("normalized", normalized)
                        put("kind", record.kind.name); put("status", record.status.name)
                        put("sensitivity", record.sensitivity.name); put("reason", record.reason)
                        put("created_at", record.createdAt)
                    })
                    record
                } else null
            }
            db.setTransactionSuccessful()
            val message = when {
                memory?.status == MemoryStatus.PROPOSAL -> "پیام ذخیره شد؛ خاطرهٔ حساس واسه تأیید توی صندوق بررسی رفت."
                memory?.kind == MemoryKind.CODE -> "پیام و حافظهٔ کد ذخیره شدن."
                memory != null -> "پیام و خاطرهٔ کم‌خطر ذخیره شدن."
                else -> "پیام ذخیره شد."
            }
            return StoreDecision(true, memory, message)
        } finally {
            db.endTransaction()
        }
    }

    private fun insertMessage(db: SQLiteDatabase, role: String, text: String) {
        db.insertOrThrow("messages", null, ContentValues().apply {
            put("id", UUID.randomUUID().toString()); put("role", role); put("text", text)
            put("normalized", MemoryPolicy.normalize(text)); put("created_at", System.currentTimeMillis())
        })
    }

    fun memories(status: MemoryStatus, query: String = ""): List<MemoryRecord> {
        val normalizedQuery = MemoryPolicy.normalize(query)
        val selection: String
        val args: Array<String>
        if (normalizedQuery.isBlank()) {
            selection = "status=?"
            args = arrayOf(status.name)
        } else {
            selection = "status=? AND normalized LIKE ?"
            args = arrayOf(status.name, "%$normalizedQuery%")
        }
        return readableDatabase.query(
            "memories", arrayOf("id", "text", "kind", "status", "sensitivity", "reason", "created_at"),
            selection, args, null, null, "created_at DESC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        MemoryRecord(
                            cursor.getString(0), cursor.getString(1),
                            MemoryKind.valueOf(cursor.getString(2)),
                            MemoryStatus.valueOf(cursor.getString(3)),
                            MemorySensitivity.valueOf(cursor.getString(4)),
                            cursor.getString(5), cursor.getLong(6),
                        )
                    )
                }
            }
        }
    }

    fun relevantMemories(query: String, limit: Int = 8): List<MemoryRecord> {
        val words = MemoryPolicy.normalize(query).split(' ').filter { it.length >= 3 }.toSet()
        return memories(MemoryStatus.ACTIVE)
            .map { record ->
                val normalized = MemoryPolicy.normalize(record.text)
                record to words.count { normalized.contains(it) }
            }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<MemoryRecord, Int>> { it.second }.thenByDescending { it.first.createdAt })
            .take(limit)
            .map { it.first }
    }

    fun approve(id: String): Boolean = writableDatabase.update(
        "memories", ContentValues().apply { put("status", MemoryStatus.ACTIVE.name) },
        "id=? AND status=?", arrayOf(id, MemoryStatus.PROPOSAL.name),
    ) == 1

    fun deleteMemory(id: String): Boolean =
        writableDatabase.delete("memories", "id=?", arrayOf(id)) == 1

    fun messageCount(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM messages", null)
        .use { if (it.moveToFirst()) it.getInt(0) else 0 }
}
