package com.wolrelay.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.wolrelay.app.MainActivity
import com.wolrelay.app.R
import com.wolrelay.app.core.ConfigManager
import com.wolrelay.app.core.LogBus
import com.wolrelay.app.core.MqttManager
import com.wolrelay.app.core.WolSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

class WolRelayService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var notificationManager: NotificationManager
    private lateinit var connectivityManager: ConnectivityManager

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var mqttManager: MqttManager? = null
    private var networkCallbackRegistered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (hasInternetCapability()) {
                mqttManager?.onNetworkAvailable()
            }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                mqttManager?.onNetworkAvailable()
            }
        }

        override fun onLost(network: Network) {
            if (!hasInternetCapability()) {
                mqttManager?.onNetworkLost()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        createNotificationChannel()
        acquireLocks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            LogBus.i("收到停止服务指令")
            stopSelf()
            return START_NOT_STICKY
        }

        // 启动后第一时间进入前台状态，避免 Android 8+ 前台服务超时异常
        startForeground(NOTIFICATION_ID, buildNotification(LogBus.ConnectionState.CONNECTING.displayName))

        val configManager = ConfigManager(this)
        val config = configManager.load()
        val validationError = config.validateForService()
        if (validationError != null) {
            LogBus.e("无法启动中继服务：$validationError")
            stopSelf()
            return START_NOT_STICKY
        }

        LogBus.setServiceRunning(true)
        registerNetworkCallbackIfNeeded()

        // 支持重新保存配置后热重启 MQTT 连接
        mqttManager?.stop()
        val clientId = configManager.getOrCreateClientId()
        val manager = MqttManager(
            config = config,
            clientId = clientId,
            scope = serviceScope,
            initialNetworkAvailable = hasInternetCapability(),
            onStateChanged = { state ->
                LogBus.setConnectionState(state)
                updateNotification(state.displayName)
            },
            onWakeTriggered = { _, _ ->
                val result = WolSender.sendWakeOnLan(config.targetMac)
                if (result.isSuccess) {
                    LogBus.i(
                        "WoL 魔术包已发送: MAC=${result.cleanedMac}, 目标=${result.targets.joinToString()}, 共 ${result.packetsSent} 包"
                    )
                } else {
                    LogBus.e("WoL 魔术包发送失败: ${result.errors.joinToString("; ")}")
                }
                if (result.errors.isNotEmpty() && result.isSuccess) {
                    LogBus.w("部分广播目标发送异常: ${result.errors.joinToString("; ")}")
                }
            }
        )
        mqttManager = manager
        manager.start()

        return START_STICKY
    }

    override fun onDestroy() {
        unregisterNetworkCallbackIfNeeded()
        mqttManager?.stop()
        mqttManager = null
        serviceScope.cancel()
        releaseLocks()
        LogBus.setServiceRunning(false)
        LogBus.setConnectionState(LogBus.ConnectionState.STOPPED)
        LogBus.i("WoLRelay 前台服务已停止")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireLocks() {
        try {
            val powerManager = getSystemService(PowerManager::class.java)
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                WAKE_LOCK_TAG
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            LogBus.e("获取 PARTIAL_WAKE_LOCK 失败", e)
        }

        try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifiManager.createWifiLock(lockMode, WIFI_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            LogBus.e("获取 WifiLock 失败", e)
        }
    }

    private fun releaseLocks() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        } finally {
            wakeLock = null
        }

        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        } finally {
            wifiLock = null
        }
    }

    private fun registerNetworkCallbackIfNeeded() {
        if (networkCallbackRegistered) return
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            connectivityManager.registerNetworkCallback(request, networkCallback)
            networkCallbackRegistered = true
        } catch (e: Exception) {
            LogBus.e("注册网络状态监听失败", e)
        }
    }

    private fun unregisterNetworkCallbackIfNeeded() {
        if (!networkCallbackRegistered) return
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
        } finally {
            networkCallbackRegistered = false
        }
    }

    private fun hasInternetCapability(): Boolean {
        val activeNetwork = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText("MQTT 状态：$statusText")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun updateNotification(statusText: String) {
        if (!LogBus.serviceRunning.value) return
        try {
            notificationManager.notify(NOTIFICATION_ID, buildNotification(statusText))
        } catch (_: Exception) {
        }
    }

    companion object {
        const val ACTION_START = "com.wolrelay.app.action.START"
        const val ACTION_STOP = "com.wolrelay.app.action.STOP"

        private const val CHANNEL_ID = "wol_relay_channel"
        private const val NOTIFICATION_ID = 1001
        private const val WAKE_LOCK_TAG = "WoLRelay::MqttWakeLock"
        private const val WIFI_LOCK_TAG = "WoLRelay::MqttWifiLock"

        fun start(context: Context) {
            val intent = Intent(context, WolRelayService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, WolRelayService::class.java).apply {
                action = ACTION_STOP
            }
            context.stopService(intent)
        }
    }
}
