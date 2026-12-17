package com.wolsender.app.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.net.ssl.SSLException

/**
 * 极简零后台远程唤醒发送客户端：
 * - EMQX 模式：HTTPS 8443 Basic Auth 发布双层 JSON 至 EMQX Cloud Serverless
 * - 公网直连模式：HTTP/HTTPS 直连旧手机或反向代理 POST /wake
 * 两种模式严格复用同一套 HMAC-SHA256 签名载荷与中文错误翻译机制。
 */
object EmqxPublishClient {

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 10_000

    sealed class PublishResult {
        abstract val mode: ConnectionMode

        data class Success(
            val httpCode: Int,
            val friendlyMessage: String,
            val ts: Long,
            val nonce: String,
            override val mode: ConnectionMode
        ) : PublishResult()

        data class Failure(
            val friendlyMessage: String,
            val detail: String? = null,
            val httpCode: Int? = null,
            override val mode: ConnectionMode
        ) : PublishResult()
    }

    suspend fun sendWakeCommand(config: SenderConfig): PublishResult = withContext(Dispatchers.IO) {
        when (config.mode) {
            ConnectionMode.EMQX -> sendViaEmqx(config)
            ConnectionMode.DIRECT -> sendViaDirect(config)
        }
    }

    private fun sendViaEmqx(config: SenderConfig): PublishResult {
        var connection: HttpURLConnection? = null
        return try {
            val urlString = PayloadSigner.buildPublishUrl(config.brokerHost)
            val signed = PayloadSigner.buildSignedPublishRequest(
                topic = config.topic,
                hmacSecret = config.hmacSecret
            )

            val rawCredentials = "${config.appId.trim()}:${config.appSecret.trim()}"
            val basicAuth = Base64.getEncoder()
                .encodeToString(rawCredentials.toByteArray(StandardCharsets.UTF_8))

            connection = openPostConnection(urlString).apply {
                setRequestProperty("Authorization", "Basic $basicAuth")
            }

            writeBody(connection, signed.emqxBodyJson)
            val code = connection.responseCode
            val responseBody = readResponseBody(connection, code)

            when (code) {
                HttpURLConnection.HTTP_OK,
                HttpURLConnection.HTTP_ACCEPTED -> PublishResult.Success(
                    httpCode = code,
                    friendlyMessage = "已通过 EMQX 发送唤醒指令（云端已接收）",
                    ts = signed.ts,
                    nonce = signed.nonce,
                    mode = ConnectionMode.EMQX
                )

                HttpURLConnection.HTTP_UNAUTHORIZED,
                HttpURLConnection.HTTP_FORBIDDEN -> PublishResult.Failure(
                    friendlyMessage = "认证失败：请检查 AppID 和 AppSecret 是否填错",
                    detail = responseBody.ifBlank { "HTTP $code" },
                    httpCode = code,
                    mode = ConnectionMode.EMQX
                )

                HttpURLConnection.HTTP_BAD_REQUEST -> PublishResult.Failure(
                    friendlyMessage = "请求格式错误：请检查 Topic 或服务器地址",
                    detail = responseBody.ifBlank { "HTTP $code" },
                    httpCode = code,
                    mode = ConnectionMode.EMQX
                )

                else -> PublishResult.Failure(
                    friendlyMessage = "服务器返回异常（HTTP $code）",
                    detail = responseBody.ifBlank { "HTTP $code" },
                    httpCode = code,
                    mode = ConnectionMode.EMQX
                )
            }
        } catch (e: Exception) {
            translateException(e, ConnectionMode.EMQX)
        } finally {
            connection?.disconnect()
        }
    }

    private fun sendViaDirect(config: SenderConfig): PublishResult {
        var connection: HttpURLConnection? = null
        return try {
            val urlString = PayloadSigner.buildDirectWakeUrl(
                rawHost = config.directHost,
                port = config.directPort,
                scheme = config.directScheme,
                deviceName = config.directDeviceName
            )
            val signed = PayloadSigner.buildSignedWakePayload(hmacSecret = config.hmacSecret)

            connection = openPostConnection(urlString)
            writeBody(connection, signed.jsonBody)

            val code = connection.responseCode
            val responseBody = readResponseBody(connection, code)
            val parsedJson = parseJsonSafely(responseBody)
            val serverStatus = parsedJson?.optString("status").orEmpty()
            val serverDevice = parsedJson?.optString("device").orEmpty()

            when (code) {
                HttpURLConnection.HTTP_OK,
                HttpURLConnection.HTTP_ACCEPTED -> {
                    val deviceHint = if (serverDevice.isNotBlank()) "（已触发：$serverDevice）" else "（接收端已发包）"
                    PublishResult.Success(
                        httpCode = code,
                        friendlyMessage = "公网直连唤醒成功$deviceHint",
                        ts = signed.ts,
                        nonce = signed.nonce,
                        mode = ConnectionMode.DIRECT
                    )
                }

                HttpURLConnection.HTTP_UNAUTHORIZED,
                HttpURLConnection.HTTP_FORBIDDEN -> {
                    val friendly = when (serverStatus) {
                        "expired" -> "时间窗校验失败：请检查两台手机系统时间是否已自动同步（误差需 ≤ 30 秒）"
                        "replayed" -> "重放拦截：该签名已被消费，请重新点击发送"
                        else -> "验签失败：请检查两端 HMAC 签名密钥是否完全一致"
                    }
                    PublishResult.Failure(
                        friendlyMessage = friendly,
                        detail = responseBody.ifBlank { "HTTP $code" },
                        httpCode = code,
                        mode = ConnectionMode.DIRECT
                    )
                }

                HttpURLConnection.HTTP_BAD_REQUEST -> PublishResult.Failure(
                    friendlyMessage = "请求格式被接收端拒绝：请检查配置参数",
                    detail = responseBody.ifBlank { "HTTP $code" },
                    httpCode = code,
                    mode = ConnectionMode.DIRECT
                )

                HttpURLConnection.HTTP_NOT_FOUND -> {
                    val friendly = if (serverStatus == "device_not_found") {
                        "接收端未匹配到目标设备：请检查「目标设备名」或确认接收端设备预设已启用"
                    } else {
                        "接口路径不存在（HTTP 404）：请确认端口指向 WoLRelay 且反代路径为 /wake"
                    }
                    PublishResult.Failure(
                        friendlyMessage = friendly,
                        detail = responseBody.ifBlank { "HTTP $code" },
                        httpCode = code,
                        mode = ConnectionMode.DIRECT
                    )
                }

                else -> PublishResult.Failure(
                    friendlyMessage = "直连接收端返回异常（HTTP $code）",
                    detail = responseBody.ifBlank { "HTTP $code" },
                    httpCode = code,
                    mode = ConnectionMode.DIRECT
                )
            }
        } catch (e: Exception) {
            translateException(e, ConnectionMode.DIRECT)
        } finally {
            connection?.disconnect()
        }
    }

    private fun openPostConnection(urlString: String): HttpURLConnection {
        return (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            useCaches = false
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
        }
    }

    private fun writeBody(connection: HttpURLConnection, jsonBody: String) {
        val bodyBytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        connection.setFixedLengthStreamingMode(bodyBytes.size)
        connection.outputStream.use { output ->
            output.write(bodyBytes)
            output.flush()
        }
    }

    private fun translateException(e: Exception, mode: ConnectionMode): PublishResult.Failure {
        val friendly = when (e) {
            is UnknownHostException -> if (mode == ConnectionMode.DIRECT) {
                "无法解析直连地址：请检查网络、域名或 IPv6/IPv4 地址是否正确"
            } else {
                "无法解析地址：请检查网络或 EMQX 网址是否正确"
            }

            is SocketTimeoutException -> if (mode == ConnectionMode.DIRECT) {
                "直连超时：请检查公网可达性、路由器防火墙或端口映射"
            } else {
                "连接超时：请检查网络连接"
            }

            is ConnectException -> if (mode == ConnectionMode.DIRECT) {
                "连接被拒绝：请检查旧手机是否已开启公网直连监听及端口是否正确"
            } else {
                "无法连接到服务器：请检查网络或 8443 端口是否可达"
            }

            is SSLException -> if (mode == ConnectionMode.DIRECT) {
                "HTTPS 握手失败：若直连旧手机未套反代请切换为 HTTP，若套了反代请检查证书"
            } else {
                "HTTPS 安全连接失败：请检查系统时间或服务器地址"
            }

            is IllegalArgumentException -> "配置参数无效：${e.message ?: "请检查设置页表单"}"
            else -> "发送失败：${e.javaClass.simpleName}"
        }
        return PublishResult.Failure(
            friendlyMessage = friendly,
            detail = e.message,
            mode = mode
        )
    }

    private fun parseJsonSafely(raw: String): JSONObject? {
        if (raw.isBlank()) return null
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun readResponseBody(connection: HttpURLConnection, code: Int): String {
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        if (stream == null) return ""
        return try {
            BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
                reader.readText().trim()
            }
        } catch (_: Exception) {
            ""
        }
    }
}
