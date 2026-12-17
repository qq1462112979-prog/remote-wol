package com.wolrelay.app.core

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object LogBus {

    enum class ConnectionState(val displayName: String) {
        STOPPED("已停止"),
        DISABLED("未启用"),
        CONNECTING("连接中..."),
        CONNECTED("已连接"),
        RECONNECTING("重连中..."),
        NETWORK_UNAVAILABLE("网络断开")
    }

    enum class DirectServerState(val displayName: String) {
        STOPPED("未启动"),
        DISABLED("未启用"),
        LISTENING("监听中"),
        ERROR("启动失败")
    }

    private const val TAG = "WoLRelay"
    private const val MAX_LOG_ENTRIES = 100

    private val lock = Any()
    private val buffer = ArrayDeque<String>(MAX_LOG_ENTRIES)

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    private val _connectionState = MutableStateFlow(ConnectionState.STOPPED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _directServerState = MutableStateFlow(DirectServerState.STOPPED)
    val directServerState: StateFlow<DirectServerState> = _directServerState.asStateFlow()

    private val _directListenPort = MutableStateFlow<Int?>(null)
    val directListenPort: StateFlow<Int?> = _directListenPort.asStateFlow()

    fun setServiceRunning(running: Boolean) {
        _serviceRunning.value = running
    }

    fun setConnectionState(state: ConnectionState) {
        _connectionState.value = state
    }

    fun setDirectServerState(state: DirectServerState, port: Int? = null) {
        _directServerState.value = state
        _directListenPort.value = if (state == DirectServerState.LISTENING) port else null
    }

    fun i(message: String) {
        append("INFO", message)
        safeAndroidLog(Log.INFO, message)
    }

    fun w(message: String) {
        append("WARN", message)
        safeAndroidLog(Log.WARN, message)
    }

    fun e(message: String, throwable: Throwable? = null) {
        val fullMessage = if (throwable != null) {
            val detail = throwable.message ?: throwable.javaClass.simpleName
            "$message: $detail"
        } else {
            message
        }
        append("ERR ", fullMessage)
        safeAndroidLog(Log.ERROR, fullMessage, throwable)
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _logs.value = emptyList()
        }
    }

    private fun append(level: String, message: String) {
        val timestamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "[$timestamp] [$level] $message"
        synchronized(lock) {
            if (buffer.size >= MAX_LOG_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(line)
            _logs.value = buffer.toList()
        }
    }

    private fun safeAndroidLog(priority: Int, message: String, throwable: Throwable? = null) {
        try {
            if (throwable != null) {
                Log.println(priority, TAG, "$message\n${Log.getStackTraceString(throwable)}")
            } else {
                Log.println(priority, TAG, message)
            }
        } catch (_: Throwable) {
            // Safe fallback when invoked outside Android runtime
        }
    }
}
