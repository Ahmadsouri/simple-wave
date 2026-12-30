package com.streamapp.receiver

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal object AirwaveCrypto {
    private const val PROTOCOL = "airwave/2"
    private val publicKeyPrefix =
        decodeHex("3059301306072a8648ce3d020106082a8648ce3d030107034200")

    data class ClientPairing(
        val keyPair: KeyPair,
        val publicKey: String,
        val nonce: String
    )

    data class EncryptedControlMessage(val nonce: String, val ciphertext: String)

    fun createClientPairing(): ClientPairing {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val keyPair = generator.generateKeyPair()
        val publicKey = keyPair.public.encoded.takeLast(65).toByteArray()
        val nonce = ByteArray(16).also(SecureRandom()::nextBytes)
        return ClientPairing(keyPair, encodeHex(publicKey), encodeHex(nonce))
    }

    fun tokenPairProof(token: String, clientPublicKey: String, clientNonce: String): String {
        val key = decodeHex(token)
        require(key.size == 16) { "Invalid pairing token." }
        return encodeHex(hmac(key, "$PROTOCOL|pair|$clientPublicKey|$clientNonce".toByteArray(StandardCharsets.UTF_8)))
    }

    fun tokenPairingResponseAuth(
        token: String,
        sessionId: String,
        clientNonce: String,
        serverPublicKey: String
    ): String {
        val key = decodeHex(token)
        require(key.size == 16) { "Invalid pairing token." }
        val message =
            "$PROTOCOL|paired-token|$sessionId|$clientNonce|$serverPublicKey"
                .toByteArray(StandardCharsets.UTF_8)
        return encodeHex(hmac(key, message))
    }

    fun deriveStreamKey(privateKey: PrivateKey, serverPublicKey: String, sessionId: String): ByteArray {
        val publicKeyBytes = decodeHex(serverPublicKey)
        require(publicKeyBytes.size == 65 && publicKeyBytes[0] == 4.toByte()) {
            "The PC sent an invalid pairing key."
        }
        val sessionBytes = decodeHex(sessionId)
        require(sessionBytes.size == 16) { "The PC sent an invalid stream session." }
        val encodedPublicKey = publicKeyPrefix + publicKeyBytes
        val publicKey = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(encodedPublicKey))
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(publicKey, true)
        val sharedSecret = agreement.generateSecret()
        val pseudorandomKey = hmac(sessionBytes, sharedSecret)
        return hmac(
            pseudorandomKey,
            "airwave/2 audio and control".toByteArray(StandardCharsets.UTF_8) + byteArrayOf(1)
        )
    }

    fun pairingResponseAuth(
        streamKey: ByteArray,
        sessionId: String,
        clientNonce: String,
        serverPublicKey: String
    ): String = encodeHex(
        hmac(
            streamKey,
            "$PROTOCOL|paired|$sessionId|$clientNonce|$serverPublicKey"
                .toByteArray(StandardCharsets.UTF_8)
        )
    )

    fun controlAuth(streamKey: ByteArray, kind: String, sessionId: String): String =
        encodeHex(hmac(streamKey, "$PROTOCOL|$kind|$sessionId".toByteArray(StandardCharsets.UTF_8)))

    fun verifyControlAuth(streamKey: ByteArray, kind: String, sessionId: String, auth: String): Boolean =
        runCatching {
            MessageDigest.isEqual(
                hmac(streamKey, "$PROTOCOL|$kind|$sessionId".toByteArray(StandardCharsets.UTF_8)),
                decodeHex(auth)
            )
        }.getOrDefault(false)

    fun encryptControlMessage(streamKey: ByteArray, message: ByteArray): EncryptedControlMessage {
        val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(streamKey, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD("airwave/2|control".toByteArray(StandardCharsets.UTF_8))
        val ciphertext = cipher.doFinal(message)
        return EncryptedControlMessage(encodeHex(nonce), encodeHex(ciphertext))
    }

    fun decryptControlMessage(streamKey: ByteArray, nonceHex: String, ciphertextHex: String): ByteArray {
        val nonce = decodeHex(nonceHex)
        require(nonce.size == 12) { "The PC sent an invalid control nonce." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(streamKey, "AES"),
            GCMParameterSpec(128, nonce)
        )
        cipher.updateAAD("airwave/2|control".toByteArray(StandardCharsets.UTF_8))
        return cipher.doFinal(decodeHex(ciphertextHex))
    }

    fun decryptAudioPacket(streamKey: ByteArray, frame: AirwaveProtocol.AudioFrame): ByteArray {
        val nonce = ByteBuffer.allocate(12)
            .order(ByteOrder.BIG_ENDIAN)
            .put(frame.sessionId.copyOfRange(0, 8))
            .putInt(frame.sequence.toInt())
            .array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(streamKey, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(frame.header)
        return cipher.doFinal(frame.payload)
    }

    private fun hmac(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }

    private fun decodeHex(value: String): ByteArray {
        require(value.length % 2 == 0 && value.matches(Regex("[0-9a-fA-F]*"))) {
            "Invalid hexadecimal value."
        }
        return ByteArray(value.length / 2) { index ->
            value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    private fun encodeHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
