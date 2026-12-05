package com.dashphone.app

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dashphone.app.ui.DashphoneAction
import com.dashphone.app.ui.DashphoneApp
import com.dashphone.app.ui.PermissionKind

class MainActivity : ComponentActivity() {
    private val viewModel: DashphoneViewModel by viewModels()
    private var pendingBluetoothAction: DashphoneAction? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        publishPermissionState()
        val pending = pendingBluetoothAction
        pendingBluetoothAction = null
        if (pending != null && permissionGranted(PermissionKind.BLUETOOTH)) {
            dispatch(pending)
        }
    }

    private val discoverableLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        viewModel.onAction(DashphoneAction.MakeDiscoverable)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        publishPermissionState()
        setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            DashphoneApp(state = state, onAction = ::dispatch)
        }
    }

    override fun onResume() {
        super.onResume()
        publishPermissionState()
        val power = getSystemService(PowerManager::class.java)
        viewModel.updateBatteryOptimization(!power.isIgnoringBatteryOptimizations(packageName))
    }

    private fun dispatch(action: DashphoneAction) {
        when (action) {
            DashphoneAction.StartDiscovery,
            DashphoneAction.MakeDiscoverable,
            is DashphoneAction.SelectDevice,
            -> {
                if (!permissionGranted(PermissionKind.BLUETOOTH)) {
                    pendingBluetoothAction = action
                    permissionLauncher.launch(permissionsFor(PermissionKind.BLUETOOTH))
                    return
                }
                if (action == DashphoneAction.MakeDiscoverable) {
                    viewModel.onAction(action)
                    discoverableLauncher.launch(
                        Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).putExtra(
                            BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION,
                            120,
                        ),
                    )
                } else {
                    viewModel.onAction(action)
                }
            }
            is DashphoneAction.RequestPermission -> {
                permissionLauncher.launch(permissionsFor(action.permission))
            }
            DashphoneAction.OpenBatterySettings -> {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    },
                )
            }
            else -> viewModel.onAction(action)
        }
    }

    private fun publishPermissionState() {
        viewModel.updatePermissions(
            PermissionKind.entries.associateWith(::permissionGranted),
        )
    }

    private fun permissionGranted(kind: PermissionKind): Boolean =
        permissionsFor(kind).all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private fun permissionsFor(kind: PermissionKind): Array<String> = when (kind) {
        PermissionKind.BLUETOOTH -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        PermissionKind.CAMERA -> arrayOf(Manifest.permission.CAMERA)
        PermissionKind.MICROPHONE -> arrayOf(Manifest.permission.RECORD_AUDIO)
        PermissionKind.NOTIFICATIONS -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            emptyArray()
        }
    }
}
