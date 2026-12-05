package com.dashphone.app.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothSocket
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers

internal class RfcommConnection(
    private val socket: BluetoothSocket,
    private val parentScope: CoroutineScope,
    private val onFrame: suspend (ByteArray) -> Unit,
    private val onClosed: (Throwable?) -> Unit,
    private val codec: LengthPrefixedFrameCodec = LengthPrefixedFrameCodec(),
    private val ioContext: CoroutineContext = Dispatchers.IO,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val sendMutex = Mutex()
    private var readerJob: Job? = null

    @get:SuppressLint("MissingPermission")
    val peer: BluetoothPeer
        get() = BluetoothPeer(
            address = socket.remoteDevice.address,
            name = socket.remoteDevice.name,
            bonded = socket.remoteDevice.bondState == android.bluetooth.BluetoothDevice.BOND_BONDED,
        )

    fun start() {
        check(readerJob == null) { "Connection reader already started" }
        readerJob = parentScope.launch(ioContext) {
            var failure: Throwable? = null
            try {
                while (isActive) {
                    val frame = codec.read(socket.inputStream)
                    ensureActive()
                    onFrame(frame)
                }
            } catch (_: EOFException) {
                // A clean remote disconnect.
            } catch (_: CancellationException) {
                throw CancellationException()
            } catch (error: IOException) {
                failure = error
            } catch (error: InvalidBluetoothFrameException) {
                failure = error
            } finally {
                closeSocket()
                onClosed(failure)
            }
        }
    }

    suspend fun send(payload: ByteArray) {
        if (closed.get()) throw BluetoothNotConnectedException()
        sendMutex.withLock {
            withContext(ioContext) {
                if (closed.get()) throw BluetoothNotConnectedException()
                codec.write(socket.outputStream, payload)
            }
        }
    }

    override fun close() {
        readerJob?.cancel()
        closeSocket()
    }

    private fun closeSocket() {
        if (closed.compareAndSet(false, true)) {
            runCatching { socket.close() }
        }
    }
}
