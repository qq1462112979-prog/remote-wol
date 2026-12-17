package com.wolsender.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.RemoteViews
import android.widget.Toast
import com.wolsender.app.R
import com.wolsender.app.core.EmqxPublishClient
import com.wolsender.app.core.SenderConfigManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 零后台桌面一键唤醒小组件：
 * 点击时按当前激活设备预设的模式（EMQX 云端中转 或 公网直连）发一次请求，完毕即结束。
 */
class WakeWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (widgetId in appWidgetIds) {
            appWidgetManager.updateAppWidget(widgetId, buildRemoteViews(context))
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action != ACTION_WIDGET_WAKE) return

        val appContext = context.applicationContext
        val config = SenderConfigManager(appContext).load()
        if (!config.isComplete()) {
            showToast(appContext, "WoLSender：请先打开应用完成「${config.name}」的配置")
            return
        }

        val pendingResult = goAsync()
        showToast(appContext, "正在通过${config.mode.displayName}唤醒「${config.name}」...")

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            try {
                val result = EmqxPublishClient.sendWakeCommand(config)
                val message = when (result) {
                    is EmqxPublishClient.PublishResult.Success -> "✅ ${config.name}：${result.friendlyMessage}"
                    is EmqxPublishClient.PublishResult.Failure -> "❌ ${config.name}：${result.friendlyMessage}"
                }
                showToast(appContext, message)
            } catch (e: Exception) {
                showToast(appContext, "❌ 唤醒异常：${e.message ?: e.javaClass.simpleName}")
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun showToast(context: Context, text: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        const val ACTION_WIDGET_WAKE = "com.wolsender.app.action.WIDGET_WAKE"

        fun updateAllWidgets(context: Context) {
            val appWidgetManager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, WakeWidgetProvider::class.java)
            val ids = appWidgetManager.getAppWidgetIds(component)
            if (ids.isEmpty()) return
            val views = buildRemoteViews(context)
            for (id in ids) {
                appWidgetManager.updateAppWidget(id, views)
            }
        }

        private fun buildRemoteViews(context: Context): RemoteViews {
            val active = SenderConfigManager(context).load()
            val views = RemoteViews(context.packageName, R.layout.widget_wake)
            views.setTextViewText(R.id.tvWidgetTitle, "唤醒 · ${active.name}")
            views.setTextViewText(R.id.tvWidgetSubtitle, active.mode.displayName)

            val clickIntent = Intent(context, WakeWidgetProvider::class.java).apply {
                action = ACTION_WIDGET_WAKE
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                0,
                clickIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widgetRoot, pendingIntent)
            return views
        }
    }
}
