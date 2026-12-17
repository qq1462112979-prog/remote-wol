package com.wolrelay.app.core

import android.content.Context
import java.util.UUID

data class RelayConfig(
    val brokerHost: String = "",
    val brokerPort: Int = DEFAULT_BROKER_PORT,
    val username: String = "",
    val password: String = "",
    val topic: String = "",
    val hmacSecret: String = "",
    val targetMac: String = "",
    val autoStart: Boolean = true
) {
    /**
     * 开机自启必填项校验（Host、Topic、MAC 非空）。
     */
    fun isMinimumConfigValid(): Boolean {
        return brokerHost.isNotBlank() && topic.isNotBlank() && targetMac.isNotBlank()
    }

    /**
     * 启动服务前的完整表单校验，合法返回 null，否则返回中文错误提示。
     */
    fun validateForService(): String? {
        if (brokerHost.isBlank()) return "请填写 MQTT Broker 主机地址"
        if (brokerPort !in 1..65535) return "Broker 端口必须在 1 ~ 65535 之间"
        if (topic.isBlank()) return "请填写订阅 Topic"
        if (hmacSecret.isBlank()) return "请填写 HMAC 签名密钥"
        if (!WolSender.isValidMac(targetMac)) return "目标 MAC 地址格式无效（示例：AA:BB:CC:DD:EE:FF）"
        return null
    }

    companion object {
        const val DEFAULT_BROKER_PORT = 8883
    }
}

class ConfigManager(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): RelayConfig {
        return RelayConfig(
            brokerHost = prefs.getString(KEY_BROKER_HOST, "").orEmpty(),
            brokerPort = prefs.getInt(KEY_BROKER_PORT, RelayConfig.DEFAULT_BROKER_PORT),
            username = prefs.getString(KEY_USERNAME, "").orEmpty(),
            password = prefs.getString(KEY_PASSWORD, "").orEmpty(),
            topic = prefs.getString(KEY_TOPIC, "").orEmpty(),
            hmacSecret = prefs.getString(KEY_HMAC_SECRET, "").orEmpty(),
            targetMac = prefs.getString(KEY_TARGET_MAC, "").orEmpty(),
            autoStart = prefs.getBoolean(KEY_AUTO_START, true)
        )
    }

    fun save(config: RelayConfig) {
        prefs.edit()
            .putString(KEY_BROKER_HOST, config.brokerHost.trim())
            .putInt(KEY_BROKER_PORT, config.brokerPort)
            .putString(KEY_USERNAME, config.username.trim())
            .putString(KEY_PASSWORD, config.password)
            .putString(KEY_TOPIC, config.topic.trim())
            .putString(KEY_HMAC_SECRET, config.hmacSecret)
            .putString(KEY_TARGET_MAC, config.targetMac.trim())
            .putBoolean(KEY_AUTO_START, config.autoStart)
            .apply()
    }

    fun getOrCreateClientId(): String {
        val existing = prefs.getString(KEY_CLIENT_ID, null)
        if (!existing.isNullOrBlank()) {
            return existing
        }
        val generated = "wolrelay_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        prefs.edit().putString(KEY_CLIENT_ID, generated).apply()
        return generated
    }

    companion object {
        private const val PREFS_NAME = "wol_relay_prefs"
        private const val KEY_BROKER_HOST = "brokerHost"
        private const val KEY_BROKER_PORT = "brokerPort"
        private const val KEY_USERNAME = "username"
        private const val KEY_PASSWORD = "password"
        private const val KEY_TOPIC = "topic"
        private const val KEY_HMAC_SECRET = "hmacSecret"
        private const val KEY_TARGET_MAC = "targetMac"
        private const val KEY_AUTO_START = "autoStart"
        private const val KEY_CLIENT_ID = "mqttClientId"
    }
}
