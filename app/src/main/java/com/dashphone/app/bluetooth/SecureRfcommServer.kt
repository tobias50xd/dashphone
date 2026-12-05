package com.dashphone.app.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import androidx.annotation.RequiresPermission
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** Client-phone endpoint. Connections from every device except [trustedMasterAddress] are rejected. */
class SecureRfcommServer(
    private val adapter: BluetoothAdapter,
    private val trustedMasterAddress: String,
    private val serviceName: String = BluetoothConfig.SERVICE_NAME,
    private val serviceUuid: UUID = BluetoothConfig.SERVICE_UUID,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    externalScope: CoroutineScope? = null,
) : BluetoothEndpoint {
    private val ownedJob = SupervisorJob()
    private val scope = externalScope ?: CoroutineScope(ownedJob + Dispatchers.Default)
    private val _state = MutableStateFlow<BluetoothConnectionState>(BluetoothConnectionState.Stopped)
    override val state: StateFlow<BluetoothConnectionState> = _state.asStateFlow()
    private val frames = Channel<ByteArray>(capacity = Channel.BUFFERED)
    override val incomingFrames: Flow<ByteArray> = frames.receiveAsFlow()
    private val activeConnection = AtomicReference<RfcommConnection?>(null)
    private val serverSocket = AtomicReference<BluetoothServerSocket?>(null)
    private var runner: Job? = null

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    override fun start() {
        if (runner?.isActive == true) return
        runner = scope.launch { acceptLoop() }
    }

    override suspend fun stop() {
        runner?.cancel()
        serverSocket.getAndSet(null)?.runCatching { close() }
        runner?.join()
        runner = null
        activeConnection.getAndSet(null)?.close()
        _state.value = BluetoothConnectionState.Stopped
    }

    override suspend fun send(frame: ByteArray) {
        activeConnection.get()?.send(frame) ?: throw BluetoothNotConnectedException()
    }

    @SuppressLint("MissingPermission")
    private suspend fun acceptLoop() {
        if (!adapter.isEnabled) {
            _state.value = BluetoothConnectionState.BluetoothDisabled
            return
        }

        while (currentCoroutineContext().isActive) {
            val listener = try {
                adapter.listenUsingRfcommWithServiceRecord(serviceName, serviceUuid)
            } catch (_: SecurityException) {
                _state.value = BluetoothConnectionState.Failed("Bluetooth permission was revoked")
                return
            }
            serverSocket.set(listener)
            try {
                _state.value = BluetoothConnectionState.Listening
                while (currentCoroutineContext().isActive) {
                    val socket = withContext(ioDispatcher) { listener.accept() }
                    if (!isTrusted(socket)) {
                        runCatching { socket.close() }
                        continue
                    }
                    awaitConnection(socket)
                    _state.value = BluetoothConnectionState.Listening
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                // Closing the socket is the normal cancellation path. Otherwise recreate it.
            } finally {
                serverSocket.compareAndSet(listener, null)
                runCatching { listener.close() }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun isTrusted(socket: BluetoothSocket): Boolean =
        socket.remoteDevice.address.equals(trustedMasterAddress, ignoreCase = true) &&
            socket.remoteDevice.bondState == BluetoothDevice.BOND_BONDED

    @SuppressLint("MissingPermission")
    private suspend fun awaitConnection(socket: BluetoothSocket) {
        suspendCancellableCoroutine { continuation ->
            lateinit var connection: RfcommConnection
            connection = RfcommConnection(
                socket = socket,
                parentScope = scope,
                ioContext = ioDispatcher,
                onFrame = frames::send,
                onClosed = {
                    activeConnection.compareAndSet(connection, null)
                    if (continuation.isActive) continuation.resume(Unit)
                },
            )
            activeConnection.set(connection)
            _state.value = BluetoothConnectionState.Connected(connection.peer)
            continuation.invokeOnCancellation { connection.close() }
            connection.start()
        }
    }
}
