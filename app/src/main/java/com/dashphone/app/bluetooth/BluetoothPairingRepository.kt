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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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

    private val receiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothAdapter.ACTION_DISCOVERY_STARTED -> _isDiscovering.value = true
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> _isDiscovering.value = false
                BluetoothDevice.ACTION_FOUND,
                BluetoothDevice.ACTION_BOND_STATE_CHANGED
                -> intent.bluetoothDevice()?.let(::upsert)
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
            ContextCompat.RECEIVER_NOT_EXPORTED,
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
        peersByAddress.clear()
        adapter.bondedDevices.forEach { upsert(it) }
        if (adapter.isDiscovering) adapter.cancelDiscovery()
        return adapter.startDiscovery()
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    fun cancelDiscovery() {
        if (adapter.isDiscovering) adapter.cancelDiscovery()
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

    override fun close() {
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
