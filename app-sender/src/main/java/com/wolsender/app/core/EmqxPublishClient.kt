package com.wolsender.app.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
 * 极简零后台 EMQX HTTP Publish 客户端：仅在用户点击时发一次 HTTPS POST，请求结束即断开。
 */
object EmqxPublishClient {

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 10_000

    sealed class PublishResult {
        data class Success(
            val httpCode: Int,
            val friendlyMessage: String,
            val ts: Long,
            val nonce: String
        ) : PublishResult()

        data class Failure(
            val friendlyMessage: String,
            val detail: String? = null,
            val httpCode: Int? = null
        ) : PublishResult()
    }

    suspend fun sendWakeCommand(config: SenderConfig): PublishResult = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            val urlString = PayloadSigner.buildPublishUrl(config.brokerHost)
            val signed = PayloadSigner.buildSignedPublishRequest(
                topic = config.topic,
                hmacSecret = config.hmacSecret
            )

            val rawCredentials = "${config.appId.trim()}:${config.appSecret.trim()}"
            val basicAuth = Base64.getEncoder()
                .encodeToString(rawCredentials.toByteArray(StandardCharsets.UTF_8))

            connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Authorization", "Basic $basicAuth")
            }

            val bodyBytes = signed.emqxBodyJson.toByteArray(StandardCharsets.UTF_8)
            connection.setFixedLengthStreamingMode(bodyBytes.size)
            connection.outputStream.use { output ->
                output.write(bodyBytes)
                output.flush()
            }

            val code = connection.responseCode
            val responseBody = readResponseBody(connection, code)

            when (code) {
                HttpURLConnection.HTTP_OK,
                HttpURLConnection.HTTP_ACCEPTED -> PublishResult.Success(
                    httpCode = code,
                    friendlyMessage = "已发送唤醒指令（EMQX 已接收）",
                    ts = signed.ts,
                    nonce = signed.nonce
                )

                HttpURLConnection.HTTP_UNAUTHORIZED,
                HttpURLConnection.HTTP_FORBIDDEN -> PublishResult.Failure(
                    friendlyMessage = "认证失败：请检查 AppID 和 AppSecret 是否填错",
                    detail = responseBody.ifBlank { "HTTP $code" },
                    httpCode = code
                )

                HttpURLConnection.HTTP_BAD_REQUEST -> PublishResult.Failure(
                    friendlyMessage = "请求格式错误：请检查 Topic 或服务器地址",
                    detail = responseBody.ifBlank { "HTTP $code" },
                    httpCode = code
                )

                else -> PublishResult.Failure(
                    friendlyMessage = "服务器返回异常（HTTP $code）",
                    detail = responseBody.ifBlank { "HTTP $code" },
                    httpCode = code
                )
            }
        } catch (e: UnknownHostException) {
            PublishResult.Failure(
                friendlyMessage = "无法解析地址：请检查网络或 EMQX 网址是否正确",
                detail = e.message
            )
        } catch (e: SocketTimeoutException) {
            PublishResult.Failure(
                friendlyMessage = "连接超时：请检查网络连接",
                detail = e.message
            )
        } catch (e: SSLException) {
            PublishResult.Failure(
                friendlyMessage = "HTTPS 安全连接失败：请检查系统时间或服务器地址",
                detail = e.message
            )
        } catch (e: ConnectException) {
            PublishResult.Failure(
                friendlyMessage = "无法连接到服务器：请检查网络或 8443 端口是否可达",
                detail = e.message
            )
        } catch (e: IllegalArgumentException) {
            PublishResult.Failure(
                friendlyMessage = "配置参数无效：${e.message ?: "请检查设置页表单"}",
                detail = e.message
            )
        } catch (e: Exception) {
            PublishResult.Failure(
                friendlyMessage = "发送失败：${e.javaClass.simpleName}",
                detail = e.message
            )
        } finally {
            connection?.disconnect()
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
