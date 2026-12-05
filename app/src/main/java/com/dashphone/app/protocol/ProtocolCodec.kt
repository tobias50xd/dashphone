package com.dashphone.app.protocol

import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

object ProtocolCodec {
    fun encode(envelope: ProtocolEnvelope): ByteArray {
        val body = ProtocolJson.encodeToString(envelope).encodeToByteArray()
        require(body.size <= MAX_FRAME_BYTES) { "Protocol frame exceeds $MAX_FRAME_BYTES bytes" }
        return ByteBuffer.allocate(Int.SIZE_BYTES + body.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(body.size)
            .put(body)
            .array()
    }

    /** Reads exactly one length-prefixed frame. Returns null only for a clean EOF before a frame. */
    fun read(input: InputStream): ProtocolEnvelope? {
        val lengthBytes = ByteArray(Int.SIZE_BYTES)
        val first = input.read()
        if (first == -1) return null
        lengthBytes[0] = first.toByte()
        readFully(input, lengthBytes, 1, lengthBytes.size - 1)
        val length = ByteBuffer.wrap(lengthBytes).order(ByteOrder.BIG_ENDIAN).int
        require(length in 1..MAX_FRAME_BYTES) { "Invalid protocol frame length: $length" }
        val body = ByteArray(length)
        readFully(input, body, 0, length)
        val envelope = try {
            ProtocolJson.decodeFromString<ProtocolEnvelope>(body.decodeToString())
        } catch (error: SerializationException) {
            throw IllegalArgumentException("Malformed protocol frame", error)
        }
        require(envelope.version == CURRENT_PROTOCOL_VERSION) {
            "Unsupported protocol version ${envelope.version}"
        }
        return envelope
    }

    private fun readFully(input: InputStream, bytes: ByteArray, offset: Int, count: Int) {
        var position = offset
        val end = offset + count
        while (position < end) {
            val read = input.read(bytes, position, end - position)
            if (read == -1) throw EOFException("Unexpected end of protocol frame")
            position += read
        }
    }
}
