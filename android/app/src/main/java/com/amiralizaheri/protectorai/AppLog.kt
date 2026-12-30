package com.amiralizaheri.protectorai

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AppLog(private val file: File) {
    constructor(context: Context) : this(File(context.filesDir, "protector-ai.log"))

    @Synchronized fun append(level: String, tag: String, message: String, error: Throwable? = null) {
        runCatching {
            file.parentFile?.mkdirs()
            if (file.exists() && file.length() > MAX_BYTES) {
                val tail = file.readText(Charsets.UTF_8).takeLast(MAX_BYTES / 2)
                file.writeText(tail, Charsets.UTF_8)
            }
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date())
            val detail = buildString {
                append(stamp).append(" [").append(level).append("] ").append(tag).append(": ")
                append(SecretRedactor.redact(message)).append('\n')
                if (error != null) append(SecretRedactor.redact(error.stackTraceToString())).append('\n')
            }
            file.appendText(detail, Charsets.UTF_8)
        }
    }
    @Synchronized fun readAll(): String = if (file.exists()) SecretRedactor.redact(file.readText(Charsets.UTF_8)) else "لاگی ثبت نشده است."
    @Synchronized fun clear() { if (file.exists()) file.writeText("", Charsets.UTF_8) }
    companion object { private const val MAX_BYTES = 512_000 }
}
