package com.wolrelay.app.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectHttpServerTest {

    private val now = 1_735_000_000L
    private val secretPc = "secret_pc_001"
    private val secretNas = "secret_nas_002"

    private fun buildSignedBody(
        secret: String,
        ts: Long = now,
        nonce: String = "a1b2c3d4",
        action: String = "wake",
        overrideSig: String? = null
    ): String {
        val sig = overrideSig ?: PayloadVerifier.computeHmacSha256Hex(secret, "$action:$ts:$nonce")
        return JSONObject()
            .put("action", action)
            .put("ts", ts)
            .put("nonce", nonce)
            .put("sig", sig)
            .toString()
    }

    private fun createServer(
        devices: List<DevicePreset>,
        clockSec: () -> Long = { now },
        triggeredDevices: MutableList<String> = mutableListOf()
    ): DirectHttpServer {
        val verifiers = devices.associate { d ->
            d.id to PayloadVerifier(hmacSecret = d.hmacSecret, clockSeconds = clockSec)
        }
        return DirectHttpServer(
            port = 19009,
            devices = devices,
            deviceVerifiers = verifiers,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            onStateChanged = { _, _ -> },
            onWakeTriggered = { device, _, _ ->
                triggeredDevices.add(device.name)
                WolSender.SendResult(
                    cleanedMac = WolSender.cleanMac(device.targetMac),
                    targets = listOf("255.255.255.255"),
                    packetsSent = 3,
                    errors = emptyList()
                )
            }
        )
    }

    @Test
    fun handleRequest_validPayload_returns200AndTriggersWol() = runBlocking {
        val triggered = mutableListOf<String>()
        val pc = DevicePreset(id = "d1", name = "书房台式机", hmacSecret = secretPc, targetMac = "AA:BB:CC:DD:EE:01")
        val server = createServer(listOf(pc), triggeredDevices = triggered)

        val body = buildSignedBody(secretPc)
        val resp = server.handleRequest("POST", "/wake", body, "1.2.3.4")

        assertEquals(200, resp.statusCode)
        val json = JSONObject(resp.jsonBody)
        assertTrue(json.getBoolean("ok"))
        assertEquals("accepted", json.getString("status"))
        assertEquals("书房台式机", json.getString("device"))
        assertEquals(listOf("书房台式机"), triggered)

        // 同一份合法签名二次提交必须被防重放拦截并返回 401
        val replayResp = server.handleRequest("POST", "/wake", body, "1.2.3.4")
        assertEquals(401, replayResp.statusCode)
        assertEquals("replayed", JSONObject(replayResp.jsonBody).getString("status"))
    }

    @Test
    fun handleRequest_invalidSignatureExpiredAndBadFormat_returnExpectedStatusCodes() = runBlocking {
        val pc = DevicePreset(id = "d1", name = "书房台式机", hmacSecret = secretPc, targetMac = "AA:BB:CC:DD:EE:01")
        val server = createServer(listOf(pc))

        // 错误签名 -> 401
        val badSigResp = server.handleRequest("POST", "/wake", buildSignedBody("wrong_secret"), "1.2.3.4")
        assertEquals(401, badSigResp.statusCode)
        assertEquals("invalid_signature", JSONObject(badSigResp.jsonBody).getString("status"))

        // 过期时间戳 -> 401
        val expiredResp = server.handleRequest("POST", "/wake", buildSignedBody(secretPc, ts = now - 35), "1.2.3.4")
        assertEquals(401, expiredResp.statusCode)
        assertEquals("expired", JSONObject(expiredResp.jsonBody).getString("status"))

        // 非法 JSON -> 400
        val badJsonResp = server.handleRequest("POST", "/wake", "{not-json}", "1.2.3.4")
        assertEquals(400, badJsonResp.statusCode)
        assertEquals("invalid_format", JSONObject(badJsonResp.jsonBody).getString("status"))

        // 空请求体 -> 400
        val emptyResp = server.handleRequest("POST", "/wake", "", "1.2.3.4")
        assertEquals(400, emptyResp.statusCode)

        // 错误方法 -> 405
        val methodResp = server.handleRequest("GET", "/wake", "", "1.2.3.4")
        assertEquals(405, methodResp.statusCode)

        // 未知路径 -> 404
        val pathResp = server.handleRequest("POST", "/unknown", buildSignedBody(secretPc), "1.2.3.4")
        assertEquals(404, pathResp.statusCode)
        assertFalse(JSONObject(pathResp.jsonBody).getBoolean("ok"))
    }

    @Test
    fun handleRequest_multiDevice_routesBySecretOrQueryParam() = runBlocking {
        val triggered = mutableListOf<String>()
        val pc = DevicePreset(id = "d1", name = "书房台式机", hmacSecret = secretPc, targetMac = "AA:BB:CC:DD:EE:01")
        val nas = DevicePreset(id = "d2", name = "客厅NAS", hmacSecret = secretNas, targetMac = "AA:BB:CC:DD:EE:02")
        val server = createServer(listOf(pc, nas), triggeredDevices = triggered)

        // 按密钥自动匹配第 2 台设备
        val respBySecret = server.handleRequest("POST", "/wake", buildSignedBody(secretNas, nonce = "n1"), "::1")
        assertEquals(200, respBySecret.statusCode)
        assertEquals("客厅NAS", JSONObject(respBySecret.jsonBody).getString("device"))

        // 共用密钥时通过 ?device= 定向匹配
        val sharedPc = DevicePreset(id = "s1", name = "PC1", hmacSecret = secretPc, targetMac = "AA:BB:CC:DD:EE:11")
        val sharedNas = DevicePreset(id = "s2", name = "NAS2", hmacSecret = secretPc, targetMac = "AA:BB:CC:DD:EE:22")
        val sharedTriggered = mutableListOf<String>()
        val sharedServer = createServer(listOf(sharedPc, sharedNas), triggeredDevices = sharedTriggered)

        val respTargeted = sharedServer.handleRequest("POST", "/wake?device=NAS2", buildSignedBody(secretPc, nonce = "n2"), "::1")
        assertEquals(200, respTargeted.statusCode)
        assertEquals(listOf("NAS2"), sharedTriggered)
    }
}
