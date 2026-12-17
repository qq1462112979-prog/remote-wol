package com.wolrelay.app.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 单个受控电脑预设：包含独立设备名、MQTT 订阅暗号 Topic、HMAC 签名密钥与目标 MAC。
 */
data class DevicePreset(
    val id: String = generateId(),
    val name: String = DEFAULT_NAME,
    val topic: String = "",
    val hmacSecret: String = "",
    val targetMac: String = "",
    val enabled: Boolean = true
) {
    fun isReadyForMqtt(): Boolean {
        return enabled && topic.isNotBlank() && hmacSecret.isNotBlank() && WolSender.isValidMac(targetMac)
    }

    fun isReadyForDirect(): Boolean {
        return enabled && hmacSecret.isNotBlank() && WolSender.isValidMac(targetMac)
    }

    companion object {
        const val DEFAULT_NAME = "默认电脑"

        fun generateId(): String = "dev_${UUID.randomUUID().toString().replace("-", "").take(8)}"
    }
}

data class RelayConfig(
    // EMQX 云端中转服务端配置（默认启用，100% 兼容旧版行为）
    val mqttEnabled: Boolean = true,
    val brokerHost: String = "",
    val brokerPort: Int = DEFAULT_BROKER_PORT,
    val username: String = "",
    val password: String = "",

    // 公网直连 HTTP 监听配置（独立保存，默认关闭）
    val directEnabled: Boolean = false,
    val directPort: Int = DEFAULT_DIRECT_PORT,

    // 多设备预设列表与当前界面选中项
    val devices: List<DevicePreset> = listOf(DevicePreset()),
    val selectedDeviceId: String = devices.firstOrNull()?.id.orEmpty(),

    // 通用配置
    val autoStart: Boolean = true
) {
    // 兼容旧版单设备字段快捷属性（指向当前选中设备或首个设备）
    val activeDevice: DevicePreset
        get() = devices.firstOrNull { it.id == selectedDeviceId }
            ?: devices.firstOrNull()
            ?: DevicePreset()

    val topic: String get() = activeDevice.topic
    val hmacSecret: String get() = activeDevice.hmacSecret
    val targetMac: String get() = activeDevice.targetMac

    fun enabledDevices(): List<DevicePreset> = devices.filter { it.enabled }

    /**
     * 开机自启必填项校验：至少开启一种通道且对应配置有效。
     */
    fun isMinimumConfigValid(): Boolean {
        val enabledList = enabledDevices()
        if (enabledList.isEmpty()) return false

        val mqttOk = mqttEnabled &&
            brokerHost.isNotBlank() &&
            brokerPort in 1..65535 &&
            enabledList.any { it.topic.isNotBlank() && it.targetMac.isNotBlank() }

        val directOk = directEnabled &&
            directPort in 1..65535 &&
            enabledList.any { it.hmacSecret.isNotBlank() && it.targetMac.isNotBlank() }

        return mqttOk || directOk
    }

    /**
     * 启动服务前的完整校验，合法返回 null，否则返回中文错误提示。
     */
    fun validateForService(): String? {
        if (!mqttEnabled && !directEnabled) {
            return "请至少开启「EMQX 云端中转」或「公网直连监听」其中一种接收模式"
        }

        val enabledList = enabledDevices()
        if (enabledList.isEmpty()) {
            return "请至少启用 1 个目标设备预设"
        }

        for (device in enabledList) {
            if (device.hmacSecret.isBlank()) {
                return "设备「${device.name}」未填写 HMAC 签名密钥"
            }
            if (!WolSender.isValidMac(device.targetMac)) {
                return "设备「${device.name}」的目标 MAC 地址格式无效"
            }
        }

        if (mqttEnabled) {
            if (brokerHost.isBlank()) return "已启用 EMQX 中转，请填写 Broker 主机地址"
            if (brokerPort !in 1..65535) return "MQTT Broker 端口必须在 1 ~ 65535 之间"
            if (enabledList.none { it.topic.isNotBlank() }) {
                return "已启用 EMQX 中转，请至少为 1 个已启用设备填写订阅 Topic"
            }
        }

        if (directEnabled) {
            if (directPort !in 1..65535) return "公网直连监听端口必须在 1 ~ 65535 之间"
        }

        return null
    }

    companion object {
        const val DEFAULT_BROKER_PORT = 8883
        const val DEFAULT_DIRECT_PORT = 19009
    }
}

class ConfigManager(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): RelayConfig {
        val devices = loadDevicesWithLegacyMigration()
        val savedSelectedId = prefs.getString(KEY_SELECTED_DEVICE_ID, "").orEmpty()
        val resolvedSelectedId = devices.firstOrNull { it.id == savedSelectedId }?.id
            ?: devices.first().id

        return RelayConfig(
            mqttEnabled = prefs.getBoolean(KEY_MQTT_ENABLED, true),
            brokerHost = prefs.getString(KEY_BROKER_HOST, "").orEmpty().trim(),
            brokerPort = prefs.getInt(KEY_BROKER_PORT, RelayConfig.DEFAULT_BROKER_PORT),
            username = prefs.getString(KEY_USERNAME, "").orEmpty().trim(),
            password = prefs.getString(KEY_PASSWORD, "").orEmpty(),
            directEnabled = prefs.getBoolean(KEY_DIRECT_ENABLED, false),
            directPort = prefs.getInt(KEY_DIRECT_PORT, RelayConfig.DEFAULT_DIRECT_PORT),
            devices = devices,
            selectedDeviceId = resolvedSelectedId,
            autoStart = prefs.getBoolean(KEY_AUTO_START, true)
        )
    }

    fun save(config: RelayConfig) {
        val sanitizedDevices = config.devices.ifEmpty { listOf(DevicePreset()) }.map { d ->
            d.copy(
                name = d.name.trim().ifBlank { DevicePreset.DEFAULT_NAME },
                topic = d.topic.trim(),
                hmacSecret = d.hmacSecret.trim(),
                targetMac = d.targetMac.trim()
            )
        }
        val selectedId = sanitizedDevices.firstOrNull { it.id == config.selectedDeviceId }?.id
            ?: sanitizedDevices.first().id
        val primary = sanitizedDevices.firstOrNull { it.id == selectedId } ?: sanitizedDevices.first()

        val devicesArray = JSONArray()
        for (device in sanitizedDevices) {
            devicesArray.put(
                JSONObject()
                    .put("id", device.id)
                    .put("name", device.name)
                    .put("topic", device.topic)
                    .put("hmacSecret", device.hmacSecret)
                    .put("targetMac", device.targetMac)
                    .put("enabled", device.enabled)
            )
        }

        prefs.edit()
            .putBoolean(KEY_MQTT_ENABLED, config.mqttEnabled)
            .putString(KEY_BROKER_HOST, config.brokerHost.trim())
            .putInt(KEY_BROKER_PORT, config.brokerPort)
            .putString(KEY_USERNAME, config.username.trim())
            .putString(KEY_PASSWORD, config.password)
            .putBoolean(KEY_DIRECT_ENABLED, config.directEnabled)
            .putInt(KEY_DIRECT_PORT, config.directPort)
            .putString(KEY_DEVICES_JSON, devicesArray.toString())
            .putString(KEY_SELECTED_DEVICE_ID, selectedId)
            .putBoolean(KEY_AUTO_START, config.autoStart)
            // 同步保留旧版键值，确保版本回退或旧工具读取兼容
            .putString(KEY_LEGACY_TOPIC, primary.topic)
            .putString(KEY_LEGACY_HMAC_SECRET, primary.hmacSecret)
            .putString(KEY_LEGACY_TARGET_MAC, primary.targetMac)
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

    private fun loadDevicesWithLegacyMigration(): List<DevicePreset> {
        val rawJson = prefs.getString(KEY_DEVICES_JSON, null)
        if (!rawJson.isNullOrBlank()) {
            try {
                val arr = JSONArray(rawJson)
                val parsed = mutableListOf<DevicePreset>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    parsed.add(
                        DevicePreset(
                            id = obj.optString("id").ifBlank { DevicePreset.generateId() },
                            name = obj.optString("name").ifBlank { "设备 ${i + 1}" },
                            topic = obj.optString("topic").trim(),
                            hmacSecret = obj.optString("hmacSecret").trim(),
                            targetMac = obj.optString("targetMac").trim(),
                            enabled = obj.optBoolean("enabled", true)
                        )
                    )
                }
                if (parsed.isNotEmpty()) {
                    return parsed
                }
            } catch (_: Exception) {
                // JSON 损坏时回退至旧版字段迁移
            }
        }

        // 旧版单设备配置无缝迁移为 1 号默认设备预设
        val legacyTopic = prefs.getString(KEY_LEGACY_TOPIC, "").orEmpty().trim()
        val legacySecret = prefs.getString(KEY_LEGACY_HMAC_SECRET, "").orEmpty().trim()
        val legacyMac = prefs.getString(KEY_LEGACY_TARGET_MAC, "").orEmpty().trim()
        return listOf(
            DevicePreset(
                id = "default_device",
                name = DevicePreset.DEFAULT_NAME,
                topic = legacyTopic,
                hmacSecret = legacySecret,
                targetMac = legacyMac,
                enabled = true
            )
        )
    }

    companion object {
        private const val PREFS_NAME = "wol_relay_prefs"
        private const val KEY_MQTT_ENABLED = "mqttEnabled"
        private const val KEY_BROKER_HOST = "brokerHost"
        private const val KEY_BROKER_PORT = "brokerPort"
        private const val KEY_USERNAME = "username"
        private const val KEY_PASSWORD = "password"
        private const val KEY_DIRECT_ENABLED = "directEnabled"
        private const val KEY_DIRECT_PORT = "directPort"
        private const val KEY_DEVICES_JSON = "devicesJson"
        private const val KEY_SELECTED_DEVICE_ID = "selectedDeviceId"
        private const val KEY_AUTO_START = "autoStart"
        private const val KEY_CLIENT_ID = "mqttClientId"

        // 兼容旧版单设备键名
        private const val KEY_LEGACY_TOPIC = "topic"
        private const val KEY_LEGACY_HMAC_SECRET = "hmacSecret"
        private const val KEY_LEGACY_TARGET_MAC = "targetMac"
    }
}
