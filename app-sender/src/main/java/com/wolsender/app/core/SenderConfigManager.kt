package com.wolsender.app.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class ConnectionMode(val displayName: String) {
    EMQX("EMQX 云端中转"),
    DIRECT("公网直连");

    companion object {
        fun fromName(raw: String?): ConnectionMode {
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: EMQX
        }
    }
}

enum class DirectScheme(val value: String, val label: String) {
    HTTP("http", "HTTP"),
    HTTPS("https", "HTTPS");

    companion object {
        fun fromValue(raw: String?): DirectScheme {
            return entries.firstOrNull { it.value.equals(raw, ignoreCase = true) } ?: HTTP
        }
    }
}

/**
 * 单个受控设备的完整发送预设：
 * 同时独立保留 EMQX 参数与公网直连参数，切换模式不会丢失另一侧配置。
 */
data class SenderConfig(
    val id: String = generateId(),
    val name: String = DEFAULT_NAME,
    val mode: ConnectionMode = ConnectionMode.EMQX,

    // EMQX 云端中转配置
    val brokerHost: String = "",
    val appId: String = "",
    val appSecret: String = "",
    val topic: String = "",

    // 公网直连配置（支持域名 / IPv4 / IPv6）
    val directScheme: DirectScheme = DirectScheme.HTTP,
    val directHost: String = "",
    val directPort: Int = DEFAULT_DIRECT_PORT,
    val directDeviceName: String = "",

    // 加密与交互配置（双模式共用 HMAC Secret）
    val hmacSecret: String = "",
    val confirmBeforeSend: Boolean = true
) {
    fun isComplete(): Boolean {
        if (hmacSecret.isBlank()) return false
        return when (mode) {
            ConnectionMode.EMQX -> brokerHost.isNotBlank() &&
                appId.isNotBlank() &&
                appSecret.isNotBlank() &&
                topic.isNotBlank()

            ConnectionMode.DIRECT -> directHost.isNotBlank() &&
                directPort in 1..65535
        }
    }

    companion object {
        const val DEFAULT_NAME = "默认电脑"
        const val DEFAULT_DIRECT_PORT = 19009

        fun generateId(): String = "preset_${UUID.randomUUID().toString().replace("-", "").take(8)}"
    }
}

data class SenderProfileStore(
    val presets: List<SenderConfig>,
    val activePresetId: String
) {
    val activePreset: SenderConfig
        get() = presets.firstOrNull { it.id == activePresetId }
            ?: presets.firstOrNull()
            ?: SenderConfig()
}

class SenderConfigManager(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadStore(): SenderProfileStore {
        val presets = loadPresetsWithLegacyMigration()
        val savedActiveId = prefs.getString(KEY_ACTIVE_PRESET_ID, "").orEmpty()
        val activeId = presets.firstOrNull { it.id == savedActiveId }?.id ?: presets.first().id
        return SenderProfileStore(presets = presets, activePresetId = activeId)
    }

    fun saveStore(store: SenderProfileStore) {
        val sanitized = store.presets.ifEmpty { listOf(SenderConfig()) }.map { sanitize(it) }
        val activeId = sanitized.firstOrNull { it.id == store.activePresetId }?.id
            ?: sanitized.first().id
        val active = sanitized.firstOrNull { it.id == activeId } ?: sanitized.first()

        val jsonArray = JSONArray()
        for (preset in sanitized) {
            jsonArray.put(
                JSONObject()
                    .put("id", preset.id)
                    .put("name", preset.name)
                    .put("mode", preset.mode.name)
                    .put("brokerHost", preset.brokerHost)
                    .put("appId", preset.appId)
                    .put("appSecret", preset.appSecret)
                    .put("topic", preset.topic)
                    .put("directScheme", preset.directScheme.value)
                    .put("directHost", preset.directHost)
                    .put("directPort", preset.directPort)
                    .put("directDeviceName", preset.directDeviceName)
                    .put("hmacSecret", preset.hmacSecret)
                    .put("confirmBeforeSend", preset.confirmBeforeSend)
            )
        }

        prefs.edit()
            .putString(KEY_PRESETS_JSON, jsonArray.toString())
            .putString(KEY_ACTIVE_PRESET_ID, activeId)
            // 同步写回旧版单配置键值以保持兼容
            .putString(KEY_BROKER_HOST, active.brokerHost)
            .putString(KEY_APP_ID, active.appId)
            .putString(KEY_APP_SECRET, active.appSecret)
            .putString(KEY_TOPIC, active.topic)
            .putString(KEY_HMAC_SECRET, active.hmacSecret)
            .putBoolean(KEY_CONFIRM_BEFORE_SEND, active.confirmBeforeSend)
            .apply()
    }

    fun load(): SenderConfig = loadStore().activePreset

    fun save(config: SenderConfig) {
        val currentStore = loadStore()
        val clean = sanitize(config)
        val mutable = currentStore.presets.toMutableList()
        val idx = mutable.indexOfFirst { it.id == clean.id }
        if (idx >= 0) {
            mutable[idx] = clean
        } else {
            mutable.add(clean)
        }
        saveStore(SenderProfileStore(presets = mutable, activePresetId = clean.id))
    }

    fun selectActivePreset(presetId: String) {
        val currentStore = loadStore()
        if (currentStore.presets.any { it.id == presetId }) {
            saveStore(currentStore.copy(activePresetId = presetId))
        }
    }

    private fun sanitize(config: SenderConfig): SenderConfig {
        return config.copy(
            name = config.name.trim().ifBlank { SenderConfig.DEFAULT_NAME },
            brokerHost = config.brokerHost.trim(),
            appId = config.appId.trim(),
            appSecret = config.appSecret.trim(),
            topic = config.topic.trim(),
            directHost = config.directHost.trim(),
            directPort = config.directPort.takeIf { it in 1..65535 } ?: SenderConfig.DEFAULT_DIRECT_PORT,
            directDeviceName = config.directDeviceName.trim(),
            hmacSecret = config.hmacSecret.trim()
        )
    }

    private fun loadPresetsWithLegacyMigration(): List<SenderConfig> {
        val rawJson = prefs.getString(KEY_PRESETS_JSON, null)
        if (!rawJson.isNullOrBlank()) {
            try {
                val arr = JSONArray(rawJson)
                val parsed = mutableListOf<SenderConfig>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    parsed.add(
                        SenderConfig(
                            id = obj.optString("id").ifBlank { SenderConfig.generateId() },
                            name = obj.optString("name").ifBlank { "设备 ${i + 1}" },
                            mode = ConnectionMode.fromName(obj.optString("mode")),
                            brokerHost = obj.optString("brokerHost").trim(),
                            appId = obj.optString("appId").trim(),
                            appSecret = obj.optString("appSecret").trim(),
                            topic = obj.optString("topic").trim(),
                            directScheme = DirectScheme.fromValue(obj.optString("directScheme")),
                            directHost = obj.optString("directHost").trim(),
                            directPort = obj.optInt("directPort", SenderConfig.DEFAULT_DIRECT_PORT),
                            directDeviceName = obj.optString("directDeviceName").trim(),
                            hmacSecret = obj.optString("hmacSecret").trim(),
                            confirmBeforeSend = obj.optBoolean("confirmBeforeSend", true)
                        )
                    )
                }
                if (parsed.isNotEmpty()) {
                    return parsed
                }
            } catch (_: Exception) {
                // 损坏时回退至旧版字段迁移
            }
        }

        // 旧版单配置无缝迁移为 1 号预设（默认保持 EMQX 模式）
        return listOf(
            SenderConfig(
                id = "default_preset",
                name = SenderConfig.DEFAULT_NAME,
                mode = ConnectionMode.EMQX,
                brokerHost = prefs.getString(KEY_BROKER_HOST, "").orEmpty().trim(),
                appId = prefs.getString(KEY_APP_ID, "").orEmpty().trim(),
                appSecret = prefs.getString(KEY_APP_SECRET, "").orEmpty().trim(),
                topic = prefs.getString(KEY_TOPIC, "").orEmpty().trim(),
                hmacSecret = prefs.getString(KEY_HMAC_SECRET, "").orEmpty().trim(),
                confirmBeforeSend = prefs.getBoolean(KEY_CONFIRM_BEFORE_SEND, true)
            )
        )
    }

    companion object {
        private const val PREFS_NAME = "wol_sender_prefs"
        private const val KEY_PRESETS_JSON = "presetsJson"
        private const val KEY_ACTIVE_PRESET_ID = "activePresetId"

        // 兼容旧版键名
        private const val KEY_BROKER_HOST = "brokerHost"
        private const val KEY_APP_ID = "appId"
        private const val KEY_APP_SECRET = "appSecret"
        private const val KEY_TOPIC = "topic"
        private const val KEY_HMAC_SECRET = "hmacSecret"
        private const val KEY_CONFIRM_BEFORE_SEND = "confirmBeforeSend"
    }
}
