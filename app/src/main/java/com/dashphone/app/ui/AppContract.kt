package com.dashphone.app.ui

enum class AppRole { MASTER, CLIENT }

enum class ConnectionUiStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
}

enum class CaptureUiState {
    UNPAIRED,
    STANDBY,
    ARMED_IDLE,
    CAMERA_ACTIVE,
    RECORDING,
    ERROR,
}

enum class PermissionKind(val label: String, val required: Boolean) {
    BLUETOOTH("Nearby devices", true),
    CAMERA("Camera", true),
    NOTIFICATIONS("Notifications", true),
    LIVE_PREVIEW("Show capture preview", true),
    MICROPHONE("Microphone audio", false),
}

data class PermissionUiState(
    val kind: PermissionKind,
    val granted: Boolean,
)

data class BluetoothDeviceUi(
    val name: String,
    val address: String,
    val bonded: Boolean,
)

data class PairingUiState(
    val role: AppRole,
    val discovering: Boolean = false,
    val devices: List<BluetoothDeviceUi> = emptyList(),
    val pairingCode: String? = null,
    val peerName: String? = null,
    val locallyConfirmed: Boolean = false,
    val error: String? = null,
)

data class MasterUiState(
    val peerName: String = "Client phone",
    val connection: ConnectionUiStatus = ConnectionUiStatus.DISCONNECTED,
    val clientState: CaptureUiState = CaptureUiState.STANDBY,
    val batteryPercent: Int? = null,
    val freeStorageBytes: Long? = null,
    val recordingElapsedSeconds: Long = 0,
    val selectedLens: String = "1×",
    val availableLenses: List<String> = listOf("1×"),
    val selectedQuality: String = "1080p",
    val availableQualities: List<String> = emptyList(),
    val audioEnabled: Boolean = true,
    val hdrEnabled: Boolean = false,
    val hdrAvailable: Boolean = false,
    val stabilizationEnabled: Boolean = false,
    val stabilizationAvailable: Boolean = false,
    val stabilizationActive: Boolean = false,
    val stabilizationControlSupported: Boolean = false,
    val lowLightBoostEnabled: Boolean = false,
    val photoDuringRecordingSupported: Boolean = false,
    val commandInFlight: Boolean = false,
    val message: String? = null,
)

data class ClientUiState(
    val peerName: String = "Master phone",
    val connection: ConnectionUiStatus = ConnectionUiStatus.DISCONNECTED,
    val captureState: CaptureUiState = CaptureUiState.STANDBY,
    val permissions: List<PermissionUiState> = PermissionKind.entries.map {
        PermissionUiState(it, granted = false)
    },
    val recordingElapsedSeconds: Long = 0,
    val selectedLens: String = "1×",
    val selectedQuality: String = "1080p",
    val audioEnabled: Boolean = true,
    val batteryOptimizationRestricted: Boolean = false,
    val lastMediaName: String? = null,
    val error: String? = null,
)

data class DashphoneUiState(
    val role: AppRole? = null,
    val paired: Boolean = false,
    val pairing: PairingUiState? = null,
    val master: MasterUiState = MasterUiState(),
    val client: ClientUiState = ClientUiState(),
)

sealed interface DashphoneAction {
    data class SelectRole(val role: AppRole) : DashphoneAction
    data object ChangeRole : DashphoneAction
    data object StartDiscovery : DashphoneAction
    data class SelectDevice(val address: String) : DashphoneAction
    data object MakeDiscoverable : DashphoneAction
    data object ConfirmPairingCode : DashphoneAction
    data object CancelPairing : DashphoneAction
    data object RetryConnection : DashphoneAction
    data object ToggleCamera : DashphoneAction
    data object ToggleRecording : DashphoneAction
    data object TakePhoto : DashphoneAction
    data class SetLens(val lens: String) : DashphoneAction
    data class SetQuality(val quality: String) : DashphoneAction
    data class SetAudio(val enabled: Boolean) : DashphoneAction
    data class SetHdr(val enabled: Boolean) : DashphoneAction
    data class SetStabilization(val enabled: Boolean) : DashphoneAction
    data object ArmClient : DashphoneAction
    data object DisarmClient : DashphoneAction
    data object StopLocalRecording : DashphoneAction
    data class RequestPermission(val permission: PermissionKind) : DashphoneAction
    data object OpenBatterySettings : DashphoneAction
    data object Unpair : DashphoneAction
    data object DismissMessage : DashphoneAction
}
