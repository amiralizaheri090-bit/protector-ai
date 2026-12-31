package com.amiralizaheri.protectorai

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

internal enum class SettingsSection(val title: String, val description: String) {
    APPEARANCE("ظاهر و تم", "تم روشن و تیره و هماهنگ با گوشی، رنگ اصلی، اندازهٔ نوشته و چیدمان"),
    MODEL("مدل", "ارائه‌دهنده، کلیدهای امن، fallback و اجازهٔ حافظهٔ حساس"),
    MEMORY("حافظه و Import Memory", "حافظهٔ اصلی یا بلندمدت، حافظهٔ کد و حافظهٔ امن کوچک، جدا از هم"),
    CONNECTORS("کانکتورها", "اتصال مستقیم به سرویس‌ها، جدا از افزونه و MCP"),
    EXTENSIONS("افزونه‌ها، مهارت‌ها و MCP", "افزونه و مهارت و سرور MCP، جدا از کانکتور"),
    UPDATE("به‌روزرسانی", "بررسی خودکار هنگام اجرای اپ و درخواست نصب نسخهٔ تازه"),
    PRIVACY("حریم خصوصی", "حالت خصوصی، یادگیری خودکار و مرز رازها"),
    ACCESSIBILITY("دسترس‌پذیری و صدا", "TalkBack، کنتراست، حرکت، پیام وضعیت و صدای خواندن"),
    LOG("لاگ کامل", "مشاهده، کپی و اشتراک‌گذاری لاگ بدون راز و توکن و کلید"),
    ABOUT("دربارهٔ Protector AI", "نسخهٔ فعلی و مرزهای واقعی این نسخه"),
}

@Composable
internal fun UnifiedSettingsScreen(
    database: ProtectorDatabase,
    appSettingsStore: AppSettingsStore,
    appSettings: AppSettingsState,
    onSettingsChanged: (AppSettingsState) -> Unit,
    privateMode: Boolean,
    updateInfo: UpdateInfo?,
    onCheckUpdateNow: () -> Unit,
    onInstallUpdate: (UpdateInfo) -> Unit,
    onOpenModel: () -> Unit,
    onOpenMemory: () -> Unit,
    onOpenExtensions: () -> Unit,
    onOpenVault: () -> Unit,
    onBack: () -> Unit,
    initialSection: SettingsSection = SettingsSection.APPEARANCE,
) {
    val context = LocalContext.current
    var section by remember(initialSection) { mutableStateOf(initialSection) }
    var status by remember {
        mutableStateOf("تنظیمات یکپارچهٔ Protector AI؛ هر تغییر همان لحظه ذخیره و از منبع ذخیره دوباره خوانده و راستی‌آزمایی می‌شود.")
    }
    var refresh by remember { mutableStateOf(0) }
    val executor = remember { Executors.newSingleThreadExecutor() }

    fun saveSettings(next: AppSettingsState, successMessage: String) {
        try {
            val reloaded = appSettingsStore.save(next)
            onSettingsChanged(reloaded)
            status = "$successMessage ذخیره و راستی‌آزمایی شد."
        } catch (error: Exception) {
            status = error.message ?: "ذخیرهٔ تنظیمات کامل نشد و ذخیره‌شده اعلام نمی‌شود."
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("تنظیمات", style = MaterialTheme.typography.headlineMedium)
        Text(
            text = status,
            modifier = Modifier.semantics {
                liveRegion = LiveRegionMode.Assertive
                contentDescription = status
            },
        )
        Text("بخش‌های تنظیمات")
        SettingsSection.entries.forEach { item ->
            val selected = section == item
            OutlinedButton(
                onClick = {
                    section = item
                    status = "بخش ${item.title} باز شد. ${item.description}."
                },
                modifier = Modifier.fillMaxWidth().semantics {
                    contentDescription = "${item.title}. ${item.description}" +
                        if (selected) " انتخاب شده." else ""
                },
            ) {
                Text((if (selected) "انتخاب شده: " else "") + item.title)
            }
        }

        Text(section.title, style = MaterialTheme.typography.titleLarge)
        Text(section.description)

        when (section) {
            SettingsSection.APPEARANCE -> {
                Text("تم")
                ThemeMode.entries.forEach { mode ->
                    OutlinedButton(
                        onClick = {
                            saveSettings(appSettings.copy(themeMode = mode), "تم ${mode.persianName}")
                        },
                        modifier = Modifier.fillMaxWidth().semantics {
                            contentDescription = "تم ${mode.persianName}" +
                                if (appSettings.themeMode == mode) " انتخاب شده" else ""
                        },
                    ) {
                        Text((if (appSettings.themeMode == mode) "انتخاب شده: " else "") + mode.persianName)
                    }
                }
                Text("رنگ اصلی")
                AccentColor.entries.forEach { accent ->
                    OutlinedButton(
                        onClick = {
                            saveSettings(appSettings.copy(accentColor = accent), "رنگ اصلی ${accent.persianName}")
                        },
                        modifier = Modifier.fillMaxWidth().semantics {
                            contentDescription = "رنگ اصلی ${accent.persianName}" +
                                if (appSettings.accentColor == accent) " انتخاب شده" else ""
                        },
                    ) {
                        Text((if (appSettings.accentColor == accent) "انتخاب شده: " else "") + accent.persianName)
                    }
                }
                SettingsSwitch(
                    title = "کنتراست بالا",
                    description = "رنگ‌ها پررنگ‌تر و خواناتر می‌شوند.",
                    checked = appSettings.highContrast,
                ) { saveSettings(appSettings.copy(highContrast = it), "کنتراست بالا ${if (it) "روشن" else "خاموش"}") }
                Text("اندازهٔ نوشته: ${appSettings.fontScalePercent} درصد")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(90, 100, 115, 130, 150).forEach { percent ->
                        OutlinedButton(
                            onClick = {
                                saveSettings(appSettings.copy(fontScalePercent = percent), "اندازهٔ نوشته $percent درصد")
                            },
                            modifier = Modifier.semantics {
                                contentDescription = "اندازهٔ نوشته $percent درصد" +
                                    if (appSettings.fontScalePercent == percent) " انتخاب شده" else ""
                            },
                        ) { Text("$percent٪") }
                    }
                }
                SettingsSwitch(
                    title = "چیدمان فشرده",
                    description = "فاصله‌های صفحه کمتر می‌شوند؛ ترتیب کنترل‌ها عوض نمی‌شود.",
                    checked = appSettings.compactLayout,
                ) { saveSettings(appSettings.copy(compactLayout = it), "چیدمان فشرده ${if (it) "روشن" else "خاموش"}") }
            }

            SettingsSection.MODEL -> {
                val config = remember(refresh) { ModelSettings(context).load() }
                Text(
                    if (config.isConfigured) {
                        "مدل واقعی تنظیم شده؛ ارائه‌دهندهٔ فعلی: ${config.provider.persianName}."
                    } else {
                        "مدل واقعی هنوز تنظیم نشده؛ ارائه‌دهندهٔ انتخاب‌شده: ${config.provider.persianName}."
                    }
                )
                Text("کلید و Secret فقط در کارت امن و حافظهٔ امن کوچک وارد می‌شوند و مقدارشان نمایش داده نمی‌شود.")
                Button(
                    onClick = onOpenModel,
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "باز کردن تنظیمات مدل" },
                ) { Text("باز کردن تنظیمات مدل") }
            }

            SettingsSection.MEMORY -> {
                MemorySettingsSection(
                    database = database,
                    privateMode = privateMode,
                    refresh = refresh,
                    onRefresh = { refresh++ },
                    onStatus = { status = it },
                    onOpenMemory = onOpenMemory,
                    onOpenVault = onOpenVault,
                )
            }

            SettingsSection.CONNECTORS -> {
                GitHubLayersSection(
                    appSettings = appSettings,
                    onSave = { next, message -> saveSettings(next, message) },
                    onStatus = { status = it },
                    executor = executor,
                )
                ConnectorsSettingsSection(
                    database = database,
                    privateMode = privateMode,
                    refresh = refresh,
                    onRefresh = { refresh++ },
                    onStatus = { status = it },
                    executor = executor,
                )
            }

            SettingsSection.EXTENSIONS -> {
                GitHubLayersSection(
                    appSettings = appSettings,
                    onSave = { next, message -> saveSettings(next, message) },
                    onStatus = { status = it },
                    executor = executor,
                )
                val extensions = remember(refresh) { database.extensions() }
                Text("افزونه و مهارت و MCP از کانکتور جدا هستند. کد دلخواه افزونه خودکار اجرا نمی‌شود و فراخوانی MCP تأیید می‌خواهد.")
                Text("ثبت‌شده‌ها: ${extensions.size} مورد؛ فعال‌ها: ${extensions.count { it.enabled }} مورد.")
                Button(
                    onClick = onOpenExtensions,
                    modifier = Modifier.fillMaxWidth().semantics {
                        contentDescription = "باز کردن افزونه‌ها، مهارت‌ها و MCP"
                    },
                ) { Text("باز کردن افزونه‌ها، مهارت‌ها و MCP") }
            }

            SettingsSection.UPDATE -> {
                UpdateSettingsSection(
                    appSettings = appSettings,
                    updateInfo = updateInfo,
                    onSave = { next, message -> saveSettings(next, message) },
                    onCheckUpdateNow = onCheckUpdateNow,
                    onInstallUpdate = onInstallUpdate,
                    onStatus = { status = it },
                )
            }

            SettingsSection.PRIVACY -> {
                SettingsSwitch(
                    title = "حالت خصوصی به‌صورت پیش‌فرض",
                    description = "وقتی اپ تازه باز می‌شود، پیام و خاطرهٔ تازه ذخیره نمی‌شود تا خودت خاموشش کنی.",
                    checked = appSettings.privateModeByDefault,
                ) {
                    saveSettings(
                        appSettings.copy(privateModeByDefault = it),
                        "حالت خصوصی پیش‌فرض ${if (it) "روشن" else "خاموش"}",
                    )
                }
                SettingsSwitch(
                    title = "یادگیری و حافظهٔ خودکار",
                    description = "کم‌خطرها خودکار فعال می‌شوند و حساس‌ها واسه تأیید می‌مانند. خاموشش کنی، گفت‌وگو واسه حافظه ذخیره نمی‌شود.",
                    checked = appSettings.automaticMemory,
                ) {
                    saveSettings(
                        appSettings.copy(automaticMemory = it),
                        "یادگیری خودکار ${if (it) "روشن" else "خاموش"}",
                    )
                }
                Text("راز، رمز، توکن و کلید هرگز وارد چت یا حافظهٔ معمولی نمی‌شوند؛ فقط کارت امن و حافظهٔ امن کوچک.")
                Text("فرستادن خاطرهٔ حساس به مدل و fallback در بخش مدل جدا تنظیم می‌شوند و پیش‌فرض خاموش‌اند.")
                Button(
                    onClick = onOpenVault,
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "باز کردن حافظهٔ امن کوچک" },
                ) { Text("باز کردن حافظهٔ امن کوچک") }
            }

            SettingsSection.ACCESSIBILITY -> {
                SettingsSwitch(
                    title = "پیام وضعیت روشن و کامل",
                    description = "نتیجهٔ ذخیره، خطا و قدم بعدی با متن روشن اعلام می‌شود.",
                    checked = appSettings.verboseStatus,
                ) {
                    saveSettings(appSettings.copy(verboseStatus = it), "پیام وضعیت کامل ${if (it) "روشن" else "خاموش"}")
                }
                SettingsSwitch(
                    title = "کاهش حرکت",
                    description = "حرکت و انیمیشن غیرضروری کم می‌شود؛ ترتیب و نام کنترل‌ها ثابت می‌ماند.",
                    checked = appSettings.reduceMotion,
                ) {
                    saveSettings(appSettings.copy(reduceMotion = it), "کاهش حرکت ${if (it) "روشن" else "خاموش"}")
                }
                Text("صدای خواندن با صدای بلند")
                Text(
                    "پنج گزینه هستن: دل‌آرا زن و فرید مرد از Worker خودت، شهاب مرد " +
                        "و مهتاب زن اول از API رایگان Gemini با صداهای Charon و Kore و اگه نشد از آلفا، " +
                        "و TTS داخلی گوشی از موتور پیش‌فرض نصب‌شده روی همین گوشی. چهار صدای اول فارسی و انگلیسی داخل " +
                        "جمله رو با همون یک صدا می‌خونن. ساخت صدای تازهٔ اون چهارتا آنلاینه و ساخت شهاب " +
                        "و مهتاب کندتره؛ متن‌هایی که یک بار خونده شدن توی کش می‌مونن و بعداً " +
                        "آفلاین هم پخش می‌شن. TTS داخلی گوشی اینترنت، Secret یا کلید نمی‌خواد؛ " +
                        "اگه موتور پیش‌فرض گوشی دادهٔ فارسی نداشته باشه یا فارسی رو پشتیبانی نکنه، " +
                        "اپ همون‌جا فارسی و روشن می‌گه و متن رو با زبان دیگه‌ای نمی‌خونه."
                )
                ProtectorVoice.entries.forEach { voice ->
                    val selected = appSettings.ttsVoice == voice
                    OutlinedButton(
                        onClick = {
                            saveSettings(
                                appSettings.copy(ttsVoice = voice),
                                "${voice.selectionLabel} انتخاب شد؛",
                            )
                        },
                        modifier = Modifier.fillMaxWidth().semantics {
                            contentDescription = voice.selectionLabel +
                                if (selected) "، انتخاب شده" else ""
                        },
                    ) {
                        Text((if (selected) "انتخاب شده: " else "") + voice.selectionLabel)
                    }
                }
                GeminiApiKeyCard(onStatus = { status = it })
                AlphaApiKeyCard(onStatus = { status = it })
                Text("سرعت خواندن با صدای بلند: ${appSettings.ttsRatePercent} درصد")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(75, 100, 125, 150).forEach { percent ->
                        OutlinedButton(
                            onClick = {
                                saveSettings(appSettings.copy(ttsRatePercent = percent), "سرعت صدا $percent درصد")
                            },
                            modifier = Modifier.semantics { contentDescription = "سرعت خواندن $percent درصد" },
                        ) { Text("$percent٪") }
                    }
                }
                Text("زیر و بمی صدا: ${appSettings.ttsPitchPercent} درصد")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(75, 100, 125, 150).forEach { percent ->
                        OutlinedButton(
                            onClick = {
                                saveSettings(appSettings.copy(ttsPitchPercent = percent), "زیر و بمی صدا $percent درصد")
                            },
                            modifier = Modifier.semantics { contentDescription = "زیر و بمی صدا $percent درصد" },
                        ) { Text("$percent٪") }
                    }
                }
                Text("همهٔ دکمه‌ها و کادرهای اصلی برچسب فارسی دارند و وضعیت مهم با Live Region اعلام می‌شود.")
            }

            SettingsSection.LOG -> { LogSettingsSection(onStatus = { status = it }) }
            SettingsSection.ABOUT -> {
                val packageInfo = remember {
                    runCatching {
                        context.packageManager.getPackageInfo(context.packageName, 0)
                    }.getOrNull()
                }
                Text("Protector AI، دستیار اندروید فارسی و دسترس‌پذیر با حافظهٔ تحت کنترل کاربر.")
                Text("نسخهٔ فعلی: ${packageInfo?.versionName ?: "نامشخص"}؛ شمارهٔ نسخه: ${packageInfo?.compatLongVersionCode() ?: 0}")
                Text("مرز واقعی: نصب به‌روزرسانی بدون اجازهٔ اندروید و تأیید تو خودکار انجام نمی‌شود. اجرای کد دلخواه افزونه، شل کامل لینوکس و Gradle روی گوشی هنوز نیست.")
            }
        }

        Text(
            text = status,
            modifier = Modifier.semantics {
                liveRegion = LiveRegionMode.Assertive
                contentDescription = status
            },
        )
        Button(
            onClick = onBack,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "برگشت به گفت‌وگو" },
        ) { Text("برگشت به گفت‌وگو") }
    }
}

@Composable
private fun SettingsSwitch(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title)
            Text(description)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.semantics { contentDescription = title },
        )
    }
}

@Composable
private fun MemorySettingsSection(
    database: ProtectorDatabase,
    privateMode: Boolean,
    refresh: Int,
    onRefresh: () -> Unit,
    onStatus: (String) -> Unit,
    onOpenMemory: () -> Unit,
    onOpenVault: () -> Unit,
) {
    val context = LocalContext.current
    val active = remember(refresh) { database.memories(MemoryStatus.ACTIVE) }
    val proposals = remember(refresh) { database.memories(MemoryStatus.PROPOSAL) }
    val vaultCount = remember(refresh) { SecureVaultDatabase(context).entries().size }
    var pendingTarget by remember { mutableStateOf<MemoryImportTarget?>(null) }

    fun readUri(uri: Uri): String {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("فایل انتخاب‌شده خوانده نشد.")
        return input.use {
            val buffer = ByteArray(8192)
            val out = ByteArrayOutputStream()
            while (true) {
                val read = it.read(buffer)
                if (read < 0) break
                require(out.size() + read <= MemoryImportParser.MAX_BYTES) {
                    "فایل Import Memory بیش از دو مگابایت است."
                }
                out.write(buffer, 0, read)
            }
            out.toString(Charsets.UTF_8.name())
        }
    }

    val fileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val target = pendingTarget
        pendingTarget = null
        if (uri == null || target == null) {
            onStatus("Import Memory لغو شد؛ چیزی وارد نشد.")
            return@rememberLauncherForActivityResult
        }
        try {
            if (privateMode) throw IllegalArgumentException("در حالت خصوصی Import Memory انجام نمی‌شود.")
            val content = readUri(uri)
            when (target) {
                MemoryImportTarget.MAIN, MemoryImportTarget.CODE -> {
                    val entries = MemoryImportParser.parse(content, target)
                    val kind = if (target == MemoryImportTarget.CODE) MemoryKind.CODE else MemoryKind.FACT
                    val result = database.importMemories(
                        entries = entries,
                        kind = kind,
                        source = "Import Memory: ${target.persianName}",
                        privateMode = privateMode,
                    )
                    onStatus(
                        "Import ${target.persianName} تموم و راستی‌آزمایی شد: " +
                            "${result.importedActive} مورد فعال، ${result.importedProposals} مورد حساس واسه تأیید، " +
                            "${result.duplicates} مورد تکراری و ${result.rejectedSecrets} مورد دارای راز رد شد."
                    )
                }
                MemoryImportTarget.SECURE -> {
                    val vault = SecureVaultDatabase(context)
                    val before = vault.entries().size
                    val imported = vault.importEncryptedBackup(content, userApproved = true)
                    val after = vault.entries().size
                    check(after == before + imported) {
                        "Import حافظهٔ امن پس از نوشتن راستی‌آزمایی نشد."
                    }
                    onStatus("Import حافظهٔ امن کوچک تموم و راستی‌آزمایی شد: $imported مورد رمزنگاری‌شده وارد شد؛ مقدار راز نمایش داده نشد.")
                }
            }
            onRefresh()
        } catch (error: Exception) {
            onStatus(error.message ?: "Import Memory کامل نشد؛ موفقیت اعلام نمی‌شود.")
        }
    }

    Text("حافظهٔ اصلی یا بلندمدت: ${active.count { it.kind != MemoryKind.CODE }} مورد فعال")
    Text("حافظهٔ کد و قانون‌های کد: ${active.count { it.kind == MemoryKind.CODE }} مورد فعال")
    Text("حافظهٔ امن کوچک: $vaultCount مورد؛ مقدار رازها نمایش داده نمی‌شود.")
    Text("پیشنهادهای حساس واسه تأیید: ${proposals.size} مورد")
    Text("حافظهٔ کد و ترجیح‌های پایدار در هر درخواست مدل جلوتر می‌آیند. حافظهٔ اصلی وقتی مرتبط باشد می‌آید. مقدار راز حافظهٔ امن به مدل نمی‌رود و فقط ابزار داخلی با تأیید از آن استفاده می‌کند.")
    Text("قالب Import حافظهٔ اصلی و کد: متن یا Markdown با هر خط یک مورد، یا JSON دارای memories یا items یا rules. مورد حساس پیشنهاد می‌شود و مورد دارای راز رد می‌شود.")
    Button(
        onClick = {
            pendingTarget = MemoryImportTarget.MAIN
            fileLauncher.launch(arrayOf("text/plain", "text/markdown", "application/json"))
        },
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = "Import Memory به حافظهٔ اصلی یا بلندمدت"
        },
    ) { Text("Import به حافظهٔ اصلی یا بلندمدت") }
    Button(
        onClick = {
            pendingTarget = MemoryImportTarget.CODE
            fileLauncher.launch(arrayOf("text/plain", "text/markdown", "application/json"))
        },
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = "Import Memory به حافظهٔ کد و قانون‌های کد"
        },
    ) { Text("Import به حافظهٔ کد") }
    Text("Import حافظهٔ امن فقط پشتیبان رمزنگاری‌شدهٔ خود Protector AI را می‌گیرد؛ فایل متنی دارای رمز و توکن وارد نمی‌شود.")
    Button(
        onClick = {
            pendingTarget = MemoryImportTarget.SECURE
            fileLauncher.launch(arrayOf("application/json", "text/plain"))
        },
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = "Import پشتیبان رمزنگاری‌شده به حافظهٔ امن کوچک"
        },
    ) { Text("Import پشتیبان رمزنگاری‌شدهٔ حافظهٔ امن") }
    OutlinedButton(
        onClick = onOpenMemory,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "باز کردن مدیریت حافظه" },
    ) { Text("مدیریت حافظهٔ اصلی و کد") }
    OutlinedButton(
        onClick = onOpenVault,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "باز کردن حافظهٔ امن کوچک و کارت امن" },
    ) { Text("حافظهٔ امن کوچک و کارت امن") }
}

@Composable
private fun ConnectorsSettingsSection(
    database: ProtectorDatabase,
    privateMode: Boolean,
    refresh: Int,
    onRefresh: () -> Unit,
    onStatus: (String) -> Unit,
    executor: java.util.concurrent.ExecutorService,
) {
    val context = LocalContext.current
    var name by remember { mutableStateOf("") }
    var service by remember { mutableStateOf("") }
    var endpoint by remember { mutableStateOf("") }
    var authReference by remember { mutableStateOf("") }
    var permissions by remember { mutableStateOf("") }
    val connectors = remember(refresh) { database.connectors() }

    Text("کانکتور اتصال مستقیم به یک سرویس است و از افزونه، مهارت و MCP جداست.")
    Text("مقدار توکن اینجا نوشته نمی‌شود؛ فقط عنوان مرجعش در حافظهٔ امن کوچک را بنویس.")
    OutlinedTextField(
        value = name, onValueChange = { name = it },
        label = { Text("نام کانکتور") },
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "نام کانکتور" },
    )
    OutlinedTextField(
        value = service, onValueChange = { service = it },
        label = { Text("نام سرویس کانکتور") },
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "نام سرویس کانکتور" },
    )
    OutlinedTextField(
        value = endpoint, onValueChange = { endpoint = it },
        label = { Text("نشانی HTTPS کانکتور") },
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "نشانی HTTPS کانکتور" },
        singleLine = true,
    )
    OutlinedTextField(
        value = authReference, onValueChange = { authReference = it },
        label = { Text("عنوان مرجع راز در حافظهٔ امن کوچک، اختیاری") },
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = "عنوان مرجع راز کانکتور در حافظهٔ امن کوچک"
        },
    )
    OutlinedTextField(
        value = permissions, onValueChange = { permissions = it },
        label = { Text("اجازه‌های کانکتور، روشن و جدا") },
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "اجازه‌های کانکتور" },
        minLines = 2,
    )
    Button(
        onClick = {
            try {
                val saved = database.saveConnector(
                    name, service, endpoint, authReference, permissions, privateMode,
                )
                if (!privateMode) {
                    database.addMemory(
                        "کانکتور «${saved.name}» برای سرویس ${saved.service} ثبت شد ولی هنوز فعال نیست. اجازه‌ها: ${saved.permissions.ifBlank { "ثبت نشده" }}",
                        MemoryKind.CODE, "بخش کانکتورها", false,
                    )
                }
                name = ""; service = ""; endpoint = ""; authReference = ""; permissions = ""
                onStatus("کانکتور «${saved.name}» ذخیره و از SQLite دوباره خوانده و راستی‌آزمایی شد؛ هنوز فعال نیست.")
                onRefresh()
            } catch (error: Exception) {
                onStatus(error.message ?: "ذخیرهٔ کانکتور کامل نشد.")
            }
        },
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "ثبت کانکتور" },
    ) { Text("ثبت کانکتور") }

    Text("کانکتورهای ثبت‌شده", style = MaterialTheme.typography.titleMedium)
    if (connectors.isEmpty()) Text("هنوز کانکتوری ثبت نشده است.")
    connectors.forEach { connector ->
        Text("${connector.name}؛ سرویس: ${connector.service}؛ ${if (connector.enabled) "فعال" else "غیرفعال"}")
        Text("نشانی: ${connector.endpoint}")
        Text("مرجع راز: ${connector.authReference.ifBlank { "ندارد" }}؛ اجازه‌ها: ${connector.permissions.ifBlank { "ثبت نشده" }}")
        Text("آخرین تست: ${connector.lastTestResult}")
        var confirmEnable by remember(connector.id) { mutableStateOf(false) }
        var confirmTest by remember(connector.id) { mutableStateOf(false) }
        var confirmDelete by remember(connector.id) { mutableStateOf(false) }
        if (confirmEnable) {
            AlertDialog(
                onDismissRequest = { confirmEnable = false },
                title = { Text("فعال‌سازی کانکتور ${connector.name}") },
                text = { Text("این کانکتور جدا از افزونه و MCP فعال شود؟ اجازه‌ها: ${connector.permissions.ifBlank { "ثبت نشده" }}") },
                confirmButton = {
                    Button(onClick = {
                        val ok = !privateMode && database.setConnectorEnabled(connector.id, true)
                        if (ok) {
                            database.recordApproval("فعال‌سازی کانکتور", connector.name, "تأیید شد")
                            database.addMemory(
                                "کانکتور «${connector.name}» با تأیید کاربر فعال شد.",
                                MemoryKind.CODE, "بخش کانکتورها", false,
                            )
                            onStatus("کانکتور «${connector.name}» فعال و راستی‌آزمایی شد.")
                            onRefresh()
                        } else {
                            onStatus("فعال‌سازی کانکتور کامل نشد.")
                        }
                        confirmEnable = false
                    }) { Text("تأیید فعال‌سازی") }
                },
                dismissButton = {
                    OutlinedButton(onClick = { confirmEnable = false }) { Text("انجام نده") }
                },
            )
        }
        if (confirmTest) {
            AlertDialog(
                onDismissRequest = { confirmTest = false },
                title = { Text("تست کانکتور ${connector.name}") },
                text = {
                    Text(
                        if (connector.authReference.isBlank()) {
                            "یک درخواست GET به نشانی کانکتور فرستاده شود؟"
                        } else {
                            "راز مرجع «${connector.authReference}» فقط داخلی از حافظهٔ امن کوچک خوانده و به همین کانکتور فرستاده شود؟ مقدارش نمایش داده نمی‌شود."
                        }
                    )
                },
                confirmButton = {
                    Button(onClick = {
                        confirmTest = false
                        onStatus("تست کانکتور «${connector.name}» شروع شد.")
                        executor.execute {
                            val result = try {
                                ConnectorClient(context).test(connector, userApproved = true)
                            } catch (error: Exception) {
                                error.message ?: "تست کانکتور کامل نشد."
                            }
                            database.updateConnectorTestResult(connector.id, result)
                            (context as? Activity)?.runOnUiThread {
                                onStatus(result)
                                onRefresh()
                            }
                        }
                    }) { Text("تأیید تست") }
                },
                dismissButton = {
                    OutlinedButton(onClick = { confirmTest = false }) { Text("انجام نده") }
                },
            )
        }
        if (confirmDelete) {
            AlertDialog(
                onDismissRequest = { confirmDelete = false },
                title = { Text("حذف کانکتور ${connector.name}") },
                text = { Text("کانکتور حذف شود؟ راز حافظهٔ امن کوچک حذف نمی‌شود.") },
                confirmButton = {
                    Button(onClick = {
                        val ok = database.deleteConnector(connector.id)
                        onStatus(if (ok) "کانکتور «${connector.name}» حذف و راستی‌آزمایی شد." else "حذف کانکتور کامل نشد.")
                        confirmDelete = false
                        onRefresh()
                    }) { Text("تأیید حذف") }
                },
                dismissButton = {
                    OutlinedButton(onClick = { confirmDelete = false }) { Text("انجام نده") }
                },
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!connector.enabled) {
                Button(
                    onClick = { confirmEnable = true },
                    modifier = Modifier.semantics { contentDescription = "فعال کردن کانکتور ${connector.name}" },
                ) { Text("فعال کردن") }
            } else {
                OutlinedButton(
                    onClick = {
                        val ok = database.setConnectorEnabled(connector.id, false)
                        onStatus(if (ok) "کانکتور «${connector.name}» غیرفعال و راستی‌آزمایی شد." else "غیرفعال‌سازی کانکتور کامل نشد.")
                        onRefresh()
                    },
                    modifier = Modifier.semantics { contentDescription = "غیرفعال کردن کانکتور ${connector.name}" },
                ) { Text("غیرفعال کردن") }
            }
            OutlinedButton(
                onClick = { confirmTest = true },
                modifier = Modifier.semantics { contentDescription = "تست کانکتور ${connector.name}" },
            ) { Text("تست اتصال") }
            OutlinedButton(
                onClick = { confirmDelete = true },
                modifier = Modifier.semantics { contentDescription = "حذف کانکتور ${connector.name}" },
            ) { Text("حذف") }
        }
    }
}

@Composable
private fun UpdateSettingsSection(
    appSettings: AppSettingsState,
    updateInfo: UpdateInfo?,
    onSave: (AppSettingsState, String) -> Unit,
    onCheckUpdateNow: () -> Unit,
    onInstallUpdate: (UpdateInfo) -> Unit,
    onStatus: (String) -> Unit,
) {
    val context = LocalContext.current
    var manifestUrl by remember(appSettings.updateManifestUrl) { mutableStateOf(appSettings.updateManifestUrl) }
    val packageInfo = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
    }
    val dateFormat = remember { DateFormat.getDateTimeInstance() }

    Text("نسخهٔ فعلی: ${packageInfo?.versionName ?: "نامشخص"}؛ شمارهٔ نسخه: ${packageInfo?.compatLongVersionCode() ?: 0}")
    SettingsSwitch(
        title = "بررسی خودکار به‌روزرسانی",
        description = "هنگام اجرای اپ و در فاصلهٔ انتخاب‌شده، منبع امن بررسی می‌شود و اگر نسخهٔ تازه بود اپ درخواست به‌روزرسانی می‌دهد.",
        checked = appSettings.autoUpdateCheck,
    ) {
        onSave(
            appSettings.copy(autoUpdateCheck = it),
            "بررسی خودکار به‌روزرسانی ${if (it) "روشن" else "خاموش"}",
        )
    }
    Text("فاصلهٔ بررسی هنگام اجرای اپ: هر ${appSettings.updateCheckIntervalHours} ساعت")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(1, 6, 12, 24).forEach { hours ->
            OutlinedButton(
                onClick = {
                    onSave(
                        appSettings.copy(updateCheckIntervalHours = hours),
                        "فاصلهٔ بررسی به‌روزرسانی هر $hours ساعت",
                    )
                },
                modifier = Modifier.semantics {
                    contentDescription = "بررسی به‌روزرسانی هر $hours ساعت" +
                        if (appSettings.updateCheckIntervalHours == hours) " انتخاب شده" else ""
                },
            ) { Text("$hours ساعت") }
        }
    }
    OutlinedTextField(
        value = manifestUrl,
        onValueChange = { manifestUrl = it },
        label = { Text("نشانی HTTPS فایل مشخصات به‌روزرسانی") },
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = "نشانی HTTPS فایل مشخصات به‌روزرسانی"
        },
        singleLine = true,
    )
    Text("فایل مشخصات باید JSON دارای versionCode و versionName و apkUrl باشد؛ sha256 اختیاری است. نشانی باید HTTPS و بدون توکن باشد.")
    Button(
        onClick = {
            onSave(appSettings.copy(updateManifestUrl = manifestUrl), "منبع به‌روزرسانی")
        },
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "ذخیرهٔ منبع به‌روزرسانی" },
    ) { Text("ذخیرهٔ منبع به‌روزرسانی") }
    Button(
        onClick = onCheckUpdateNow,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "بررسی به‌روزرسانی همین حالا" },
    ) { Text("بررسی به‌روزرسانی همین حالا") }
    Text("آخرین بررسی: ${if (appSettings.lastUpdateCheckAt > 0) dateFormat.format(Date(appSettings.lastUpdateCheckAt)) else "انجام نشده"}")
    Text("نتیجهٔ آخرین بررسی: ${appSettings.lastUpdateResult}")
    if (updateInfo != null) {
        Text("نسخهٔ تازهٔ ${updateInfo.versionName} آماده است.")
        if (updateInfo.notes.isNotBlank()) Text(updateInfo.notes)
        if (updateInfo.sha256.isNotBlank()) Text("اپ خودش APK را دانلود می‌کند و کد بررسی، نسخه و امضا را پیش از نصب بررسی می‌کند.")
        Button(
            onClick = {
                onInstallUpdate(updateInfo)
            },
            modifier = Modifier.fillMaxWidth().semantics {
                contentDescription = "دانلود و نصب نسخهٔ تازهٔ ${updateInfo.versionName}"
            },
        ) { Text("دانلود و نصب نسخهٔ تازه") }
    }
    Text("اپ خودش دانلود و بررسی می‌کند؛ نصب نهایی فقط با تأیید تو در صفحهٔ نصب اندروید انجام می‌شود.")
}

@Composable
internal fun NavigationMenuScreen(
    updateInfo: UpdateInfo?,
    onBack: () -> Unit,
    onOpenChat: () -> Unit,
    onOpenSettingsSection: (SettingsSection) -> Unit,
    onOpenModel: () -> Unit,
    onOpenMemory: () -> Unit,
    onOpenExtensions: () -> Unit,
    onOpenVault: () -> Unit,
    onOpenAgent: (String) -> Unit,
    onOpenResearch: () -> Unit,
    onOpenQueue: () -> Unit,
    onCheckUpdate: () -> Unit,
) {
    val context = LocalContext.current
    val packageInfo = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
    }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("منوی ناوبری", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Protector AI؛ نسخهٔ ${packageInfo?.versionName ?: "نامشخص"}" +
                if (updateInfo != null) "؛ نسخهٔ تازهٔ ${updateInfo.versionName} آماده است." else "."
        )
        Button(
            onClick = onCheckUpdate,
            modifier = Modifier.fillMaxWidth().semantics {
                contentDescription = "به‌روزرسانی" +
                    if (updateInfo != null) "؛ نسخهٔ تازهٔ ${updateInfo.versionName} آماده است" else ""
            },
        ) {
            Text(
                if (updateInfo != null) "به‌روزرسانی؛ نسخهٔ تازهٔ ${updateInfo.versionName} آماده است"
                else "به‌روزرسانی"
            )
        }
        Button(
            onClick = onOpenChat,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "گفت‌وگو" },
        ) { Text("گفت‌وگو") }
        Button(
            onClick = { onOpenAgent("Chat") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "بخش Chat ایجنت" },
        ) { Text("Chat ایجنت") }
        Button(
            onClick = { onOpenAgent("Code") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "بخش Code ایجنت" },
        ) { Text("Code ایجنت") }
        Button(
            onClick = onOpenResearch,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "پژوهش وب" },
        ) { Text("پژوهش وب") }
        Button(
            onClick = onOpenQueue,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "صف کارها" },
        ) { Text("صف کارها") }

        Text("تنظیمات", style = MaterialTheme.typography.titleLarge)
        SettingsSection.entries.forEach { section ->
            OutlinedButton(
                onClick = { onOpenSettingsSection(section) },
                modifier = Modifier.fillMaxWidth().semantics {
                    contentDescription = "تنظیمات ${section.title}. ${section.description}"
                },
            ) { Text(section.title) }
        }

        Text("دسترسی سریع", style = MaterialTheme.typography.titleLarge)
        Button(
            onClick = onOpenModel,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "تنظیمات مدل" },
        ) { Text("تنظیمات مدل") }
        Button(
            onClick = onOpenMemory,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "مدیریت حافظهٔ اصلی و کد" },
        ) { Text("مدیریت حافظه") }
        Button(
            onClick = onOpenVault,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "حافظهٔ امن کوچک" },
        ) { Text("حافظهٔ امن کوچک") }
        Button(
            onClick = onOpenExtensions,
            modifier = Modifier.fillMaxWidth().semantics {
                contentDescription = "افزونه‌ها، مهارت‌ها و MCP"
            },
        ) { Text("افزونه‌ها، مهارت‌ها و MCP") }
        Button(
            onClick = { onOpenSettingsSection(SettingsSection.ABOUT) },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "دربارهٔ اپ" },
        ) { Text("دربارهٔ اپ") }
        OutlinedButton(
            onClick = onBack,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "بستن منوی ناوبری" },
        ) { Text("بستن منو") }
    }
}

@Composable
private fun LogSettingsSection(onStatus: (String) -> Unit) {
    val context = LocalContext.current
    val appLog = remember { AppLog(context) }
    var logText by remember { mutableStateOf(appLog.readAll()) }
    Text("لاگ کامل Protector AI بدون راز، توکن و کلید؛ رازها پیش از ثبت و نمایش حذف می‌شوند.")
    OutlinedTextField(value = logText, onValueChange = {}, readOnly = true, label = { Text("متن کامل لاگ") }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "متن کامل لاگ" })
    Button(onClick = { logText = appLog.readAll(); onStatus("لاگ تازه خوانده شد.") }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "بازخوانی لاگ" }) { Text("بازخوانی لاگ") }
    Button(onClick = {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Protector AI log", appLog.readAll()))
        onStatus("لاگ کامل کپی شد.")
    }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "کپی لاگ کامل" }) { Text("کپی لاگ کامل") }
    Button(onClick = {
        val intent = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_SUBJECT, "لاگ Protector AI"); putExtra(Intent.EXTRA_TEXT, appLog.readAll()) }
        context.startActivity(Intent.createChooser(intent, "اشتراک‌گذاری لاگ کامل"))
        onStatus("اشتراک‌گذاری لاگ کامل باز شد.")
    }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "اشتراک‌گذاری لاگ کامل" }) { Text("اشتراک‌گذاری لاگ کامل") }
    OutlinedButton(onClick = { appLog.clear(); logText = appLog.readAll(); onStatus("لاگ پاک شد.") }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "پاک کردن لاگ" }) { Text("پاک کردن لاگ") }
}



/** کارت امن کلید Gemini واسه شهاب و مهتاب؛ همان کلید مدل Gemini است و فقط در حافظهٔ امن کوچک می‌ماند. */
@Composable
internal fun GeminiApiKeyCard(onStatus: (String) -> Unit) {
    val context = LocalContext.current
    var key by remember { mutableStateOf("") }
    var saved by remember {
        mutableStateOf(SecureVaultDatabase(context).findByTitle(ModelSettings.GEMINI_KEY_TITLE) != null)
    }
    Text("کارت امن کلید Google AI Studio/Gemini واسه شهاب و مهتاب")
    Text(
        if (saved) {
            "کلید Gemini ذخیره شده و مقدارش نمایش داده نمی‌شه. شهاب با صدای Charon و مهتاب با صدای Kore از Gemini خوانده می‌شن؛ واسه عوض کردنش کلید تازه رو وارد کن."
        } else {
            "واسه شهاب و مهتاب، در Chrome گوشی aistudio.google.com/apikey رو با حساب FRP باز کن و کلید Protector AI رو کپی کن؛ بعد فقط اینجا بچسبان، نه توی چت. مستقیم در حافظهٔ امن کوچک ذخیره می‌شه."
        }
    )
    OutlinedTextField(
        value = key,
        onValueChange = { key = it },
        label = { Text("کلید Google AI Studio/Gemini، محرمانه") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = "کارت امن کلید Google AI Studio/Gemini واسه شهاب و مهتاب"
        },
    )
    Button(
        onClick = {
            val clean = key.trim()
            if (clean.isBlank()) {
                onStatus("اول کلید Gemini رو در کارت امن وارد کن.")
            } else {
                runCatching {
                    val vault = SecureVaultDatabase(context)
                    vault.findByTitle(ModelSettings.GEMINI_KEY_TITLE)?.let { vault.delete(it.id, userApproved = true) }
                    vault.add(ModelSettings.GEMINI_KEY_TITLE, "کلید API", clean, service = "Google AI Studio/Gemini")
                    check(vault.findByTitle(ModelSettings.GEMINI_KEY_TITLE) != null) { "ذخیرهٔ کلید راستی‌آزمایی نشد." }
                }.onSuccess {
                    key = ""
                    saved = true
                    onStatus("کلید Gemini در حافظهٔ امن کوچک ذخیره و راستی‌آزمایی شد؛ شهاب و مهتاب آماده‌ان.")
                }.onFailure { error ->
                    onStatus("ذخیرهٔ کلید Gemini کامل نشد: ${error.message}")
                }
            }
        },
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = "ذخیرهٔ کلید Gemini در حافظهٔ امن کوچک"
        },
    ) { Text("ذخیرهٔ کلید Gemini") }
}

internal const val ALPHA_API_KEY_TITLE = "کلید API آلفا واسه صدای آیسادا"

/** کارت امن کلید API آلفا؛ مقدار فقط در حافظهٔ امن کوچک می‌ماند و نمایش داده نمی‌شود. */
@Composable
internal fun AlphaApiKeyCard(onStatus: (String) -> Unit) {
    val context = LocalContext.current
    var key by remember { mutableStateOf("") }
    var saved by remember {
        mutableStateOf(SecureVaultDatabase(context).findByTitle(ALPHA_API_KEY_TITLE) != null)
    }
    Text("کارت امن کلید API آلفا واسه شهاب و مهتاب آیسادا")
    Text(
        if (saved) {
            "کلید API آلفا ذخیره شده و مقدارش نمایش داده نمی‌شه. واسه عوض کردنش کلید تازه رو وارد کن."
        } else {
            "واسه شهاب و مهتاب، در api.appalpha.ir با حساب گوگل ثبت‌نام کن؛ کلید API " +
                "همان لحظه ساخته می‌شه و اعتبار هدیه داره. کلید رو فقط اینجا وارد کن؛ " +
                "مستقیم در حافظهٔ امن کوچک ذخیره می‌شه."
        }
    )
    OutlinedTextField(
        value = key,
        onValueChange = { key = it },
        label = { Text("کلید API آلفا، محرمانه") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = "کارت امن کلید API آلفا واسه صدای آیسادا"
        },
    )
    Button(
        onClick = {
            val clean = key.trim()
            if (clean.isBlank()) {
                onStatus("اول کلید API آلفا رو در کارت امن وارد کن.")
            } else {
                runCatching {
                    val vault = SecureVaultDatabase(context)
                    vault.findByTitle(ALPHA_API_KEY_TITLE)?.let { vault.delete(it.id, userApproved = true) }
                    vault.add(ALPHA_API_KEY_TITLE, "کلید API", clean, service = "آلفا و آیسادا")
                    check(vault.findByTitle(ALPHA_API_KEY_TITLE) != null) { "ذخیرهٔ کلید راستی‌آزمایی نشد." }
                }.onSuccess {
                    key = ""
                    saved = true
                    onStatus("کلید API آلفا در حافظهٔ امن کوچک ذخیره و راستی‌آزمایی شد؛ شهاب و مهتاب آماده‌ان.")
                }.onFailure { error ->
                    onStatus("ذخیرهٔ کلید API آلفا کامل نشد: ${error.message}")
                }
            }
        },
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = "ذخیرهٔ کلید API آلفا در حافظهٔ امن کوچک"
        },
    ) { Text("ذخیرهٔ کلید API آلفا") }
}

/**
 * اتصال سه‌لایهٔ GitHub با ترتیب اجباری: افزونه، کانکتور، اتصال عمیق با توکن.
 * هر لایه کلید فعال‌سازی و تست واقعی جدا دارد؛ قطع یکی بقیه را خراب نمی‌کند.
 */
@Composable
internal fun GitHubLayersSection(
    appSettings: AppSettingsState,
    onSave: (AppSettingsState, String) -> Unit,
    onStatus: (String) -> Unit,
    executor: java.util.concurrent.ExecutorService,
) {
    val context = LocalContext.current
    var token by remember { mutableStateOf("") }
    var tokenSaved by remember {
        mutableStateOf(SecureVaultDatabase(context).findByTitle(GITHUB_DEEP_TOKEN_TITLE) != null)
    }
    var repo by remember(appSettings.githubRepo) { mutableStateOf(appSettings.githubRepo) }

    fun save(next: AppSettingsState, message: String) {
        runCatching { GitHubLayerOrder.validate(next) }
            .onSuccess { onSave(next, message) }
            .onFailure { onStatus(it.message ?: "ترتیب اتصال GitHub درست نیست.") }
    }

    fun runTest(label: String, block: (GitHubLayersClient) -> GitHubLayerResult) {
        onStatus("تست $label شروع شد.")
        executor.execute {
            val result = runCatching { block(GitHubLayersClient(context)) }
            (context as? Activity)?.runOnUiThread {
                result.onSuccess { onStatus(it.message) }
                    .onFailure { onStatus("تست $label کامل نشد: ${it.message ?: "خطای نامشخص"}") }
            }
        }
    }

    Text("اتصال سه‌لایهٔ GitHub", style = MaterialTheme.typography.titleLarge)
    Text(
        "ترتیب اتصال اینه: اول افزونه با دسترسی سطحی خواندنی، بعد کانکتور با هویت حساب، " +
            "بعد اتصال عمیق با توکن خودت واسه نوشتن و Workflow. قطع شدن یکی بقیه رو خراب نمی‌کنه. " +
            "اگه GitHub اجازهٔ Workflow نداد، فایل Workflow از مرورگر گذاشته می‌شه."
    )
    OutlinedTextField(
        value = repo,
        onValueChange = { repo = it },
        label = { Text("ریپوی GitHub، صاحب و ریپو") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "ریپوی GitHub" },
    )
    Button(
        onClick = { save(appSettings.copy(githubRepo = repo.trim()), "ریپوی GitHub") },
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "ذخیرهٔ ریپوی GitHub" },
    ) { Text("ذخیرهٔ ریپوی GitHub") }

    SettingsSwitch(
        title = "لایهٔ یک، افزونهٔ GitHub",
        description = "دسترسی سطحی خواندنی به ریپوی عمومی، بدون توکن.",
        checked = appSettings.githubPluginEnabled,
    ) { save(appSettings.copy(githubPluginEnabled = it), "افزونهٔ GitHub ${if (it) "فعال" else "غیرفعال"}") }
    Button(
        onClick = { runTest("افزونهٔ GitHub") { it.testPlugin(appSettings.githubRepo) } },
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "تست واقعی افزونهٔ GitHub" },
    ) { Text("تست واقعی افزونهٔ GitHub") }

    SettingsSwitch(
        title = "لایهٔ دو، کانکتور GitHub",
        description = "هویت حساب با توکن حافظهٔ امن کوچک؛ اول افزونه باید فعال باشد.",
        checked = appSettings.githubConnectorEnabled,
    ) { save(appSettings.copy(githubConnectorEnabled = it), "کانکتور GitHub ${if (it) "فعال" else "غیرفعال"}") }
    Button(
        onClick = { runTest("کانکتور GitHub") { it.testConnector(userApproved = true) } },
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "تست واقعی کانکتور GitHub" },
    ) { Text("تست واقعی کانکتور GitHub") }

    Text("کارت امن توکن عمیق GitHub")
    Text(
        if (tokenSaved) {
            "توکن عمیق GitHub ذخیره شده و مقدارش نمایش داده نمی‌شه. واسه عوض کردنش توکن تازه رو وارد کن."
        } else {
            "توکن رو فقط اینجا وارد کن؛ مستقیم در حافظهٔ امن کوچک ذخیره می‌شه و در چت، مدل، گزارش یا گیت نمی‌آید. " +
                "واسه اتصال عمیق، توکن باید به همین ریپو دسترسی خواندن و نوشتن و Workflow داشته باشد."
        }
    )
    OutlinedTextField(
        value = token,
        onValueChange = { token = it },
        label = { Text("توکن عمیق GitHub، محرمانه") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = "کارت امن توکن عمیق GitHub"
        },
    )
    Button(
        onClick = {
            val clean = token.trim()
            if (clean.isBlank()) {
                onStatus("اول توکن عمیق GitHub رو در کارت امن وارد کن.")
            } else {
                runCatching {
                    val vault = SecureVaultDatabase(context)
                    vault.findByTitle(GITHUB_DEEP_TOKEN_TITLE)?.let { vault.delete(it.id, userApproved = true) }
                    vault.add(GITHUB_DEEP_TOKEN_TITLE, "توکن", clean, service = "GitHub")
                    check(vault.findByTitle(GITHUB_DEEP_TOKEN_TITLE) != null) { "ذخیرهٔ توکن راستی‌آزمایی نشد." }
                }.onSuccess {
                    token = ""
                    tokenSaved = true
                    onStatus("توکن عمیق GitHub در حافظهٔ امن کوچک ذخیره و راستی‌آزمایی شد.")
                }.onFailure { error ->
                    onStatus("ذخیرهٔ توکن عمیق GitHub کامل نشد: ${error.message}")
                }
            }
        },
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = "ذخیرهٔ توکن عمیق GitHub در حافظهٔ امن کوچک"
        },
    ) { Text("ذخیرهٔ توکن عمیق GitHub") }

    SettingsSwitch(
        title = "لایهٔ سه، اتصال عمیق GitHub با توکن",
        description = "دسترسی نوشتن و Workflow با اجازهٔ خودت؛ بعد از افزونه و کانکتور فعال می‌شود.",
        checked = appSettings.githubDeepEnabled,
    ) { save(appSettings.copy(githubDeepEnabled = it), "اتصال عمیق GitHub ${if (it) "فعال" else "غیرفعال"}") }
    Button(
        onClick = {
            runTest("اتصال عمیق GitHub") { it.testDeep(appSettings.githubRepo, userApproved = true) }
        },
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "تست واقعی اتصال عمیق GitHub" },
    ) { Text("تست واقعی اتصال عمیق GitHub") }
}
