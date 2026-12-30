package com.amiralizaheri.protectorai

import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.WindowManager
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
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

@Composable
internal fun SecureWindowEffect() {
    val context = LocalContext.current
    androidx.compose.runtime.DisposableEffect(context) {
        val window = (context as? android.app.Activity)?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

@Composable
internal fun ScreenColumn(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) { content() }
}

@Composable
internal fun StatusText(text: String) {
    Text(
        text = text,
        modifier = Modifier.semantics {
            liveRegion = LiveRegionMode.Polite
            contentDescription = text
        },
    )
}

@Composable
internal fun AgentScreen(
    database: ProtectorDatabase,
    privateMode: Boolean,
    initialMode: String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var mode by remember { mutableStateOf(initialMode) }
    var goal by remember { mutableStateOf("") }
    var status by remember {
        mutableStateOf("بخش Code واسه پروژه و فایل و تست داخلیه؛ بخش Chat واسه گفت‌وگو و پژوهش. همهٔ نتیجه‌ها به حافظه وصلن، مگر حالت خصوصی روشن باشد.")
    }
    var result by remember { mutableStateOf<AgentResult?>(null) }
    var pendingGoal by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableStateOf(0) }
    val executor = remember { Executors.newSingleThreadExecutor() }

    fun execute(text: String, approved: Boolean) {
        status = "ایجنت در حال اجراست."
        executor.execute {
            val researchEndpoint = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE)
                .getString("research_endpoint", "https://html.duckduckgo.com/html/?q=").orEmpty()
            val agentResult = AgentEngine(context, database, researchEndpoint)
                .run(mode, text, privateMode, approved)
            (context as? android.app.Activity)?.runOnUiThread {
                result = agentResult
                status = agentResult.needsApproval ?: "اجرای ایجنت تموم شد."
                if (agentResult.needsApproval != null) pendingGoal = text
                refresh++
            }
        }
    }

    if (pendingGoal != null && result?.needsApproval != null) {
        AlertDialog(
            onDismissRequest = { pendingGoal = null },
            title = { Text("تأیید کار حساس") },
            text = { Text(result?.needsApproval.orEmpty()) },
            confirmButton = {
                Button(onClick = {
                    val text = pendingGoal.orEmpty()
                    pendingGoal = null
                    execute(text, approved = true)
                }) { Text("تأیید می‌کنم") }
            },
            dismissButton = {
                OutlinedButton(onClick = { pendingGoal = null }) { Text("انجام نده") }
            },
        )
    }

    ScreenColumn {
        Text("ایجنت Protector AI", style = MaterialTheme.typography.headlineMedium)
        StatusText(status)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { mode = "Chat"; status = "بخش Chat انتخاب شد." },
                modifier = Modifier.semantics { contentDescription = "بخش Chat" },
            ) { Text("Chat") }
            Button(
                onClick = { mode = "Code"; status = "بخش Code انتخاب شد." },
                modifier = Modifier.semantics { contentDescription = "بخش Code" },
            ) { Text("Code") }
        }
        Text("بخش فعلی: $mode")
        OutlinedTextField(
            value = goal,
            onValueChange = { goal = it },
            label = { Text("هدف یا فرمان ایجنت") },
            placeholder = { Text("مثلاً فهرست فایل‌ها یا پژوهش: موضوع") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "هدف یا فرمان ایجنت" },
            minLines = 3,
        )
        Text("فرمان‌های واقعی: فهرست فایل‌ها؛ بخوان: نام فایل؛ بنویس: نام فایل و متن در خط بعد؛ جست‌وجوی کد: عبارت؛ فرمان: ls یا git status؛ پژوهش: موضوع؛ مرورگر: نشانی؛ زیرایجنت: کار.")
        Text("مرز واقعی: شل کامل لینوکس، Gradle روی گوشی، کنترل کلیکی مرورگر و اجرای کد دلخواه افزونه نیست؛ workspace امن، کارت ابزار، پژوهش خواندنی، صف، diff و undo واقعی‌اند.")
        Button(
            onClick = { if (goal.isBlank()) status = "اول هدف را بنویس." else execute(goal, approved = false) },
            modifier = Modifier.semantics { contentDescription = "اجرای ایجنت" },
        ) { Text("اجرای ایجنت") }
        OutlinedButton(
            onClick = {
                if (goal.isBlank()) status = "اول هدف را بنویس."
                else if (privateMode) status = "حالت خصوصی روشنه؛ تحویل به Code و صف ماندگار انجام نشد."
                else try {
                    val item = database.enqueue("تحویل از Chat به Code: ${goal.take(80)}", goal, privateMode = false)
                    AgentWorkScheduler.enqueue(context)
                    status = "کار به Code تحویل و در صف ماندگار گذاشته شد؛ وضعیت: ${item.status}."
                    refresh++
                } catch (error: Exception) {
                    status = error.message ?: "تحویل به Code کامل نشد."
                }
            },
            modifier = Modifier.semantics { contentDescription = "تحویل کار به Code و گذاشتن در صف" },
        ) { Text("تحویل به Code و صف") }

        result?.let { agentResult ->
            Text("نتیجه", style = MaterialTheme.typography.titleMedium)
            Text(agentResult.answer)
            Text("کارت‌های ابزار", style = MaterialTheme.typography.titleMedium)
            agentResult.cards.forEach { card ->
                Text("${card.tool}؛ ${card.title}؛ وضعیت: ${card.status}")
                Text(card.detail)
            }
        }

        Text("تغییرها و برگشت", style = MaterialTheme.typography.titleMedium)
        val changes = remember(refresh) { database.changes() }
        if (changes.isEmpty()) Text("تغییر ثبت‌شده‌ای نیست.")
        changes.take(10).forEach { change ->
            Text("${change.path}؛ ${change.status}")
            Text(change.diff)
            if (change.status == "قابل برگشت") {
                var confirmUndo by remember(change.id) { mutableStateOf(false) }
                if (confirmUndo) {
                    AlertDialog(
                        onDismissRequest = { confirmUndo = false },
                        title = { Text("برگرداندن تغییر") },
                        text = { Text("تغییر ${change.path} برگردانده شود؟") },
                        confirmButton = {
                            Button(onClick = {
                                status = AgentEngine(context, database).workspace.undo(change, approved = true)
                                confirmUndo = false
                                refresh++
                            }) { Text("تأیید برگشت") }
                        },
                        dismissButton = {
                            OutlinedButton(onClick = { confirmUndo = false }) { Text("انجام نده") }
                        },
                    )
                }
                OutlinedButton(
                    onClick = { confirmUndo = true },
                    modifier = Modifier.semantics { contentDescription = "برگرداندن تغییر ${change.path}" },
                ) { Text("برگرداندن تغییر") }
            }
        }
        Button(onClick = onBack, modifier = Modifier.semantics { contentDescription = "برگشت به گفت‌وگو" }) {
            Text("برگشت به گفت‌وگو")
        }
    }
}

@Composable
internal fun ResearchScreen(database: ProtectorDatabase, privateMode: Boolean, onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE) }
    var query by remember { mutableStateOf("") }
    var endpoint by remember {
        mutableStateOf(prefs.getString("research_endpoint", "https://html.duckduckgo.com/html/?q=").orEmpty())
    }
    var deep by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("پژوهش بدون کلید با DuckDuckGo انجام می‌شود و منبع‌ها در حافظه ثبت می‌شوند.") }
    var answer by remember { mutableStateOf("") }
    val executor = remember { Executors.newSingleThreadExecutor() }

    ScreenColumn {
        Text("پژوهش وب عمیق", style = MaterialTheme.typography.headlineMedium)
        StatusText(status)
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("موضوع یا ادعای پژوهش") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "موضوع یا ادعای پژوهش" },
            minLines = 2,
        )
        OutlinedTextField(
            value = endpoint,
            onValueChange = { endpoint = it },
            label = { Text("نشانی سرویس پژوهش، قابل تنظیم") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "نشانی سرویس پژوهش" },
            singleLine = true,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("خواندن عمیق صفحه‌ها")
            Switch(
                checked = deep,
                onCheckedChange = { deep = it },
                modifier = Modifier.semantics { contentDescription = "خواندن عمیق صفحه‌ها" },
            )
        }
        Button(
            onClick = {
                try { SafeUrl.validateHttps(endpoint.trim(), allowQuery = true, resolveDns = false) } catch (error: Exception) { status = error.message ?: "نشانی پژوهش معتبر نیست."; return@Button }
                if (!privateMode) prefs.edit().putString("research_endpoint", endpoint.trim()).apply()
                status = "پژوهش در حال اجراست."
                executor.execute {
                    val result = AgentEngine(context, database, endpoint.trim())
                        .run("Chat", "پژوهش: " + query + if (deep) " عمیق" else "", privateMode)
                    (context as? android.app.Activity)?.runOnUiThread {
                        answer = result.answer
                        status = "پژوهش تموم شد و منبع‌ها در حافظه ثبت شدن، مگر حالت خصوصی روشن باشد."
                    }
                }
            },
            modifier = Modifier.semantics { contentDescription = "شروع پژوهش" },
        ) { Text("شروع پژوهش") }
        if (answer.isNotBlank()) Text(answer)
        Button(onClick = onBack, modifier = Modifier.semantics { contentDescription = "برگشت به گفت‌وگو" }) {
            Text("برگشت به گفت‌وگو")
        }
    }
}

@Composable
internal fun ExtensionsScreen(database: ProtectorDatabase, privateMode: Boolean, onBack: () -> Unit) {
    val context = LocalContext.current
    var type by remember { mutableStateOf("مهارت") }
    var name by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var endpoint by remember { mutableStateOf("") }
    var manifest by remember { mutableStateOf("{}") }
    var status by remember {
        mutableStateOf("مهارت و افزونه و MCP ثبت و اعتبارسنجی می‌شوند؛ کد نامطمئن خودکار اجرا نمی‌شود و راز فقط با مرجع حافظهٔ امن کوچک می‌آید.")
    }
    var refresh by remember { mutableStateOf(0) }
    var mcpResult by remember { mutableStateOf("") }
    val executor = remember { Executors.newSingleThreadExecutor() }

    ScreenColumn {
        Text("افزونه‌ها، مهارت‌ها و MCP", style = MaterialTheme.typography.headlineMedium)
        StatusText(status)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("مهارت", "افزونه", "MCP").forEach { item ->
                OutlinedButton(
                    onClick = { type = item; status = "نوع $item انتخاب شد." },
                    modifier = Modifier.semantics { contentDescription = "انتخاب نوع $item" },
                ) { Text(item) }
            }
        }
        Text("نوع فعلی: $type")
        OutlinedTextField(
            value = name, onValueChange = { name = it },
            label = { Text("نام مهارت یا افزونه یا MCP") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "نام مهارت یا افزونه یا MCP" },
        )
        OutlinedTextField(
            value = description, onValueChange = { description = it },
            label = { Text("توضیح و دستور مهارت") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "توضیح و دستور مهارت" },
            minLines = 2,
        )
        OutlinedTextField(
            value = endpoint, onValueChange = { endpoint = it },
            label = { Text("نشانی MCP، اگر لازم است") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "نشانی MCP" },
            singleLine = true,
        )
        OutlinedTextField(
            value = manifest, onValueChange = { manifest = it },
            label = { Text("مانیفست JSON بدون راز") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "مانیفست JSON بدون راز" },
            minLines = 3,
        )
        Button(
            onClick = {
                try {
                    val validation = ExtensionValidator.validate(type, name, endpoint, manifest)
                    val saved = database.saveExtension(type, name.trim(), description.trim(), endpoint.trim(), manifest.trim(), privateMode)
                    if (!privateMode) {
                        database.addMemory(
                            "$type «${saved.name}» ثبت شد ولی هنوز فعال نیست. توضیح: ${saved.description}",
                            MemoryKind.CODE, "بخش افزونه‌ها و MCP", false,
                        )
                    }
                    status = validation
                    refresh++
                } catch (error: Exception) {
                    status = error.message ?: "ثبت کامل نشد."
                }
            },
            modifier = Modifier.semantics { contentDescription = "ثبت و اعتبارسنجی افزونه" },
        ) { Text("ثبت و اعتبارسنجی") }

        Text("ثبت‌شده‌ها", style = MaterialTheme.typography.titleMedium)
        val extensions = remember(refresh) { database.extensions() }
        if (extensions.isEmpty()) Text("هنوز مهارت یا افزونه یا MCP ثبت نشده.")
        extensions.forEach { extension ->
            Text("${extension.type}: ${extension.name}؛ ${if (extension.enabled) "فعال" else "غیرفعال"}")
            if (extension.description.isNotBlank()) Text(extension.description)
            if (extension.endpoint.isNotBlank()) Text("نشانی: ${extension.endpoint}")
            var confirmEnable by remember(extension.id) { mutableStateOf(false) }
            if (confirmEnable) {
                AlertDialog(
                    onDismissRequest = { confirmEnable = false },
                    title = { Text("فعال‌سازی ${extension.name}") },
                    text = { Text("فعال شود؟ کد دلخواه افزونه خودکار اجرا نمی‌شود؛ MCP فقط با فراخوانی تأییدشده کار می‌کند.") },
                    confirmButton = {
                        Button(onClick = {
                            if (privateMode) { status = "حالت خصوصی روشنه؛ فعال‌سازی ذخیره نشد."; confirmEnable = false; return@Button }
                            database.setExtensionEnabled(extension.id, true)
                            database.recordApproval("فعال‌سازی افزونه", extension.name, "تأیید شد")
                            if (!privateMode) database.addMemory(
                                "${extension.type} «${extension.name}» با تأیید کاربر فعال شد.",
                                MemoryKind.CODE, "بخش افزونه‌ها و MCP", false,
                            )
                            confirmEnable = false
                            refresh++
                            status = "${extension.name} فعال شد."
                        }) { Text("تأیید فعال‌سازی") }
                    },
                    dismissButton = {
                        OutlinedButton(onClick = { confirmEnable = false }) { Text("انجام نده") }
                    },
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!extension.enabled) {
                    Button(
                        onClick = { confirmEnable = true },
                        modifier = Modifier.semantics { contentDescription = "فعال کردن ${extension.name}" },
                    ) { Text("فعال کردن") }
                } else {
                    OutlinedButton(
                        onClick = {
                            database.setExtensionEnabled(extension.id, false)
                            refresh++
                            status = "${extension.name} غیرفعال شد."
                        },
                        modifier = Modifier.semantics { contentDescription = "غیرفعال کردن ${extension.name}" },
                    ) { Text("غیرفعال کردن") }
                }
                OutlinedButton(
                    onClick = {
                        database.deleteExtension(extension.id)
                        refresh++
                        status = "${extension.name} حذف شد."
                    },
                    modifier = Modifier.semantics { contentDescription = "حذف ${extension.name}" },
                ) { Text("حذف") }
            }
            if (extension.type == "MCP" && extension.enabled) {
                OutlinedButton(
                    onClick = {
                        status = "در حال گرفتن فهرست ابزارهای MCP."
                        executor.execute {
                            val text = try {
                                McpHttpClient().initialize(extension.endpoint) + "\n" +
                                    McpHttpClient().listTools(extension.endpoint)
                            } catch (error: Exception) {
                                error.message ?: "اتصال MCP کامل نشد."
                            }
                            (context as? android.app.Activity)?.runOnUiThread {
                                mcpResult = text
                                status = "بررسی MCP تموم شد."
                            }
                        }
                    },
                    modifier = Modifier.semantics { contentDescription = "بررسی ابزارهای MCP ${extension.name}" },
                ) { Text("بررسی ابزارهای MCP") }
            }
        }
        if (mcpResult.isNotBlank()) Text(mcpResult)
        Button(onClick = onBack, modifier = Modifier.semantics { contentDescription = "برگشت به گفت‌وگو" }) {
            Text("برگشت به گفت‌وگو")
        }
    }
}

@Composable
internal fun QueueScreen(database: ProtectorDatabase, privateMode: Boolean = false, onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE) }
    var title by remember { mutableStateOf("") }
    var payload by remember { mutableStateOf("") }
    var autoContinue by remember { mutableStateOf(prefs.getBoolean("auto_continue", false)) }
    var status by remember { mutableStateOf("صف در SQLite می‌ماند و با JobScheduler یا سرویس پیش‌زمینه ادامه پیدا می‌کند.") }
    var refresh by remember { mutableStateOf(0) }

    ScreenColumn {
        Text("صف کارها و اجرای طولانی", style = MaterialTheme.typography.headlineMedium)
        StatusText(status)
        OutlinedTextField(
            value = title, onValueChange = { title = it },
            label = { Text("عنوان کار") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "عنوان کار" },
        )
        OutlinedTextField(
            value = payload, onValueChange = { payload = it },
            label = { Text("هدف یا فرمان کار") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "هدف یا فرمان کار" },
            minLines = 2,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("ادامهٔ خودکار صف")
            Switch(
                checked = autoContinue,
                onCheckedChange = {
                    autoContinue = it
                    prefs.edit().putBoolean("auto_continue", it).apply()
                    status = if (it) "ادامهٔ خودکار روشن شد." else "ادامهٔ خودکار خاموش شد."
                },
                modifier = Modifier.semantics { contentDescription = "ادامهٔ خودکار صف" },
            )
        }
        Button(
            onClick = {
                try {
                    val item = database.enqueue(title.ifBlank { payload.take(80) }, payload, privateMode)
                    AgentWorkScheduler.enqueue(context)
                    status = "کار در صف ماندگار گذاشته شد؛ وضعیت: ${item.status}."
                    refresh++
                } catch (error: Exception) {
                    status = error.message ?: "گذاشتن کار در صف کامل نشد."
                }
            },
            modifier = Modifier.semantics { contentDescription = "گذاشتن کار در صف" },
        ) { Text("گذاشتن در صف") }
        OutlinedButton(
            onClick = {
                val intent = Intent(context, AgentForegroundService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                status = "سرویس پیش‌زمینه واسه اجرای صف شروع شد."
            },
            modifier = Modifier.semantics { contentDescription = "شروع اجرای پیش‌زمینهٔ صف" },
        ) { Text("شروع اجرای پیش‌زمینه") }
        OutlinedButton(
            onClick = { refresh++; status = "وضعیت صف تازه شد." },
            modifier = Modifier.semantics { contentDescription = "تازه کردن وضعیت صف" },
        ) { Text("تازه کردن وضعیت") }

        Text("کارها", style = MaterialTheme.typography.titleMedium)
        val queue = remember(refresh) { database.queue() }
        if (queue.isEmpty()) Text("صف خالیه.")
        queue.forEach { item ->
            Text("${item.title}؛ وضعیت: ${item.status}؛ تلاش: ${item.attempts}")
            Text(item.payload)
        }
        Text("اجراهای قبلی", style = MaterialTheme.typography.titleMedium)
        database.runs().take(10).forEach { run ->
            Text("${run.mode}؛ ${run.goal}؛ وضعیت: ${run.status}")
            if (run.summary.isNotBlank()) Text(run.summary.take(500))
        }
        Button(onClick = onBack, modifier = Modifier.semantics { contentDescription = "برگشت به گفت‌وگو" }) {
            Text("برگشت به گفت‌وگو")
        }
    }
}

@Composable
internal fun SecureEntryCard(
    suggestedType: String,
    suggestedService: String,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val context = LocalContext.current
    val vault = remember { SecureVaultDatabase(context) }
    var service by remember { mutableStateOf(suggestedService) }
    var title by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var type by remember { mutableStateOf(suggestedType) }
    var secret by remember { mutableStateOf("") }
    var showSecret by remember { mutableStateOf(false) }
    SecureWindowEffect()
    var localStatus by remember { mutableStateOf("مقدار مستقیم وارد حافظهٔ امن کوچک می‌شود و در چت یا حافظهٔ معمولی نمی‌آید.") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("کارت ورود امن") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StatusText(localStatus)
                OutlinedTextField(
                    value = service, onValueChange = { service = it },
                    label = { Text("سرویس") },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "سرویس کارت ورود امن" },
                )
                OutlinedTextField(
                    value = title, onValueChange = { title = it },
                    label = { Text("عنوان") },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "عنوان کارت ورود امن" },
                )
                OutlinedTextField(
                    value = username, onValueChange = { username = it },
                    label = { Text("نام کاربری") },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "نام کاربری کارت ورود امن" },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("رمز عبور", "Secret Key", "توکن", "کلید API").forEach { item ->
                        OutlinedButton(
                            onClick = { type = item },
                            modifier = Modifier.semantics { contentDescription = "نوع راز $item" },
                        ) { Text(item) }
                    }
                }
                Text("نوع فعلی: $type")
                OutlinedTextField(
                    value = secret, onValueChange = { secret = it },
                    label = { Text("رمز یا توکن، محرمانه") },
                    visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "رمز یا توکن، محرمانه" },
                    singleLine = true,
                )
                OutlinedButton(
                    onClick = { showSecret = !showSecret },
                    modifier = Modifier.semantics {
                        contentDescription = if (showSecret) "پنهان کردن رمز" else "نمایش کنترل‌شدهٔ رمز"
                    },
                ) { Text(if (showSecret) "پنهان کردن رمز" else "نمایش رمز") }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    try {
                        val finalTitle = title.ifBlank {
                            listOf(service, type).filter { it.isNotBlank() }.joinToString(" - ").ifBlank { type }
                        }
                        val saved = vault.add(finalTitle, type, secret, service, username)
                        secret = ""
                        onSaved("«${saved.title}» در حافظهٔ امن کوچک ذخیره شد؛ مقدارش در چت یا حافظهٔ معمولی نیامد.")
                    } catch (error: Exception) {
                        localStatus = error.message ?: "ذخیرهٔ امن کامل نشد."
                    }
                },
                modifier = Modifier.semantics { contentDescription = "ذخیرهٔ امن" },
            ) { Text("ذخیرهٔ امن") }
        },
        dismissButton = {
            OutlinedButton(
                onClick = { secret = ""; onDismiss() },
                modifier = Modifier.semantics { contentDescription = "لغو کارت ورود امن" },
            ) { Text("لغو") }
        },
    )
}

@Composable
internal fun SecureVaultScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val vault = remember { SecureVaultDatabase(context) }
    var service by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var type by remember { mutableStateOf("توکن") }
    var secret by remember { mutableStateOf("") }
    var showSecret by remember { mutableStateOf(false) }
    var backupText by remember { mutableStateOf("") }
    var status by remember {
        mutableStateOf("حافظهٔ امن کوچک جدا از حافظهٔ معمولیه؛ مقدار راز نمایش داده نمی‌شود، به مدل نمی‌رود و فقط رمزنگاری‌شده با Android Keystore روی گوشی می‌ماند.")
    }
    SecureWindowEffect()
    var refresh by remember { mutableStateOf(0) }
    val dateFormat = remember { DateFormat.getDateTimeInstance() }

    ScreenColumn {
        Text("حافظهٔ امن کوچک", style = MaterialTheme.typography.headlineMedium)
        StatusText(status)
        Text("اینجا جای توکن و رمز عبوره، مثل کارت امن؛ ولی حافظهٔ معمولی نیست و مقدار راز در فهرست دیده نمی‌شود.")
        OutlinedTextField(
            value = service, onValueChange = { service = it },
            label = { Text("سرویس") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "سرویس راز" },
        )
        OutlinedTextField(
            value = title, onValueChange = { title = it },
            label = { Text("عنوان راز") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "عنوان راز" },
        )
        OutlinedTextField(
            value = username, onValueChange = { username = it },
            label = { Text("نام کاربری") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "نام کاربری راز" },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("توکن", "رمز عبور", "Secret Key", "کلید API", "دیگر").forEach { item ->
                OutlinedButton(
                    onClick = { type = item; status = "نوع $item انتخاب شد." },
                    modifier = Modifier.semantics { contentDescription = "انتخاب نوع راز $item" },
                ) { Text(item) }
            }
        }
        Text("نوع فعلی: $type")
        OutlinedTextField(
            value = secret, onValueChange = { secret = it },
            label = { Text("مقدار راز، محرمانه") },
            visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "مقدار راز، محرمانه" },
            singleLine = true,
        )
        OutlinedButton(
            onClick = { showSecret = !showSecret },
            modifier = Modifier.semantics { contentDescription = if (showSecret) "پنهان کردن رمز" else "نمایش کنترل‌شدهٔ رمز" },
        ) { Text(if (showSecret) "پنهان کردن رمز" else "نمایش رمز") }
        Button(
            onClick = {
                try {
                    val saved = vault.add(title, type, secret, service, username)
                    secret = ""
                    status = "«${saved.title}» در حافظهٔ امن کوچک ذخیره شد؛ مقدارش نمایش داده نمی‌شود."
                    refresh++
                } catch (error: Exception) {
                    status = error.message ?: "ذخیره در حافظهٔ امن کوچک کامل نشد."
                }
            },
            modifier = Modifier.semantics { contentDescription = "ذخیره در حافظهٔ امن کوچک" },
        ) { Text("ذخیره در حافظهٔ امن کوچک") }

        Text("پشتیبان رمزنگاری‌شده", style = MaterialTheme.typography.titleMedium)
        Text("پشتیبان فقط متن رمزنگاری‌شده دارد و با کلید همین دستگاه باز می‌شود؛ مقدار خام راز داخل آن نیست.")
        OutlinedButton(
            onClick = {
                backupText = vault.exportEncryptedBackup()
                status = "پشتیبان رمزنگاری‌شده ساخته شد؛ مقدار خام راز داخل آن نیست."
            },
            modifier = Modifier.semantics { contentDescription = "ساخت پشتیبان رمزنگاری‌شدهٔ حافظهٔ امن کوچک" },
        ) { Text("ساخت پشتیبان رمزنگاری‌شده") }
        OutlinedTextField(
            value = backupText, onValueChange = { backupText = it },
            label = { Text("متن پشتیبان رمزنگاری‌شده") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "متن پشتیبان رمزنگاری‌شده" },
            minLines = 3,
        )
        OutlinedButton(
            onClick = {
                try {
                    val count = vault.importEncryptedBackup(backupText, userApproved = true)
                    status = "$count مورد از پشتیبان رمزنگاری‌شده وارد حافظهٔ امن کوچک شد."
                    refresh++
                } catch (error: Exception) {
                    status = error.message ?: "وارد کردن پشتیبان کامل نشد."
                }
            },
            modifier = Modifier.semantics { contentDescription = "وارد کردن پشتیبان رمزنگاری‌شدهٔ حافظهٔ امن کوچک" },
        ) { Text("وارد کردن پشتیبان") }

        Text("موردهای ذخیره‌شده، بدون مقدار راز", style = MaterialTheme.typography.titleMedium)
        val entries = remember(refresh) { vault.entries() }
        if (entries.isEmpty()) Text("هنوز رازی ذخیره نشده.")
        entries.forEach { entry ->
            Text("${entry.title}؛ سرویس: ${entry.service.ifBlank { "نامشخص" }}؛ نام کاربری: ${entry.username.ifBlank { "ندارد" }}؛ نوع: ${entry.type}؛ زمان: ${dateFormat.format(Date(entry.updatedAt))}")
            var confirmDelete by remember(entry.id) { mutableStateOf(false) }
            if (confirmDelete) {
                AlertDialog(
                    onDismissRequest = { confirmDelete = false },
                    title = { Text("حذف از حافظهٔ امن کوچک") },
                    text = { Text("«${entry.title}» حذف شود؟ مقدار راز نمایش داده نمی‌شود.") },
                    confirmButton = {
                        Button(onClick = {
                            if (vault.delete(entry.id, userApproved = true)) {
                                status = "«${entry.title}» از حافظهٔ امن کوچک حذف شد."
                                refresh++
                            }
                            confirmDelete = false
                        }) { Text("تأیید حذف") }
                    },
                    dismissButton = {
                        OutlinedButton(onClick = { confirmDelete = false }) { Text("انجام نده") }
                    },
                )
            }
            OutlinedButton(
                onClick = { confirmDelete = true },
                modifier = Modifier.semantics { contentDescription = "حذف ${entry.title} از حافظهٔ امن کوچک" },
            ) { Text("حذف") }
        }
        Button(onClick = onBack, modifier = Modifier.semantics { contentDescription = "برگشت به گفت‌وگو" }) {
            Text("برگشت به گفت‌وگو")
        }
    }
}
