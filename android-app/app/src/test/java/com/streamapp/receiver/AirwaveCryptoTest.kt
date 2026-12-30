package com.streamapp.receiver

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class AirwaveCryptoTest {
    @Test
    fun derivesMatchingP256SessionKeys() {
        val first = AirwaveCrypto.createClientPairing()
        val second = AirwaveCrypto.createClientPairing()
        val sessionId = "05050505050505050505050505050505"

        val firstKey = AirwaveCrypto.deriveStreamKey(
            first.keyPair.private,
            second.publicKey,
            sessionId
        )
        val secondKey = AirwaveCrypto.deriveStreamKey(
            second.keyPair.private,
            first.publicKey,
            sessionId
        )

        assertArrayEquals(firstKey, secondKey)
    }

    @Test
    fun tokenProofMatchesTheRustProtocolVector() {
        assertEquals(
            "ca48f8e419896f305bec36c2a5cb34f7b9475bd04999af71d470b36f3bfd80d6",
            AirwaveCrypto.tokenPairProof(
                "00112233445566778899aabbccddeeff",
                "pub",
                "nonce"
            )
        )
    }

    @Test
    fun qrPairingResponseMatchesTheRustAuthenticationVector() {
        assertEquals(
            "f0153a707b95404b7864a53f4755b7650913abcbf5401142809e18f8c88ec267",
            AirwaveCrypto.tokenPairingResponseAuth(
                "00112233445566778899aabbccddeeff",
                "0102030405060708090a0b0c0d0e0f10",
                "101112131415161718191a1b1c1d1e1f",
                "04abcd"
            )
        )
    }

    @Test
    fun decryptsRustCompatibleAudioAndRejectsTampering() {
        val packet = decodeHex(
            "41575632022000000505050505050505050505050505050500000011000003c0" +
                "dc05eb1dd7da862492c89c3d35c611afcccbc2"
        )
        val frame = AirwaveProtocol.parseAudioPacket(packet, packet.size, ByteArray(16) { 5 })
        assertTrue(frame != null)
        assertArrayEquals(
            byteArrayOf(0x21, 0x32, 0x43),
            AirwaveCrypto.decryptAudioPacket(ByteArray(32) { 9 }, frame!!)
        )

        packet[packet.lastIndex] = (packet.last().toInt() xor 1).toByte()
        val changedFrame = AirwaveProtocol.parseAudioPacket(packet, packet.size, ByteArray(16) { 5 })
        assertTrue(changedFrame != null)
        val failed = runCatching {
            AirwaveCrypto.decryptAudioPacket(ByteArray(32) { 9 }, changedFrame!!)
        }
        assertFalse(failed.isSuccess)
    }

    @Test
    fun encryptsControlMessagesAndRejectsTampering() {
        val key = ByteArray(32) { 7 }
        val plaintext = """{"type":"hello","protocol":"airwave/2"}"""
            .toByteArray(StandardCharsets.UTF_8)
        val envelope = AirwaveCrypto.encryptControlMessage(key, plaintext)

        assertArrayEquals(
            plaintext,
            AirwaveCrypto.decryptControlMessage(
                key,
                envelope.nonce,
                envelope.ciphertext
            )
        )
        val modified = decodeHex(envelope.ciphertext)
        modified[modified.lastIndex] = (modified.last().toInt() xor 1).toByte()
        val failed = runCatching {
            AirwaveCrypto.decryptControlMessage(
                key,
                envelope.nonce,
                encodeHex(modified)
            )
        }
        assertFalse(failed.isSuccess)
    }

    @Test
    fun decryptsRustCompatibleControlMessage() {
        val plaintext = """{"type":"hello","protocol":"airwave/2"}"""
            .toByteArray(StandardCharsets.UTF_8)

        assertArrayEquals(
            plaintext,
            AirwaveCrypto.decryptControlMessage(
                ByteArray(32) { 7 },
                "000102030405060708090a0b",
                "63a39d096d6cfb7355da80f08e374ed6c34cc4e16c0d145e7aec5998efbe1f72" +
                    "bf1923cda5ed4c30c0c354106c36fead553300f828fdac"
            )
        )
    }

    private fun encodeHex(value: ByteArray): String =
        value.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun decodeHex(value: String): ByteArray =
        ByteArray(value.length / 2) { index ->
            value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
}
