package com.deerflow.app.data.background

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.deerflow.app.R
import com.deerflow.app.data.schedule.ScheduleAlert
import com.deerflow.app.data.schedule.ScheduleDelivery
import com.deerflow.app.ui.MainActivity

/** Notifications contain status only: no prompts, tool arguments, outputs, or credentials. */
class TaskNotifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    init {
        manager.createNotificationChannel(NotificationChannel(PROGRESS_CHANNEL, "后台任务连接", NotificationManager.IMPORTANCE_LOW).apply {
            description = "显示后台连接与任务同步状态"
        })
        manager.createNotificationChannel(NotificationChannel(EVENT_CHANNEL, "任务完成与待处理提醒", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "任务结束、需要授权或输入时提醒"
        })
        manager.createNotificationChannel(NotificationChannel(SCHEDULE_CHANNEL, "定时任务通知", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "提醒定时任务的执行结果，点按返回原会话或执行历史"
            enableVibration(true)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        })
    }

    private fun openApp() = PendingIntent.getActivity(context, 0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun builder(channel: String, destination: PendingIntent = openApp()) = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_task_notification)
        .setContentIntent(destination)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setShowWhen(false)

    fun progress(work: BackgroundWork, connected: Boolean, keepAlive: Boolean = false): Notification {
        val pause = PendingIntent.getService(context, 1,
            Intent(context, BackgroundConnectionService::class.java).setAction(BackgroundConnectionService.ACTION_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val contentText = when {
            !connected -> if (work.hasWork) "连接正在恢复，服务器任务继续执行" else "连接正在恢复，稍后继续后台同步"
            work.hasWork -> work.progressText
            keepAlive -> "已开启后台保活，正在静默同步会话消息"
            else -> work.progressText
        }
        return builder(PROGRESS_CHANNEL)
            .setContentTitle("DeerFlow · 后台接收中")
            .setContentText(contentText)
            .setSubText("暂停接收不会停止服务器任务")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "暂停后台接收", pause)
            .build()
    }

    fun updateProgress(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        manager.notify(PROGRESS_ID, notification)
    }

    fun event(sessionId: String, needsAttention: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        manager.notify(sessionId, EVENT_ID, builder(EVENT_CHANNEL)
            .setContentTitle(if (needsAttention) "DeerFlow · 任务需要处理" else "DeerFlow · 任务已结束")
            .setContentText(if (needsAttention) "有任务等待授权或输入，点此返回应用" else "点此查看执行结果")
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setOnlyAlertOnce(needsAttention)
            .build())
    }

    fun scheduleEnabled(): Boolean = manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(SCHEDULE_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    fun testSchedule(): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        if (!scheduleEnabled()) return false
        manager.notify(TEST_ID, builder(SCHEDULE_CHANNEL)
            .setContentTitle("DeerFlow · 定时任务通知测试")
            .setContentText("通知渠道可用。此测试不会执行定时任务。")
            .setAutoCancel(true)
            .build())
        return true
    }

    internal fun schedule(alert: ScheduleAlert, delivery: ScheduleDelivery): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        if (!scheduleEnabled()) return false
        val tag = "schedule/${alert.profileKey}/${delivery.messageId}"
        val intent = Intent(context, MainActivity::class.java)
            .setAction(OPEN_SCHEDULE)
            .setIdentifier(tag)
            .putExtra(PROFILE, alert.profileKey)
            .putExtra(THREAD, alert.threadId)
            .putExtra(SOURCE, alert.sourceSessionId)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val destination = PendingIntent.getActivity(context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val title = when (delivery.status) {
            "completed" -> "定时任务已完成"
            "failed" -> "定时任务执行失败"
            "needs_attention" -> "定时任务需要处理"
            "skipped" -> "定时任务已跳过"
            "unknown" -> "定时任务结果待确认"
            else -> "定时任务有新结果"
        }
        val destinationText = when {
            alert.pending -> "会话空闲后将显示结果"
            alert.threadId != null -> "点此返回原会话"
            alert.sourceSessionId != null -> "点此查看结果"
            else -> "点此查看执行历史"
        }
        val name = delivery.scheduleName.lineSequence().first().trim().take(64)
        val public = builder(SCHEDULE_CHANNEL, destination)
            .setContentTitle("DeerFlow · 定时任务有新结果")
            .setContentText("解锁后查看")
            .build()
        manager.notify(tag, SCHEDULE_ID, builder(SCHEDULE_CHANNEL, destination)
            .setContentTitle("DeerFlow · $title")
            .setContentText(if (name.isEmpty()) destinationText else "$name · $destinationText")
            .setPublicVersion(public)
            .setShowWhen(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .build())
        return true
    }

    companion object {
        private const val OPEN_SCHEDULE = "com.deerflow.app.OPEN_SCHEDULE"
        private const val PROFILE = "schedule_profile"
        private const val THREAD = "schedule_thread"
        private const val SOURCE = "schedule_source"

        fun scheduleAlert(intent: Intent?): ScheduleAlert? {
            if (intent?.action != OPEN_SCHEDULE) return null
            val profile = intent.getStringExtra(PROFILE)?.takeIf { it.isNotBlank() } ?: return null
            return ScheduleAlert(profile, intent.getStringExtra(THREAD), sourceSessionId = intent.getStringExtra(SOURCE))
        }

        const val PROGRESS_ID = 4101
        private const val EVENT_ID = 4102
        private const val SCHEDULE_ID = 4103
        private const val TEST_ID = 4104
        const val SCHEDULE_CHANNEL = "deerflow_schedule_results"
        private const val PROGRESS_CHANNEL = "deerflow_background_connection"
        private const val EVENT_CHANNEL = "deerflow_task_events"
    }
}
