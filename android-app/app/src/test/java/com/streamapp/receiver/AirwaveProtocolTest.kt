package com.streamapp.receiver

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AirwaveProtocolTest {
    @Test
    fun identifiesPairingCompatibleSenders() {
        assertTrue(AirwaveProtocol.supportsPairingVersion(AirwaveProtocol.PAIRING_VERSION))
        assertFalse(AirwaveProtocol.supportsPairingVersion(-1))
        assertFalse(AirwaveProtocol.supportsPairingVersion(AirwaveProtocol.PAIRING_VERSION + 1))
    }

    @Test
    fun parsesDesktopPairingUri() {
        val token = "0123456789abcdef0123456789abcdef"
        val link = "airwave://pair?host=192.168.1.8&port=45820&token=$token"

        val pairing = AirwaveProtocol.parsePairingLink(link)

        assertEquals("192.168.1.8", pairing?.host)
        assertEquals(token, pairing?.token)
    }

    @Test
    fun rejectsIncorrectPairingUriAndToken() {
        assertNull(AirwaveProtocol.parsePairingLink("https://pair?host=192.168.1.8&token=bad"))
        assertNull(AirwaveProtocol.parsePairingLink("airwave://pair?host=example.com&port=45820&token=bad"))
        assertNull(AirwaveProtocol.parsePairingLink("airwave://pair?host=192.168.1.8&port=45820&token=bad"))
    }

    @Test
    fun parsesThePcBigEndianAudioHeader() {
        val session = ByteArray(16) { (it + 1).toByte() }
        val encryptedPayload = ByteArray(19) { it.toByte() }
        val packet = ByteBuffer.allocate(AirwaveProtocol.HEADER_SIZE + encryptedPayload.size)
            .order(ByteOrder.BIG_ENDIAN)
            .put("AWV2".toByteArray(StandardCharsets.US_ASCII))
            .put(2)
            .put(AirwaveProtocol.HEADER_SIZE.toByte())
            .putShort(0)
            .put(session)
            .putInt(0x10203040)
            .putInt(0x50607080)
            .put(encryptedPayload)
            .array()

        val frame = AirwaveProtocol.parseAudioPacket(packet, packet.size, session)

        assertEquals(0x10203040L, frame?.sequence)
        assertEquals(0x50607080L, frame?.timestamp)
        assertArrayEquals(session, frame?.sessionId)
        assertArrayEquals(packet.copyOfRange(0, AirwaveProtocol.HEADER_SIZE), frame?.header)
        assertArrayEquals(encryptedPayload, frame?.payload)
    }

    @Test
    fun rejectsShortPacketsAndPacketsFromAnotherSession() {
        val session = ByteArray(16)
        val packet = ByteArray(AirwaveProtocol.HEADER_SIZE + 17)
        "AWV2".toByteArray(StandardCharsets.US_ASCII).copyInto(packet)
        packet[4] = 2
        packet[5] = AirwaveProtocol.HEADER_SIZE.toByte()

        assertNull(AirwaveProtocol.parseAudioPacket(packet, AirwaveProtocol.HEADER_SIZE, session))
        assertNull(AirwaveProtocol.parseAudioPacket(packet, packet.size, ByteArray(16) { 1 }))
    }
}
