package com.wolrelay.app.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

object WolSender {

    const val DEFAULT_WOL_PORT = 9
    const val DEFAULT_REPEAT_COUNT = 3
    const val DEFAULT_INTERVAL_MS = 100L
    const val MAGIC_PACKET_LENGTH = 102
    private const val GLOBAL_BROADCAST_IP = "255.255.255.255"
    private val HEX_MAC_REGEX = Regex("^[0-9A-F]{12}$")

    data class SendResult(
        val cleanedMac: String,
        val targets: List<String>,
        val packetsSent: Int,
        val errors: List<String>
    ) {
        val isSuccess: Boolean get() = packetsSent > 0
    }

    /**
     * 清洗 MAC 地址：移除 ':'、'-' 与空白字符并转为 12 位大写十六进制。
     */
    fun cleanMac(mac: String): String {
        val cleaned = mac
            .replace(":", "")
            .replace("-", "")
            .replace(Regex("\\s+"), "")
            .uppercase()
        require(HEX_MAC_REGEX.matches(cleaned)) {
            "无效的 MAC 地址格式: $mac"
        }
        return cleaned
    }

    fun isValidMac(mac: String): Boolean {
        return try {
            cleanMac(mac)
            true
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    /**
     * 构造标准 102 字节 WoL 魔术包：6 字节 0xFF + 16 次重复的 6 字节 MAC 地址。
     */
    fun buildMagicPacket(mac: String): ByteArray {
        val cleaned = cleanMac(mac)
        val macBytes = ByteArray(6) { index ->
            cleaned.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }

        val packet = ByteArray(MAGIC_PACKET_LENGTH)
        for (i in 0 until 6) {
            packet[i] = 0xFF.toByte()
        }
        for (repeat in 0 until 16) {
            System.arraycopy(macBytes, 0, packet, 6 + repeat * 6, 6)
        }
        return packet
    }

    /**
     * 收集本机活跃 IPv4 网卡的子网广播地址，并追加全局广播地址 255.255.255.255。
     */
    fun discoverBroadcastAddresses(): List<InetAddress> {
        val addresses = LinkedHashMap<String, InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val netIf = interfaces.nextElement()
                if (!netIf.isUp || netIf.isLoopback || netIf.isVirtual) {
                    continue
                }
                for (ifAddr in netIf.interfaceAddresses) {
                    val broadcast = ifAddr.broadcast
                    if (broadcast is Inet4Address && !broadcast.isLoopbackAddress) {
                        addresses[broadcast.hostAddress ?: continue] = broadcast
                    }
                }
            }
        } catch (_: Exception) {
            // 网卡枚举失败时仍会回退至全局广播地址
        }

        val globalBroadcast = InetAddress.getByName(GLOBAL_BROADCAST_IP)
        addresses[GLOBAL_BROADCAST_IP] = globalBroadcast
        return addresses.values.toList()
    }

    /**
     * 同时向局域网子网广播地址与全局广播地址 255.255.255.255 的 UDP 9 端口各发送 3 次（间隔 100ms）。
     */
    suspend fun sendWakeOnLan(
        mac: String,
        port: Int = DEFAULT_WOL_PORT,
        repeatCount: Int = DEFAULT_REPEAT_COUNT,
        intervalMs: Long = DEFAULT_INTERVAL_MS
    ): SendResult = withContext(Dispatchers.IO) {
        val cleanedMac = cleanMac(mac)
        val magicPacket = buildMagicPacket(cleanedMac)
        val targets = discoverBroadcastAddresses()
        val targetStrings = targets.mapNotNull { it.hostAddress }
        val errors = mutableListOf<String>()
        var sentCount = 0

        DatagramSocket().use { socket ->
            socket.broadcast = true
            for (target in targets) {
                val hostLabel = target.hostAddress ?: target.toString()
                for (attempt in 1..repeatCount) {
                    try {
                        val datagram = DatagramPacket(magicPacket, magicPacket.size, target, port)
                        socket.send(datagram)
                        sentCount++
                    } catch (e: Exception) {
                        errors.add("$hostLabel #$attempt 失败: ${e.message ?: e.javaClass.simpleName}")
                    }
                    if (attempt < repeatCount && intervalMs > 0) {
                        delay(intervalMs)
                    }
                }
            }
        }

        SendResult(
            cleanedMac = cleanedMac,
            targets = targetStrings,
            packetsSent = sentCount,
            errors = errors
        )
    }
}
