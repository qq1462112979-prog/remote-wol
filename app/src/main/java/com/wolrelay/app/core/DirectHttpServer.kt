package com.wolrelay.app.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 零外部依赖的轻量级公网直连 HTTP/JSON 监听端点：
 * - 监听 POST /wake（支持 IPv4/IPv6 双栈，可选 ?device=<设备名或ID> 定向匹配）
 * - 严格复用 PayloadVerifier 执行与 EMQX 完全一致的字段、±30s 时间窗、HMAC-SHA256 验签与 120s 防重放
 * - 内置 5s 读超时、4KB 请求头/请求体上限与最大 8 并发连接限流，抵御公网扫描
 */
class DirectHttpServer(
    private val port: Int,
    private val devices: List<DevicePreset>,
    private val deviceVerifiers: Map<String, PayloadVerifier>,
    private val scope: CoroutineScope,
    private val onStateChanged: (LogBus.DirectServerState, Int?) -> Unit,
    private val onWakeTriggered: suspend (device: DevicePreset, ts: Long, nonce: String) -> WolSender.SendResult
) {
    private val running = AtomicBoolean(false)
    private val concurrencyLimiter = Semaphore(MAX_CONCURRENT_CONNECTIONS)

    @Volatile
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    data class HttpResponse(
        val statusCode: Int,
        val reasonPhrase: String,
        val jsonBody: String
    )

    fun start() {
        if (!running.compareAndSet(false, true)) return

        acceptJob = scope.launch(Dispatchers.IO) {
            try {
                val socket = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
                serverSocket = socket
                onStateChanged(LogBus.DirectServerState.LISTENING, port)
                LogBus.i("[直连] HTTP 监听已启动: 端口 $port (端点 POST /wake)")

                while (running.get() && isActive && !socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (e: SocketException) {
                        if (!running.get()) break
                        LogBus.w("[直连] 接受连接异常: ${e.message}")
                        continue
                    }

                    if (!concurrencyLimiter.tryAcquire()) {
                        closeQuietly(client)
                        continue
                    }

                    scope.launch(Dispatchers.IO) {
                        try {
                            handleClient(client)
                        } finally {
                            closeQuietly(client)
                            concurrencyLimiter.release()
                        }
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    LogBus.e("[直连] 启动端口 $port 监听失败", e)
                    onStateChanged(LogBus.DirectServerState.ERROR, null)
                }
            } finally {
                closeQuietly(serverSocket)
                serverSocket = null
                if (!running.get()) {
                    onStateChanged(LogBus.DirectServerState.STOPPED, null)
                }
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        closeQuietly(serverSocket)
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
        onStateChanged(LogBus.DirectServerState.STOPPED, null)
    }

    /**
     * 核心请求路由与验签逻辑（拆出以便单元测试直接验证各 HTTP 状态码与响应 JSON）。
     */
    internal suspend fun handleRequest(
        method: String,
        rawTarget: String,
        body: String,
        remoteHost: String
    ): HttpResponse {
        val (path, targetDeviceQuery) = parseTarget(rawTarget)
        val normalizedPath = path.trimEnd('/').ifEmpty { "/" }

        if (normalizedPath != WAKE_PATH) {
            return buildJsonResponse(404, "Not Found", false, "not_found", "Unknown endpoint: $path")
        }

        if (!method.equals("POST", ignoreCase = true)) {
            return buildJsonResponse(405, "Method Not Allowed", false, "method_not_allowed", "Only POST /wake is supported")
        }

        if (body.isBlank()) {
            LogBus.w("[直连] 来自 $remoteHost 的请求体为空，已拒绝")
            return buildJsonResponse(400, "Bad Request", false, "invalid_format", "Empty request body")
        }

        val candidates = selectCandidateDevices(targetDeviceQuery)
        if (candidates.isEmpty()) {
            LogBus.w("[直连] 来自 $remoteHost 的请求未匹配到目标设备 (device=${targetDeviceQuery.orEmpty()})")
            return buildJsonResponse(404, "Not Found", false, "device_not_found", "No matching enabled device preset")
        }

        var firstFormatError: VerifyResult.InvalidFormat? = null
        var firstExpired: VerifyResult.Expired? = null
        var firstReplayed: VerifyResult.Replayed? = null
        var firstInvalidSig: VerifyResult.InvalidSignature? = null

        for (device in candidates) {
            val verifier = deviceVerifiers[device.id] ?: continue
            when (val result = verifier.verify(body)) {
                is VerifyResult.Valid -> {
                    LogBus.i("[直连][${device.name}] 来自 $remoteHost 验签通过 (ts=${result.ts}, nonce=${result.nonce})，准备发送 WoL")
                    return try {
                        val sendResult = onWakeTriggered(device, result.ts, result.nonce)
                        if (sendResult.isSuccess) {
                            val json = JSONObject()
                                .put("ok", true)
                                .put("status", "accepted")
                                .put("device", device.name)
                                .put("ts", result.ts)
                                .put("nonce", result.nonce)
                                .put("packetsSent", sendResult.packetsSent)
                                .put("message", "WoL magic packet sent")
                                .toString()
                            HttpResponse(200, "OK", json)
                        } else {
                            buildJsonResponse(
                                500,
                                "Internal Server Error",
                                false,
                                "wol_send_failed",
                                sendResult.errors.joinToString("; ").ifBlank { "WoL send failed" }
                            )
                        }
                    } catch (e: Exception) {
                        LogBus.e("[直连][${device.name}] 触发 WoL 发包异常", e)
                        buildJsonResponse(500, "Internal Server Error", false, "internal_error", e.message ?: "Internal error")
                    }
                }

                is VerifyResult.InvalidFormat -> if (firstFormatError == null) firstFormatError = result
                is VerifyResult.Expired -> if (firstExpired == null) firstExpired = result
                is VerifyResult.Replayed -> if (firstReplayed == null) firstReplayed = result
                is VerifyResult.InvalidSignature -> if (firstInvalidSig == null) firstInvalidSig = result
            }
        }

        return when {
            firstFormatError != null -> {
                LogBus.w("[直连] 来自 $remoteHost 消息格式非法：${firstFormatError.reason}")
                buildJsonResponse(400, "Bad Request", false, "invalid_format", firstFormatError.reason)
            }
            firstExpired != null -> {
                LogBus.w("[直连] 来自 $remoteHost 安全拦截：时间戳超出允许窗口 (偏差 ${firstExpired.diffSeconds} 秒)")
                buildJsonResponse(401, "Unauthorized", false, "expired", "Timestamp out of allowed window")
            }
            firstReplayed != null -> {
                LogBus.w("[直连] 来自 $remoteHost 安全拦截：检测到重放攻击 (sig=${firstReplayed.sig.take(12)}...)")
                buildJsonResponse(401, "Unauthorized", false, "replayed", "Replayed signature rejected")
            }
            else -> {
                val reason = firstInvalidSig?.reason ?: "Invalid HMAC signature"
                LogBus.w("[直连] 来自 $remoteHost 安全拦截：$reason")
                buildJsonResponse(401, "Unauthorized", false, "invalid_signature", reason)
            }
        }
    }

    private suspend fun handleClient(socket: Socket) {
        val remoteHost = socket.inetAddress?.hostAddress ?: "unknown"
        try {
            socket.soTimeout = SOCKET_READ_TIMEOUT_MS
            val input = socket.getInputStream()

            val headerBytes = readUntilHeaderEnd(input) ?: return
            if (headerBytes.size > MAX_HEADER_BYTES) {
                writeHttpResponse(
                    socket,
                    buildJsonResponse(413, "Payload Too Large", false, "header_too_large", "HTTP header too large")
                )
                return
            }

            val headerText = String(headerBytes, StandardCharsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull()?.trim().orEmpty()
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                writeHttpResponse(
                    socket,
                    buildJsonResponse(400, "Bad Request", false, "invalid_http", "Malformed HTTP request line")
                )
                return
            }

            val method = parts[0]
            val target = parts[1]

            var contentLength = 0
            for (i in 1 until lines.size) {
                val line = lines[i]
                val colonIndex = line.indexOf(':')
                if (colonIndex > 0) {
                    val key = line.substring(0, colonIndex).trim()
                    val value = line.substring(colonIndex + 1).trim()
                    if (key.equals("Content-Length", ignoreCase = true)) {
                        contentLength = value.toIntOrNull() ?: -1
                    }
                }
            }

            if (contentLength < 0) {
                writeHttpResponse(
                    socket,
                    buildJsonResponse(400, "Bad Request", false, "invalid_content_length", "Invalid Content-Length")
                )
                return
            }

            if (contentLength > MAX_BODY_BYTES) {
                writeHttpResponse(
                    socket,
                    buildJsonResponse(413, "Payload Too Large", false, "body_too_large", "Request body exceeds limit")
                )
                return
            }

            val body = if (contentLength > 0) {
                val bodyBytes = readExactBytes(input, contentLength)
                if (bodyBytes == null) {
                    writeHttpResponse(
                        socket,
                        buildJsonResponse(400, "Bad Request", false, "incomplete_body", "Incomplete request body")
                    )
                    return
                }
                String(bodyBytes, StandardCharsets.UTF_8)
            } else {
                ""
            }

            val response = handleRequest(method, target, body, remoteHost)
            writeHttpResponse(socket, response)
        } catch (e: Exception) {
            if (running.get()) {
                LogBus.w("[直连] 处理来自 $remoteHost 的连接异常: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun selectCandidateDevices(deviceQuery: String?): List<DevicePreset> {
        val enabled = devices.filter { it.isReadyForDirect() }
        if (deviceQuery.isNullOrBlank()) {
            return enabled
        }
        val query = deviceQuery.trim()
        return enabled.filter {
            it.id.equals(query, ignoreCase = true) || it.name.equals(query, ignoreCase = true)
        }
    }

    private fun parseTarget(rawTarget: String): Pair<String, String?> {
        val qIdx = rawTarget.indexOf('?')
        if (qIdx < 0) return rawTarget to null

        val path = rawTarget.substring(0, qIdx)
        val queryStr = rawTarget.substring(qIdx + 1)
        var deviceParam: String? = null
        for (pair in queryStr.split("&")) {
            val eqIdx = pair.indexOf('=')
            if (eqIdx > 0) {
                val k = pair.substring(0, eqIdx)
                val v = pair.substring(eqIdx + 1)
                if (k == "device" || k == "target") {
                    deviceParam = try {
                        URLDecoder.decode(v, StandardCharsets.UTF_8.name())
                    } catch (_: Exception) {
                        v
                    }
                    break
                }
            }
        }
        return path to deviceParam
    }

    private fun readUntilHeaderEnd(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var matched = 0
        while (out.size() <= MAX_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) {
                return if (out.size() == 0) null else out.toByteArray()
            }
            out.write(b)
            matched = when (matched) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (matched == 4) {
                return out.toByteArray()
            }
        }
        return out.toByteArray()
    }

    private fun readExactBytes(input: InputStream, length: Int): ByteArray? {
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read == -1) return null
            offset += read
        }
        return buffer
    }

    private fun writeHttpResponse(socket: Socket, response: HttpResponse) {
        val bodyBytes = response.jsonBody.toByteArray(StandardCharsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 ${response.statusCode} ${response.reasonPhrase}\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        val output = socket.getOutputStream()
        output.write(header.toByteArray(StandardCharsets.ISO_8859_1))
        output.write(bodyBytes)
        output.flush()
    }

    private fun buildJsonResponse(
        statusCode: Int,
        reasonPhrase: String,
        ok: Boolean,
        status: String,
        message: String
    ): HttpResponse {
        val json = JSONObject()
            .put("ok", ok)
            .put("status", status)
            .put("message", message)
            .toString()
        return HttpResponse(statusCode, reasonPhrase, json)
    }

    private fun closeQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }

    private fun closeQuietly(server: ServerSocket?) {
        try {
            server?.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        const val WAKE_PATH = "/wake"
        private const val SOCKET_READ_TIMEOUT_MS = 5_000
        private const val MAX_HEADER_BYTES = 4096
        private const val MAX_BODY_BYTES = 4096
        private const val MAX_CONCURRENT_CONNECTIONS = 8
    }
}
