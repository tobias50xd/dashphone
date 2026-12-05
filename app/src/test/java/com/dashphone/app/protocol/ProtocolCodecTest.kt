package com.dashphone.app.protocol

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.nio.ByteBuffer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProtocolCodecTest {
    @Test
    fun roundTrip_preservesEnvelope() {
        val envelope = ProtocolEnvelope(
            id = "message-1",
            type = MessageTypes.COMMAND,
            correlationId = "request-0",
            payload = buildJsonObject { put("command", CommandType.START_CAMERA.name) },
        )

        assertEquals(envelope, ProtocolCodec.read(ByteArrayInputStream(ProtocolCodec.encode(envelope))))
    }

    @Test
    fun cleanEndOfStream_returnsNull() {
        assertNull(ProtocolCodec.read(ByteArrayInputStream(byteArrayOf())))
    }

    @Test(expected = EOFException::class)
    fun truncatedFrame_isRejected() {
        ProtocolCodec.read(ByteArrayInputStream(byteArrayOf(0, 0, 0, 10, 1, 2)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun oversizedFrame_isRejectedBeforeAllocation() {
        val header = ByteBuffer.allocate(4).putInt(MAX_FRAME_BYTES + 1).array()
        ProtocolCodec.read(ByteArrayInputStream(header))
    }

    @Test(expected = IllegalArgumentException::class)
    fun unsupportedVersion_isRejected() {
        val frame = ProtocolCodec.encode(ProtocolEnvelope(version = 9, id = "x", type = MessageTypes.HEARTBEAT))
        ProtocolCodec.read(ByteArrayInputStream(frame))
    }

    @Test
    fun stabilizationCommand_roundTripsDisabledSetting() {
        val command = CommandEnvelope(
            id = "stabilization-1",
            type = CommandType.SET_STABILIZATION,
            stabilizationEnabled = false,
        )
        val encoded = ProtocolJson.encodeToString(CommandEnvelope.serializer(), command)

        assertEquals(
            command,
            ProtocolJson.decodeFromString(CommandEnvelope.serializer(), encoded),
        )
    }

    @Test
    fun legacyPayloads_defaultStabilizationControlToDisabled() {
        val status = ProtocolJson.decodeFromString(
            ClientStatus.serializer(),
            "{\"state\":\"ARMED_IDLE\"}",
        )
        val capabilities = ProtocolJson.decodeFromString(
            ClientCapabilities.serializer(),
            "{}",
        )

        assertEquals(false, status.stabilizationRequested)
        assertEquals(false, capabilities.stabilizationControlSupported)
    }
}
