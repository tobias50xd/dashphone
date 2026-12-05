package com.dashphone.app.bluetooth

data class BluetoothPeer(
    val address: String,
    val name: String?,
    val bonded: Boolean,
)

sealed interface BluetoothConnectionState {
    data object Stopped : BluetoothConnectionState
    data object BluetoothDisabled : BluetoothConnectionState
    data object Listening : BluetoothConnectionState
    data class Connecting(val attempt: Int) : BluetoothConnectionState
    data class Connected(val peer: BluetoothPeer) : BluetoothConnectionState
    data class Reconnecting(val delayMillis: Long) : BluetoothConnectionState
    data class Failed(val message: String) : BluetoothConnectionState
}
