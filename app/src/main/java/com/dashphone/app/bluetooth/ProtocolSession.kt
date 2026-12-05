package com.dashphone.app.bluetooth

import com.dashphone.app.protocol.CURRENT_PROTOCOL_VERSION
import com.dashphone.app.protocol.MessageTypes
import com.dashphone.app.protocol.ProtocolEnvelope
import com.dashphone.app.protocol.ProtocolJson
import java.io.Closeable
import java.security.SecureRandom
import java.util.Collections
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

/**
 * Protocol semantics layered on top of [BluetoothEndpoint].
 *
 * The endpoint owns the four-byte frame prefix; this class encodes only the JSON body. A response
 * correlates to a request by setting `correlationId` to the request ID. Handlers should call
 * [respondOnce] so command retransmission never executes an action twice.
 */
class ProtocolSession(
    private val endpoint: BluetoothEndpoint,
    private val scope: CoroutineScope,
    private val requestTimeoutMillis: Long = 5_000,
    duplicateCacheSize: Int = 128,
) : Closeable {
    init {
        require(requestTimeoutMillis > 0)
        require(duplicateCacheSize > 0)
    }

    private val _messages = MutableSharedFlow<ProtocolEnvelope>(extraBufferCapacity = 32)
    val messages: SharedFlow<ProtocolEnvelope> = _messages

    private val _failures = MutableSharedFlow<Throwable>(extraBufferCapacity = 8)
    val failures: SharedFlow<Throwable> = _failures

    val connectionState: Flow<BluetoothConnectionState> = endpoint.state

    private val pending = ConcurrentHashMap<String, CompletableDeferred<ProtocolEnvelope>>()
    private val executingRequestIds = Collections.synchronizedSet(mutableSetOf<String>())
    private val cachedResponses = Collections.synchronizedMap(
        object : LinkedHashMap<String, ProtocolEnvelope>(duplicateCacheSize, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, ProtocolEnvelope>?,
            ): Boolean = size > duplicateCacheSize
        },
    )
    private var receiveJob: Job? = null
    private var stateJob: Job? = null

    fun start() {
        if (receiveJob?.isActive == true) return
        endpoint.start()
        receiveJob = scope.launch {
            endpoint.incomingFrames.collect(::handleFrame)
        }
        stateJob = scope.launch {
            endpoint.state
                .filter { it !is BluetoothConnectionState.Connected }
                .collect {
                    failPending(BluetoothNotConnectedException())
                }
        }
    }

    suspend fun send(envelope: ProtocolEnvelope) {
        require(envelope.version == CURRENT_PROTOCOL_VERSION) {
            "Cannot send unsupported protocol version ${envelope.version}"
        }
        endpoint.send(ProtocolJson.encodeToString(envelope).encodeToByteArray())
    }

    /** Sends [request] and waits for the first envelope correlated to its ID. */
    suspend fun request(request: ProtocolEnvelope): ProtocolEnvelope {
        require(request.correlationId == null) { "A request cannot already be correlated" }
        val response = CompletableDeferred<ProtocolEnvelope>()
        check(pending.putIfAbsent(request.id, response) == null) {
            "A request with ID ${request.id} is already pending"
        }
        try {
            send(request)
            return withTimeout(requestTimeoutMillis) { response.await() }
        } catch (timeout: TimeoutCancellationException) {
            throw ProtocolRequestTimeoutException(request.id, timeout)
        } finally {
            pending.remove(request.id, response)
        }
    }

    /**
     * Stores and sends a response to [request]. Any later duplicate request is answered from the
     * cache and is not emitted to [messages].
     */
    suspend fun respondOnce(request: ProtocolEnvelope, response: ProtocolEnvelope) {
        require(response.correlationId == request.id) {
            "Response correlationId must equal request ID"
        }
        cachedResponses[request.id] = response
        executingRequestIds.remove(request.id)
        send(response)
    }

    suspend fun sendHeartbeat() {
        send(
            ProtocolEnvelope(
                id = newMessageId(),
                type = MessageTypes.HEARTBEAT,
            ),
        )
    }

    suspend fun stop() {
        receiveJob?.cancelAndJoin()
        receiveJob = null
        stateJob?.cancelAndJoin()
        stateJob = null
        failPending(BluetoothNotConnectedException())
        endpoint.stop()
    }

    override fun close() {
        receiveJob?.cancel()
        stateJob?.cancel()
        failPending(BluetoothNotConnectedException())
    }

    private suspend fun handleFrame(frame: ByteArray) {
        val envelope = try {
            ProtocolJson.decodeFromString<ProtocolEnvelope>(frame.decodeToString())
        } catch (error: SerializationException) {
            _failures.emit(MalformedProtocolMessageException(error))
            return
        } catch (error: IllegalArgumentException) {
            _failures.emit(MalformedProtocolMessageException(error))
            return
        }

        if (envelope.version != CURRENT_PROTOCOL_VERSION) {
            _failures.emit(ProtocolVersionException(envelope.version))
            return
        }

        envelope.correlationId?.let { correlationId ->
            if (pending.remove(correlationId)?.complete(envelope) == true) return
        }

        if (envelope.type == MessageTypes.COMMAND || envelope.type == MessageTypes.PAIRING) {
            val cached = cachedResponses[envelope.id]
            if (cached != null) {
                send(cached)
                return
            }
            if (!executingRequestIds.add(envelope.id)) return
        }

        _messages.emit(envelope)
    }

    private fun failPending(error: Throwable) {
        pending.values.forEach { it.completeExceptionally(error) }
        pending.clear()
    }

    companion object {
        fun newMessageId(): String = UUID.randomUUID().toString()
    }
}

class ProtocolRequestTimeoutException(
    val requestId: String,
    cause: Throwable,
) : Exception("Timed out waiting for response to $requestId", cause)

class ProtocolVersionException(val receivedVersion: Int) :
    IllegalArgumentException("Unsupported protocol version $receivedVersion")

class MalformedProtocolMessageException(cause: Throwable) :
    IllegalArgumentException("Malformed Bluetooth protocol message", cause)

object PairingCodeGenerator {
    private val random = SecureRandom()

    /** Six digits for one-time, attended confirmation after Android Bluetooth bonding. */
    fun create(): String = random.nextInt(1_000_000).toString().padStart(6, '0')
}
