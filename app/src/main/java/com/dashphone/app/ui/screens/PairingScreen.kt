package com.dashphone.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.dashphone.app.ui.AppRole
import com.dashphone.app.ui.DashphoneAction
import com.dashphone.app.ui.PairingUiState
import com.dashphone.app.ui.components.ScreenHeader
import com.dashphone.app.ui.components.SectionCard

@Composable
fun PairingScreen(
    state: PairingUiState,
    onAction: (DashphoneAction) -> Unit,
) {
    Scaffold { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(PaddingValues(horizontal = 20.dp, vertical = 24.dp)),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ScreenHeader(
                title = if (state.role == AppRole.MASTER) "Pair a client" else "Pair your master",
                subtitle = if (state.role == AppRole.MASTER) {
                    "Select the client phone. Android may ask you to approve Bluetooth pairing on both devices."
                } else {
                    "Make this phone visible, then select either phone from the other's nearby-device list."
                },
            )

            state.pairingCode?.let { code ->
                SectionCard {
                    Text("Confirm this code", style = MaterialTheme.typography.titleMedium)
                    Text(code, style = MaterialTheme.typography.displaySmall)
                    Text("Only continue if the same code appears on both phones.")
                    if (state.locallyConfirmed) {
                        Text("Confirmed. Waiting for the other phone…")
                    } else {
                        Button(
                            onClick = { onAction(DashphoneAction.ConfirmPairingCode) },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Codes match") }
                    }
                    OutlinedButton(
                        onClick = { onAction(DashphoneAction.CancelPairing) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Cancel") }
                }
            } ?: state.peerName?.let { peerName ->
                SectionCard {
                    Text("Connecting securely", style = MaterialTheme.typography.titleMedium)
                    Text("Waiting for $peerName…")
                    CircularProgressIndicator()
                    OutlinedButton(
                        onClick = { onAction(DashphoneAction.CancelPairing) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Cancel") }
                }
            } ?: if (state.role == AppRole.MASTER) {
                Button(
                    onClick = { onAction(DashphoneAction.StartDiscovery) },
                    enabled = !state.discovering,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (state.discovering) {
                        CircularProgressIndicator(Modifier.padding(end = 12.dp))
                        Text("Searching…")
                    } else Text("Find client phones")
                }
                if (state.devices.isEmpty()) {
                    Text(
                        "No phones found yet. Make the client discoverable and keep both phones nearby.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    SectionCard {
                        Text("Nearby phones", style = MaterialTheme.typography.titleMedium)
                        state.devices.forEachIndexed { index, device ->
                            if (index > 0) HorizontalDivider()
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { onAction(DashphoneAction.SelectDevice(device.address)) }
                                    .padding(vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column {
                                    Text(device.name)
                                    Text(
                                        if (device.bonded) "Already bonded" else "Tap to pair",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text("Select", color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            } else {
                Button(
                    onClick = { onAction(DashphoneAction.MakeDiscoverable) },
                    enabled = !state.discovering,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (state.discovering) {
                        CircularProgressIndicator(Modifier.padding(end = 12.dp))
                        Text("Searching…")
                    } else {
                        Text("Make discoverable and find master")
                    }
                }
                Text(
                    "Discoverability is temporary. Nearby unpaired and already bonded phones appear below.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.devices.isNotEmpty()) {
                    SectionCard {
                        Text("Nearby phones", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Select the master. Android will ask both phones to approve bonding if needed.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        state.devices.forEachIndexed { index, device ->
                            if (index > 0) HorizontalDivider()
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { onAction(DashphoneAction.SelectDevice(device.address)) }
                                    .padding(vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column {
                                    Text(device.name)
                                    Text(
                                        if (device.bonded) "Already bonded" else "Tap to pair",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text("Select", color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                } else Unit
            }

            state.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error)
            }
            OutlinedButton(
                onClick = { onAction(DashphoneAction.ChangeRole) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Choose a different role") }
        }
    }
}
