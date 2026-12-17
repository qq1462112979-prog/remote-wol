package com.wolsender.app.core

import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 与接收端 WoLRelay 的 PayloadVerifier 100% 协议兼容的签名与请求体构造器。
 */
object PayloadSigner {

    const val ACTION_WAKE = "wake"
    const val DEFAULT_QOS = 1
    const val EMQX_HTTP_PORT = 8443
    const val EMQX_PUBLISH_PATH = "/api/v5/publish"

    private const val NONCE_BYTE_LENGTH = 8
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val PROTOCOL_PREFIX_REGEX = Regex("^https?://", RegexOption.IGNORE_CASE)
    private val secureRandom = SecureRandom()

    data class SignedPublishRequest(
        val ts: Long,
        val nonce: String,
        val sig: String,
        val wolPayloadJson: String,
        val emqxBodyJson: String
    )

    /**
     * 生成 8 字节安全随机数并编码为 16 位小写十六进制字符串。
     */
    fun generateNonce(): String {
        val bytes = ByteArray(NONCE_BYTE_LENGTH)
        secureRandom.nextBytes(bytes)
        return toLowerHex(bytes)
    }

    /**
     * 按 "{action}:{ts}:{nonce}" 明文格式计算 64 位小写十六进制 HMAC-SHA256 签名。
     */
    fun computeSignature(
        hmacSecret: String,
        action: String = ACTION_WAKE,
        ts: Long,
        nonce: String
    ): String {
        require(hmacSecret.isNotEmpty()) { "HMAC 密钥不能为空" }
        val signingInput = "$action:$ts:$nonce"
        val mac = Mac.getInstance("HmacSHA256")
        val keySpec = SecretKeySpec(hmacSecret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256")
        mac.init(keySpec)
        val digest = mac.doFinal(signingInput.toByteArray(StandardCharsets.UTF_8))
        return toLowerHex(digest)
    }

    /**
     * 构造双层 JSON 请求体（外层 EMQX Publish Body + 内层转义后的 wolPayload 字符串），retain 强制为 false。
     */
    fun buildSignedPublishRequest(
        topic: String,
        hmacSecret: String,
        action: String = ACTION_WAKE,
        ts: Long = System.currentTimeMillis() / 1000L,
        nonce: String = generateNonce()
    ): SignedPublishRequest {
        val cleanTopic = topic.trim()
        require(cleanTopic.isNotEmpty()) { "Topic 不能为空" }
        require(hmacSecret.isNotEmpty()) { "HMAC 密钥不能为空" }
        require(nonce.isNotBlank()) { "nonce 不能为空" }

        val sig = computeSignature(
            hmacSecret = hmacSecret,
            action = action,
            ts = ts,
            nonce = nonce
        )

        val wolPayloadJson = JSONObject()
            .put("action", action)
            .put("ts", ts)
            .put("nonce", nonce)
            .put("sig", sig)
            .toString()

        val emqxBodyJson = JSONObject()
            .put("topic", cleanTopic)
            .put("qos", DEFAULT_QOS)
            .put("retain", false)
            .put("payload", wolPayloadJson)
            .toString()

        return SignedPublishRequest(
            ts = ts,
            nonce = nonce,
            sig = sig,
            wolPayloadJson = wolPayloadJson,
            emqxBodyJson = emqxBodyJson
        )
    }

    /**
     * 清洗用户输入的 Broker 主机地址：剥离首尾空格、http(s)://、路径后缀及误填端口号。
     */
    fun cleanBrokerHost(rawHost: String): String {
        var host = rawHost.trim()
        host = PROTOCOL_PREFIX_REGEX.replace(host, "")
        host = host.substringBefore("/")
        // 若非带方括号的 IPv6 地址，则同时剥离误填的 :port（如 :8883 或 :8443）
        if (!host.startsWith("[")) {
            host = host.substringBefore(":")
        }
        host = host.trim()
        require(host.isNotEmpty() && !host.any { it.isWhitespace() }) {
            "EMQX 服务器地址无效: $rawHost"
        }
        return host
    }

    /**
     * 拼接标准 EMQX Cloud Serverless v5 Publish API URL。
     */
    fun buildPublishUrl(rawHost: String): String {
        val cleanHost = cleanBrokerHost(rawHost)
        return "https://$cleanHost:$EMQX_HTTP_PORT$EMQX_PUBLISH_PATH"
    }

    private fun toLowerHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }
}
