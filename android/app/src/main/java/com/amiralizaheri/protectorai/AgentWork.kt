package com.amiralizaheri.protectorai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import java.util.concurrent.Executors

/** صف ماندگار با JobScheduler اندروید و سرویس پیش‌زمینه اجرا می‌شود؛ وابستگی بیرونی تازه لازم نیست. */
object AgentWorkScheduler {
    fun enqueue(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val job = JobInfo.Builder(4101, ComponentName(context, AgentQueueJobService::class.java))
            .setMinimumLatency(0)
            .setOverrideDeadline(15 * 60 * 1000L)
            .setPersisted(true)
            .build()
        scheduler.schedule(job)
    }
}

class AgentQueueJobService : JobService() {
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var stopped = false

    override fun onStartJob(params: JobParameters?): Boolean {
        stopped = false
        executor.execute {
            try {
                processQueue(this)
            } finally {
                if (!stopped) jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        stopped = true
        return true
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }
}

internal fun processQueue(context: Context) {
    val database = ProtectorDatabase(context)
    val engine = AgentEngine(context, database)
    val prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE)
    val autoContinue = prefs.getBoolean("auto_continue", false)
    var processed = 0
    while (database.nextQueued() != null && processed < 10) {
        val before = database.nextQueued()
        engine.processNextQueued(privateMode = false)
        processed++
        if (!autoContinue || before?.status == "نیازمند ادامه") break
    }
}

class AgentForegroundService : Service() {
    private val executor = Executors.newSingleThreadExecutor()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(41, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(41, notification)
        }
        executor.execute {
            try {
                processQueue(this)
            } finally {
                stopSelf(startId)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    "protector-agent",
                    "اجرای Protector AI",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { description = "وضعیت صف و اجرای طولانی Protector AI" }
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, "protector-agent")
        } else {
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Protector AI در حال اجراست")
            .setContentText("صف کارها در حال بررسی است؛ واسه توقف، اپ را باز کن.")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()
    }
}
