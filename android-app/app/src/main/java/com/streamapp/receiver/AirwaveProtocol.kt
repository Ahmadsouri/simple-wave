package com.streamapp.receiver

import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

internal object AirwaveProtocol {
    const val HEADER_SIZE = 32
    const val PAIRING_VERSION = 1
    private const val SESSION_ID_SIZE = 16
    private const val MAX_OPUS_BYTES = 1275
    private const val GCM_TAG_SIZE = 16

    data class Pairing(val host: String, val token: String)
    data class AudioFrame(
        val sessionId: ByteArray,
        val sequence: Long,
        val timestamp: Long,
        val header: ByteArray,
        val payload: ByteArray
    )

    fun supportsPairingVersion(version: Int): Boolean = version == PAIRING_VERSION

    fun parsePairingLink(value: String): Pairing? = runCatching {
        val uri = URI(value.trim())
        if (uri.scheme != "airwave" || uri.host != "pair") return null
        val query = uri.rawQuery
            ?.split('&')
            ?.mapNotNull { item ->
                val index = item.indexOf('=')
                if (index < 0) null else {
                    val key = URLDecoder.decode(item.substring(0, index), StandardCharsets.UTF_8.name())
                    val content = URLDecoder.decode(item.substring(index + 1), StandardCharsets.UTF_8.name())
                    key to content
                }
            }
            ?.toMap() ?: return null
        val host = query["host"] ?: return null
        val token = query["token"] ?: return null
        if (query["port"]?.toIntOrNull() != 45820) return null
        if (!host.matches(Regex("[0-9a-fA-F:.]+"))) return null
        if (!token.matches(Regex("[0-9a-fA-F]{32}"))) return null
        Pairing(host, token)
    }.getOrNull()

    fun parseAudioPacket(data: ByteArray, length: Int, expectedSessionId: ByteArray?): AudioFrame? {
        if (length <= HEADER_SIZE + GCM_TAG_SIZE ||
            length > data.size ||
            length - HEADER_SIZE - GCM_TAG_SIZE > MAX_OPUS_BYTES
        ) return null
        if (data[0] != 'A'.code.toByte() ||
            data[1] != 'W'.code.toByte() ||
            data[2] != 'V'.code.toByte() ||
            data[3] != '2'.code.toByte() ||
            data[4].toInt() != 2 ||
            data[5].toInt() != HEADER_SIZE
        ) return null

        return runCatching {
            val header = ByteBuffer.wrap(data, 6, HEADER_SIZE - 6).order(ByteOrder.BIG_ENDIAN)
            header.short
            val sessionId = ByteArray(SESSION_ID_SIZE)
            header.get(sessionId)
            if (expectedSessionId == null || !sessionId.contentEquals(expectedSessionId)) return null
            val sequence = header.int.toLong() and 0xffffffffL
            val timestamp = header.int.toLong() and 0xffffffffL
            AudioFrame(
                sessionId,
                sequence,
                timestamp,
                data.copyOfRange(0, HEADER_SIZE),
                data.copyOfRange(HEADER_SIZE, length)
            )
        }.getOrNull()
    }
}
