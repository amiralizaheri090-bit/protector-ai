package com.amiralizaheri.protectorai

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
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
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.util.Locale
import java.util.concurrent.Executors
import kotlinx.coroutines.delay
import androidx.compose.ui.text.input.PasswordVisualTransformation

/** Control order requested for the screen after an assistant response. */
val responseControlOrder = listOf(
    "کپی",
    "پاسخ خوب",
    "پاسخ بد",
    "خواندن با صدای بلند",
    "اشتراک‌گذاری",
    "گزینه‌های بیشتر",
    "گفتار به نوشتار",
    "کادر ویرایش پیام",
    "شروع چت صوتی زنده",
)

fun sampleResponse(userText: String, privateMode: Boolean): String {
    val privacy = if (privateMode) {
        "حالت خصوصی روشنه و این پیام واسه حافظه ذخیره نمی‌شه."
    } else {
        "Worker Protector AI آماده است؛ فقط Secret خودت را در کارت امن تنظیمات مدل وارد کن."
    }
    return "پیامت رسید: «${userText.trim()}». $privacy"
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                ProtectorApp()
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
    val appSettingsStore = remember { AppSettingsStore(context) }
    var appSettings by remember { mutableStateOf(appSettingsStore.load()) }
    var privateMode by remember { mutableStateOf(appSettings.privateModeByDefault) }
    var showSettings by remember { mutableStateOf(false) }
    var showNavigation by remember { mutableStateOf(false) }
    var settingsInitialSection by remember { mutableStateOf(SettingsSection.APPEARANCE) }
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var showUpdateDialog by remember { mutableStateOf(false) }
    var pendingInstallUpdate by remember { mutableStateOf<UpdateInfo?>(null) }
    var showMemory by remember { mutableStateOf(false) }
    var showModelSettings by remember { mutableStateOf(false) }
    var showAgent by remember { mutableStateOf(false) }
    var showResearch by remember { mutableStateOf(false) }
    var showExtensions by remember { mutableStateOf(false) }
    var showQueue by remember { mutableStateOf(false) }
    var showVault by remember { mutableStateOf(false) }
    var agentMode by remember { mutableStateOf("Chat") }
    var secureCardText by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    val database = remember { ProtectorDatabase(context) }
    val modelSettings = remember { ModelSettings(context) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(executor) { onDispose { executor.shutdownNow() } }
    var showMore by remember { mutableStateOf(false) }
    var lastUserText by remember { mutableStateOf("") }
    var responseKey by remember { mutableStateOf<String?>(null) }
    var responseCreatedAt by remember { mutableStateOf<Long?>(null) }
    var responseFeedback by remember { mutableStateOf<ResponseRating?>(null) }
    var liveVoice by remember { mutableStateOf(false) }
    var tts by remember { mutableStateOf<TextToSpeech?>(null) }
    var speaking by remember { mutableStateOf(false) }
    val voicePlayer = remember { ProtectorVoicePlayer(context) }
    DisposableEffect(voicePlayer) { onDispose { voicePlayer.shutdown() } }
    val deviceTtsPlayer = remember { DeviceTtsPlayer(context) }
    DisposableEffect(deviceTtsPlayer) { onDispose { deviceTtsPlayer.shutdown() } }

    DisposableEffect(context) {
        val engine = TextToSpeech(context) { result ->
            if (result == TextToSpeech.SUCCESS) {
                tts?.language = Locale("fa", "IR")
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit
                    override fun onDone(utteranceId: String?) {
                        (context as? Activity)?.runOnUiThread { speaking = false }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        (context as? Activity)?.runOnUiThread { speaking = false }
                    }
                })
            }
        }
        tts = engine
        onDispose {
            engine.stop()
            engine.shutdown()
        }
    }

    fun speakWithSystemFallback(text: String, reason: String) {
        // fallback شفاف: فقط وقتی صدای انتخاب‌شده ساخته نشد و کش هم نبود.
        tts?.setSpeechRate(appSettings.ttsRatePercent / 100f)
        tts?.setPitch(appSettings.ttsPitchPercent / 100f)
        val result = tts?.speak(
            SpeechText.cleanForSpeech(text),
            TextToSpeech.QUEUE_FLUSH,
            null,
            "protector-response-fallback",
        )
        speaking = result == TextToSpeech.SUCCESS
        status = if (result == TextToSpeech.SUCCESS) {
            "$reason واسه اینکه بی‌صدا نمونی، فعلاً با صدای سیستم گوشی می‌خونم؛ " +
                "این صدای ${appSettings.ttsVoice.persianName} نیست."
        } else {
            "$reason صدای سیستم گوشی هم آماده نشد."
        }
    }

    fun speak(text: String) {
        if (speaking) {
            voicePlayer.stop()
            deviceTtsPlayer.stop()
            tts?.stop()
            speaking = false
            status = "خواندن با صدای بلند متوقف شد."
            return
        }
        val voice = appSettings.ttsVoice
        speaking = true
        if (voice.isSystemTts) {
            status = "در حال آماده‌کردن TTS داخلی گوشی…"
            deviceTtsPlayer.speak(
                text = text,
                ratePercent = appSettings.ttsRatePercent,
                pitchPercent = appSettings.ttsPitchPercent,
                onStatus = { message ->
                    (context as? Activity)?.runOnUiThread { status = message }
                },
                onFinished = {
                    (context as? Activity)?.runOnUiThread { speaking = false }
                },
                onFailure = { message ->
                    (context as? Activity)?.runOnUiThread {
                        speaking = false
                        status = message
                    }
                },
            )
            return
        }
        status = "در حال آماده‌کردن صدای ${voice.persianName}…"
        voicePlayer.speak(
            text = text,
            voice = voice,
            ratePercent = appSettings.ttsRatePercent,
            pitchPercent = appSettings.ttsPitchPercent,
            workerEndpoint = modelSettings.load().workerEndpoint,
            geminiKeyProvider = {
                modelSettings.credentialFor(ModelProviderId.GOOGLE_GEMINI)
            },
            secretProvider = {
                if (voice.usesAlphaApi) {
                    val vault = SecureVaultDatabase(context)
                    vault.findByTitle(ALPHA_API_KEY_TITLE)?.let {
                        vault.useInternally(it.id, "سنتز صدای آیسادا از API آلفا", userApproved = true)
                    }.orEmpty()
                } else {
                    modelSettings.credentialFor(ModelProviderId.PROTECTOR_WORKER)
                }
            },
            onStatus = { message ->
                (context as? Activity)?.runOnUiThread { status = message }
            },
            onFinished = {
                (context as? Activity)?.runOnUiThread { speaking = false }
            },
            onFailure = { message ->
                (context as? Activity)?.runOnUiThread {
                    speakWithSystemFallback(text, message)
                }
            },
        )
    }

    fun send(text: String = draft) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            status = "اول یه پیام بنویس یا با گفتار به نوشتار بگو."
            return
        }
        if (SecretIntent.shouldOpenSecureCard(clean)) {
            secureCardText = clean
            draft = ""
            status = "کارت ورود امن باز شد؛ مقدار را فقط همان‌جا وارد کن تا مستقیم در حافظهٔ امن کوچک ذخیره شود."
            return
        }
        if (sending) {
            status = "یه درخواست مدل در جریانه؛ صبر کن جوابش بیاد."
            return
        }
        draft = ""
        lastUserText = clean
        sending = true
        status = "درخواست به مدل فرستاده شد؛ منتظر پاسخم."
        val wasPrivate = privateMode || !appSettings.automaticMemory
        executor.execute {
            val config = modelSettings.load()
            val memories = if (privateMode) emptyList() else database.relevantMemories(clean, limit = 12)
            var providerNote = ""
            val answer = try {
                if (config.isConfigured) {
                    val modelAnswer = OpenAiCompatibleModelClient(
                        credentialResolver = { provider -> modelSettings.credentialFor(provider) },
                    ).chatWithProvider(config, clean, memories)
                    providerNote = "ارائه‌دهندهٔ مدل: ${modelAnswer.provider.persianName}؛ " +
                        "مدل: ${modelAnswer.model}؛ نتیجه: موفق" +
                        if (modelAnswer.usedFallback) " با ارائه‌دهندهٔ جایگزین." else "."
                    modelAnswer.text
                } else {
                    providerNote = "ارائه‌دهندهٔ مدل: ${config.provider.persianName}؛ نتیجه: هنوز تنظیم نشده."
                    sampleResponse(clean, wasPrivate)
                }
            } catch (error: Exception) {
                val modelError = error as? ModelException
                providerNote = "ارائه‌دهندهٔ مدل: ${config.provider.persianName}؛ " +
                    "مدل: ${config.effectiveModel}؛ نتیجه: خطا؛ دسته: ${modelError?.category ?: "نامشخص"}" +
                    (modelError?.statusCode?.let { "؛ کد: $it" } ?: "")
                error.message ?: "اتصال به مدل کامل نشد."
            }
            if (!wasPrivate && providerNote.isNotBlank()) {
                database.addMemory(providerNote, MemoryKind.CODE, "اتصال مدل", false)
            }
            val decision = database.recordExchange(clean, answer, wasPrivate)
            (context as? Activity)?.runOnUiThread {
                response = answer
                responseKey = decision.assistantMessageId
                responseCreatedAt = decision.createdAt
                responseFeedback = decision.assistantMessageId?.let { database.responseFeedback(it)?.rating }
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
                    status = "گفتار به نوشتار انجام شد و متن داخل کادر ویرایش پیام آمد."
                }
            } else {
                status = "از گفتار به نوشتار متنی برنگشت."
            }
        } else {
            status = "گفتار به نوشتار لغو شد یا کامل نشد."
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
                if (live) "چت صوتی زنده؛ حرف بزن" else "گفتار به نوشتار فارسی؛ حرف بزن",
            )
        }
        try {
            speechLauncher.launch(intent)
            status = if (live) "چت صوتی زنده شروع شد." else "گفتار به نوشتار فارسی شروع شد."
        } catch (_: Exception) {
            liveVoice = false
            status = "سرویس گفتار به نوشتار روی این دستگاه پیدا نشد."
        }
    }

    val microphoneLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startSpeech(liveVoice)
        } else {
            status = "اجازهٔ میکروفون داده نشد؛ گفتار به نوشتار شروع نشد."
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


    fun checkForUpdate(force: Boolean = false) {
        val currentSettings = appSettingsStore.load()
        appSettings = currentSettings
        if (!UpdateChecker.shouldCheck(currentSettings, System.currentTimeMillis(), force)) {
            if (force) status = "منبع به‌روزرسانی خالی است؛ اول در تنظیمات، بخش به‌روزرسانی، نشانی HTTPS را ذخیره کن."
            return
        }
        val currentVersionCode = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).compatLongVersionCode()
        }.getOrDefault(0L)
        if (force) status = "بررسی به‌روزرسانی شروع شد."
        AppLog(context).append("INFO", "update", "بررسی به‌روزرسانی شروع شد؛ منبع: ${currentSettings.updateManifestUrl}")
        executor.execute {
            val now = System.currentTimeMillis()
            val result = runCatching {
                UpdateChecker.check(currentSettings.updateManifestUrl, currentVersionCode)
            }
            (context as? Activity)?.runOnUiThread {
                val found = result.getOrNull()
                AppLog(context).append(if (result.isFailure) "ERROR" else "INFO", "update", if (result.isFailure) "بررسی به‌روزرسانی کامل نشد" else "بررسی به‌روزرسانی کامل شد؛ نسخهٔ تازه: ${found?.versionName ?: "نیست"}", result.exceptionOrNull())
                val message = when {
                    result.isFailure -> "بررسی به‌روزرسانی کامل نشد: ${result.exceptionOrNull()?.message ?: "خطای نامشخص"}"
                    found != null -> "نسخهٔ تازهٔ ${found.versionName} آماده است."
                    else -> "نسخهٔ تازه‌ای نیست؛ همین نسخه به‌روز است."
                }
                val next = currentSettings.copy(
                    lastUpdateCheckAt = now,
                    lastUpdateResult = message,
                )
                runCatching { appSettingsStore.save(next) }
                    .onSuccess { appSettings = it }
                    .onFailure { error ->
                        status = "نتیجهٔ بررسی به‌روزرسانی ذخیره و راستی‌آزمایی نشد: ${error.message ?: "خطای نامشخص"}"
                    }
                if (found != null) {
                    updateInfo = found
                    if (force || found.versionCode != appSettings.dismissedUpdateVersionCode) {
                        showUpdateDialog = true
                    }
                } else if (result.isSuccess) {
                    updateInfo = null
                }
                if (force || found != null) status = message
            }
        }
    }

    fun installUpdate(info: UpdateInfo) {
        if (!UpdateInstaller.canInstall(context)) {
            pendingInstallUpdate = info
            status = "برای نصب آپدیت، اجازهٔ نصب برنامه‌های ناشناخته برای Protector AI لازم است."
            return
        }
        status = "دانلود نسخهٔ تازه شروع شد؛ بعد از بررسی کد و امضا، صفحهٔ نصب اندروید باز می‌شود."
        AppLog(context).append("INFO", "update", "دانلود و بررسی نسخهٔ ${info.versionName} شروع شد.")
        executor.execute {
            val result = runCatching { UpdateInstaller.downloadAndVerify(context, info) }
            (context as? Activity)?.runOnUiThread {
                result.onSuccess { apk ->
                    AppLog(context).append("INFO", "update", "APK نسخهٔ ${info.versionName} دانلود و بررسی شد.")
                    runCatching { context.startActivity(UpdateInstaller.installIntent(context, apk)) }
                        .onSuccess {
                            status = "نسخهٔ تازه دانلود و بررسی شد؛ نصب را در صفحهٔ اندروید تأیید کن."
                        }
                        .onFailure { error ->
                            status = "صفحهٔ نصب اندروید باز نشد: ${error.message ?: "خطای نامشخص"}"
                            AppLog(context).append("ERROR", "update", status, error)
                        }
                }.onFailure { error ->
                    status = error.message ?: "دانلود و بررسی به‌روزرسانی کامل نشد."
                    AppLog(context).append("ERROR", "update", status, error)
                }
            }
        }
    }

    LaunchedEffect(appSettings.autoUpdateCheck, appSettings.updateManifestUrl, appSettings.updateCheckIntervalHours) {
        // هنگام اجرای اپ بررسی می‌شود و تا وقتی اپ باز است، سررسید بعدی هم زیر نظر می‌ماند.
        while (true) {
            checkForUpdate(force = false)
            delay(60_000L)
        }
    }

    if (showUpdateDialog && updateInfo != null) {
        val info = updateInfo!!
        AlertDialog(
            onDismissRequest = { showUpdateDialog = false },
            title = { Text("به‌روزرسانی Protector AI") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("نسخهٔ تازهٔ ${info.versionName} آماده است. می‌خوای دانلود و نصبش کنی؟")
                    if (info.simpleExplanation.isNotBlank()) {
                        Text("توضیح ساده: ${info.simpleExplanation}")
                    }
                    if (info.notes.isNotBlank()) Text(info.notes)
                    if (info.added.isNotEmpty()) {
                        Text("تغییرات اضافه‌شده:")
                        info.added.forEach { Text("• $it") }
                    }
                    if (info.fixed.isNotEmpty()) {
                        Text("مشکلات حل‌شده:")
                        info.fixed.forEach { Text("• $it") }
                    }
                    if (info.remaining.isNotEmpty()) {
                        Text("تغییرات باقی‌مانده:")
                        info.remaining.forEach { Text("• $it") }
                    }
                    if (info.unchanged.isNotEmpty()) {
                        Text("تغییراتی که سر جایشان مانده‌اند:")
                        info.unchanged.forEach { Text("• $it") }
                    }
                    if (info.limitations.isNotEmpty()) {
                        Text("محدودیت‌های صادقانه:")
                        info.limitations.forEach { Text("• $it") }
                    }
                    if (info.technicalExplanation.isNotBlank()) {
                        Text("توضیح تخصصی: ${info.technicalExplanation}")
                    }
                    Text("نصب فقط با تأیید تو و اجازهٔ اندروید انجام می‌شود؛ اپ بی‌اجازه نصب نمی‌کند.")
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showUpdateDialog = false
                        installUpdate(info)
                    },
                    modifier = Modifier.semantics {
                        contentDescription = "دانلود و نصب نسخهٔ تازهٔ ${info.versionName}"
                    },
                ) { Text("دانلود و نصب") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            val next = appSettings.copy(dismissedUpdateVersionCode = info.versionCode)
                            runCatching { appSettingsStore.save(next) }
                                .onSuccess { appSettings = it }
                            showUpdateDialog = false
                            status = "درخواست به‌روزرسانی این نسخه بعداً دوباره نشان داده نمی‌شود؛ در تنظیمات می‌توانی دستی بررسی کنی."
                        },
                        modifier = Modifier.semantics { contentDescription = "بعداً، نشان ندادن این نسخه" },
                    ) { Text("بعداً") }
                    OutlinedButton(
                        onClick = { showUpdateDialog = false },
                        modifier = Modifier.semantics { contentDescription = "بستن درخواست به‌روزرسانی" },
                    ) { Text("بستن") }
                }
            },
        )
    }

    pendingInstallUpdate?.let { info ->
        AlertDialog(
            onDismissRequest = { pendingInstallUpdate = null },
            title = { Text("اجازهٔ نصب آپدیت") },
            text = {
                Text(
                    "برای اینکه Protector AI بتواند نسخهٔ تازه را نصب کند، اندروید اجازهٔ نصب برنامه‌های ناشناخته برای همین اپ را می‌خواهد. " +
                        "در صفحهٔ بعدی گزینهٔ اجازه دادن به نصب از این منبع را روشن کن، به Protector AI برگرد و دوباره دانلود و نصب را بزن. " +
                        "نصب نهایی هم فقط با تأیید تو در صفحهٔ نصب اندروید انجام می‌شود."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingInstallUpdate = null
                        runCatching {
                            context.startActivity(UpdateInstaller.installPermissionIntent(context))
                        }.onSuccess {
                            status = "صفحهٔ اجازهٔ نصب برنامه‌های ناشناخته باز شد؛ گزینهٔ اجازه دادن به نصب از این منبع را روشن کن."
                        }.onFailure { error ->
                            status = "صفحهٔ اجازهٔ نصب باز نشد: ${error.message ?: "خطای نامشخص"}"
                        }
                    },
                    modifier = Modifier.semantics {
                        contentDescription = "باز کردن صفحهٔ اجازهٔ نصب برنامه‌های ناشناخته برای Protector AI"
                    },
                ) { Text("باز کردن صفحهٔ اجازهٔ نصب") }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { pendingInstallUpdate = null },
                    modifier = Modifier.semantics { contentDescription = "فعلاً نه، بستن درخواست اجازهٔ نصب" },
                ) { Text("فعلاً نه") }
            },
        )
    }

    secureCardText?.let { triggerText ->
        SecureEntryCard(
            suggestedType = SecretIntent.suggestedType(triggerText),
            suggestedService = SecretIntent.suggestedService(triggerText),
            onDismiss = {
                secureCardText = null
                status = "کارت ورود امن لغو شد؛ چیزی ذخیره نشد."
            },
            onSaved = { message ->
                secureCardText = null
                status = message
                response = message
            },
        )
    }

    if (showAgent) {
        ProtectorTheme(appSettings) {
            AgentScreen(database, privateMode, agentMode) { showAgent = false }
        }
        return
    }
    if (showResearch) {
        ProtectorTheme(appSettings) {
            ResearchScreen(database, privateMode) { showResearch = false }
        }
        return
    }
    if (showExtensions) {
        ProtectorTheme(appSettings) {
            ExtensionsScreen(database, privateMode) { showExtensions = false }
        }
        return
    }
    if (showQueue) {
        ProtectorTheme(appSettings) {
            QueueScreen(database, privateMode) { showQueue = false }
        }
        return
    }
    if (showVault) {
        ProtectorTheme(appSettings) {
            SecureVaultScreen { showVault = false }
        }
        return
    }


    if (showNavigation) {
        ProtectorTheme(appSettings) {
            NavigationMenuScreen(
                updateInfo = updateInfo,
                onBack = { showNavigation = false },
                onOpenChat = { showNavigation = false },
                onOpenSettingsSection = { section ->
                    settingsInitialSection = section
                    showNavigation = false
                    showSettings = true
                },
                onOpenModel = {
                    showNavigation = false
                    showSettings = true
                    showModelSettings = true
                },
                onOpenMemory = {
                    showNavigation = false
                    showSettings = true
                    showMemory = true
                },
                onOpenExtensions = {
                    showNavigation = false
                    showSettings = true
                    showExtensions = true
                },
                onOpenVault = {
                    showNavigation = false
                    showSettings = true
                    showVault = true
                },
                onOpenAgent = { mode ->
                    agentMode = mode
                    showNavigation = false
                    showAgent = true
                },
                onOpenResearch = {
                    showNavigation = false
                    showResearch = true
                },
                onOpenQueue = {
                    showNavigation = false
                    showQueue = true
                },
                onCheckUpdate = {
                    showNavigation = false
                    settingsInitialSection = SettingsSection.UPDATE
                    showSettings = true
                    checkForUpdate(force = true)
                },
            )
        }
        return
    }

    if (showSettings && !showModelSettings && !showMemory && !showExtensions && !showVault) {
        ProtectorTheme(appSettings) {
            UnifiedSettingsScreen(
                database = database,
                appSettingsStore = appSettingsStore,
                appSettings = appSettings,
                onSettingsChanged = { appSettings = it },
                privateMode = privateMode,
                updateInfo = updateInfo,
                onCheckUpdateNow = { checkForUpdate(force = true) },
                onInstallUpdate = { installUpdate(it) },
                onOpenModel = { showModelSettings = true },
                onOpenMemory = { showMemory = true },
                onOpenExtensions = { showExtensions = true },
                onOpenVault = { showVault = true },
                onBack = { showSettings = false },
                initialSection = settingsInitialSection,
            )
        }
        return
    }

    if (showModelSettings) {
        ProtectorTheme(appSettings) {
            ModelSettingsScreen(
                settings = modelSettings,
                onBack = { showModelSettings = false },
                onStatus = { status = it },
            )
        }
        return
    }

    if (showMemory) {
        ProtectorTheme(appSettings) {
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
        }
        return
    }

    ProtectorTheme(appSettings) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(if (appSettings.compactLayout) 8.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(if (appSettings.compactLayout) 6.dp else 12.dp),
    ) {
        Button(
            onClick = { showNavigation = true },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "باز کردن منوی ناوبری" },
        ) { Text("منوی ناوبری") }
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

            ResponseTextBlocks.extract(text).forEach { block ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = {
                            val share = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, block.text)
                            }
                            context.startActivity(Intent.createChooser(share, "اشتراک‌گذاری ${block.title}"))
                            status = "پنجرهٔ اشتراک‌گذاری ${block.title} باز شد؛ فقط همان متن فرستاده می‌شود."
                        },
                        modifier = Modifier.semantics { contentDescription = "اشتراک‌گذاری ${block.title}" },
                    ) { Text("اشتراک‌گذاری") }
                    Text(
                        text = "✍️ ${block.title}",
                        modifier = Modifier.semantics { contentDescription = block.title },
                    )
                    Button(
                        onClick = {
                            val clipboard =
                                context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText(block.title, block.text))
                            status = "${block.title} کپی شد؛ فقط همان متن کپی شد."
                        },
                        modifier = Modifier.semantics { contentDescription = "کپی ${block.title}" },
                    ) { Text("کپی") }
                }
                Text(
                    text = block.text,
                    modifier = Modifier.semantics { contentDescription = "${block.title}: ${block.text}" },
                )
            }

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
                        val key = responseKey
                        if (key == null) {
                            status = "شناسهٔ پاسخ آماده نیست؛ بازخورد ذخیره نشد."
                        } else {
                            runCatching { database.saveResponseFeedback(key, ResponseRating.GOOD) }
                                .onSuccess {
                                    responseFeedback = it.rating
                                    status = "بازخورد پاسخ خوب ذخیره و راستی‌آزمایی شد."
                                }
                                .onFailure { status = "بازخورد ذخیره نشد: ${it.message ?: "خطای نامشخص"}" }
                        }
                    },
                    modifier = Modifier.semantics {
                        contentDescription = if (responseFeedback == ResponseRating.GOOD) {
                            "پاسخ خوب، انتخاب شده"
                        } else "پاسخ خوب"
                    },
                ) { Text("پاسخ خوب") }

                Button(
                    onClick = {
                        val key = responseKey
                        if (key == null) {
                            status = "شناسهٔ پاسخ آماده نیست؛ بازخورد ذخیره نشد."
                        } else {
                            runCatching { database.saveResponseFeedback(key, ResponseRating.BAD) }
                                .onSuccess {
                                    responseFeedback = it.rating
                                    status = "بازخورد پاسخ بد ذخیره و راستی‌آزمایی شد."
                                }
                                .onFailure { status = "بازخورد ذخیره نشد: ${it.message ?: "خطای نامشخص"}" }
                        }
                    },
                    modifier = Modifier.semantics {
                        contentDescription = if (responseFeedback == ResponseRating.BAD) {
                            "پاسخ بد، انتخاب شده"
                        } else "پاسخ بد"
                    },
                ) { Text("پاسخ بد") }

                Button(
                    onClick = { speak(text) },
                    modifier = Modifier.semantics {
                        contentDescription = if (speaking) {
                            "توقف خواندن با صدای بلند"
                        } else if (appSettings.ttsVoice.isSystemTts) {
                            "خواندن با صدای بلند، با TTS داخلی گوشی"
                        } else {
                            "خواندن با صدای بلند، با صدای ${appSettings.ttsVoice.persianName}"
                        }
                    },
                ) { Text(if (speaking) "توقف خواندن" else "خواندن با صدای بلند") }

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
                            text = {
                                Text(
                                    "زمان پاسخ: " + (responseCreatedAt?.let {
                                        java.text.SimpleDateFormat(
                                            "yyyy/MM/dd HH:mm:ss", Locale("fa", "IR"),
                                        ).format(java.util.Date(it))
                                    } ?: "نامشخص")
                                )
                            },
                            onClick = {
                                showMore = false
                                status = "زمان پاسخ: " + (responseCreatedAt?.let {
                                    java.text.SimpleDateFormat(
                                        "yyyy/MM/dd HH:mm:ss", Locale("fa", "IR"),
                                    ).format(java.util.Date(it))
                                } ?: "نامشخص")
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("تلاش مجدد") },
                            onClick = {
                                showMore = false
                                if (lastUserText.isNotBlank()) send(lastUserText)
                                else status = "پیام قبلی برای تلاش مجدد پیدا نشد."
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("شاخه‌سازی در چت جدید") },
                            onClick = {
                                showMore = false
                                draft = lastUserText
                                response = null
                                responseKey = null
                                responseCreatedAt = null
                                responseFeedback = null
                                status = "چت جدید از همین پیام شاخه شد؛ پیام داخل کادر ویرایش پیام آماده است."
                            },
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        OutlinedButton(
            onClick = { requestSpeech(live = false) },
            modifier = Modifier.semantics { contentDescription = "گفتار به نوشتار" },
        ) { Text("گفتار به نوشتار") }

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
                onClick = { showSettings = true },
                modifier = Modifier.semantics { contentDescription = "تنظیمات" },
            ) { Text("تنظیمات") }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { agentMode = "Chat"; showAgent = true },
                modifier = Modifier.semantics { contentDescription = "بخش Chat ایجنت" },
            ) { Text("Chat") }
            OutlinedButton(
                onClick = { agentMode = "Code"; showAgent = true },
                modifier = Modifier.semantics { contentDescription = "بخش Code ایجنت" },
            ) { Text("Code") }
            OutlinedButton(
                onClick = { showResearch = true },
                modifier = Modifier.semantics { contentDescription = "پژوهش وب" },
            ) { Text("پژوهش") }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { showExtensions = true },
                modifier = Modifier.semantics { contentDescription = "افزونه‌ها، مهارت‌ها و MCP" },
            ) { Text("افزونه و MCP") }
            OutlinedButton(
                onClick = { showQueue = true },
                modifier = Modifier.semantics { contentDescription = "صف کارها" },
            ) { Text("صف کارها") }
            OutlinedButton(
                onClick = { showVault = true },
                modifier = Modifier.semantics { contentDescription = "حافظهٔ امن کوچک" },
            ) { Text("حافظهٔ امن کوچک") }
        }
    }
    }
}

@Composable
private fun ProtectorTheme(settings: AppSettingsState, content: @Composable () -> Unit) {
    val systemDark = isSystemInDarkTheme()
    val dark = when (settings.themeMode) {
        ThemeMode.SYSTEM -> systemDark
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val accent = when (settings.accentColor) {
        AccentColor.BLUE -> Color(0xFF1565C0)
        AccentColor.GREEN -> Color(0xFF2E7D32)
        AccentColor.PURPLE -> Color(0xFF6A1B9A)
        AccentColor.ORANGE -> Color(0xFFEF6C00)
    }
    val scheme = if (dark) {
        darkColorScheme(
            primary = if (settings.highContrast) Color(0xFF90CAF9) else accent,
            onPrimary = Color.Black,
            background = if (settings.highContrast) Color.Black else Color(0xFF121212),
            onBackground = Color.White,
            surface = if (settings.highContrast) Color(0xFF1A1A1A) else Color(0xFF1E1E1E),
            onSurface = Color.White,
        )
    } else {
        lightColorScheme(
            primary = if (settings.highContrast) Color(0xFF003C8F) else accent,
            onPrimary = Color.White,
            background = Color.White,
            onBackground = Color.Black,
            surface = Color.White,
            onSurface = Color.Black,
        )
    }
    val baseDensity = LocalDensity.current
    val density = Density(
        density = baseDensity.density,
        fontScale = baseDensity.fontScale * (settings.fontScalePercent / 100f),
    )
    MaterialTheme(colorScheme = scheme) {
        CompositionLocalProvider(LocalDensity provides density) {
            Surface(modifier = Modifier.fillMaxSize()) {
                content()
            }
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
    var folderName by remember { mutableStateOf("") }
    var folderColor by remember { mutableStateOf("آبی") }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var triggerDrafts by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var relationTarget by remember { mutableStateOf("") }
    var relationName by remember { mutableStateOf("مرتبط با") }
    var confirmDeleteSelected by remember { mutableStateOf(false) }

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

        Text("پوشه‌های حافظه", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = folderName, onValueChange = { folderName = it },
            label = { Text("نام پوشهٔ تازه") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "نام پوشهٔ تازه" },
        )
        OutlinedTextField(
            value = folderColor, onValueChange = { folderColor = it },
            label = { Text("رنگ پوشه با نام فارسی") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "رنگ پوشه با نام فارسی" },
        )
        Button(
            onClick = {
                try {
                    val folder = database.createFolder(folderName, folderColor)
                    folderName = ""
                    localStatus = "پوشهٔ «${folder.name}» ساخته شد."
                    refresh++
                } catch (error: Exception) {
                    localStatus = error.message ?: "ساخت پوشه کامل نشد."
                }
            },
            modifier = Modifier.semantics { contentDescription = "ساخت پوشهٔ حافظه" },
        ) { Text("ساخت پوشه") }
        val folders = remember(refresh) { database.folders() }
        if (folders.isEmpty()) Text("هنوز پوشه‌ای نیست.")
        folders.forEach { folder ->
            Text("پوشه: ${folder.name}؛ رنگ: ${folder.colorName}")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        val count = database.moveMemories(selectedIds, folder.id)
                        localStatus = "$count خاطره به پوشهٔ «${folder.name}» رفت."
                        selectedIds = emptySet()
                        refresh++
                    },
                    modifier = Modifier.semantics { contentDescription = "بردن خاطره‌های انتخاب‌شده به پوشهٔ ${folder.name}" },
                ) { Text("بردن انتخاب‌شده‌ها به این پوشه") }
                OutlinedButton(
                    onClick = {
                        database.deleteFolder(folder.id)
                        localStatus = "پوشهٔ «${folder.name}» حذف شد؛ خاطره‌ها حذف نشدن."
                        refresh++
                    },
                    modifier = Modifier.semantics { contentDescription = "حذف پوشهٔ ${folder.name}" },
                ) { Text("حذف پوشه") }
            }
        }
        if (selectedIds.isNotEmpty()) {
            Text("${selectedIds.size} خاطره انتخاب شده.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        val count = database.moveMemories(selectedIds, null)
                        localStatus = "$count خاطره از پوشه بیرون آمد."
                        selectedIds = emptySet(); refresh++
                    },
                    modifier = Modifier.semantics { contentDescription = "بیرون آوردن خاطره‌های انتخاب‌شده از پوشه" },
                ) { Text("بیرون آوردن از پوشه") }
                OutlinedButton(
                    onClick = { confirmDeleteSelected = true },
                    modifier = Modifier.semantics { contentDescription = "حذف خاطره‌های انتخاب‌شده" },
                ) { Text("حذف انتخاب‌شده‌ها") }
            }
        }
        if (confirmDeleteSelected) {
            AlertDialog(
                onDismissRequest = { confirmDeleteSelected = false },
                title = { Text("حذف چند خاطره") },
                text = { Text("${selectedIds.size} خاطره حذف شود؟") },
                confirmButton = {
                    Button(onClick = {
                        val count = database.deleteMemories(selectedIds)
                        localStatus = "$count خاطره حذف شد."
                        selectedIds = emptySet(); confirmDeleteSelected = false; refresh++
                    }) { Text("تأیید حذف") }
                },
                dismissButton = {
                    OutlinedButton(onClick = { confirmDeleteSelected = false }) { Text("انجام نده") }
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
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Checkbox(
                    checked = record.id in selectedIds,
                    onCheckedChange = { checked ->
                        selectedIds = if (checked) selectedIds + record.id else selectedIds - record.id
                    },
                    modifier = Modifier.semantics { contentDescription = "انتخاب خاطرهٔ ${record.text}" },
                )
                Text("انتخاب خاطره")
            }
            Text("${kindLabel(record.kind)}: ${record.text}")
            Text(record.reason)
            Text("منبع: ${record.source}")
            val folder = folders.firstOrNull { it.id == record.folderId }
            Text("پوشه: ${folder?.name ?: "بدون پوشه"}")
            var triggerText by remember(record.id, refresh) {
                mutableStateOf(triggerDrafts[record.id] ?: record.triggerWords)
            }
            var triggerOnly by remember(record.id, refresh) { mutableStateOf(record.triggerOnly) }
            OutlinedTextField(
                value = triggerText,
                onValueChange = {
                    triggerText = it
                    triggerDrafts = triggerDrafts + (record.id to it)
                },
                label = { Text("کلمه‌های فعال‌ساز، با ویرگول جدا کن") },
                modifier = Modifier.fillMaxWidth().semantics {
                    contentDescription = "کلمه‌های فعال‌ساز خاطرهٔ ${record.text}"
                },
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("فقط با کلمهٔ فعال‌ساز بیاید")
                Switch(
                    checked = triggerOnly,
                    onCheckedChange = { triggerOnly = it },
                    modifier = Modifier.semantics {
                        contentDescription = "فقط با کلمهٔ فعال‌ساز بیاید برای خاطرهٔ ${record.text}"
                    },
                )
            }
            OutlinedButton(
                onClick = {
                    if (database.updateMemoryShape(record.id, record.folderId, triggerText, triggerOnly)) {
                        localStatus = "فعال‌ساز خاطره ذخیره شد."
                        refresh++
                    }
                },
                modifier = Modifier.semantics { contentDescription = "ذخیرهٔ فعال‌ساز خاطرهٔ ${record.text}" },
            ) { Text("ذخیرهٔ فعال‌ساز") }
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

        Text("نقشهٔ ارتباط خاطره‌ها", style = MaterialTheme.typography.titleMedium)
        Text(database.relationMapText())
        if (active.size >= 2) {
            OutlinedTextField(
                value = relationName, onValueChange = { relationName = it },
                label = { Text("نام رابطه") },
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "نام رابطهٔ خاطره‌ها" },
            )
            Text("واسه ساخت رابطه، دو خاطره را انتخاب کن و دکمهٔ زیر را بزن.")
            Button(
                onClick = {
                    val ids = selectedIds.toList()
                    if (ids.size != 2) {
                        localStatus = "دقیقاً دو خاطره انتخاب کن."
                    } else {
                        try {
                            database.addRelation(ids[0], ids[1], relationName)
                            localStatus = "رابطهٔ خاطره‌ها ثبت شد."
                            selectedIds = emptySet(); refresh++
                        } catch (error: Exception) {
                            localStatus = error.message ?: "ثبت رابطه کامل نشد."
                        }
                    }
                },
                modifier = Modifier.semantics { contentDescription = "ساخت رابطه بین دو خاطرهٔ انتخاب‌شده" },
            ) { Text("ساخت رابطه") }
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
    SecureWindowEffect()
    val initial = remember { settings.load() }
    var provider by remember { mutableStateOf(initial.provider) }
    var accountId by remember { mutableStateOf(initial.accountId) }
    var endpoint by remember { mutableStateOf(initial.endpoint) }
    var model by remember {
        mutableStateOf(initial.model.ifBlank { ModelProviders.CLOUDFLARE_DEFAULT_MODEL })
    }
    var apiKey by remember { mutableStateOf("") }
    var fallbackEndpoint by remember { mutableStateOf(initial.fallbackEndpoint) }
    var fallbackModel by remember { mutableStateOf(initial.fallbackModel) }
    var fallbackApiKey by remember { mutableStateOf("") }
    var geminiApiKey by remember { mutableStateOf("") }
    var geminiModel by remember { mutableStateOf(initial.geminiModel) }
    var workerEndpoint by remember { mutableStateOf(initial.workerEndpoint) }
    var workerModel by remember { mutableStateOf(initial.workerModel) }
    var workerSecret by remember { mutableStateOf("") }
    var allowFallback by remember { mutableStateOf(initial.allowFallback) }
    var allowSensitiveMemories by remember { mutableStateOf(initial.allowSensitiveMemories) }
    var workerHostConfirmed by remember { mutableStateOf(false) }
    var localStatus by remember {
        mutableStateOf(
            when {
                initial.isConfigured -> "مدل تنظیم شده؛ مقدار کلیدها نمایش داده نمی‌شود و فقط هنگام ارسال، کلید لازم از حافظهٔ امن کوچک خوانده می‌شود."
                provider == ModelProviderId.PROTECTOR_WORKER -> "Worker Protector AI پیش‌فرض و آماده است؛ نشانی و مدل پر شده‌اند و فقط Secret خودت را در کارت امن وارد کن."
                provider == ModelProviderId.GOOGLE_GEMINI -> "Google AI Studio/Gemini با API key خودت فعال می‌شه."
                else -> "Cloudflare Workers AI مستقیم با Account ID و توکن خودت فعال می‌شه."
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
        Text("ارائه‌دهنده‌های مدل")
        ModelProviders.presets.forEach { preset ->
            val selected = provider == preset.id
            OutlinedButton(
                onClick = {
                    provider = preset.id
                    if (preset.id == ModelProviderId.CLOUDFLARE && model.isBlank()) {
                        model = preset.defaultModel
                    }
                    localStatus = preset.status
                },
                enabled = preset.usable,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        contentDescription = "${preset.title}. ${preset.status}" +
                            if (selected) " انتخاب شده." else ""
                    },
            ) {
                Text((if (selected) "انتخاب شده: " else "") + preset.title)
            }
            Text(preset.status)
        }
        Text("Worker Protector AI، ارائه‌دهندهٔ پیش‌فرض آماده")
        Text("نشانی Worker و مدل از قبل پر شده‌اند. فقط Secret خودت را در کارت امن وارد کن؛ مستقیم در حافظهٔ امن کوچک ذخیره می‌شود و در چت، حافظهٔ معمولی، مدل، گزارش یا GitHub نمی‌آید.")
        OutlinedTextField(
            value = workerEndpoint, onValueChange = { workerEndpoint = it },
            label = { Text("نشانی Worker Protector AI، از قبل پر شده") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "نشانی Worker Protector AI، از قبل پر شده" },
            singleLine = true,
        )
        OutlinedTextField(
            value = workerModel, onValueChange = { workerModel = it },
            label = { Text("مدل Worker Protector AI، از قبل پر شده") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "مدل Worker Protector AI، از قبل پر شده" },
            singleLine = true,
        )
        Text("کارت امن Secret مربوط به Worker Protector AI")
        OutlinedTextField(
            value = workerSecret, onValueChange = { workerSecret = it },
            label = { Text("Secret مربوط به Worker Protector AI، محرمانه") },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "کارت امن Secret مربوط به Worker Protector AI" },
            singleLine = true,
        )
        run {
            Text(
                "سهمیهٔ رایگان Cloudflare Workers AI روزانه ده هزار Neuron است؛ " +
                    "اگه تموم بشه، اپ روشن می‌گه سهمیه تموم شده و اگه جایگزین تنظیم کرده باشی خودکار سراغ اون می‌ره."
            )
            OutlinedTextField(
                value = accountId,
                onValueChange = { accountId = it },
                label = { Text("Account ID کلادفلر") },
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = "Account ID کلادفلر" },
                singleLine = true,
            )
            Text("کارت امن توکن Cloudflare")
            Text("توکن مستقیم در حافظهٔ امن کوچک ذخیره می‌شه؛ در چت، حافظهٔ معمولی، مدل یا گزارش نمی‌آد.")
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                label = { Text("توکن Cloudflare Workers AI، محرمانه") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = "کارت امن توکن Cloudflare Workers AI" },
                singleLine = true,
            )
        }
        Text("Google AI Studio/Gemini")
        Text("API key فقط در حافظهٔ امن کوچک ذخیره می‌شه و نمایش داده نمی‌شه.")
        OutlinedTextField(
            value = geminiModel,
            onValueChange = { geminiModel = it },
            label = { Text("نام مدل Gemini") },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "نام مدل Gemini" },
            singleLine = true,
        )
        OutlinedTextField(
            value = geminiApiKey,
            onValueChange = { geminiApiKey = it },
            label = { Text("API key گوگل AI Studio، محرمانه") },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "کارت امن API key گوگل AI Studio" },
            singleLine = true,
        )
        OutlinedTextField(
            value = model,
            onValueChange = { model = it },
            label = { Text("نام مدل Cloudflare") },
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "نام مدل Cloudflare" },
            singleLine = true,
        )
        Text("API سفارشی سازگار با OpenAI واسه fallback")
        Text("اگه ارائه‌دهندهٔ اصلی خطا بده یا سهمیه‌ش تموم بشه، fallback خودکار انجام می‌شه.")
        OutlinedTextField(
            value = fallbackEndpoint,
            onValueChange = { fallbackEndpoint = it },
            label = { Text("نشانی endpoint API سفارشی سازگار با OpenAI") },
            placeholder = { Text("https://.../v1") },
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "نشانی endpoint API سفارشی سازگار با OpenAI" },
            singleLine = true,
        )
        OutlinedTextField(
            value = fallbackModel,
            onValueChange = { fallbackModel = it },
            label = { Text("نام مدل API سفارشی سازگار با OpenAI") },
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "نام مدل API سفارشی سازگار با OpenAI" },
            singleLine = true,
        )
        OutlinedTextField(
            value = fallbackApiKey,
            onValueChange = { fallbackApiKey = it },
            label = { Text("کلید API سفارشی سازگار با OpenAI، اختیاری و محرمانه، فقط در حافظهٔ امن کوچک") },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "کلید API سفارشی سازگار با OpenAI، اختیاری و محرمانه، فقط در حافظهٔ امن کوچک" },
            singleLine = true,
        )
        Text("اجازه‌های جدا")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("fallback خودکار به ارائه‌دهنده‌های دیگر")
            Switch(
                checked = allowFallback,
                onCheckedChange = { allowFallback = it },
                modifier = Modifier.semantics { contentDescription = "اجازهٔ fallback خودکار به ارائه‌دهنده‌های دیگر" },
            )
        }
        Text("پیش‌فرض خاموش است؛ روشنش کنی، اگه ارائه‌دهندهٔ اصلی خطا بده پیام و حافظه‌های مجاز به ارائه‌دهندهٔ بعدی هم می‌رن.")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("فرستادن خاطره‌های حساس فعال به مدل")
            Switch(
                checked = allowSensitiveMemories,
                onCheckedChange = { allowSensitiveMemories = it },
                modifier = Modifier.semantics { contentDescription = "اجازهٔ فرستادن خاطره‌های حساس فعال به مدل" },
            )
        }
        Text("پیش‌فرض خاموش است؛ خاطرهٔ حساس و راز به مدل نمی‌رن.")
        Text(
            text = localStatus,
            modifier = Modifier.semantics {
                liveRegion = LiveRegionMode.Assertive
                contentDescription = localStatus
            },
        )
        Button(
            onClick = {
                try {
                    val workerHost = runCatching { java.net.URI(workerEndpoint.trim()).host.orEmpty().lowercase() }.getOrDefault("")
                    val defaultWorkerHost = java.net.URI(ModelProviders.PROTECTOR_WORKER_ENDPOINT).host.orEmpty().lowercase()
                    if (workerHost != defaultWorkerHost && !workerHostConfirmed) {
                        workerHostConfirmed = true
                        localStatus = "هشدار: میزبان Worker عوض شده و Secret به میزبان تازه فرستاده می‌شود. اگه مطمئنی، Secret همان میزبان را دوباره در کارت امن وارد کن و ذخیره را دوباره بزن."
                        return@Button
                    }
                    if (workerHost != defaultWorkerHost) {
                        require(workerSecret.isNotBlank()) { "واسه میزبان تازهٔ Worker، Secret همان میزبان را دوباره وارد کن." }
                    }
                    val config = ModelConfig(
                        endpoint = endpoint,
                        model = model,
                        apiKey = apiKey,
                        provider = provider,
                        accountId = accountId,
                        fallbackEndpoint = fallbackEndpoint,
                        fallbackModel = fallbackModel,
                        fallbackApiKey = fallbackApiKey,
                        geminiApiKey = geminiApiKey,
                        geminiModel = geminiModel,
                        workerEndpoint = workerEndpoint,
                        workerModel = workerModel,
                        workerSecret = workerSecret,
                        configuredProviders = initial.configuredProviders,
                        allowFallback = allowFallback,
                        allowSensitiveMemories = allowSensitiveMemories,
                    )
                    if (provider == ModelProviderId.PROTECTOR_WORKER) {
                        OpenAiCompatibleModelClient.workerChatUrl(workerEndpoint)
                        require(workerModel.isNotBlank()) { "مدل Worker Protector AI را وارد کن." }
                        require(workerSecret.isNotBlank() || ModelProviderId.PROTECTOR_WORKER in initial.configuredProviders) {
                            "Secret مربوط به Worker Protector AI را در کارت امن وارد کن."
                        }
                    } else if (provider == ModelProviderId.CLOUDFLARE) {
                        ModelProviders.cloudflareEndpoint(accountId)
                        require(apiKey.isNotBlank() || ModelProviderId.CLOUDFLARE in initial.configuredProviders) {
                            "توکن Cloudflare رو توی کارت امن وارد کن."
                        }
                    } else if (provider == ModelProviderId.GOOGLE_GEMINI) {
                        require(geminiApiKey.isNotBlank() || ModelProviderId.GOOGLE_GEMINI in initial.configuredProviders) {
                            "API key گوگل AI Studio رو توی کارت امن وارد کن."
                        }
                    } else if (provider == ModelProviderId.CUSTOM) {
                        OpenAiCompatibleModelClient.chatCompletionsUrl(fallbackEndpoint)
                        require(fallbackModel.isNotBlank()) { "نام مدل API سفارشی رو وارد کن." }
                    }
                    if (fallbackEndpoint.isNotBlank()) {
                        OpenAiCompatibleModelClient.chatCompletionsUrl(fallbackEndpoint)
                        require(fallbackModel.isNotBlank()) { "نام مدل جایگزین رو وارد کن." }
                    }
                    settings.save(config)
                    apiKey = ""; fallbackApiKey = ""; geminiApiKey = ""; workerSecret = ""
                    val reloaded = settings.load()
                    localStatus = if (reloaded.isConfigured) "تنظیمات مدل ذخیره شد و مدل واقعی تنظیم شده؛ ارائه‌دهنده: ${reloaded.provider.persianName}." else "تنظیمات ذخیره شد، ولی مدل واقعی هنوز تنظیم نشده؛ ارائه‌دهندهٔ انتخاب‌شده: ${reloaded.provider.persianName}. کلید یا Secret همان ارائه‌دهنده را وارد کن."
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
                geminiApiKey = ""
                fallbackApiKey = ""
                workerSecret = ""
                localStatus = "توکن و کلیدهای ذخیره‌شده حذف شدن."
                onStatus(localStatus)
            },
            modifier = Modifier.semantics { contentDescription = "حذف توکن و کلید مدل" },
        ) { Text("حذف توکن و کلید مدل") }
        Button(
            onClick = onBack,
            modifier = Modifier.semantics { contentDescription = "برگشت به گفت‌وگو" },
        ) { Text("برگشت به گفت‌وگو") }
    }
}
