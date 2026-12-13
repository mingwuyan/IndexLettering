package com.example.indexlettering

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * 批量任务前台服务：任务期间显示常驻通知，把进程提升为前台优先级，
 * 避免切到后台后被系统冻结/回收导致任务中断。
 */
class BatchForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "批量任务进行中，请勿关闭应用"
        startForeground(NOTIFICATION_ID, buildNotification(applicationContext, text))
        // 被系统杀死后不自动重建：批量任务随 Activity 的后台线程，重建服务无意义。
        return START_NOT_STICKY
    }

    companion object {
        const val CHANNEL_ID = "batch_task"
        const val NOTIFICATION_ID = 20240613
        const val EXTRA_TEXT = "batch_text"

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    val channel = NotificationChannel(
                        CHANNEL_ID, "批量任务进度", NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "批量识别、擦除、翻译、导出期间的常驻进度通知"
                        setSound(null, null)
                    }
                    nm.createNotificationChannel(channel)
                }
            }
        }

        fun buildNotification(context: Context, text: String): Notification {
            val open = Intent(context, BrowseActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                context, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_notify)
                .setContentTitle("索引嵌字 · 批量任务")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(pi)
                .build()
        }

        /** 更新常驻通知文字（进度）。context 应传 applicationContext。 */
        fun update(context: Context, text: String) {
            ensureChannel(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            try {
                nm.notify(NOTIFICATION_ID, buildNotification(context, text))
            } catch (_: Throwable) {
                // 未授予通知权限的 ROM 上 notify 可能失败，忽略即可，不影响前台服务本身。
            }
        }

        fun start(context: Context, text: String) {
            ensureChannel(context.applicationContext)
            val intent = Intent(context, BatchForegroundService::class.java).apply {
                putExtra(EXTRA_TEXT, text)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BatchForegroundService::class.java))
        }
    }
}
