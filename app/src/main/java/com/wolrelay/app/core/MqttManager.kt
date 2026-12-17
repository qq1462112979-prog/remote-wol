package com.wolrelay.app.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 基于 Paho 纯 Java MqttAsyncClient 的出站 MQTTS 管理器：
 * - 强制 ssl:// + TLS 主机名校验 + MemoryPersistence + cleanSession = true + KeepAlive = 45s
 * - 支持同时订阅多个已启用设备预设的 Topic，并复用共享的 PayloadVerifier 验签与防重放
 * - 自研协程指数退避重连（2s -> 5s -> 15s -> 30s -> 60s）
 */
class MqttManager(
    private val config: RelayConfig,
    private val clientId: String,
    private val scope: CoroutineScope,
    private val initialNetworkAvailable: Boolean,
    private val deviceVerifiers: Map<String, PayloadVerifier>,
    private val onStateChanged: (LogBus.ConnectionState) -> Unit,
    private val onWakeTriggered: suspend (device: DevicePreset, ts: Long, nonce: String) -> Unit
) {
    private val mqttDevices: List<DevicePreset> = config.enabledDevices()
        .filter { it.topic.isNotBlank() && it.hmacSecret.isNotBlank() }

    private val running = AtomicBoolean(false)
    private val networkAvailable = AtomicBoolean(initialNetworkAvailable)

    private val reconnectSignals = Channel<Boolean>(Channel.CONFLATED)

    @Volatile
    private var currentClient: MqttAsyncClient? = null

    @Volatile
    private var activeDisconnectSignal: CompletableDeferred<Throwable?>? = null

    private var connectionLoopJob: Job? = null

    fun start() {
        if (!running.compareAndSet(false, true)) {
            return
        }
        connectionLoopJob = scope.launch(Dispatchers.IO) {
            runConnectionLoop()
        }
    }

    fun onNetworkAvailable() {
        val wasDown = !networkAvailable.getAndSet(true)
        if (!running.get()) return
        if (wasDown) {
            LogBus.i("[MQTT] 检测到网络恢复，重置退避计时并立即重连")
        }
        val client = currentClient
        if (client == null || !client.isConnected) {
            reconnectSignals.trySend(true)
        }
    }

    fun onNetworkLost() {
        val wasUp = networkAvailable.getAndSet(false)
        if (!running.get()) return
        if (wasUp) {
            LogBus.w("[MQTT] 当前无可用网络连接，等待网络恢复...")
            onStateChanged(LogBus.ConnectionState.NETWORK_UNAVAILABLE)
            activeDisconnectSignal?.complete(IllegalStateException("网络已断开"))
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) {
            return
        }
        activeDisconnectSignal?.complete(null)
        connectionLoopJob?.cancel()
        connectionLoopJob = null
        reconnectSignals.close()
        closeClientQuietly(currentClient)
        currentClient = null
        onStateChanged(LogBus.ConnectionState.STOPPED)
    }

    private suspend fun runConnectionLoop() {
        var backoffIndex = 0

        while (running.get() && scope.isActive) {
            if (!networkAvailable.get()) {
                onStateChanged(LogBus.ConnectionState.NETWORK_UNAVAILABLE)
                val received = reconnectSignals.receiveCatching().getOrNull() ?: break
                if (received) {
                    backoffIndex = 0
                }
                continue
            }

            onStateChanged(
                if (backoffIndex == 0) LogBus.ConnectionState.CONNECTING
                else LogBus.ConnectionState.RECONNECTING
            )

            val disconnectDeferred = CompletableDeferred<Throwable?>()
            activeDisconnectSignal = disconnectDeferred

            try {
                connectAndSubscribe(disconnectDeferred)
                backoffIndex = 0
                onStateChanged(LogBus.ConnectionState.CONNECTED)
                val topicsSummary = mqttDevices.map { it.topic.trim() }.distinct().joinToString()
                LogBus.i("[MQTT] 已连接并订阅 ${mqttDevices.size} 个设备频道: $topicsSummary (QoS 1)")

                val cause = disconnectDeferred.await()
                if (!running.get()) break

                if (!networkAvailable.get()) {
                    LogBus.w("[MQTT] 连接因网络断开而终止")
                    continue
                }
                LogBus.w("[MQTT] 连接断开: ${cause?.message ?: "未知原因"}")
            } catch (e: Exception) {
                if (!running.get()) break
                LogBus.e("[MQTT] 连接或订阅失败", e)
            } finally {
                activeDisconnectSignal = null
                closeClientQuietly(currentClient)
                currentClient = null
            }

            if (!running.get()) break
            if (!networkAvailable.get()) {
                onStateChanged(LogBus.ConnectionState.NETWORK_UNAVAILABLE)
                continue
            }

            val delayMs = BACKOFF_DELAYS_MS[backoffIndex]
            backoffIndex = (backoffIndex + 1).coerceAtMost(BACKOFF_DELAYS_MS.lastIndex)
            onStateChanged(LogBus.ConnectionState.RECONNECTING)
            LogBus.i("[MQTT] 将在 ${delayMs / 1000} 秒后尝试重连...")

            val resetRequested = withTimeoutOrNull(delayMs) {
                reconnectSignals.receiveCatching().getOrNull()
            }
            if (resetRequested == true) {
                backoffIndex = 0
            }
        }
    }

    private suspend fun connectAndSubscribe(disconnectSignal: CompletableDeferred<Throwable?>) {
        val topics = mqttDevices.map { it.topic.trim() }.distinct()
        require(topics.isNotEmpty()) { "没有可订阅的设备 Topic" }

        val host = config.brokerHost.trim()
        val serverUri = "ssl://$host:${config.brokerPort}"
        LogBus.i("[MQTT] 正在连接 $serverUri (clientId=$clientId)...")

        val client = MqttAsyncClient(serverUri, clientId, MemoryPersistence())
        currentClient = client

        client.setCallback(object : MqttCallback {
            override fun connectionLost(cause: Throwable?) {
                disconnectSignal.complete(cause)
            }

            override fun messageArrived(topic: String?, message: MqttMessage?) {
                handleIncomingMessage(topic, message)
            }

            override fun deliveryComplete(token: IMqttDeliveryToken?) {
                // 接收端仅订阅
            }
        })

        val options = MqttConnectOptions().apply {
            isCleanSession = true
            isAutomaticReconnect = false
            keepAliveInterval = KEEP_ALIVE_SECONDS
            connectionTimeout = CONNECT_TIMEOUT_SECONDS
            isHttpsHostnameVerificationEnabled = true
            socketFactory = createTlsSocketFactory()
            if (config.username.isNotBlank()) {
                userName = config.username.trim()
                password = config.password.toCharArray()
            }
        }

        awaitToken { listener -> client.connect(options, null, listener) }
        val topicArray = topics.toTypedArray()
        val qosArray = IntArray(topicArray.size) { SUBSCRIBE_QOS }
        awaitToken { listener -> client.subscribe(topicArray, qosArray, null, listener) }
    }

    private fun handleIncomingMessage(topic: String?, message: MqttMessage?) {
        if (message == null) return

        if (message.isRetained) {
            LogBus.w("[MQTT] 安全拦截：丢弃 Retained 保留消息 (topic=${topic.orEmpty()})")
            return
        }

        val incomingTopic = topic.orEmpty().trim()
        val candidates = mqttDevices.filter { it.topic.trim() == incomingTopic }
        if (candidates.isEmpty()) {
            LogBus.w("[MQTT] 收到未匹配到设备的消息 (topic=$incomingTopic)，已忽略")
            return
        }

        val payload = String(message.payload, StandardCharsets.UTF_8)
        var lastFailure: VerifyResult? = null

        for (device in candidates) {
            val verifier = deviceVerifiers[device.id] ?: continue
            when (val result = verifier.verify(payload)) {
                is VerifyResult.Valid -> {
                    LogBus.i("[MQTT][${device.name}] 验签通过 (ts=${result.ts}, nonce=${result.nonce})，准备发送 WoL")
                    scope.launch(Dispatchers.IO) {
                        try {
                            onWakeTriggered(device, result.ts, result.nonce)
                        } catch (e: Exception) {
                            LogBus.e("[MQTT][${device.name}] 触发 WoL 发包异常", e)
                        }
                    }
                    return
                }

                else -> {
                    lastFailure = result
                }
            }
        }

        when (val failure = lastFailure) {
            is VerifyResult.Expired -> {
                LogBus.w("[MQTT] 安全拦截：时间戳超出允许窗口 (偏差 ${failure.diffSeconds} 秒)")
            }
            is VerifyResult.Replayed -> {
                LogBus.w("[MQTT] 安全拦截：检测到重放攻击，已拒绝 (sig=${failure.sig.take(12)}...)")
            }
            is VerifyResult.InvalidSignature -> {
                LogBus.w("[MQTT] 安全拦截：${failure.reason}")
            }
            is VerifyResult.InvalidFormat -> {
                LogBus.w("[MQTT] 消息格式非法，已丢弃：${failure.reason}")
            }
            else -> {
                LogBus.w("[MQTT] 消息校验未通过，已丢弃")
            }
        }
    }

    private suspend fun awaitToken(action: (IMqttActionListener) -> IMqttToken) {
        withContext(Dispatchers.IO) {
            suspendCancellableCoroutine<Unit> { cont ->
                try {
                    action(object : IMqttActionListener {
                        override fun onSuccess(asyncActionToken: IMqttToken?) {
                            if (cont.isActive) {
                                cont.resume(Unit)
                            }
                        }

                        override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                            if (cont.isActive) {
                                cont.resumeWithException(
                                    exception ?: IllegalStateException("MQTT 操作失败")
                                )
                            }
                        }
                    })
                } catch (e: Throwable) {
                    if (cont.isActive) {
                        cont.resumeWithException(e)
                    }
                }
            }
        }
    }

    private fun closeClientQuietly(client: MqttAsyncClient?) {
        if (client == null) return
        try {
            if (client.isConnected) {
                client.disconnectForcibly(500, 500)
            }
        } catch (_: Exception) {
        }
        try {
            client.close(true)
        } catch (_: Exception) {
        }
    }

    private fun createTlsSocketFactory(): SSLSocketFactory {
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, null, null)
        return sslContext.socketFactory
    }

    companion object {
        private const val KEEP_ALIVE_SECONDS = 45
        private const val CONNECT_TIMEOUT_SECONDS = 15
        private const val SUBSCRIBE_QOS = 1
        private val BACKOFF_DELAYS_MS = longArrayOf(
            2_000L,
            5_000L,
            15_000L,
            30_000L,
            60_000L
        )
    }
}
