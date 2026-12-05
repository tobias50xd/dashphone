package com.dashphone.app.bluetooth

import com.dashphone.app.protocol.MessageTypes
import com.dashphone.app.protocol.ProtocolEnvelope
import com.dashphone.app.protocol.ProtocolJson
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.decodeFromString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ProtocolSessionTest {
    @Test
    fun `correlates a response to its request`() = runTest(UnconfinedTestDispatcher()) {
        val endpoint = FakeBluetoothEndpoint()
        val session = ProtocolSession(endpoint, this)
        session.start()
        val request = ProtocolEnvelope(id = "request-1", type = MessageTypes.COMMAND)

        val result = async { session.request(request) }
        assertEquals(request, endpoint.sent.receive().decodeEnvelope())
        val response = ProtocolEnvelope(
            id = "response-1",
            type = MessageTypes.ACK,
            correlationId = request.id,
        )
        endpoint.receive(response)

        assertEquals(response, result.await())
        session.stop()
    }

    @Test
    fun `replays cached response without emitting duplicate request`() =
        runTest(UnconfinedTestDispatcher()) {
            val endpoint = FakeBluetoothEndpoint()
            val session = ProtocolSession(endpoint, this)
            session.start()
            val request = ProtocolEnvelope(id = "command-1", type = MessageTypes.COMMAND)
            val delivered = Channel<ProtocolEnvelope>(Channel.UNLIMITED)
            val collectJob = launch { session.messages.collect(delivered::send) }

            endpoint.receive(request)
            assertEquals(request, delivered.receive())
            val response = ProtocolEnvelope(
                id = "ack-1",
                type = MessageTypes.ACK,
                correlationId = request.id,
            )
            session.respondOnce(request, response)
            assertEquals(response, endpoint.sent.receive().decodeEnvelope())

            endpoint.receive(request)
            assertEquals(response, endpoint.sent.receive().decodeEnvelope())
            assertFalse(delivered.tryReceive().isSuccess)
            collectJob.cancel()
            session.stop()
        }

    private fun ByteArray.decodeEnvelope(): ProtocolEnvelope =
        ProtocolJson.decodeFromString(decodeToString())
}

private class FakeBluetoothEndpoint : BluetoothEndpoint {
    private val _state = MutableStateFlow<BluetoothConnectionState>(
        BluetoothConnectionState.Connected(BluetoothPeer("00:11:22:33:44:55", "Fake", true)),
    )
    override val state: StateFlow<BluetoothConnectionState> = _state
    private val received = MutableSharedFlow<ByteArray>(extraBufferCapacity = 8)
    override val incomingFrames: Flow<ByteArray> = received
    val sent = Channel<ByteArray>(Channel.UNLIMITED)

    override fun start() = Unit
    override suspend fun stop() = Unit
    override suspend fun send(frame: ByteArray) { sent.send(frame) }

    suspend fun receive(envelope: ProtocolEnvelope) {
        received.emit(ProtocolJson.encodeToString(ProtocolEnvelope.serializer(), envelope).encodeToByteArray())
    }
}
