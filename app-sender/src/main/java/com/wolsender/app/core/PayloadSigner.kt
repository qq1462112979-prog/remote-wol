package com.wolsender.app.core

import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 与接收端 WoLRelay 的 PayloadVerifier 100% 协议兼容的签名与请求体构造器：
 * 同时服务于 EMQX 云端中转模式与公网直连模式（含域名 / IPv4 / IPv6 [ipv6]:port 处理）。
 */
object PayloadSigner {

    const val ACTION_WAKE = "wake"
    const val DEFAULT_QOS = 1
    const val EMQX_HTTP_PORT = 8443
    const val EMQX_PUBLISH_PATH = "/api/v5/publish"
    const val DIRECT_WAKE_PATH = "/wake"

    private const val NONCE_BYTE_LENGTH = 8
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val PROTOCOL_PREFIX_REGEX = Regex("^https?://", RegexOption.IGNORE_CASE)
    private val secureRandom = SecureRandom()

    data class SignedWakePayload(
        val ts: Long,
        val nonce: String,
        val sig: String,
        val jsonBody: String
    )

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
     * 构造标准唤醒 JSON 载荷（直连模式直接作为 POST /wake 请求体，EMQX 模式作为外层 payload 字符串）。
     */
    fun buildSignedWakePayload(
        hmacSecret: String,
        action: String = ACTION_WAKE,
        ts: Long = System.currentTimeMillis() / 1000L,
        nonce: String = generateNonce()
    ): SignedWakePayload {
        require(hmacSecret.isNotEmpty()) { "HMAC 密钥不能为空" }
        require(nonce.isNotBlank()) { "nonce 不能为空" }

        val sig = computeSignature(
            hmacSecret = hmacSecret,
            action = action,
            ts = ts,
            nonce = nonce
        )

        val jsonBody = JSONObject()
            .put("action", action)
            .put("ts", ts)
            .put("nonce", nonce)
            .put("sig", sig)
            .toString()

        return SignedWakePayload(
            ts = ts,
            nonce = nonce,
            sig = sig,
            jsonBody = jsonBody
        )
    }

    /**
     * 构造 EMQX 双层 JSON 请求体（外层 EMQX Publish Body + 内层转义后的 wolPayload 字符串），retain 强制为 false。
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

        val inner = buildSignedWakePayload(
            hmacSecret = hmacSecret,
            action = action,
            ts = ts,
            nonce = nonce
        )

        val emqxBodyJson = JSONObject()
            .put("topic", cleanTopic)
            .put("qos", DEFAULT_QOS)
            .put("retain", false)
            .put("payload", inner.jsonBody)
            .toString()

        return SignedPublishRequest(
            ts = inner.ts,
            nonce = inner.nonce,
            sig = inner.sig,
            wolPayloadJson = inner.jsonBody,
            emqxBodyJson = emqxBodyJson
        )
    }

    /**
     * 清洗 EMQX Broker 主机地址：剥离首尾空格、http(s)://、路径后缀及误填端口号。
     */
    fun cleanBrokerHost(rawHost: String): String {
        var host = rawHost.trim()
        host = PROTOCOL_PREFIX_REGEX.replace(host, "")
        host = host.substringBefore("/")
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

    /**
     * 清洗公网直连主机地址，兼容域名、IPv4 以及裸 IPv6 / 带方括号 IPv6：
     * - 裸 IPv6（如 240e:1234::1）自动包裹为 [240e:1234::1]
     * - 已带方括号 IPv6（如 [240e:1234::1]:19009）剥离误填端口并保留 [240e:1234::1]
     * - 域名 / IPv4 剥离协议头、路径与误填端口
     */
    fun cleanDirectHost(rawHost: String): String {
        var host = rawHost.trim()
        host = PROTOCOL_PREFIX_REGEX.replace(host, "")
        host = host.substringBefore("/").substringBefore("?").trim()

        if (host.startsWith("[")) {
            val closeIdx = host.indexOf(']')
            require(closeIdx > 1) { "IPv6 地址格式无效: $rawHost" }
            val inside = host.substring(1, closeIdx).substringBefore("%").trim()
            require(inside.isNotEmpty() && inside.contains(":") && !inside.any { it.isWhitespace() }) {
                "IPv6 地址格式无效: $rawHost"
            }
            return "[$inside]"
        }

        val colonCount = host.count { it == ':' }
        if (colonCount > 1) {
            val pureIpv6 = host.substringBefore("%").trim()
            require(pureIpv6.isNotEmpty() && !pureIpv6.any { it.isWhitespace() }) {
                "IPv6 地址格式无效: $rawHost"
            }
            return "[$pureIpv6]"
        }

        if (colonCount == 1) {
            host = host.substringBefore(":")
        }
        host = host.trim()
        require(host.isNotEmpty() && !host.any { it.isWhitespace() }) {
            "直连地址无效: $rawHost"
        }
        return host
    }

    /**
     * 拼接公网直连 URL：http(s)://<domain|ipv4|[ipv6]>:<port>/wake（可选附带 ?device=...）
     */
    fun buildDirectWakeUrl(
        rawHost: String,
        port: Int,
        scheme: DirectScheme = DirectScheme.HTTP,
        deviceName: String = ""
    ): String {
        require(port in 1..65535) { "直连端口必须在 1 ~ 65535 之间" }
        val normalizedHost = cleanDirectHost(rawHost)
        val baseUrl = "${scheme.value}://$normalizedHost:$port$DIRECT_WAKE_PATH"
        val cleanDevice = deviceName.trim()
        return if (cleanDevice.isEmpty()) {
            baseUrl
        } else {
            val encoded = URLEncoder.encode(cleanDevice, StandardCharsets.UTF_8.name())
            "$baseUrl?device=$encoded"
        }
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
