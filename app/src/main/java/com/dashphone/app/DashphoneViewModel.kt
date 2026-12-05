package com.dashphone.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.dashphone.app.bluetooth.BluetoothConnectionState
import com.dashphone.app.bluetooth.BluetoothPairingRepository
import com.dashphone.app.bluetooth.BluetoothPeer
import com.dashphone.app.bluetooth.PairingCodeGenerator
import com.dashphone.app.bluetooth.ProtocolSession
import com.dashphone.app.bluetooth.SecureRfcommClient
import com.dashphone.app.bluetooth.SecureRfcommServer
import com.dashphone.app.data.AppPreferences
import com.dashphone.app.data.StoredSettings
import com.dashphone.app.protocol.Acknowledgement
import com.dashphone.app.protocol.ClientCapabilities
import com.dashphone.app.protocol.ClientState
import com.dashphone.app.protocol.ClientStatus
import com.dashphone.app.protocol.CommandEnvelope
import com.dashphone.app.protocol.CommandType
import com.dashphone.app.protocol.LensOption
import com.dashphone.app.protocol.MessageTypes
import com.dashphone.app.protocol.PairingPayload
import com.dashphone.app.protocol.ProtocolEnvelope
import com.dashphone.app.protocol.ProtocolJson
import com.dashphone.app.protocol.RecordingQuality
import com.dashphone.app.service.ClientForegroundService
import com.dashphone.app.service.ClientServiceBridge
import com.dashphone.app.ui.AppRole
import com.dashphone.app.ui.BluetoothDeviceUi
import com.dashphone.app.ui.CaptureUiState
import com.dashphone.app.ui.ClientUiState
import com.dashphone.app.ui.ConnectionUiStatus
import com.dashphone.app.ui.DashphoneAction
import com.dashphone.app.ui.DashphoneUiState
import com.dashphone.app.ui.MasterUiState
import com.dashphone.app.ui.PairingUiState
import com.dashphone.app.ui.PermissionKind
import com.dashphone.app.ui.PermissionUiState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

class DashphoneViewModel(application: Application) : AndroidViewModel(application) {
    private val preferences = AppPreferences(application)
    private val adapter = application.getSystemService(BluetoothManager::class.java).adapter
    private val pairingRepository = adapter?.let { BluetoothPairingRepository(application, it) }
    private val mutableState = MutableStateFlow(DashphoneUiState())
    val state: StateFlow<DashphoneUiState> = mutableState.asStateFlow()

    private var settings = StoredSettings()
    private var activeSession: ProtocolSession? = null
    private var activeEndpoint: Any? = null
    private var sessionJobs = mutableListOf<Job>()
    private var activeRuntimeKey: String? = null
    private var pairingPeer: BluetoothPeer? = null
    private var pairingCode: String? = null
    private var localPairingConfirmed = false
    private var remotePairingConfirmed = false
    private var pairingMode = false
    private var pendingBondAddress: String? = null
    private var latestRemoteStatus = ClientStatus()
    private var latestCapabilities = ClientCapabilities()
    private var permissions = PermissionKind.entries.associateWith { false }

    init {
        viewModelScope.launch {
            preferences.settings.collect { stored ->
                settings = stored
                val role = stored.role?.let { runCatching { AppRole.valueOf(it) }.getOrNull() }
                mutableState.value = mutableState.value.copy(
                    role = role,
                    paired = stored.trustedDeviceAddress != null,
                    pairing = role?.let { currentPairingState(it) },
                )
                if (!pairingMode && role != null && stored.trustedDeviceAddress != null) {
                    ensureNormalRuntime(role, stored)
                }
            }
        }
        pairingRepository?.let { repository ->
            viewModelScope.launch {
                repository.discoveredPeers.collect { peers ->
                    val role = mutableState.value.role ?: return@collect
                    mutableState.value = mutableState.value.copy(
                        pairing = currentPairingState(role).copy(
                            devices = peers.map(BluetoothPeer::toUi),
                        ),
                    )
                    val pending = pendingBondAddress
                    if (pending != null) {
                        peers.firstOrNull { it.address == pending && it.bonded }?.let {
                            pendingBondAddress = null
                            beginPairing(it)
                        }
                    }
                }
            }
            viewModelScope.launch {
                repository.isDiscovering.collect { discovering ->
                    mutableState.value.pairing?.let {
                        mutableState.value = mutableState.value.copy(
                            pairing = it.copy(discovering = discovering),
                        )
                    }
                }
            }
        }
        viewModelScope.launch {
            ClientServiceBridge.status.collect(::applyLocalClientStatus)
        }
        viewModelScope.launch {
            ClientServiceBridge.connection.collect { connection ->
                val current = mutableState.value.client
                mutableState.value = mutableState.value.copy(
                    client = current.copy(connection = connection.toUiConnection()),
                )
            }
        }
        viewModelScope.launch {
            while (true) {
                delay(1_000)
                val current = mutableState.value
                if (current.master.clientState == CaptureUiState.RECORDING) {
                    mutableState.value = current.copy(
                        master = current.master.copy(
                            recordingElapsedSeconds = current.master.recordingElapsedSeconds + 1,
                        ),
                    )
                } else if (current.client.captureState == CaptureUiState.RECORDING) {
                    mutableState.value = current.copy(
                        client = current.client.copy(
                            recordingElapsedSeconds = current.client.recordingElapsedSeconds + 1,
                        ),
                    )
                }
            }
        }
    }

    fun onAction(action: DashphoneAction) {
        when (action) {
            is DashphoneAction.SelectRole -> viewModelScope.launch {
                preferences.setRole(action.role.name)
                mutableState.value = mutableState.value.copy(
                    role = action.role,
                    paired = false,
                    pairing = currentPairingState(action.role),
                )
            }
            DashphoneAction.ChangeRole -> viewModelScope.launch {
                if (mutableState.value.role == AppRole.CLIENT && settings.standbyEnabled) {
                    ClientForegroundService.start(
                        getApplication(),
                        ClientForegroundService.ACTION_STOP_SERVICE,
                    )
                }
                stopRuntime()
                preferences.clearTrustedDevice()
                preferences.setRole(null)
                mutableState.value = DashphoneUiState()
            }
            DashphoneAction.StartDiscovery -> startDiscovery()
            is DashphoneAction.SelectDevice -> selectDevice(action.address)
            DashphoneAction.MakeDiscoverable -> showBondedDevicesForClient()
            DashphoneAction.ConfirmPairingCode -> confirmPairing()
            DashphoneAction.CancelPairing -> cancelPairing()
            DashphoneAction.RetryConnection -> viewModelScope.launch {
                activeRuntimeKey = null
                stopRuntime()
                ensureNormalRuntime(mutableState.value.role ?: return@launch, settings)
            }
            DashphoneAction.ToggleCamera -> sendCommand(
                if (latestRemoteStatus.state == ClientState.CAMERA_ACTIVE) {
                    CommandType.STOP_CAMERA
                } else {
                    CommandType.START_CAMERA
                },
            )
            DashphoneAction.ToggleRecording -> sendCommand(
                if (latestRemoteStatus.state == ClientState.RECORDING) {
                    CommandType.STOP_RECORDING
                } else {
                    CommandType.START_RECORDING
                },
            )
            DashphoneAction.TakePhoto -> sendCommand(CommandType.TAKE_PHOTO)
            is DashphoneAction.SetLens -> {
                val lens = LensOption.entries.firstOrNull { it.displayName == action.lens } ?: return
                viewModelScope.launch { preferences.setLens(lens) }
                sendCommand(CommandType.SET_LENS, lens = lens)
            }
            is DashphoneAction.SetQuality -> {
                val quality = RecordingQuality.entries.firstOrNull { it.displayName == action.quality } ?: return
                viewModelScope.launch { preferences.setQuality(quality) }
                sendCommand(CommandType.SET_QUALITY, quality = quality)
            }
            is DashphoneAction.SetAudio -> {
                viewModelScope.launch { preferences.setAudioEnabled(action.enabled) }
                sendCommand(CommandType.SET_AUDIO, audioEnabled = action.enabled)
            }
            DashphoneAction.ArmClient -> ClientForegroundService.start(
                getApplication(),
                ClientForegroundService.ACTION_ARM,
            )
            DashphoneAction.DisarmClient -> ClientForegroundService.start(
                getApplication(),
                ClientForegroundService.ACTION_DISARM,
            )
            DashphoneAction.StopLocalRecording -> ClientForegroundService.start(
                getApplication(),
                ClientForegroundService.ACTION_STOP_RECORDING,
            )
            is DashphoneAction.RequestPermission -> Unit // Activity owns runtime permission dialogs.
            DashphoneAction.OpenBatterySettings -> Unit // Activity owns external settings intents.
            DashphoneAction.Unpair -> unpair()
            DashphoneAction.DismissMessage -> {
                mutableState.value = mutableState.value.copy(
                    master = mutableState.value.master.copy(message = null),
                )
            }
        }
    }

    fun updatePermissions(grants: Map<PermissionKind, Boolean>) {
        permissions = grants
        val current = mutableState.value.client
        mutableState.value = mutableState.value.copy(
            client = current.copy(
                permissions = PermissionKind.entries.map {
                    PermissionUiState(it, grants[it] == true)
                },
            ),
        )
    }

    fun updateBatteryOptimization(restricted: Boolean) {
        mutableState.value = mutableState.value.copy(
            client = mutableState.value.client.copy(batteryOptimizationRestricted = restricted),
        )
    }

    @SuppressLint("MissingPermission")
    private fun startDiscovery() {
        val repository = pairingRepository ?: return pairingError("Bluetooth is unavailable")
        if (!hasBluetoothPermissions()) return pairingError("Nearby-device permission is required")
        runCatching { repository.startDiscovery() }
            .onFailure { pairingError("Nearby-device permission is required") }
    }

    @SuppressLint("MissingPermission")
    private fun showBondedDevicesForClient() {
        val role = mutableState.value.role ?: return
        if (!hasBluetoothPermissions()) return pairingError("Nearby-device permission is required")
        val peers = runCatching { pairingRepository?.bondedPeers().orEmpty() }.getOrDefault(emptyList())
        mutableState.value = mutableState.value.copy(
            pairing = currentPairingState(role).copy(devices = peers.map(BluetoothPeer::toUi)),
        )
    }

    @SuppressLint("MissingPermission")
    private fun selectDevice(address: String) {
        if (!hasBluetoothPermissions()) return pairingError("Nearby-device permission is required")
        val peer = (pairingRepository?.discoveredPeers?.value.orEmpty() +
            runCatching { pairingRepository?.bondedPeers().orEmpty() }.getOrDefault(emptyList()))
            .distinctBy { it.address }
            .firstOrNull { it.address == address }
            ?: return pairingError("Selected phone is no longer available")
        if (peer.bonded) {
            beginPairing(peer)
        } else {
            pendingBondAddress = address
            runCatching { pairingRepository?.requestBond(address) }
                .onFailure { pairingError("Could not start Android Bluetooth pairing") }
        }
    }

    private fun beginPairing(peer: BluetoothPeer) {
        val role = mutableState.value.role ?: return
        if (adapter == null) return pairingError("Bluetooth is unavailable")
        viewModelScope.launch {
            stopRuntime()
            pairingMode = true
            pairingPeer = peer
            localPairingConfirmed = false
            remotePairingConfirmed = false
            val endpoint = if (role == AppRole.MASTER) {
                pairingCode = PairingCodeGenerator.create()
                SecureRfcommClient(adapter, peer.address, externalScope = viewModelScope)
            } else {
                pairingCode = null
                SecureRfcommServer(adapter, peer.address, externalScope = viewModelScope)
            }
            activeEndpoint = endpoint
            val session = ProtocolSession(endpoint, viewModelScope, requestTimeoutMillis = 15_000)
            activeSession = session
            session.start()
            sessionJobs += viewModelScope.launch {
                endpoint.state.collect { connection ->
                    if (role == AppRole.MASTER && connection is BluetoothConnectionState.Connected) {
                        mutableState.value = mutableState.value.copy(
                            pairing = currentPairingState(role).copy(
                                peerName = peer.name ?: peer.address,
                                pairingCode = pairingCode,
                            ),
                        )
                        runCatching { sendPairingPayload(confirmed = localPairingConfirmed) }
                    }
                }
            }
            sessionJobs += viewModelScope.launch {
                session.messages.collect { envelope ->
                    if (envelope.type == MessageTypes.PAIRING) handlePairingMessage(envelope)
                }
            }
            mutableState.value = mutableState.value.copy(
                pairing = currentPairingState(role).copy(
                    peerName = peer.name ?: peer.address,
                    pairingCode = if (role == AppRole.CLIENT) pairingCode else null,
                ),
            )
        }
    }

    private suspend fun handlePairingMessage(envelope: ProtocolEnvelope) {
        val payload = runCatching {
            ProtocolJson.decodeFromJsonElement<PairingPayload>(envelope.payload)
        }.getOrNull() ?: return
        if (pairingCode == null) pairingCode = payload.verificationCode
        if (payload.verificationCode != pairingCode) {
            pairingError("The pairing verification codes do not match")
            return
        }
        remotePairingConfirmed = payload.confirmed
        val role = mutableState.value.role ?: return
        mutableState.value = mutableState.value.copy(
            pairing = currentPairingState(role).copy(
                peerName = pairingPeer?.name ?: pairingPeer?.address,
                pairingCode = pairingCode,
            ),
        )
        completePairingIfReady()
    }

    private fun confirmPairing() {
        localPairingConfirmed = true
        viewModelScope.launch {
            runCatching { sendPairingPayload(confirmed = true) }
                .onFailure { pairingError("Waiting for the other phone to connect") }
            completePairingIfReady()
        }
    }

    private suspend fun sendPairingPayload(confirmed: Boolean) {
        val code = pairingCode ?: return
        val peerName = android.os.Build.MODEL ?: "Android phone"
        activeSession?.send(
            ProtocolEnvelope(
                id = ProtocolSession.newMessageId(),
                type = MessageTypes.PAIRING,
                payload = ProtocolJson.encodeToJsonElement(
                    PairingPayload(peerName, code, confirmed),
                ).jsonObject,
            ),
        )
    }

    private suspend fun completePairingIfReady() {
        if (!localPairingConfirmed || !remotePairingConfirmed) return
        val peer = pairingPeer ?: return
        val role = mutableState.value.role ?: return
        preferences.trustDevice(peer.address, peer.name ?: peer.address)
        pairingMode = false
        stopRuntime()
        mutableState.value = mutableState.value.copy(paired = true, pairing = null)
        if (role == AppRole.CLIENT) {
            ClientForegroundService.start(getApplication())
        } else {
            ensureNormalRuntime(role, preferences.settings.first())
        }
    }

    private fun cancelPairing() {
        viewModelScope.launch {
            pairingMode = false
            pairingCode = null
            pairingPeer = null
            stopRuntime()
            mutableState.value.role?.let {
                mutableState.value = mutableState.value.copy(pairing = currentPairingState(it))
            }
        }
    }

    private suspend fun ensureNormalRuntime(role: AppRole, stored: StoredSettings) {
        val address = stored.trustedDeviceAddress ?: return
        val runtimeKey = "${role.name}:$address"
        if (activeRuntimeKey == runtimeKey) return
        stopRuntime()
        activeRuntimeKey = runtimeKey
        if (role == AppRole.CLIENT) {
            ClientForegroundService.start(getApplication())
            return
        }
        val bluetooth = adapter ?: return
        val endpoint = SecureRfcommClient(bluetooth, address, externalScope = viewModelScope)
        activeEndpoint = endpoint
        val session = ProtocolSession(endpoint, viewModelScope)
        activeSession = session
        session.start()
        sessionJobs += viewModelScope.launch {
            endpoint.state.collect { connection ->
                val current = mutableState.value.master
                mutableState.value = mutableState.value.copy(
                    master = current.copy(
                        peerName = stored.trustedDeviceName ?: "Client phone",
                        connection = connection.toUiConnection(),
                    ),
                )
                if (connection is BluetoothConnectionState.Connected) {
                    requestCapabilities()
                    requestStatus()
                }
            }
        }
        sessionJobs += viewModelScope.launch {
            session.messages.collect { envelope ->
                if (envelope.type == MessageTypes.STATUS) {
                    runCatching {
                        ProtocolJson.decodeFromJsonElement<ClientStatus>(envelope.payload)
                    }.getOrNull()?.let(::applyRemoteStatus)
                }
            }
        }
        sessionJobs += viewModelScope.launch {
            session.failures.collect { error -> showMasterMessage(error.message ?: "Bluetooth protocol error") }
        }
    }

    private fun sendCommand(
        type: CommandType,
        lens: LensOption? = null,
        quality: RecordingQuality? = null,
        audioEnabled: Boolean? = null,
    ) {
        viewModelScope.launch {
            val session = activeSession ?: return@launch showMasterMessage("Client is not connected")
            setCommandInFlight(true)
            val command = CommandEnvelope(
                id = ProtocolSession.newMessageId(),
                type = type,
                lens = lens,
                quality = quality,
                audioEnabled = audioEnabled,
            )
            runCatching { session.request(commandEnvelope(command)) }
                .onSuccess { response ->
                    if (response.type == MessageTypes.ACK) {
                        val ack = runCatching {
                            ProtocolJson.decodeFromJsonElement<Acknowledgement>(response.payload)
                        }.getOrNull()
                        if (ack?.accepted == false) showMasterMessage(ack.error?.message ?: "Command rejected")
                    }
                    if (type == CommandType.START_CAMERA ||
                        type == CommandType.SET_LENS ||
                        type == CommandType.SET_QUALITY
                    ) {
                        requestCapabilities()
                    }
                    requestStatus()
                }
                .onFailure { showMasterMessage(it.message ?: "Command failed") }
            setCommandInFlight(false)
        }
    }

    private suspend fun requestCapabilities() {
        val session = activeSession ?: return
        val command = CommandEnvelope(ProtocolSession.newMessageId(), CommandType.GET_CAPABILITIES)
        runCatching { session.request(commandEnvelope(command)) }
            .getOrNull()
            ?.takeIf { it.type == MessageTypes.CAPABILITIES }
            ?.let { ProtocolJson.decodeFromJsonElement<ClientCapabilities>(it.payload) }
            ?.let {
                latestCapabilities = it
                applyRemoteStatus(latestRemoteStatus)
            }
    }

    private suspend fun requestStatus() {
        val session = activeSession ?: return
        val command = CommandEnvelope(ProtocolSession.newMessageId(), CommandType.GET_STATUS)
        runCatching { session.request(commandEnvelope(command)) }
            .getOrNull()
            ?.takeIf { it.type == MessageTypes.STATUS }
            ?.let { ProtocolJson.decodeFromJsonElement<ClientStatus>(it.payload) }
            ?.let(::applyRemoteStatus)
    }

    private fun commandEnvelope(command: CommandEnvelope) = ProtocolEnvelope(
        id = command.id,
        type = MessageTypes.COMMAND,
        payload = ProtocolJson.encodeToJsonElement(command).jsonObject,
    )

    private fun applyRemoteStatus(status: ClientStatus) {
        latestRemoteStatus = status
        val current = mutableState.value.master
        val qualities = latestCapabilities.qualitiesByLens[status.lens]
            .orEmpty()
            .sortedByDescending { it.order }
            .map { it.displayName }
        mutableState.value = mutableState.value.copy(
            master = current.copy(
                clientState = status.state.toUiCapture(),
                batteryPercent = status.batteryPercent,
                freeStorageBytes = status.freeStorageBytes,
                recordingElapsedSeconds = status.recordingElapsedMs / 1_000,
                selectedLens = status.lens.displayName,
                availableLenses = latestCapabilities.lenses.map { it.displayName },
                selectedQuality = status.quality.displayName,
                availableQualities = qualities,
                audioEnabled = status.audioEnabled,
                photoDuringRecordingSupported = latestCapabilities.photoWhileRecording,
                message = status.lastError?.message ?: current.message,
            ),
        )
    }

    private fun applyLocalClientStatus(status: ClientStatus) {
        val current = mutableState.value.client
        mutableState.value = mutableState.value.copy(
            client = current.copy(
                peerName = settings.trustedDeviceName ?: "Master phone",
                captureState = status.state.toUiCapture(),
                permissions = PermissionKind.entries.map {
                    PermissionUiState(it, permissions[it] == true)
                },
                recordingElapsedSeconds = status.recordingElapsedMs / 1_000,
                selectedLens = status.lens.displayName,
                selectedQuality = status.quality.displayName,
                audioEnabled = status.audioEnabled,
                lastMediaName = status.lastMediaName,
                error = status.lastError?.message,
            ),
        )
    }

    private fun unpair() {
        viewModelScope.launch {
            if (mutableState.value.role == AppRole.CLIENT) {
                ClientForegroundService.start(getApplication(), ClientForegroundService.ACTION_STOP_SERVICE)
            }
            stopRuntime()
            preferences.clearTrustedDevice()
            preferences.setStandbyEnabled(false)
            mutableState.value = mutableState.value.copy(
                paired = false,
                pairing = mutableState.value.role?.let(::currentPairingState),
            )
        }
    }

    private suspend fun stopRuntime() {
        sessionJobs.forEach(Job::cancel)
        sessionJobs.clear()
        activeSession?.stop()
        activeSession = null
        activeEndpoint = null
        activeRuntimeKey = null
    }

    private fun currentPairingState(role: AppRole) = PairingUiState(
        role = role,
        discovering = pairingRepository?.isDiscovering?.value == true,
        devices = pairingRepository?.discoveredPeers?.value.orEmpty().map(BluetoothPeer::toUi),
        pairingCode = pairingCode,
        peerName = pairingPeer?.name,
        error = mutableState.value.pairing?.error,
    )

    private fun pairingError(message: String) {
        val role = mutableState.value.role ?: return
        mutableState.value = mutableState.value.copy(
            pairing = currentPairingState(role).copy(error = message),
        )
    }

    private fun showMasterMessage(message: String) {
        mutableState.value = mutableState.value.copy(
            master = mutableState.value.master.copy(message = message),
        )
    }

    private fun setCommandInFlight(value: Boolean) {
        mutableState.value = mutableState.value.copy(
            master = mutableState.value.master.copy(commandInFlight = value),
        )
    }

    private fun hasBluetoothPermissions(): Boolean {
        val context = getApplication<Application>()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_SCAN,
                ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    override fun onCleared() {
        pairingRepository?.close()
        activeSession?.close()
        activeEndpoint = null
        super.onCleared()
    }
}

private fun BluetoothPeer.toUi() = BluetoothDeviceUi(
    name = name ?: address,
    address = address,
    bonded = bonded,
)

private fun BluetoothConnectionState.toUiConnection() = when (this) {
    is BluetoothConnectionState.Connected -> ConnectionUiStatus.CONNECTED
    is BluetoothConnectionState.Connecting,
    is BluetoothConnectionState.Listening,
    is BluetoothConnectionState.Reconnecting,
    -> ConnectionUiStatus.CONNECTING
    else -> ConnectionUiStatus.DISCONNECTED
}

private fun ClientState.toUiCapture() = when (this) {
    ClientState.UNPAIRED -> CaptureUiState.UNPAIRED
    ClientState.STANDBY -> CaptureUiState.STANDBY
    ClientState.ARMED_IDLE -> CaptureUiState.ARMED_IDLE
    ClientState.CAMERA_ACTIVE -> CaptureUiState.CAMERA_ACTIVE
    ClientState.RECORDING -> CaptureUiState.RECORDING
    ClientState.ERROR -> CaptureUiState.ERROR
}
