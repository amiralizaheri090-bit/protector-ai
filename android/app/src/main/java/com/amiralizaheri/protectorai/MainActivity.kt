package com.amiralizaheri.protectorai

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.util.Locale
import java.util.concurrent.Executors
import androidx.compose.ui.text.input.PasswordVisualTransformation

/** Control order requested for the screen after an assistant response. */
val responseControlOrder = listOf(
    "کپی",
    "اشتراک‌گذاری",
    "گزینه‌های بیشتر",
    "خواندن با صدای بلند",
    "کادر ویرایش پیام",
    "دیکتیشن",
    "شروع چت صوتی زنده",
)

fun sampleResponse(userText: String, privateMode: Boolean): String {
    val privacy = if (privateMode) {
        "حالت خصوصی روشنه و این پیام واسه حافظه ذخیره نمی‌شه."
    } else {
        "مدل واقعی هنوز تنظیم نشده؛ نشانی سرویس و نام مدل رو توی تنظیمات مدل وارد کن."
    }
    return "پیامت رسید: «${userText.trim()}». $privacy"
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    Surface(modifier = Modifier.fillMaxSize()) {
                        ProtectorApp()
                    }
                }
            }
        }
    }
}

@Composable
private fun ProtectorApp() {
    val context = LocalContext.current
    var draft by remember { mutableStateOf("") }
    var response by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("صفحهٔ گفت‌وگو خالی و ساده است.") }
    var privateMode by remember { mutableStateOf(false) }
    var showMemory by remember { mutableStateOf(false) }
    var showModelSettings by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    val database = remember { ProtectorDatabase(context) }
    val modelSettings = remember { ModelSettings(context) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(executor) { onDispose { executor.shutdownNow() } }
    var showMore by remember { mutableStateOf(false) }
    var liveVoice by remember { mutableStateOf(false) }
    var tts by remember { mutableStateOf<TextToSpeech?>(null) }

    DisposableEffect(context) {
        val engine = TextToSpeech(context) { result ->
            if (result == TextToSpeech.SUCCESS) {
                tts?.language = Locale("fa", "IR")
            }
        }
        tts = engine
        onDispose {
            engine.stop()
            engine.shutdown()
        }
    }

    fun speak(text: String) {
        val result = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "protector-response")
        status = if (result == TextToSpeech.SUCCESS) {
            "خواندن پاسخ با صدای بلند شروع شد."
        } else {
            "خواندن با صدای بلند روی این دستگاه آماده نشد."
        }
    }

    fun send(text: String = draft) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            status = "اول یه پیام بنویس یا با دیکتیشن بگو."
            return
        }
        if (sending) {
            status = "یه درخواست مدل در جریانه؛ صبر کن جوابش بیاد."
            return
        }
        draft = ""
        sending = true
        status = "درخواست به مدل فرستاده شد؛ منتظر پاسخم."
        val wasPrivate = privateMode
        executor.execute {
            val config = modelSettings.load()
            val memories = if (wasPrivate) emptyList() else database.relevantMemories(clean)
            val answer = try {
                if (config.isConfigured) {
                    OpenAiCompatibleModelClient().chat(config, clean, memories)
                } else {
                    sampleResponse(clean, wasPrivate)
                }
            } catch (error: Exception) {
                error.message ?: "اتصال به مدل کامل نشد."
            }
            val decision = database.recordExchange(clean, answer, wasPrivate)
            (context as? Activity)?.runOnUiThread {
                response = answer
                sending = false
                status = if (config.isConfigured) {
                    "پاسخ مدل آماده شد. ${decision.message}"
                } else {
                    "مدل واقعی تنظیم نشده. ${decision.message}"
                }
                if (liveVoice) speak(answer)
            }
        }
    }

    val speechLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                .orEmpty()
            if (spoken.isNotBlank()) {
                if (liveVoice) {
                    send(spoken)
                } else {
                    draft = spoken
                    status = "دیکتیشن انجام شد و متن داخل کادر ویرایش پیام آمد."
                }
            } else {
                status = "از دیکتیشن متنی برنگشت."
            }
        } else {
            status = "دیکتیشن لغو شد یا کامل نشد."
        }
    }

    fun startSpeech(live: Boolean) {
        liveVoice = live
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fa-IR")
            putExtra(
                RecognizerIntent.EXTRA_PROMPT,
                if (live) "چت صوتی زنده؛ حرف بزن" else "دیکتیشن فارسی؛ حرف بزن",
            )
        }
        try {
            speechLauncher.launch(intent)
            status = if (live) "چت صوتی زنده شروع شد." else "دیکتیشن فارسی شروع شد."
        } catch (_: Exception) {
            liveVoice = false
            status = "سرویس دیکتیشن روی این دستگاه پیدا نشد."
        }
    }

    val microphoneLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startSpeech(liveVoice)
        } else {
            status = "اجازهٔ میکروفون داده نشد؛ دیکتیشن شروع نشد."
            liveVoice = false
        }
    }

    fun requestSpeech(live: Boolean) {
        liveVoice = live
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startSpeech(live)
        } else {
            microphoneLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    if (showModelSettings) {
        ModelSettingsScreen(
            settings = modelSettings,
            onBack = { showModelSettings = false },
            onStatus = { status = it },
        )
        return
    }

    if (showMemory) {
        MemoryScreen(
            database = database,
            privateMode = privateMode,
            onPrivateModeChange = { enabled ->
                privateMode = enabled
                status = if (enabled) {
                    "حالت خصوصی روشن شد؛ خاطرهٔ تازه ذخیره نمی‌شود."
                } else {
                    "حالت خصوصی خاموش شد."
                }
            },
            onBack = { showMemory = false },
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = status,
            modifier = Modifier.semantics {
                liveRegion = LiveRegionMode.Polite
                contentDescription = status
            },
        )

        response?.let { text ->
            Text(
                text = text,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.semantics { contentDescription = "پاسخ دستیار: $text" },
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        val clipboard =
                            context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("Protector AI", text))
                        status = "پاسخ کپی شد."
                    },
                    modifier = Modifier.semantics { contentDescription = "کپی" },
                ) { Text("کپی") }

                Button(
                    onClick = {
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, text)
                        }
                        context.startActivity(Intent.createChooser(share, "اشتراک‌گذاری پاسخ"))
                        status = "پنجرهٔ اشتراک‌گذاری پاسخ باز شد."
                    },
                    modifier = Modifier.semantics { contentDescription = "اشتراک‌گذاری" },
                ) { Text("اشتراک‌گذاری") }

                Column {
                    Button(
                        onClick = { showMore = true },
                        modifier = Modifier.semantics { contentDescription = "گزینه‌های بیشتر" },
                    ) { Text("گزینه‌های بیشتر") }
                    DropdownMenu(expanded = showMore, onDismissRequest = { showMore = false }) {
                        DropdownMenuItem(
                            text = { Text("حافظه") },
                            onClick = {
                                showMore = false
                                showMemory = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("تنظیمات مدل") },
                            onClick = {
                                showMore = false
                                showModelSettings = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("پاک کردن گفت‌وگو") },
                            onClick = {
                                showMore = false
                                response = null
                                draft = ""
                                status = "گفت‌وگو پاک شد و صفحه دوباره خالی و ساده است."
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    if (privateMode) {
                                        "خاموش کردن حالت خصوصی"
                                    } else {
                                        "روشن کردن حالت خصوصی"
                                    }
                                )
                            },
                            onClick = {
                                showMore = false
                                privateMode = !privateMode
                                status = if (privateMode) {
                                    "حالت خصوصی روشن شد؛ خاطرهٔ تازه ذخیره نمی‌شود."
                                } else {
                                    "حالت خصوصی خاموش شد."
                                }
                            },
                        )
                    }
                }

                Button(
                    onClick = { speak(text) },
                    modifier = Modifier.semantics {
                        contentDescription = "خواندن با صدای بلند"
                    },
                ) { Text("خواندن با صدای بلند") }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            label = { Text("کادر ویرایش پیام") },
            placeholder = { Text("پیامت رو اینجا بنویس") },
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "کادر ویرایش پیام" },
            minLines = 2,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(
                onClick = { requestSpeech(live = false) },
                modifier = Modifier.semantics { contentDescription = "دیکتیشن" },
            ) { Text("دیکتیشن") }

            OutlinedButton(
                onClick = { requestSpeech(live = true) },
                modifier = Modifier.semantics {
                    contentDescription = "شروع چت صوتی زنده"
                },
            ) { Text("شروع چت صوتی زنده") }

            Button(
                onClick = { send() },
                enabled = !sending,
                modifier = Modifier.semantics { contentDescription = "ارسال پیام" },
            ) { Text(if (sending) "در حال ارسال" else "ارسال پیام") }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { showMemory = true },
                modifier = Modifier.semantics { contentDescription = "حافظه" },
            ) { Text("حافظه") }
            OutlinedButton(
                onClick = { showModelSettings = true },
                modifier = Modifier.semantics { contentDescription = "تنظیمات مدل" },
            ) { Text("تنظیمات مدل") }
        }
    }
}

@Composable
private fun MemoryScreen(
    database: ProtectorDatabase,
    privateMode: Boolean,
    onPrivateModeChange: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var refresh by remember { mutableStateOf(0) }
    var localStatus by remember { mutableStateOf("حافظهٔ SQLite روی همین گوشی ذخیره می‌شه.") }
    val active = remember(query, refresh) { database.memories(MemoryStatus.ACTIVE, query) }
    val proposals = remember(query, refresh) { database.memories(MemoryStatus.PROPOSAL, query) }

    fun kindLabel(kind: MemoryKind): String = when (kind) {
        MemoryKind.CODE -> "حافظهٔ کد"
        MemoryKind.PROJECT -> "حافظهٔ پروژه"
        MemoryKind.PREFERENCE -> "ترجیح"
        MemoryKind.FACT -> "خاطره"
        MemoryKind.CONVERSATION -> "گفت‌وگو"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("حافظه", style = MaterialTheme.typography.headlineMedium)
        Text(
            text = localStatus,
            modifier = Modifier.semantics {
                liveRegion = LiveRegionMode.Polite
                contentDescription = localStatus
            },
        )
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("جست‌وجوی حافظه") },
            placeholder = { Text("مثلاً نام پروژه یا یه تیکه کد") },
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "جست‌وجوی حافظه" },
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("حالت خصوصی بدون ذخیره")
            Switch(
                checked = privateMode,
                onCheckedChange = {
                    onPrivateModeChange(it)
                    localStatus = if (it) {
                        "حالت خصوصی روشن شد؛ پیام و خاطرهٔ تازه ذخیره نمی‌شه."
                    } else {
                        "حالت خصوصی خاموش شد."
                    }
                },
                modifier = Modifier.semantics {
                    contentDescription = "حالت خصوصی بدون ذخیره"
                },
            )
        }

        Text("پیشنهادهای تازهٔ حافظه", style = MaterialTheme.typography.titleMedium)
        if (proposals.isEmpty()) {
            Text("پیشنهاد تازه‌ای نیست.")
        }
        proposals.forEach { record ->
            Text("${kindLabel(record.kind)}: ${record.text}")
            Text(record.reason)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        if (database.approve(record.id)) {
                            localStatus = "خاطره تأیید و فعال شد."
                            refresh++
                        }
                    },
                    modifier = Modifier.semantics {
                        contentDescription = "تأیید خاطرهٔ ${record.text}"
                    },
                ) { Text("تأیید") }
                OutlinedButton(
                    onClick = {
                        if (database.deleteMemory(record.id)) {
                            localStatus = "پیشنهاد حافظه حذف شد."
                            refresh++
                        }
                    },
                    modifier = Modifier.semantics {
                        contentDescription = "رد و حذف پیشنهاد ${record.text}"
                    },
                ) { Text("رد و حذف") }
            }
        }

        Text("خاطره‌های فعال", style = MaterialTheme.typography.titleMedium)
        if (active.isEmpty()) {
            Text("خاطرهٔ فعالی پیدا نشد.")
        }
        active.forEach { record ->
            Text("${kindLabel(record.kind)}: ${record.text}")
            Text(record.reason)
            OutlinedButton(
                onClick = {
                    if (database.deleteMemory(record.id)) {
                        localStatus = "خاطره حذف شد."
                        refresh++
                    }
                },
                modifier = Modifier.semantics {
                    contentDescription = "حذف خاطرهٔ ${record.text}"
                },
            ) { Text("حذف خاطره") }
        }

        Text("تعارض‌هایی که تصمیم لازم دارند")
        Text("در این نسخه تعارض خودکار ساخته نمی‌شه؛ پیشنهادهای حساس همین بالا واسه تصمیم تو می‌مونن.")
        Button(
            onClick = onBack,
            modifier = Modifier.semantics { contentDescription = "برگشت به گفت‌وگو" },
        ) { Text("برگشت به گفت‌وگو") }
    }
}

@Composable
private fun ModelSettingsScreen(
    settings: ModelSettings,
    onBack: () -> Unit,
    onStatus: (String) -> Unit,
) {
    val initial = remember { settings.load() }
    var endpoint by remember { mutableStateOf(initial.endpoint) }
    var model by remember { mutableStateOf(initial.model) }
    var apiKey by remember { mutableStateOf(initial.apiKey) }
    var localStatus by remember {
        mutableStateOf(
            if (initial.isConfigured) {
                "مدل تنظیم شده؛ کلید، اگه وارد شده باشه، رمزنگاری‌شده روی گوشی نگه داشته می‌شه."
            } else {
                "نشانی سرویس سازگار با OpenAI یا Workers AI و نام مدل رو وارد کن."
            }
        )
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("تنظیمات مدل", style = MaterialTheme.typography.headlineMedium)
        Text(
            text = localStatus,
            modifier = Modifier.semantics {
                liveRegion = LiveRegionMode.Polite
                contentDescription = localStatus
            },
        )
        OutlinedTextField(
            value = endpoint,
            onValueChange = { endpoint = it },
            label = { Text("نشانی سرویس مدل") },
            placeholder = { Text("https://.../v1") },
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "نشانی سرویس مدل" },
            singleLine = true,
        )
        OutlinedTextField(
            value = model,
            onValueChange = { model = it },
            label = { Text("نام مدل") },
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "نام مدل" },
            singleLine = true,
        )
        OutlinedTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            label = { Text("کلید مدل، اختیاری و محرمانه") },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "کلید مدل، اختیاری و محرمانه" },
            singleLine = true,
        )
        Text("کلید داخل کد یا حافظه نوشته نمی‌شه؛ با Android Keystore رمزنگاری و فقط روی گوشی ذخیره می‌شه.")
        Button(
            onClick = {
                try {
                    OpenAiCompatibleModelClient.chatCompletionsUrl(endpoint)
                    settings.save(ModelConfig(endpoint, model, apiKey))
                    localStatus = "تنظیمات مدل ذخیره شد."
                    onStatus(localStatus)
                } catch (error: Exception) {
                    localStatus = error.message ?: "تنظیمات مدل ذخیره نشد."
                }
            },
            modifier = Modifier.semantics { contentDescription = "ذخیرهٔ تنظیمات مدل" },
        ) { Text("ذخیرهٔ تنظیمات مدل") }
        OutlinedButton(
            onClick = {
                settings.clearKey()
                apiKey = ""
                localStatus = "کلید ذخیره‌شده حذف شد."
                onStatus(localStatus)
            },
            modifier = Modifier.semantics { contentDescription = "حذف کلید مدل" },
        ) { Text("حذف کلید مدل") }
        Button(
            onClick = onBack,
            modifier = Modifier.semantics { contentDescription = "برگشت به گفت‌وگو" },
        ) { Text("برگشت به گفت‌وگو") }
    }
}
