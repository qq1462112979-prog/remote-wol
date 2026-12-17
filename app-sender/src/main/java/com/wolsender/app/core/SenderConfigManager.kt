package com.wolsender.app.core

import android.content.Context

data class SenderConfig(
    val brokerHost: String = "",
    val appId: String = "",
    val appSecret: String = "",
    val topic: String = "",
    val hmacSecret: String = "",
    val confirmBeforeSend: Boolean = true
) {
    fun isComplete(): Boolean {
        return brokerHost.isNotBlank() &&
            appId.isNotBlank() &&
            appSecret.isNotBlank() &&
            topic.isNotBlank() &&
            hmacSecret.isNotBlank()
    }
}

class SenderConfigManager(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): SenderConfig {
        return SenderConfig(
            brokerHost = prefs.getString(KEY_BROKER_HOST, "").orEmpty().trim(),
            appId = prefs.getString(KEY_APP_ID, "").orEmpty().trim(),
            appSecret = prefs.getString(KEY_APP_SECRET, "").orEmpty().trim(),
            topic = prefs.getString(KEY_TOPIC, "").orEmpty().trim(),
            hmacSecret = prefs.getString(KEY_HMAC_SECRET, "").orEmpty().trim(),
            confirmBeforeSend = prefs.getBoolean(KEY_CONFIRM_BEFORE_SEND, true)
        )
    }

    fun save(config: SenderConfig) {
        prefs.edit()
            .putString(KEY_BROKER_HOST, config.brokerHost.trim())
            .putString(KEY_APP_ID, config.appId.trim())
            .putString(KEY_APP_SECRET, config.appSecret.trim())
            .putString(KEY_TOPIC, config.topic.trim())
            .putString(KEY_HMAC_SECRET, config.hmacSecret.trim())
            .putBoolean(KEY_CONFIRM_BEFORE_SEND, config.confirmBeforeSend)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "wol_sender_prefs"
        private const val KEY_BROKER_HOST = "brokerHost"
        private const val KEY_APP_ID = "appId"
        private const val KEY_APP_SECRET = "appSecret"
        private const val KEY_TOPIC = "topic"
        private const val KEY_HMAC_SECRET = "hmacSecret"
        private const val KEY_CONFIRM_BEFORE_SEND = "confirmBeforeSend"
    }
}
