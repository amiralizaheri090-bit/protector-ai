package com.amiralizaheri.protectorai

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * «حافظهٔ امن کوچک» خزانه‌ای جدا از حافظهٔ معمولی است.
 * مقدار راز فقط رمزنگاری‌شده نگه داشته می‌شود و در فهرست، مدل، گزارش یا حافظهٔ معمولی نمی‌آید.
 */
data class VaultEntryMetadata(
    val id: String,
    val title: String,
    val type: String,
    val createdAt: Long,
    val updatedAt: Long,
    val service: String = "",
    val username: String = "",
)

object SecretIntent {
    private val secretWords = listOf(
        "این رمز منه", "رمز من", "رمز عبور", "پسورد", "password", "secret key", "کلید مخفی",
        "توکن", "token", "api key", "کلید api", "ورود امن", "کارت امن", "حافظهٔ امن کوچک",
    )
    private val exampleWords = listOf("مثال", "مثلاً", "مثلا", "ساختگی", "فرضی", "نمونه")
    private val codeWords = listOf("کد برنامه", "کد پایتون", "کد کاتلین", "fun ", "class ", "import ", "```")

    fun shouldOpenSecureCard(text: String): Boolean {
        val clean = text.trim().lowercase()
        if (clean.isBlank()) return false
        if (exampleWords.any { clean.contains(it) }) return false
        if (codeWords.any { clean.contains(it) }) return false
        // «کد تأیید من ...» به‌تنهایی مثال/حرف عادی است؛ فقط وقتی صریحاً ذخیرهٔ امن خواست کارت باز شود.
        if (clean.contains("کد تأیید") && !clean.contains("ذخیره") && !clean.contains("حافظهٔ امن")) return false
        return secretWords.any { clean.contains(it) }
    }

    fun suggestedType(text: String): String {
        val clean = text.lowercase()
        return when {
            clean.contains("secret key") || clean.contains("کلید مخفی") -> "Secret Key"
            clean.contains("توکن") || clean.contains("token") -> "توکن"
            clean.contains("api") -> "کلید API"
            else -> "رمز عبور"
        }
    }

    fun suggestedService(text: String): String {
        val services = listOf("Telegram", "GitHub", "Cloudflare", "Google", "Gmail", "1Password", "Proton", "Dropbox")
        return services.firstOrNull { text.contains(it, ignoreCase = true) }.orEmpty()
    }
}

interface SecretCipher {
    fun encrypt(plainText: String, aad: String = ""): String
    fun decrypt(cipherText: String, aad: String = ""): String
}

class AndroidKeystoreSecretCipher(
    private val alias: String = "protector-small-memory-vault",
) : SecretCipher {
    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            )
        }.generateKey()
    }

    override fun encrypt(plainText: String, aad: String): String {
        require(plainText.toByteArray(Charsets.UTF_8).size <= 64_000) { "مقدار راز بیش از حد بزرگ است." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        if (aad.isNotBlank()) cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val prefix = if (aad.isBlank()) "" else "v2:"
        return prefix + Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    override fun decrypt(cipherText: String, aad: String): String {
        val versioned = cipherText.startsWith("v2:")
        require(!versioned || aad.isNotBlank()) { "دادهٔ حافظهٔ امن کوچک خوانا نیست." }
        val payload = if (versioned) cipherText.removePrefix("v2:") else cipherText
        val parts = payload.split(':', limit = 2)
        require(parts.size == 2) { "دادهٔ حافظهٔ امن کوچک خوانا نیست." }
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        val encrypted = Base64.decode(parts[1], Base64.NO_WRAP)
        require(iv.size == 12 && encrypted.size in 17..65_536) { "دادهٔ حافظهٔ امن کوچک خوانا نیست." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        if (versioned) cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        return String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }
}

class SecureVaultDatabase(
    context: Context,
    private val cipher: SecretCipher = AndroidKeystoreSecretCipher(),
) : SQLiteOpenHelper(context, "protector-secure-vault.db", null, 2) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE vault_entries(
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                type TEXT NOT NULL,
                encrypted_value TEXT NOT NULL,
                service TEXT NOT NULL DEFAULT '',
                username TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL)"""
        )
        db.execSQL(
            """CREATE TABLE vault_audit(
                id TEXT PRIMARY KEY,
                entry_id TEXT,
                action TEXT NOT NULL,
                purpose TEXT NOT NULL,
                created_at INTEGER NOT NULL)"""
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            val existing = db.rawQuery("PRAGMA table_info(vault_entries)", null).use { c ->
                buildSet { while (c.moveToNext()) add(c.getString(1)) }
            }
            if ("service" !in existing) db.execSQL("ALTER TABLE vault_entries ADD COLUMN service TEXT NOT NULL DEFAULT ''")
            if ("username" !in existing) db.execSQL("ALTER TABLE vault_entries ADD COLUMN username TEXT NOT NULL DEFAULT ''")
        }
    }

    fun add(
        title: String,
        type: String,
        secretValue: String,
        service: String = "",
        username: String = "",
    ): VaultEntryMetadata {
        require(title.isNotBlank()) { "عنوان راز را بنویس." }
        require(type.isNotBlank()) { "نوع راز را بنویس." }
        require(secretValue.isNotBlank()) { "مقدار راز خالیه." }
        require(listOf(title, type, service, username).none { MemoryPolicy.sensitivity(it) == MemorySensitivity.SECRET }) {
            "عنوان و سرویس و نام کاربری نباید خود راز را داشته باشند."
        }
        require(title.length <= 200 && type.length <= 80 && service.length <= 200 && username.length <= 200) {
            "فرادادهٔ راز بیش از حد بلند است."
        }
        val now = System.currentTimeMillis()
        val entry = VaultEntryMetadata(
            UUID.randomUUID().toString(), title.trim(), type.trim(), now, now,
            service.trim(), username.trim(),
        )
        writableDatabase.insertOrThrow("vault_entries", null, ContentValues().apply {
            put("id", entry.id)
            put("title", entry.title)
            put("type", entry.type)
            put("encrypted_value", cipher.encrypt(secretValue, aad(entry)))
            put("service", entry.service)
            put("username", entry.username)
            put("created_at", now)
            put("updated_at", now)
        })
        audit(entry.id, "افزودن", "ذخیره در حافظهٔ امن کوچک")
        return entry
    }

    fun entries(): List<VaultEntryMetadata> = readableDatabase.query(
        "vault_entries",
        arrayOf("id", "title", "type", "created_at", "updated_at", "service", "username"),
        null, null, null, null, "updated_at DESC",
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(
                    VaultEntryMetadata(
                        cursor.getString(0), cursor.getString(1), cursor.getString(2),
                        cursor.getLong(3), cursor.getLong(4),
                        cursor.getString(5).orEmpty(), cursor.getString(6).orEmpty(),
                    )
                )
            }
        }
    }

    fun findByTitle(title: String): VaultEntryMetadata? =
        entries().firstOrNull { it.title.equals(title.trim(), ignoreCase = true) }

    /**
     * استفاده فقط برای مصرف داخلی محدود است؛ فراخواننده نباید مقدار را نمایش دهد،
     * در حافظهٔ معمولی بنویسد، به مدل بدهد یا در گزارش بیاورد.
     */
    fun useInternally(id: String, purpose: String, userApproved: Boolean): String {
        require(userApproved) { "استفاده از حافظهٔ امن کوچک تأیید تو را می‌خواد." }
        require(purpose.isNotBlank()) { "دلیل استفاده از راز روشن نیست." }
        val row = readableDatabase.query(
            "vault_entries", arrayOf("title", "type", "service", "username", "encrypted_value"), "id=?", arrayOf(id), null, null, null,
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                VaultEntryMetadata(id, cursor.getString(0), cursor.getString(1), 0, 0, cursor.getString(2).orEmpty(), cursor.getString(3).orEmpty()) to cursor.getString(4)
            } else null
        } ?: throw IllegalArgumentException("این مورد در حافظهٔ امن کوچک پیدا نشد.")
        audit(id, "استفادهٔ داخلی", SecretRedactor.redact(purpose).take(300))
        return cipher.decrypt(row.second, aad(row.first))
    }

    fun delete(id: String, userApproved: Boolean): Boolean {
        require(userApproved) { "حذف از حافظهٔ امن کوچک تأیید تو را می‌خواد." }
        val deleted = writableDatabase.delete("vault_entries", "id=?", arrayOf(id)) == 1
        if (deleted) audit(id, "حذف", "حذف با تأیید کاربر")
        return deleted
    }

    /** پشتیبان فقط متن رمزنگاری‌شده و فراداده دارد؛ مقدار خام راز داخل آن نیست. */
    fun exportEncryptedBackup(): String {
        val entries = org.json.JSONArray()
        readableDatabase.query(
            "vault_entries",
            arrayOf("title", "type", "service", "username", "encrypted_value", "created_at", "updated_at"),
            null, null, null, null, "created_at ASC",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                entries.put(org.json.JSONObject()
                    .put("title", cursor.getString(0)).put("type", cursor.getString(1))
                    .put("service", cursor.getString(2)).put("username", cursor.getString(3))
                    .put("encrypted_value", cursor.getString(4))
                    .put("created_at", cursor.getLong(5)).put("updated_at", cursor.getLong(6)))
            }
        }
        val canonical = entries.toString()
        val checksum = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return org.json.JSONObject()
            .put("format", "protector-small-memory-vault-encrypted-backup")
            .put("version", 2)
            .put("entries", entries)
            .put("checksum_sha256", checksum)
            .toString(2)
    }

    fun importEncryptedBackup(backup: String, userApproved: Boolean): Int {
        require(userApproved) { "وارد کردن پشتیبان حافظهٔ امن کوچک تأیید تو را می‌خواد." }
        val root = org.json.JSONObject(backup)
        require(root.optString("format") == "protector-small-memory-vault-encrypted-backup") {
            "قالب پشتیبان حافظهٔ امن کوچک درست نیست."
        }
        val entries = root.getJSONArray("entries")
        require(entries.length() <= 1000) { "پشتیبان حافظهٔ امن کوچک بیش از حد بزرگ است." }
        val expectedChecksum = root.optString("checksum_sha256")
        require(expectedChecksum.matches(Regex("[0-9a-f]{64}"))) { "پشتیبان بدون کد بررسی یکپارچگی وارد نمی‌شود." }
        val actualChecksum = MessageDigest.getInstance("SHA-256").digest(entries.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        require(MessageDigest.isEqual(expectedChecksum.toByteArray(), actualChecksum.toByteArray())) {
            "پشتیبان حافظهٔ امن کوچک دست‌کاری شده یا خراب است."
        }
        var imported = 0
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (i in 0 until entries.length()) {
                val item = entries.getJSONObject(i)
                val metadata = VaultEntryMetadata(
                    "", item.getString("title"), item.getString("type"), 0, 0,
                    item.optString("service"), item.optString("username"),
                )
                require(listOf(metadata.title, metadata.type, metadata.service, metadata.username)
                    .none { MemoryPolicy.sensitivity(it) == MemorySensitivity.SECRET }) {
                    "فرادادهٔ پشتیبان نباید راز داشته باشد."
                }
                // اگر کلید Keystore این دستگاه نتواند رمزگشایی کند، پشتیبان وارد نمی‌شود.
                cipher.decrypt(item.getString("encrypted_value"), aad(metadata))
                db.insertOrThrow("vault_entries", null, ContentValues().apply {
                    put("id", UUID.randomUUID().toString())
                    put("title", item.getString("title")); put("type", item.getString("type"))
                    put("service", item.optString("service")); put("username", item.optString("username"))
                    put("encrypted_value", item.getString("encrypted_value"))
                    put("created_at", item.optLong("created_at", System.currentTimeMillis()))
                    put("updated_at", System.currentTimeMillis())
                })
                imported++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        audit(null, "وارد کردن پشتیبان رمزنگاری‌شده", "$imported مورد")
        return imported
    }

    fun auditTrail(): List<String> = readableDatabase.query(
        "vault_audit", arrayOf("action", "purpose", "created_at"), null, null, null, null, "created_at DESC",
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add("${cursor.getString(0)}؛ ${cursor.getString(1)}؛ ${cursor.getLong(2)}")
            }
        }
    }

    private fun aad(entry: VaultEntryMetadata): String =
        listOf(entry.title, entry.type, entry.service, entry.username).joinToString("\u001f")

    private fun audit(entryId: String?, action: String, purpose: String) {
        writableDatabase.insertOrThrow("vault_audit", null, ContentValues().apply {
            put("id", UUID.randomUUID().toString())
            if (entryId == null) putNull("entry_id") else put("entry_id", entryId)
            put("action", SecretRedactor.redact(action).take(120))
            put("purpose", SecretRedactor.redact(purpose).take(300))
            put("created_at", System.currentTimeMillis())
        })
    }
}
