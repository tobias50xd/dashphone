package com.dashphone.app.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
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
import kotlinx.coroutines.delay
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

/** Master-side RFCOMM endpoint. It only connects to the configured bonded client. */
class SecureRfcommClient(
    private val adapter: BluetoothAdapter,
    private val targetAddress: String,
    private val serviceUuid: UUID = BluetoothConfig.SERVICE_UUID,
    private val reconnectPolicy: ReconnectPolicy = ReconnectPolicy(),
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
    private val connectingSocket = AtomicReference<android.bluetooth.BluetoothSocket?>(null)
    private var runner: Job? = null

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    override fun start() {
        if (runner?.isActive == true) return
        runner = scope.launch { connectionLoop() }
    }

    override suspend fun stop() {
        runner?.cancel()
        connectingSocket.getAndSet(null)?.runCatching { close() }
        activeConnection.getAndSet(null)?.close()
        runner?.join()
        runner = null
        _state.value = BluetoothConnectionState.Stopped
    }

    override suspend fun send(frame: ByteArray) {
        activeConnection.get()?.send(frame) ?: throw BluetoothNotConnectedException()
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectionLoop() {
        if (!adapter.isEnabled) {
            _state.value = BluetoothConnectionState.BluetoothDisabled
            return
        }

        val device = runCatching { adapter.getRemoteDevice(targetAddress) }.getOrElse {
            _state.value = BluetoothConnectionState.Failed("Invalid trusted client address")
            return
        }
        if (device.bondState != BluetoothDevice.BOND_BONDED) {
            _state.value = BluetoothConnectionState.Failed("Trusted client is not Bluetooth bonded")
            return
        }

        var attempt = 1
        while (currentCoroutineContext().isActive) {
            _state.value = BluetoothConnectionState.Connecting(attempt)
            val socket = device.createRfcommSocketToServiceRecord(serviceUuid)
            connectingSocket.set(socket)
            adapter.cancelDiscovery()
            try {
                withContext(ioDispatcher) { socket.connect() }
                connectingSocket.compareAndSet(socket, null)
                attempt = 1
                awaitConnection(socket)
            } catch (cancelled: CancellationException) {
                runCatching { socket.close() }
                throw cancelled
            } catch (_: IOException) {
                runCatching { socket.close() }
            } catch (_: SecurityException) {
                runCatching { socket.close() }
                _state.value = BluetoothConnectionState.Failed("Bluetooth permission was revoked")
                return
            } finally {
                connectingSocket.compareAndSet(socket, null)
            }

            if (!currentCoroutineContext().isActive) break
            val waitMillis = reconnectPolicy.delayForAttempt(attempt)
            _state.value = BluetoothConnectionState.Reconnecting(waitMillis)
            delay(waitMillis)
            attempt += 1
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun awaitConnection(socket: android.bluetooth.BluetoothSocket) {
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
