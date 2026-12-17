package com.wolrelay.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.wolrelay.app.core.ConfigManager
import com.wolrelay.app.core.LogBus

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) {
            return
        }

        val config = ConfigManager(context).load()
        if (!config.autoStart) {
            LogBus.i("开机自启已关闭，跳过自动启动")
            return
        }

        if (!config.isMinimumConfigValid()) {
            LogBus.w("开机自启跳过：尚未配置有效的 EMQX 或公网直连通道及受控设备")
            return
        }

        LogBus.i("检测到设备开机，正在自动启动 WoLRelayService")
        WolRelayService.start(context)
    }
}
