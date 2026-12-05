package com.dashphone.app.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.annotation.RequiresPermission
import androidx.core.content.ContextCompat
import java.io.Closeable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface BluetoothBondEvent {
    data class Bonded(val peer: BluetoothPeer) : BluetoothBondEvent
    data class Failed(val address: String) : BluetoothBondEvent
}

/** Android discovery/bonding boundary; callers can replace it with a fake in UI tests. */
class BluetoothPairingRepository(
    context: Context,
    private val adapter: BluetoothAdapter,
) : Closeable {
    private val appContext = context.applicationContext
    private val peersByAddress = linkedMapOf<String, BluetoothPeer>()
    private val _discoveredPeers = MutableStateFlow<List<BluetoothPeer>>(emptyList())
    val discoveredPeers: StateFlow<List<BluetoothPeer>> = _discoveredPeers.asStateFlow()
    private val _isDiscovering = MutableStateFlow(false)
    val isDiscovering: StateFlow<Boolean> = _isDiscovering.asStateFlow()
    private val _bondEvents = MutableSharedFlow<BluetoothBondEvent>(extraBufferCapacity = 8)
    val bondEvents: SharedFlow<BluetoothBondEvent> = _bondEvents

    private val receiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothAdapter.ACTION_DISCOVERY_STARTED -> _isDiscovering.value = true
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> _isDiscovering.value = false
                BluetoothDevice.ACTION_FOUND -> intent.bluetoothDevice()?.let(::upsert)
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> intent.bluetoothDevice()?.let { device ->
                    upsert(device)
                    val current = intent.getIntExtra(
                        BluetoothDevice.EXTRA_BOND_STATE,
                        BluetoothDevice.ERROR,
                    )
                    val previous = intent.getIntExtra(
                        BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE,
                        BluetoothDevice.ERROR,
                    )
                    when {
                        current == BluetoothDevice.BOND_BONDED -> {
                            _bondEvents.tryEmit(BluetoothBondEvent.Bonded(device.toPeer()))
                        }
                        current == BluetoothDevice.BOND_NONE &&
                            previous == BluetoothDevice.BOND_BONDING -> {
                            _bondEvents.tryEmit(BluetoothBondEvent.Failed(device.address))
                        }
                    }
                }
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(
            appContext,
            receiver,
            filter,
            // Bluetooth broadcasts originate from a privileged Bluetooth process rather than
            // the app or system UID. Android therefore requires an exported dynamic receiver.
            ContextCompat.RECEIVER_EXPORTED,
        )
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun isEnabled(): Boolean = adapter.isEnabled

    @SuppressLint("MissingPermission")
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun bondedPeers(): List<BluetoothPeer> = adapter.bondedDevices
        .map { device -> device.toPeer() }
        .sortedWith(peerComparator)

    @SuppressLint("MissingPermission")
    @RequiresPermission(allOf = [
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN,
    ])
    fun startDiscovery(): Boolean {
        if (adapter.isDiscovering) return true
        peersByAddress.clear()
        adapter.bondedDevices.forEach { upsert(it) }
        return adapter.startDiscovery()
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    fun cancelDiscovery() {
        if (adapter.isDiscovering) {
            adapter.cancelDiscovery()
            _isDiscovering.value = false
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun requestBond(address: String): Boolean = adapter.getRemoteDevice(address).createBond()

    /** Launch this intent from an Activity on the client phone. */
    fun discoverableIntent(durationSeconds: Int = 120): Intent {
        require(durationSeconds in 1..300)
        return Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).putExtra(
            BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION,
            durationSeconds,
        )
    }

    @SuppressLint("MissingPermission")
    override fun close() {
        runCatching { cancelDiscovery() }
        runCatching { appContext.unregisterReceiver(receiver) }
    }

    @SuppressLint("MissingPermission")
    private fun upsert(device: BluetoothDevice) {
        val peer = device.toPeer()
        peersByAddress[peer.address] = peer
        _discoveredPeers.value = peersByAddress.values.sortedWith(peerComparator)
    }

    @SuppressLint("MissingPermission")
    private fun BluetoothDevice.toPeer() = BluetoothPeer(
        address = address,
        name = name,
        bonded = bondState == BluetoothDevice.BOND_BONDED,
    )

    @Suppress("DEPRECATION")
    private fun Intent.bluetoothDevice(): BluetoothDevice? =
        getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)

    private companion object {
        val peerComparator = compareBy<BluetoothPeer>(
            { it.name.orEmpty().lowercase() },
            { it.address },
        )
    }
}
