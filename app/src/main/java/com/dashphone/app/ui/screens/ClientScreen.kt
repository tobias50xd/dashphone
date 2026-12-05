package com.dashphone.app.ui.screens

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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.dashphone.app.ui.CaptureUiState
import com.dashphone.app.ui.ClientUiState
import com.dashphone.app.ui.ConnectionUiStatus
import com.dashphone.app.ui.DashphoneAction
import com.dashphone.app.ui.components.ConnectionBadge
import com.dashphone.app.ui.components.LabelValueRow
import com.dashphone.app.ui.components.ScreenHeader
import com.dashphone.app.ui.components.SectionCard
import com.dashphone.app.ui.components.formatDuration

@Composable
fun ClientScreen(
    state: ClientUiState,
    onAction: (DashphoneAction) -> Unit,
) {
    val armed = state.captureState in setOf(
        CaptureUiState.ARMED_IDLE,
        CaptureUiState.CAMERA_ACTIVE,
        CaptureUiState.RECORDING,
    )
    val recording = state.captureState == CaptureUiState.RECORDING
    val missingRequired = state.permissions.any { it.kind.required && !it.granted }

    Scaffold { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(PaddingValues(horizontal = 20.dp, vertical = 24.dp)),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                ScreenHeader(
                    title = "Client camera",
                    subtitle = "Trusted master: ${state.peerName}",
                    modifier = Modifier.weight(1f),
                )
                ConnectionBadge(state.connection)
            }

            SectionCard {
                Text(
                    when {
                        recording -> "Recording ${formatDuration(state.recordingElapsedSeconds)}"
                        armed -> "Client is armed"
                        else -> "Client is not armed"
                    },
                    style = MaterialTheme.typography.headlineSmall,
                    color = if (recording) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    if (armed) {
                        "Remote commands remain available when the screen turns off. Android shows a persistent notification."
                    } else {
                        "Arm once after every reboot or service restart before turning off the screen."
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (armed) {
                    Button(
                        onClick = { onAction(DashphoneAction.DisarmClient) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (recording) "Stop and disarm" else "Disarm client") }
                } else {
                    Button(
                        onClick = { onAction(DashphoneAction.ArmClient) },
                        enabled = !missingRequired,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Arm client") }
                }
            }

            if (recording) {
                SectionCard {
                    Text("Recording in progress", style = MaterialTheme.typography.titleMedium)
                    LabelValueRow("Lens", state.selectedLens)
                    LabelValueRow("Quality", state.selectedQuality)
                    LabelValueRow("Audio", if (state.audioEnabled) "On" else "Off")
                    OutlinedButton(
                        onClick = { onAction(DashphoneAction.StopLocalRecording) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Stop recording locally") }
                }
            }

            SectionCard {
                Text("Permissions", style = MaterialTheme.typography.titleMedium)
                state.permissions.forEach { permission ->
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(permission.kind.label)
                            Text(
                                if (permission.kind.required) "Required" else "Optional — silent video works without it",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (permission.granted) {
                            Text("Allowed", color = MaterialTheme.colorScheme.primary)
                        } else {
                            OutlinedButton(
                                onClick = { onAction(DashphoneAction.RequestPermission(permission.kind)) },
                            ) { Text("Allow") }
                        }
                    }
                }
            }

            if (state.batteryOptimizationRestricted) {
                SectionCard {
                    Text("Background reliability", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "This phone may stop Dashphone to save battery. Allow unrestricted battery use for more reliable standby.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(
                        onClick = { onAction(DashphoneAction.OpenBatterySettings) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Open battery settings") }
                }
            }

            state.lastMediaName?.let {
                Text(
                    "Saved to Gallery: $it",
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            state.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error)
            }

            OutlinedButton(
                onClick = { onAction(DashphoneAction.Unpair) },
                enabled = !recording,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Unpair master") }
        }
    }
}
