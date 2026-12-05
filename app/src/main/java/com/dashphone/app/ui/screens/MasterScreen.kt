package com.dashphone.app.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.dashphone.app.ui.CaptureUiState
import com.dashphone.app.ui.ConnectionUiStatus
import com.dashphone.app.ui.DashphoneAction
import com.dashphone.app.ui.MasterUiState
import com.dashphone.app.ui.components.ConnectionBadge
import com.dashphone.app.ui.components.LabelValueRow
import com.dashphone.app.ui.components.ScreenHeader
import com.dashphone.app.ui.components.SectionCard
import com.dashphone.app.ui.components.formatBytes
import com.dashphone.app.ui.components.formatDuration

@Composable
fun MasterScreen(
    state: MasterUiState,
    onAction: (DashphoneAction) -> Unit,
) {
    val connected = state.connection == ConnectionUiStatus.CONNECTED
    val recording = state.clientState == CaptureUiState.RECORDING
    val cameraActive = state.clientState == CaptureUiState.CAMERA_ACTIVE || recording
    val armed = state.clientState in setOf(
        CaptureUiState.ARMED_IDLE,
        CaptureUiState.CAMERA_ACTIVE,
        CaptureUiState.RECORDING,
    )
    val controlsEnabled = connected && armed && !state.commandInFlight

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
                    title = "Dashphone",
                    subtitle = state.peerName,
                    modifier = Modifier.weight(1f),
                )
                ConnectionBadge(state.connection)
            }

            if (!connected) {
                SectionCard {
                    Text("Client unavailable", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Keep Bluetooth enabled on both phones and make sure the client service is running.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = { onAction(DashphoneAction.RetryConnection) },
                        enabled = state.connection != ConnectionUiStatus.CONNECTING,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Reconnect") }
                }
            } else if (!armed) {
                SectionCard {
                    Text("Client is not armed", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Open Dashphone on the client and tap Arm client. Android requires this after a reboot or service restart.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            SectionCard {
                LabelValueRow("Client state", state.clientState.displayName())
                state.batteryPercent?.let { LabelValueRow("Battery", "$it%") }
                state.freeStorageBytes?.let { LabelValueRow("Free storage", formatBytes(it)) }
                if (recording) {
                    Text(
                        formatDuration(state.recordingElapsedSeconds),
                        style = MaterialTheme.typography.displayMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            SectionCard {
                Text("Camera", style = MaterialTheme.typography.titleMedium)
                Button(
                    onClick = { onAction(DashphoneAction.ToggleCamera) },
                    enabled = controlsEnabled && !recording,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (cameraActive) "Stop camera" else "Start camera") }
                Button(
                    onClick = { onAction(DashphoneAction.ToggleRecording) },
                    enabled = controlsEnabled && cameraActive,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (recording) "Stop recording" else "Start recording") }
                OutlinedButton(
                    onClick = { onAction(DashphoneAction.TakePhoto) },
                    enabled = controlsEnabled && cameraActive && (!recording || state.photoDuringRecordingSupported),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Take photo") }
                if (recording && !state.photoDuringRecordingSupported) {
                    Text(
                        "This client cannot take a photo while recording.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            SectionCard {
                Text("Lens", style = MaterialTheme.typography.titleMedium)
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    state.availableLenses.forEach { lens ->
                        FilterChip(
                            selected = state.selectedLens == lens,
                            onClick = { onAction(DashphoneAction.SetLens(lens)) },
                            enabled = controlsEnabled && !recording,
                            label = { Text(lens) },
                        )
                    }
                }
                if (state.availableLenses.size <= 1) {
                    Text(
                        "Ultrawide is unavailable because the client did not expose a compatible rear camera.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            SectionCard {
                Text("Recording", style = MaterialTheme.typography.titleMedium)
                Text("Quality", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    state.availableQualities.forEach { quality ->
                        FilterChip(
                            selected = state.selectedQuality == quality,
                            onClick = { onAction(DashphoneAction.SetQuality(quality)) },
                            enabled = controlsEnabled && !recording,
                            label = { Text(quality) },
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Record audio")
                        Text(
                            "Uses the microphone permission on the client.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.audioEnabled,
                        onCheckedChange = { onAction(DashphoneAction.SetAudio(it)) },
                        enabled = controlsEnabled && !recording,
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("10-bit HDR (HLG)")
                        Text(
                            if (state.hdrAvailable) {
                                "More highlight and color range; requires an HDR-aware editor."
                            } else {
                                "Unavailable for this lens and quality."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.hdrEnabled,
                        onCheckedChange = { onAction(DashphoneAction.SetHdr(it)) },
                        enabled = controlsEnabled && !recording && state.hdrAvailable,
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Electronic stabilization")
                        Text(
                            when {
                                !state.stabilizationControlSupported ->
                                    "Update Dashphone on the client to control this setting."
                                !state.stabilizationAvailable ->
                                    "Unavailable for the selected lens."
                                !state.stabilizationEnabled ->
                                    "Off by default to preserve the widest field of view."
                                cameraActive && !state.stabilizationActive ->
                                    "Requested, but the client could not activate it for this camera mode."
                                state.selectedQuality == "4K" ->
                                    "Crops the view. Android only guarantees stabilization through 1080p at 30 fps."
                                state.stabilizationActive ->
                                    "Active. Expect a narrower field of view and smoother motion."
                                else ->
                                    "Will activate when the camera starts and crop the field of view."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.stabilizationEnabled,
                        onCheckedChange = { onAction(DashphoneAction.SetStabilization(it)) },
                        enabled = controlsEnabled &&
                            !recording &&
                            state.stabilizationAvailable &&
                            state.stabilizationControlSupported,
                    )
                }
                Text(
                    "Recordings are split into one-hour files.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.lowLightBoostEnabled) {
                    Text(
                        "Automatic low-light boost is available and will activate in dark scenes.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            OutlinedButton(
                onClick = { onAction(DashphoneAction.Unpair) },
                enabled = !recording,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Unpair client") }
        }
    }

    state.message?.let { message ->
        AlertDialog(
            onDismissRequest = { onAction(DashphoneAction.DismissMessage) },
            title = { Text("Dashphone") },
            text = { Text(message) },
            confirmButton = {
                Button(onClick = { onAction(DashphoneAction.DismissMessage) }) { Text("OK") }
            },
        )
    }
}

private fun CaptureUiState.displayName(): String = when (this) {
    CaptureUiState.UNPAIRED -> "Unpaired"
    CaptureUiState.STANDBY -> "Standby — not armed"
    CaptureUiState.ARMED_IDLE -> "Armed"
    CaptureUiState.CAMERA_ACTIVE -> "Camera active"
    CaptureUiState.RECORDING -> "Recording"
    CaptureUiState.ERROR -> "Needs attention"
}
