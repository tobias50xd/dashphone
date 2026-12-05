package com.dashphone.app.bluetooth

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LengthPrefixedFrameCodecTest {
    private val codec = LengthPrefixedFrameCodec(maxFrameBytes = 8)

    @Test
    fun `round trips a payload`() {
        val payload = byteArrayOf(1, 2, 3, 4)
        val output = ByteArrayOutputStream()
        codec.write(output, payload)

        assertArrayEquals(payload, codec.read(ByteArrayInputStream(output.toByteArray())))
    }

    @Test
    fun `rejects an empty payload`() {
        assertThrows(InvalidBluetoothFrameException::class.java) {
            codec.write(ByteArrayOutputStream(), byteArrayOf())
        }
    }

    @Test
    fun `rejects an oversized declared frame`() {
        val declaredNineBytes = byteArrayOf(0, 0, 0, 9)
        assertThrows(InvalidBluetoothFrameException::class.java) {
            codec.read(ByteArrayInputStream(declaredNineBytes))
        }
    }

    @Test
    fun `fails a truncated frame`() {
        val truncated = byteArrayOf(0, 0, 0, 3, 1)
        assertThrows(EOFException::class.java) {
            codec.read(ByteArrayInputStream(truncated))
        }
    }
}
