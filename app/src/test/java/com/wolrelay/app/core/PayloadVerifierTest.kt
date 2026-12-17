package com.wolrelay.app.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PayloadVerifierTest {

    private val secret = "test_hmac_secret_2026_!@#"

    private fun buildSignedPayload(
        action: String = "wake",
        ts: Long,
        nonce: String = "a1b2c3d4",
        signSecret: String = secret,
        overrideSig: String? = null
    ): String {
        val sig = overrideSig ?: PayloadVerifier.computeHmacSha256Hex(
            signSecret,
            "$action:$ts:$nonce"
        )
        return JSONObject()
            .put("action", action)
            .put("ts", ts)
            .put("nonce", nonce)
            .put("sig", sig)
            .toString()
    }

    @Test
    fun verify_validSignatureWithinWindow_returnsValid() {
        val now = 1_735_000_000L
        val verifier = PayloadVerifier(hmacSecret = secret, clockSeconds = { now })

        val exactResult = verifier.verify(buildSignedPayload(ts = now, nonce = "n1"))
        assertTrue(exactResult is VerifyResult.Valid)
        exactResult as VerifyResult.Valid
        assertEquals(now, exactResult.ts)
        assertEquals("n1", exactResult.nonce)

        val boundaryPast = verifier.verify(buildSignedPayload(ts = now - 30, nonce = "n2"))
        assertTrue(boundaryPast is VerifyResult.Valid)

        val boundaryFuture = verifier.verify(buildSignedPayload(ts = now + 30, nonce = "n3"))
        assertTrue(boundaryFuture is VerifyResult.Valid)
    }

    @Test
    fun verify_expiredTimestampOver30Seconds_returnsExpired() {
        val now = 1_735_000_000L
        val verifier = PayloadVerifier(hmacSecret = secret, clockSeconds = { now })

        val pastExpired = verifier.verify(buildSignedPayload(ts = now - 31, nonce = "old1"))
        assertTrue(pastExpired is VerifyResult.Expired)
        assertEquals(31L, (pastExpired as VerifyResult.Expired).diffSeconds)

        val futureExpired = verifier.verify(buildSignedPayload(ts = now + 31, nonce = "fut1"))
        assertTrue(futureExpired is VerifyResult.Expired)
        assertEquals(31L, (futureExpired as VerifyResult.Expired).diffSeconds)
    }

    @Test
    fun verify_replayedValidPayload_returnsReplayedOnSecondSubmit() {
        var currentTime = 1_735_000_000L
        val verifier = PayloadVerifier(hmacSecret = secret, clockSeconds = { currentTime })
        val payload = buildSignedPayload(ts = currentTime, nonce = "replay01")

        val first = verifier.verify(payload)
        assertTrue(first is VerifyResult.Valid)

        currentTime += 5
        val second = verifier.verify(payload)
        assertTrue(second is VerifyResult.Replayed)
    }

    @Test
    fun verify_tamperedTsOrActionWithoutUpdatingSig_returnsInvalidSignature() {
        val now = 1_735_000_000L
        val verifier = PayloadVerifier(hmacSecret = secret, clockSeconds = { now })
        val originalSig = PayloadVerifier.computeHmacSha256Hex(secret, "wake:$now:nonce1")

        // 篡改 ts 但保留原签名
        val tamperedTs = buildSignedPayload(
            action = "wake",
            ts = now + 1,
            nonce = "nonce1",
            overrideSig = originalSig
        )
        assertTrue(verifier.verify(tamperedTs) is VerifyResult.InvalidSignature)

        // 篡改 action 但保留原签名
        val tamperedAction = buildSignedPayload(
            action = "reboot",
            ts = now,
            nonce = "nonce1",
            overrideSig = originalSig
        )
        assertTrue(verifier.verify(tamperedAction) is VerifyResult.InvalidSignature)
    }

    @Test
    fun verify_invalidJsonOrMissingFields_returnsInvalidFormat() {
        val now = 1_735_000_000L
        val verifier = PayloadVerifier(hmacSecret = secret, clockSeconds = { now })

        assertTrue(verifier.verify("not-a-json") is VerifyResult.InvalidFormat)
        assertTrue(
            verifier.verify("""{"action":"wake","ts":$now,"nonce":"","sig":"${"a".repeat(64)}"}""")
                is VerifyResult.InvalidFormat
        )
        assertTrue(
            verifier.verify("""{"action":"wake","ts":$now,"nonce":"n1","sig":"short"}""")
                is VerifyResult.InvalidFormat
        )
    }
}
