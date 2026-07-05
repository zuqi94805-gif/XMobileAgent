package com.xmobile.agent.util

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import com.xmobile.agent.R

/**
 * 任务执行过程实时通知：在 App 退到后台时也能看到当前步骤。
 */
class AgentExecutionNotifier(context: Context) {

    companion object {
        private const val CHANNEL_ID = "agent_execution"
        private const val NOTIFICATION_ID = 1002
        private const val MAX_LINES = 8
    }

    private val appContext = context.applicationContext
    private val notificationManager =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val recentLines = ArrayDeque<String>(MAX_LINES)
    private var instruction: String = ""

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                appContext.getString(R.string.agent_notification_channel),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = appContext.getString(R.string.agent_notification_channel_desc)
                setShowBadge(true)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    fun start(instruction: String) {
        this.instruction = instruction
        recentLines.clear()
        pushLine("指令: $instruction")
        notify("执行中", ongoing = true)
    }

    fun update(message: String) {
        val line = simplify(message) ?: return
        pushLine(line)
        notify(line, ongoing = true)
    }

    fun finish(success: Boolean, summary: String) {
        pushLine(if (success) "✓ $summary" else "✗ $summary")
        notify(
            title = if (success) "任务完成" else "任务失败",
            ongoing = false,
            autoCancel = true
        )
    }

    fun cancel() {
        notificationManager.cancel(NOTIFICATION_ID)
    }

    private fun pushLine(line: String) {
        if (recentLines.size >= MAX_LINES) {
            recentLines.removeFirst()
        }
        recentLines.addLast(line)
    }

    /** 过滤过长的 OCR 明细，通知里只保留关键步骤 */
    private fun simplify(message: String): String? {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("    「")) return null
        if (trimmed.startsWith("    …")) return null
        if (trimmed.length > 120) return trimmed.take(117) + "…"
        return trimmed
    }

    private fun notify(title: String, ongoing: Boolean, autoCancel: Boolean = false) {
        val inboxStyle = NotificationCompat.InboxStyle()
            .setBigContentTitle(
                if (instruction.isNotEmpty()) instruction else appContext.getString(R.string.app_name)
            )
        for (line in recentLines) {
            inboxStyle.addLine(line)
        }

        val latest = recentLines.lastOrNull() ?: title
        val builder = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("${appContext.getString(R.string.app_name)} · $title")
            .setContentText(latest)
            .setStyle(inboxStyle)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(autoCancel)

        notificationManager.notify(NOTIFICATION_ID, builder.build())
    }
}
