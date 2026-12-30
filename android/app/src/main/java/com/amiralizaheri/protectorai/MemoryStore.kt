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
    val folderId: String? = null,
    val triggerWords: String = "",
    val triggerOnly: Boolean = false,
    val source: String = "گفتهٔ مستقیم کاربر",
)

data class MemoryFolder(val id: String, val name: String, val colorName: String, val createdAt: Long)
data class MemoryRelation(val id: String, val fromId: String, val toId: String, val relation: String, val createdAt: Long)
data class AgentRunRecord(val id: String, val mode: String, val goal: String, val status: String, val summary: String, val createdAt: Long, val updatedAt: Long)
data class ToolCardRecord(val id: String, val runId: String, val tool: String, val title: String, val detail: String, val status: String, val createdAt: Long)
data class QueueRecord(val id: String, val title: String, val payload: String, val status: String, val attempts: Int, val createdAt: Long, val updatedAt: Long)
data class ExtensionRecord(val id: String, val type: String, val name: String, val description: String, val endpoint: String, val manifest: String, val enabled: Boolean, val createdAt: Long)
data class ResearchSourceRecord(val id: String, val runId: String, val title: String, val url: String, val snippet: String, val claimCheck: String, val createdAt: Long)
data class ChangeRecord(val id: String, val path: String, val beforeText: String?, val afterText: String?, val diff: String, val status: String, val createdAt: Long)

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
        Regex("(?i)(این\\s+)?(رمز|پسورد|توکن|کلید مخفی|secret key)\\s+(منه|من است|من هست)\\s*[:=]?\\s*\\S+"),
        Regex("(?i)(توکن|رمز عبور|secret key)\\s+(تلگرام|گیت‌هاب|github|telegram|cloudflare)\\s*[:=]\\s*\\S+"),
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
        SecretRedactor.containsSecret(text) || secretPatterns.any { it.containsMatchIn(text) } -> MemorySensitivity.SECRET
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

class ProtectorDatabase(context: Context) : SQLiteOpenHelper(context, "protector-ai.db", null, 2) {
    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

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
        createAgentSchema(db)
        addMemoryShapeColumns(db)
    }

    private fun addMemoryShapeColumns(db: SQLiteDatabase) {
        val existing = db.rawQuery("PRAGMA table_info(memories)", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(1)) }
        }
        if ("folder_id" !in existing) db.execSQL("ALTER TABLE memories ADD COLUMN folder_id TEXT")
        if ("trigger_words" !in existing) db.execSQL("ALTER TABLE memories ADD COLUMN trigger_words TEXT NOT NULL DEFAULT ''")
        if ("trigger_only" !in existing) db.execSQL("ALTER TABLE memories ADD COLUMN trigger_only INTEGER NOT NULL DEFAULT 0")
        if ("source" !in existing) db.execSQL("ALTER TABLE memories ADD COLUMN source TEXT NOT NULL DEFAULT 'گفتهٔ مستقیم کاربر'")
    }

    private fun createAgentSchema(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS memory_folders(id TEXT PRIMARY KEY, name TEXT NOT NULL, color_name TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS memory_relations(id TEXT PRIMARY KEY, from_id TEXT NOT NULL, to_id TEXT NOT NULL, relation TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS agent_runs(id TEXT PRIMARY KEY, mode TEXT NOT NULL, goal TEXT NOT NULL, status TEXT NOT NULL, summary TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS tool_cards(id TEXT PRIMARY KEY, run_id TEXT NOT NULL, tool TEXT NOT NULL, title TEXT NOT NULL, detail TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS work_queue(id TEXT PRIMARY KEY, title TEXT NOT NULL, payload TEXT NOT NULL, status TEXT NOT NULL, attempts INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS extensions(id TEXT PRIMARY KEY, type TEXT NOT NULL, name TEXT NOT NULL, description TEXT NOT NULL, endpoint TEXT NOT NULL, manifest TEXT NOT NULL, enabled INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS research_sources(id TEXT PRIMARY KEY, run_id TEXT NOT NULL, title TEXT NOT NULL, url TEXT NOT NULL, snippet TEXT NOT NULL, claim_check TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS change_records(id TEXT PRIMARY KEY, path TEXT NOT NULL, before_text TEXT, after_text TEXT, diff TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS approvals(id TEXT PRIMARY KEY, action TEXT NOT NULL, detail TEXT NOT NULL, decision TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS tool_cards_run_idx ON tool_cards(run_id, created_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS work_queue_status_idx ON work_queue(status, created_at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            addMemoryShapeColumns(db)
            createAgentSchema(db)
        }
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
            "memories", arrayOf("id", "text", "kind", "status", "sensitivity", "reason", "created_at", "folder_id", "trigger_words", "trigger_only", "source"),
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
                            if (cursor.isNull(7)) null else cursor.getString(7),
                            cursor.getString(8).orEmpty(), cursor.getInt(9) == 1,
                            cursor.getString(10).orEmpty(),
                        )
                    )
                }
            }
        }
    }

    fun relevantMemories(query: String, limit: Int = 8): List<MemoryRecord> {
        val words = MemoryPolicy.normalize(query).split(' ').filter { it.length >= 3 }.toSet()
        val normalizedQuery = MemoryPolicy.normalize(query)
        return memories(MemoryStatus.ACTIVE)
            .filter { record ->
                if (!record.triggerOnly) true else record.triggerWords.split(',', '،', ';')
                    .map { MemoryPolicy.normalize(it) }.filter { it.isNotBlank() }
                    .any { normalizedQuery.contains(it) }
            }
            .map { record ->
                val normalized = MemoryPolicy.normalize(record.text)
                val triggerHit = record.triggerWords.split(',', '،', ';')
                    .map { MemoryPolicy.normalize(it) }.filter { it.isNotBlank() }
                    .any { normalizedQuery.contains(it) }
                record to (words.count { normalized.contains(it) } + if (triggerHit) 10 else 0)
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

    fun addMemory(text: String, kind: MemoryKind, source: String, privateMode: Boolean): MemoryRecord? {
        if (privateMode || MemoryPolicy.sensitivity(text) == MemorySensitivity.SECRET || MemoryPolicy.sensitivity(source) == MemorySensitivity.SECRET) return null
        val sensitivity = MemoryPolicy.sensitivity(text)
        val status = if (sensitivity == MemorySensitivity.SENSITIVE) MemoryStatus.PROPOSAL else MemoryStatus.ACTIVE
        val record = MemoryRecord(UUID.randomUUID().toString(), text, kind, status, sensitivity,
            if (status == MemoryStatus.PROPOSAL) "حساسه و تأیید می‌خواد." else "از ابزار یا کار تأییدشده ثبت شد.",
            System.currentTimeMillis(), source = source)
        writableDatabase.insertOrThrow("memories", null, ContentValues().apply {
            put("id", record.id); put("text", record.text); put("normalized", MemoryPolicy.normalize(record.text))
            put("kind", record.kind.name); put("status", record.status.name); put("sensitivity", record.sensitivity.name)
            put("reason", record.reason); put("created_at", record.createdAt); put("source", source)
            put("trigger_words", ""); put("trigger_only", 0)
        })
        return record
    }

    fun updateMemoryShape(id: String, folderId: String?, triggerWords: String, triggerOnly: Boolean): Boolean {
        require(MemoryPolicy.sensitivity(triggerWords) != MemorySensitivity.SECRET) { "کلمهٔ فعال‌ساز نباید راز باشد." }
        return writableDatabase.update("memories", ContentValues().apply {
            if (folderId == null) putNull("folder_id") else put("folder_id", folderId)
            put("trigger_words", triggerWords.trim()); put("trigger_only", if (triggerOnly) 1 else 0)
        }, "id=?", arrayOf(id)) == 1
    }

    fun moveMemories(ids: Collection<String>, folderId: String?): Int =
        ids.count { id -> writableDatabase.update("memories", ContentValues().apply {
            if (folderId == null) putNull("folder_id") else put("folder_id", folderId)
        }, "id=?", arrayOf(id)) == 1 }

    fun deleteMemories(ids: Collection<String>): Int = ids.count { deleteMemory(it) }

    fun createFolder(name: String, colorName: String): MemoryFolder {
        val folder = MemoryFolder(UUID.randomUUID().toString(), name.trim(), colorName.trim(), System.currentTimeMillis())
        require(folder.name.isNotBlank()) { "نام پوشه خالیه." }
        require(MemoryPolicy.sensitivity(folder.name + " " + folder.colorName) != MemorySensitivity.SECRET) { "نام پوشه نباید راز داشته باشد." }
        writableDatabase.insertOrThrow("memory_folders", null, ContentValues().apply {
            put("id", folder.id); put("name", folder.name); put("color_name", folder.colorName); put("created_at", folder.createdAt)
        })
        return folder
    }

    fun folders(): List<MemoryFolder> = readableDatabase.query(
        "memory_folders", arrayOf("id", "name", "color_name", "created_at"), null, null, null, null, "created_at DESC",
    ).use { c -> buildList { while (c.moveToNext()) add(MemoryFolder(c.getString(0), c.getString(1), c.getString(2), c.getLong(3))) } }

    fun deleteFolder(id: String): Boolean {
        val db = writableDatabase
        db.update("memories", ContentValues().apply { putNull("folder_id") }, "folder_id=?", arrayOf(id))
        return db.delete("memory_folders", "id=?", arrayOf(id)) == 1
    }

    fun addRelation(fromId: String, toId: String, relation: String): MemoryRelation {
        require(fromId != toId && relation.isNotBlank()) { "رابطه باید بین دو خاطرهٔ جدا و با نام روشن باشد." }
        require(MemoryPolicy.sensitivity(relation) != MemorySensitivity.SECRET) { "نام رابطه نباید راز داشته باشد." }
        val record = MemoryRelation(UUID.randomUUID().toString(), fromId, toId, relation.trim(), System.currentTimeMillis())
        writableDatabase.insertOrThrow("memory_relations", null, ContentValues().apply {
            put("id", record.id); put("from_id", fromId); put("to_id", toId); put("relation", record.relation); put("created_at", record.createdAt)
        })
        return record
    }

    fun relations(): List<MemoryRelation> = readableDatabase.query(
        "memory_relations", arrayOf("id", "from_id", "to_id", "relation", "created_at"), null, null, null, null, "created_at DESC",
    ).use { c -> buildList { while (c.moveToNext()) add(MemoryRelation(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4))) } }

    fun relationMapText(): String {
        val all = memories(MemoryStatus.ACTIVE) + memories(MemoryStatus.PROPOSAL)
        val byId = all.associateBy { it.id }
        val rels = relations()
        if (rels.isEmpty()) return "هنوز رابطه‌ای بین خاطره‌ها ثبت نشده."
        return rels.joinToString("\n") { r ->
            val from = byId[r.fromId]?.text?.take(80) ?: "خاطرهٔ حذف‌شده"
            val to = byId[r.toId]?.text?.take(80) ?: "خاطرهٔ حذف‌شده"
            "«$from» ← ${r.relation} ← «$to»"
        }
    }

    fun startRun(mode: String, goal: String, privateMode: Boolean): AgentRunRecord {
        val now = System.currentTimeMillis()
        val safeMode = SecretRedactor.redact(mode).take(80)
        val safeGoal = if (privateMode) "هدف خصوصی" else SecretRedactor.redact(goal).take(4000)
        val run = AgentRunRecord(UUID.randomUUID().toString(), safeMode, safeGoal, "در حال اجرا", "", now, now)
        if (!privateMode) writableDatabase.insertOrThrow("agent_runs", null, ContentValues().apply {
            put("id", run.id); put("mode", safeMode); put("goal", safeGoal); put("status", run.status); put("summary", ""); put("created_at", now); put("updated_at", now)
        })
        return run
    }

    fun finishRun(id: String, status: String, summary: String, privateMode: Boolean) {
        if (privateMode) return
        writableDatabase.update("agent_runs", ContentValues().apply {
            put("status", SecretRedactor.redact(status).take(120)); put("summary", SecretRedactor.redact(summary).take(4000)); put("updated_at", System.currentTimeMillis())
        }, "id=?", arrayOf(id))
    }

    fun runs(): List<AgentRunRecord> = readableDatabase.query(
        "agent_runs", arrayOf("id", "mode", "goal", "status", "summary", "created_at", "updated_at"), null, null, null, null, "created_at DESC",
    ).use { c -> buildList { while (c.moveToNext()) add(AgentRunRecord(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getLong(5), c.getLong(6))) } }

    fun addToolCard(runId: String, tool: String, title: String, detail: String, status: String, privateMode: Boolean): ToolCardRecord {
        val card = ToolCardRecord(UUID.randomUUID().toString(), runId, SecretRedactor.redact(tool).take(120), SecretRedactor.redact(title).take(500), SecretRedactor.redact(detail).take(8000), SecretRedactor.redact(status).take(120), System.currentTimeMillis())
        if (!privateMode) {
            writableDatabase.insertOrThrow("tool_cards", null, ContentValues().apply {
                put("id", card.id); put("run_id", runId); put("tool", card.tool); put("title", card.title)
                put("detail", card.detail); put("status", card.status); put("created_at", card.createdAt)
            })
        }
        return card
    }

    fun toolCards(runId: String): List<ToolCardRecord> = readableDatabase.query(
        "tool_cards", arrayOf("id", "run_id", "tool", "title", "detail", "status", "created_at"),
        "run_id=?", arrayOf(runId), null, null, "created_at ASC",
    ).use { c -> buildList { while (c.moveToNext()) add(ToolCardRecord(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getLong(6))) } }

    fun enqueue(title: String, payload: String, privateMode: Boolean = false): QueueRecord {
        require(!privateMode) { "در حالت خصوصی کار وارد صف ماندگار نمی‌شود." }
        require(MemoryPolicy.sensitivity(title) != MemorySensitivity.SECRET && MemoryPolicy.sensitivity(payload) != MemorySensitivity.SECRET) { "کار دارای راز وارد صف نمی‌شود؛ راز فقط در حافظهٔ امن کوچک می‌ماند." }
        val now = System.currentTimeMillis()
        val item = QueueRecord(UUID.randomUUID().toString(), title, payload, "در صف", 0, now, now)
        writableDatabase.insertOrThrow("work_queue", null, ContentValues().apply {
            put("id", item.id); put("title", title); put("payload", payload); put("status", item.status)
            put("attempts", 0); put("created_at", now); put("updated_at", now)
        })
        return item
    }

    fun queue(): List<QueueRecord> = readableDatabase.query(
        "work_queue", arrayOf("id", "title", "payload", "status", "attempts", "created_at", "updated_at"), null, null, null, null, "created_at ASC",
    ).use { c -> buildList { while (c.moveToNext()) add(QueueRecord(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getInt(4), c.getLong(5), c.getLong(6))) } }

    fun nextQueued(): QueueRecord? = queue().firstOrNull { it.status == "در صف" || it.status == "نیازمند ادامه" }

    fun updateQueue(id: String, status: String, incrementAttempt: Boolean = false) {
        val current = queue().firstOrNull { it.id == id } ?: return
        writableDatabase.update("work_queue", ContentValues().apply {
            put("status", status); put("attempts", current.attempts + if (incrementAttempt) 1 else 0)
            put("updated_at", System.currentTimeMillis())
        }, "id=?", arrayOf(id))
    }

    fun saveExtension(type: String, name: String, description: String, endpoint: String, manifest: String, privateMode: Boolean = false): ExtensionRecord {
        require(!privateMode) { "در حالت خصوصی افزونه ذخیره نمی‌شود." }
        require(listOf(type, name, description, endpoint, manifest).none { MemoryPolicy.sensitivity(it) == MemorySensitivity.SECRET }) { "افزونهٔ دارای راز ذخیره نمی‌شود؛ فقط مرجع حافظهٔ امن کوچک را بنویس." }
        if (endpoint.isNotBlank()) SafeUrl.validateHttps(endpoint, allowQuery = false, resolveDns = false)
        val record = ExtensionRecord(UUID.randomUUID().toString(), type, name, description, endpoint, manifest, false, System.currentTimeMillis())
        writableDatabase.insertOrThrow("extensions", null, ContentValues().apply {
            put("id", record.id); put("type", type); put("name", name); put("description", description)
            put("endpoint", endpoint); put("manifest", manifest); put("enabled", 0); put("created_at", record.createdAt)
        })
        return record
    }

    fun extensions(): List<ExtensionRecord> = readableDatabase.query(
        "extensions", arrayOf("id", "type", "name", "description", "endpoint", "manifest", "enabled", "created_at"), null, null, null, null, "created_at DESC",
    ).use { c -> buildList { while (c.moveToNext()) add(ExtensionRecord(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getInt(6) == 1, c.getLong(7))) } }

    fun setExtensionEnabled(id: String, enabled: Boolean): Boolean = writableDatabase.update(
        "extensions", ContentValues().apply { put("enabled", if (enabled) 1 else 0) }, "id=?", arrayOf(id),
    ) == 1

    fun deleteExtension(id: String): Boolean = writableDatabase.delete("extensions", "id=?", arrayOf(id)) == 1

    fun addResearchSource(runId: String, title: String, url: String, snippet: String, claimCheck: String, privateMode: Boolean) {
        if (privateMode) return
        SafeUrl.validateHttps(url, allowQuery = true, resolveDns = false)
        writableDatabase.insertOrThrow("research_sources", null, ContentValues().apply {
            put("id", UUID.randomUUID().toString()); put("run_id", runId); put("title", SecretRedactor.redact(title).take(500)); put("url", url)
            put("snippet", SecretRedactor.redact(snippet).take(4000)); put("claim_check", SecretRedactor.redact(claimCheck).take(1000)); put("created_at", System.currentTimeMillis())
        })
    }

    fun researchSources(runId: String): List<ResearchSourceRecord> = readableDatabase.query(
        "research_sources", arrayOf("id", "run_id", "title", "url", "snippet", "claim_check", "created_at"),
        "run_id=?", arrayOf(runId), null, null, "created_at ASC",
    ).use { c -> buildList { while (c.moveToNext()) add(ResearchSourceRecord(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getLong(6))) } }

    fun addChange(path: String, beforeText: String?, afterText: String?, diff: String): ChangeRecord {
        require(listOfNotNull(path, beforeText, afterText, diff).none { MemoryPolicy.sensitivity(it) == MemorySensitivity.SECRET }) {
            "تغییر دارای راز در سابقهٔ diff ذخیره نمی‌شود."
        }
        val record = ChangeRecord(UUID.randomUUID().toString(), path, beforeText, afterText, diff, "قابل برگشت", System.currentTimeMillis())
        writableDatabase.insertOrThrow("change_records", null, ContentValues().apply {
            put("id", record.id); put("path", path)
            if (beforeText == null) putNull("before_text") else put("before_text", beforeText)
            if (afterText == null) putNull("after_text") else put("after_text", afterText)
            put("diff", diff); put("status", record.status); put("created_at", record.createdAt)
        })
        return record
    }

    fun changes(): List<ChangeRecord> = readableDatabase.query(
        "change_records", arrayOf("id", "path", "before_text", "after_text", "diff", "status", "created_at"), null, null, null, null, "created_at DESC",
    ).use { c -> buildList { while (c.moveToNext()) add(ChangeRecord(c.getString(0), c.getString(1), if (c.isNull(2)) null else c.getString(2), if (c.isNull(3)) null else c.getString(3), c.getString(4), c.getString(5), c.getLong(6))) } }

    fun markChangeUndone(id: String) {
        writableDatabase.update("change_records", ContentValues().apply { put("status", "برگردانده شد") }, "id=?", arrayOf(id))
    }

    fun recordApproval(action: String, detail: String, decision: String) {
        writableDatabase.insertOrThrow("approvals", null, ContentValues().apply {
            put("id", UUID.randomUUID().toString()); put("action", SecretRedactor.redact(action).take(200)); put("detail", SecretRedactor.redact(detail).take(2000))
            put("decision", SecretRedactor.redact(decision).take(200)); put("created_at", System.currentTimeMillis())
        })
    }
}
