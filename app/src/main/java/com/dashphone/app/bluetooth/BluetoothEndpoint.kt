package com.dashphone.app.bluetooth

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** A bidirectional stream of already-framed protocol payloads. */
interface BluetoothEndpoint {
    val state: StateFlow<BluetoothConnectionState>
    val incomingFrames: Flow<ByteArray>

    /** Starts listening or connecting. Calling this repeatedly is safe. */
    fun start()

    /** Stops all work and closes sockets. Calling this repeatedly is safe. */
    suspend fun stop()

    /** Sends one protocol payload. Throws when there is no active peer. */
    suspend fun send(frame: ByteArray)
}

class BluetoothNotConnectedException : IllegalStateException("No Bluetooth peer is connected")

class InvalidBluetoothFrameException(message: String) : IllegalArgumentException(message)
