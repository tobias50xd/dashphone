package com.dashphone.app.bluetooth

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/** Four-byte, network-byte-order length followed by an opaque payload. */
class LengthPrefixedFrameCodec(
    private val maxFrameBytes: Int = BluetoothConfig.MAX_FRAME_BYTES,
) {
    init {
        require(maxFrameBytes > 0) { "maxFrameBytes must be positive" }
    }

    @Throws(EOFException::class, InvalidBluetoothFrameException::class)
    fun read(input: InputStream): ByteArray {
        val length = DataInputStream(input).readInt()
        if (length <= 0 || length > maxFrameBytes) {
            throw InvalidBluetoothFrameException(
                "Bluetooth frame length $length is outside 1..$maxFrameBytes",
            )
        }
        return ByteArray(length).also { DataInputStream(input).readFully(it) }
    }

    @Throws(InvalidBluetoothFrameException::class)
    fun write(output: OutputStream, payload: ByteArray) {
        if (payload.isEmpty() || payload.size > maxFrameBytes) {
            throw InvalidBluetoothFrameException(
                "Bluetooth frame length ${payload.size} is outside 1..$maxFrameBytes",
            )
        }
        DataOutputStream(output).apply {
            writeInt(payload.size)
            write(payload)
            flush()
        }
    }
}
