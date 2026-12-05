package com.dashphone.app.service

import com.dashphone.app.bluetooth.BluetoothConnectionState
import com.dashphone.app.protocol.ClientCapabilities
import com.dashphone.app.protocol.ClientStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** In-process observation bridge between the foreground service and the Compose UI. */
object ClientServiceBridge {
    private val mutableStatus = MutableStateFlow(ClientStatus())
    val status = mutableStatus.asStateFlow()

    private val mutableCapabilities = MutableStateFlow<ClientCapabilities?>(null)
    val capabilities = mutableCapabilities.asStateFlow()

    private val mutableConnection = MutableStateFlow<BluetoothConnectionState>(BluetoothConnectionState.Stopped)
    val connection = mutableConnection.asStateFlow()

    internal fun updateStatus(value: ClientStatus) { mutableStatus.value = value }
    internal fun updateCapabilities(value: ClientCapabilities?) { mutableCapabilities.value = value }
    internal fun updateConnection(value: BluetoothConnectionState) { mutableConnection.value = value }
}
