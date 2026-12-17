package com.wolrelay.app.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WolSenderTest {

    @Test
    fun cleanMac_andBuildMagicPacket_handlesHyphenAndColonFormats() {
        val expectedMacBytes = byteArrayOf(
            0xAA.toByte(),
            0xBB.toByte(),
            0xCC.toByte(),
            0xDD.toByte(),
            0xEE.toByte(),
            0xFF.toByte()
        )

        val hyphenPacket = WolSender.buildMagicPacket("AA-BB-CC-DD-EE-FF")
        val colonPacket = WolSender.buildMagicPacket("aa:bb:cc:dd:ee:ff")
        val spacedPacket = WolSender.buildMagicPacket("  aa:BB-cc:DD-ee:FF  ")

        assertEquals("AABBCCDDEEFF", WolSender.cleanMac("aa:bb:cc:dd:ee:ff"))
        assertEquals(102, hyphenPacket.size)
        assertEquals(102, colonPacket.size)
        assertArrayEquals(hyphenPacket, colonPacket)
        assertArrayEquals(hyphenPacket, spacedPacket)

        // 前 6 字节必须全为 0xFF
        for (i in 0 until 6) {
            assertEquals(0xFF.toByte(), hyphenPacket[i])
        }

        // 后 96 字节必须为 16 次重复的目标 MAC
        for (repeat in 0 until 16) {
            val slice = hyphenPacket.copyOfRange(6 + repeat * 6, 6 + (repeat + 1) * 6)
            assertArrayEquals(expectedMacBytes, slice)
        }
    }

    @Test
    fun isValidMac_rejectsMalformedInputs() {
        assertTrue(WolSender.isValidMac("00:11:22:33:44:55"))
        assertTrue(WolSender.isValidMac("AA-BB-CC-DD-EE-FF"))
        assertFalse(WolSender.isValidMac("AA:BB:CC:DD:EE"))
        assertFalse(WolSender.isValidMac("GG:BB:CC:DD:EE:FF"))
        assertFalse(WolSender.isValidMac(""))
    }

    @Test(expected = IllegalArgumentException::class)
    fun buildMagicPacket_throwsOnInvalidMac() {
        WolSender.buildMagicPacket("INVALID-MAC")
    }
}
