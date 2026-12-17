package com.wolsender.app.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PayloadSignerTest {

    @Test
    fun computeSignature_matchesStandardHmacSha256Vector() {
        val secret = "test_hmac_secret_2026_!@#"
        val sig = PayloadSigner.computeSignature(
            hmacSecret = secret,
            action = "wake",
            ts = 1_735_000_000L,
            nonce = "a1b2c3d4"
        )

        assertEquals(64, sig.length)
        assertEquals(
            "acacff68f7a2665220a1bc4469761baa237a9ee407dc58ddef32853a0eb850dd",
            sig
        )
    }

    @Test
    fun buildSignedPublishRequest_producesValidNestedEmqxJson() {
        val secret = "test_hmac_secret_2026_!@#"
        val topic = "wol/secret_channel_32chars/cmd"
        val ts = 1_735_000_000L
        val nonce = "a1b2c3d4e5f60718"

        val signed = PayloadSigner.buildSignedPublishRequest(
            topic = "  $topic  ",
            hmacSecret = secret,
            ts = ts,
            nonce = nonce
        )

        val outer = JSONObject(signed.emqxBodyJson)
        assertEquals(topic, outer.getString("topic"))
        assertEquals(1, outer.getInt("qos"))
        assertFalse(outer.getBoolean("retain"))

        val payloadRaw = outer.get("payload")
        assertTrue("payload 必须是字符串类型", payloadRaw is String)

        val inner = JSONObject(payloadRaw as String)
        assertEquals("wake", inner.getString("action"))
        assertEquals(ts, inner.getLong("ts"))
        assertEquals(nonce, inner.getString("nonce"))
        assertEquals(signed.sig, inner.getString("sig"))
        assertEquals(64, inner.getString("sig").length)
    }

    @Test
    fun buildPublishUrl_cleansSpacesSchemeTrailingSlashAndPort() {
        val expected = "https://tf2a9939.ala.asia-southeast1.emqxsl.com:8443/api/v5/publish"

        assertEquals(
            expected,
            PayloadSigner.buildPublishUrl("tf2a9939.ala.asia-southeast1.emqxsl.com")
        )
        assertEquals(
            expected,
            PayloadSigner.buildPublishUrl("  https://tf2a9939.ala.asia-southeast1.emqxsl.com/  ")
        )
        assertEquals(
            expected,
            PayloadSigner.buildPublishUrl("HTTPS://tf2a9939.ala.asia-southeast1.emqxsl.com/api/v5/publish")
        )
        assertEquals(
            expected,
            PayloadSigner.buildPublishUrl("http://tf2a9939.ala.asia-southeast1.emqxsl.com:8883/")
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun buildPublishUrl_blankHost_throwsIllegalArgumentException() {
        PayloadSigner.buildPublishUrl("   https:///   ")
    }

    @Test
    fun generateNonce_returns16CharLowercaseHex() {
        val n1 = PayloadSigner.generateNonce()
        val n2 = PayloadSigner.generateNonce()
        val hexRegex = Regex("^[0-9a-f]{16}$")

        assertTrue(hexRegex.matches(n1))
        assertTrue(hexRegex.matches(n2))
        assertNotEquals(n1, n2)
    }
}
