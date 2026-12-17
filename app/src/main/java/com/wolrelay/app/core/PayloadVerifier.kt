package com.wolrelay.app.core

import org.json.JSONException
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

sealed class VerifyResult {
    data class Valid(val ts: Long, val nonce: String) : VerifyResult()
    data class InvalidFormat(val reason: String) : VerifyResult()
    data class Expired(val diffSeconds: Long) : VerifyResult()
    data class InvalidSignature(val reason: String) : VerifyResult()
    data class Replayed(val sig: String) : VerifyResult()
}

/**
 * 负责验证 MQTT 下发的 WoL JSON 指令：
 * 1. 字段完整性校验
 * 2. 时间戳窗口校验（±30s）
 * 3. HMAC-SHA256 常量时间签名校验（防篡改）
 * 4. action 语义校验（必须为 "wake"）
 * 5. 120s 内存防重放校验（仅在验签通过后写入缓存，防止伪造包撑爆内存）
 */
class PayloadVerifier(
    private val hmacSecret: String,
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
    private val allowedClockSkewSeconds: Long = DEFAULT_CLOCK_SKEW_SECONDS,
    private val replayWindowSeconds: Long = DEFAULT_REPLAY_WINDOW_SECONDS,
    private val maxReplayCacheSize: Int = DEFAULT_MAX_REPLAY_CACHE_SIZE
) {
    private val lock = Any()
    private val consumedSignatures = LinkedHashMap<String, Long>()

    fun verify(rawPayload: String): VerifyResult {
        if (hmacSecret.isEmpty()) {
            return VerifyResult.InvalidSignature("本地未配置 HMAC 密钥")
        }

        val json = try {
            JSONObject(rawPayload)
        } catch (e: JSONException) {
            return VerifyResult.InvalidFormat("JSON 解析失败: ${e.message}")
        }

        val action = json.opt("action") as? String
        if (action.isNullOrBlank()) {
            return VerifyResult.InvalidFormat("缺少合法的 action 字段")
        }

        val ts = when (val rawTs = json.opt("ts")) {
            is Long -> rawTs
            is Int -> rawTs.toLong()
            else -> return VerifyResult.InvalidFormat("ts 必须为整型秒级 Unix 时间戳")
        }

        val nonce = json.opt("nonce") as? String
        if (nonce.isNullOrBlank()) {
            return VerifyResult.InvalidFormat("nonce 必须为非空字符串")
        }

        val sig = json.opt("sig") as? String
        if (sig == null || sig.length != SIGNATURE_HEX_LENGTH) {
            return VerifyResult.InvalidFormat("sig 必须为 64 位字符串")
        }

        val nowSec = clockSeconds()
        val diff = abs(nowSec - ts)
        if (diff > allowedClockSkewSeconds) {
            return VerifyResult.Expired(diff)
        }

        val signingInput = "$action:$ts:$nonce"
        val expectedSig = computeHmacSha256Hex(hmacSecret, signingInput)
        val isMatch = MessageDigest.isEqual(
            expectedSig.toByteArray(StandardCharsets.UTF_8),
            sig.toByteArray(StandardCharsets.UTF_8)
        )
        if (!isMatch) {
            return VerifyResult.InvalidSignature("HMAC-SHA256 签名不匹配")
        }

        if (action != ACTION_WAKE) {
            return VerifyResult.InvalidFormat("不支持的 action: $action")
        }

        if (!recordSignatureIfFresh(sig, nowSec)) {
            return VerifyResult.Replayed(sig)
        }

        return VerifyResult.Valid(ts = ts, nonce = nonce)
    }

    private fun recordSignatureIfFresh(sig: String, nowSec: Long): Boolean {
        synchronized(lock) {
            pruneExpiredLocked(nowSec)
            if (consumedSignatures.containsKey(sig)) {
                return false
            }
            if (consumedSignatures.size >= maxReplayCacheSize) {
                val oldestKey = consumedSignatures.entries.firstOrNull()?.key
                if (oldestKey != null) {
                    consumedSignatures.remove(oldestKey)
                }
            }
            consumedSignatures[sig] = nowSec
            return true
        }
    }

    private fun pruneExpiredLocked(nowSec: Long) {
        val iterator = consumedSignatures.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowSec - entry.value > replayWindowSeconds) {
                iterator.remove()
            }
        }
    }

    companion object {
        const val ACTION_WAKE = "wake"
        const val DEFAULT_CLOCK_SKEW_SECONDS = 30L
        const val DEFAULT_REPLAY_WINDOW_SECONDS = 120L
        const val DEFAULT_MAX_REPLAY_CACHE_SIZE = 2048
        private const val SIGNATURE_HEX_LENGTH = 64
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        fun computeHmacSha256Hex(secret: String, data: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            val keySpec = SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256")
            mac.init(keySpec)
            val digest = mac.doFinal(data.toByteArray(StandardCharsets.UTF_8))
            return toLowerHex(digest)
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
}
