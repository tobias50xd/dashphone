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
import com.dashphone.app.bluetooth.BluetoothBondEvent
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
import com.dashphone.app.protocol.ErrorCode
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
import kotlinx.coroutines.CoroutineStart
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
    private var latestLocalCapabilities = ClientCapabilities()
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
            viewModelScope.launch {
                repository.bondEvents.collect { event ->
                    when (event) {
                        is BluetoothBondEvent.Bonded -> {
                            if (event.peer.address == pendingBondAddress) {
                                pendingBondAddress = null
                                beginPairing(event.peer)
                            }
                        }
                        is BluetoothBondEvent.Failed -> {
                            if (event.address == pendingBondAddress) {
                                pendingBondAddress = null
                                pairingError("Android Bluetooth pairing was canceled or rejected")
                            }
                        }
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
            ClientServiceBridge.capabilities.collect { capabilities ->
                if (capabilities != null) {
                    latestLocalCapabilities = capabilities
                    applyLocalClientStatus(ClientServiceBridge.status.value)
                }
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
            DashphoneAction.ChangeRole -> {
                resetPairingTransient()
                viewModelScope.launch {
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
            }
            DashphoneAction.StartDiscovery -> startDiscovery()
            is DashphoneAction.SelectDevice -> selectDevice(action.address)
            DashphoneAction.MakeDiscoverable -> discoverPeersForClient()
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
                val lens = latestCapabilities.lensLabels.entries
                    .firstOrNull { it.value == action.lens }
                    ?.key
                    ?: LensOption.entries.firstOrNull { it.displayName == action.lens }
                    ?: return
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
            is DashphoneAction.SetHdr -> {
                viewModelScope.launch { preferences.setHdrEnabled(action.enabled) }
                sendCommand(CommandType.SET_HDR, hdrEnabled = action.enabled)
            }
            is DashphoneAction.SetStabilization -> {
                sendCommand(
                    CommandType.SET_STABILIZATION,
                    stabilizationEnabled = action.enabled,
                )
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

    fun onDiscoverabilityResult(approved: Boolean) {
        if (approved) {
            discoverPeersForClient()
        } else {
            pairingError("The client must be discoverable before an unpaired master can find it")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startDiscovery() {
        val repository = pairingRepository ?: return pairingError("Bluetooth is unavailable")
        if (!hasBluetoothPermissions()) return pairingError("Nearby-device permission is required")
        if (!runCatching { repository.isEnabled() }.getOrDefault(false)) {
            return pairingError("Turn on Bluetooth, then try again")
        }
        clearPairingError()
        runCatching { repository.startDiscovery() }
            .onSuccess { started ->
                if (!started) pairingError("Android could not start Bluetooth discovery. Try again.")
            }
            .onFailure { pairingError("Could not search for nearby phones") }
    }

    @SuppressLint("MissingPermission")
    private fun discoverPeersForClient() {
        val role = mutableState.value.role ?: return
        val repository = pairingRepository ?: return pairingError("Bluetooth is unavailable")
        if (!hasBluetoothPermissions()) return pairingError("Nearby-device permission is required")
        if (!runCatching { repository.isEnabled() }.getOrDefault(false)) {
            return pairingError("Turn on Bluetooth, then try again")
        }
        clearPairingError()
        val peers = runCatching { repository.bondedPeers() }.getOrDefault(emptyList())
        mutableState.value = mutableState.value.copy(
            pairing = currentPairingState(role).copy(devices = peers.map(BluetoothPeer::toUi)),
        )
        runCatching { repository.startDiscovery() }
            .onSuccess { started ->
                if (!started) pairingError("Android could not start Bluetooth discovery. Try again.")
            }
            .onFailure { pairingError("Could not search for nearby phones") }
    }

    @SuppressLint("MissingPermission")
    private fun selectDevice(address: String) {
        if (pairingMode || pendingBondAddress != null) return
        if (!hasBluetoothPermissions()) return pairingError("Nearby-device permission is required")
        val peer = (pairingRepository?.discoveredPeers?.value.orEmpty() +
            runCatching { pairingRepository?.bondedPeers().orEmpty() }.getOrDefault(emptyList()))
            .distinctBy { it.address }
            .firstOrNull { it.address == address }
            ?: return pairingError("Selected phone is no longer available")
        if (peer.bonded) {
            beginPairing(peer)
        } else {
            runCatching { pairingRepository?.cancelDiscovery() }
            pendingBondAddress = address
            clearPairingError()
            runCatching { pairingRepository?.requestBond(address) == true }
                .onSuccess { started ->
                    if (!started) {
                        pendingBondAddress = null
                        pairingError("Android could not start Bluetooth pairing. Try again.")
                    }
                }
                .onFailure {
                    pendingBondAddress = null
                    pairingError("Could not start Android Bluetooth pairing")
                }
        }
    }

    @SuppressLint("MissingPermission")
    private fun beginPairing(peer: BluetoothPeer) {
        val role = mutableState.value.role ?: return
        if (adapter == null) return pairingError("Bluetooth is unavailable")
        if (pairingMode) return
        pairingMode = true
        pendingBondAddress = null
        pairingPeer = peer
        pairingCode = if (role == AppRole.MASTER) PairingCodeGenerator.create() else null
        localPairingConfirmed = false
        remotePairingConfirmed = false
        runCatching { pairingRepository?.cancelDiscovery() }
        mutableState.value = mutableState.value.copy(
            pairing = currentPairingState(role).copy(
                peerName = peer.name ?: peer.address,
                pairingCode = null,
                error = null,
            ),
        )
        viewModelScope.launch {
            try {
                stopRuntime()
                val endpoint = if (role == AppRole.MASTER) {
                    SecureRfcommClient(adapter, peer.address, externalScope = viewModelScope)
                } else {
                    SecureRfcommServer(adapter, peer.address, externalScope = viewModelScope)
                }
                activeEndpoint = endpoint
                val session = ProtocolSession(endpoint, viewModelScope, requestTimeoutMillis = 15_000)
                activeSession = session
                sessionJobs += viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    session.messages.collect { envelope ->
                        if (envelope.type == MessageTypes.PAIRING) handlePairingMessage(envelope)
                    }
                }
                sessionJobs += viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    endpoint.state.collect { connection ->
                        if (role == AppRole.MASTER && connection is BluetoothConnectionState.Connected) {
                            mutableState.value = mutableState.value.copy(
                                pairing = currentPairingState(role).copy(
                                    peerName = peer.name ?: peer.address,
                                    pairingCode = pairingCode,
                                    error = null,
                                ),
                            )
                            runCatching { sendPairingPayload(confirmed = localPairingConfirmed) }
                        }
                    }
                }
                session.start()
            } catch (_: Exception) {
                stopRuntime()
                resetPairingTransient()
                pairingError("Could not establish the secure Bluetooth connection")
            }
        }
    }

    private suspend fun handlePairingMessage(envelope: ProtocolEnvelope) {
        val payload = runCatching {
            ProtocolJson.decodeFromJsonElement<PairingPayload>(envelope.payload)
        }.getOrNull() ?: return pairingError("The other phone sent invalid pairing data")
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
                error = null,
            ),
        )
        completePairingIfReady()
    }

    private fun confirmPairing() {
        localPairingConfirmed = true
        mutableState.value.pairing?.let { pairing ->
            mutableState.value = mutableState.value.copy(
                pairing = pairing.copy(locallyConfirmed = true, error = null),
            )
        }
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
        resetPairingTransient()
        mutableState.value = mutableState.value.copy(paired = true, pairing = null)
        if (role == AppRole.CLIENT) {
            ClientForegroundService.start(getApplication())
        } else {
            ensureNormalRuntime(role, preferences.settings.first())
        }
    }

    private fun cancelPairing() {
        resetPairingTransient()
        viewModelScope.launch {
            stopRuntime()
            mutableState.value.role?.let {
                mutableState.value = mutableState.value.copy(
                    pairing = currentPairingState(it).copy(error = null),
                )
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
            session.failures.collect {
                if (mutableState.value.master.connection == ConnectionUiStatus.DISCONNECTED) {
                    showMasterMessage("The Bluetooth connection was lost. Reconnect and try again.")
                }
            }
        }
    }

    private fun sendCommand(
        type: CommandType,
        lens: LensOption? = null,
        quality: RecordingQuality? = null,
        audioEnabled: Boolean? = null,
        hdrEnabled: Boolean? = null,
        stabilizationEnabled: Boolean? = null,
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
                hdrEnabled = hdrEnabled,
                stabilizationEnabled = stabilizationEnabled,
            )
            try {
                val response = session.request(commandEnvelope(command))
                if (response.type != MessageTypes.ACK) {
                    showMasterMessage("The client returned an unexpected response. Try the command again.")
                    return@launch
                }
                val acknowledgement = runCatching {
                    ProtocolJson.decodeFromJsonElement<Acknowledgement>(response.payload)
                }.getOrNull()
                if (acknowledgement == null) {
                    showMasterMessage("The client response could not be read. Try the command again.")
                } else if (!acknowledgement.accepted) {
                    showMasterMessage(commandErrorMessage(type, acknowledgement))
                } else {
                    clearMasterMessage()
                    if (type == CommandType.START_CAMERA ||
                        type == CommandType.SET_LENS ||
                        type == CommandType.SET_QUALITY
                    ) {
                        requestCapabilities()
                    }
                    requestStatus()
                }
            } catch (_: Exception) {
                // The command may have succeeded even if its acknowledgement was lost. The client
                // pushes authoritative status independently, so avoid a false error while connected.
                viewModelScope.launch { requestStatus() }
                if (mutableState.value.master.connection == ConnectionUiStatus.DISCONNECTED) {
                    showMasterMessage("The client disconnected before confirming the command.")
                }
            } finally {
                setCommandInFlight(false)
            }
        }
    }

    private suspend fun requestCapabilities() {
        val session = activeSession ?: return
        val command = CommandEnvelope(ProtocolSession.newMessageId(), CommandType.GET_CAPABILITIES)
        runCatching { session.request(commandEnvelope(command)) }
            .getOrNull()
            ?.takeIf { it.type == MessageTypes.CAPABILITIES }
            ?.let {
                runCatching {
                    ProtocolJson.decodeFromJsonElement<ClientCapabilities>(it.payload)
                }.getOrNull()
            }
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
            ?.let {
                runCatching {
                    ProtocolJson.decodeFromJsonElement<ClientStatus>(it.payload)
                }.getOrNull()
            }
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
        val hdrAvailable = status.quality in latestCapabilities.hdrQualitiesByLens[status.lens].orEmpty()
        mutableState.value = mutableState.value.copy(
            master = current.copy(
                clientState = status.state.toUiCapture(),
                batteryPercent = status.batteryPercent,
                freeStorageBytes = status.freeStorageBytes,
                recordingElapsedSeconds = status.recordingElapsedMs / 1_000,
                selectedLens = latestCapabilities.label(status.lens),
                availableLenses = latestCapabilities.lenses.map(latestCapabilities::label),
                selectedQuality = status.quality.displayName,
                availableQualities = qualities,
                audioEnabled = status.audioEnabled,
                hdrEnabled = status.hdrEnabled,
                hdrAvailable = hdrAvailable,
                stabilizationEnabled = status.stabilizationRequested,
                stabilizationAvailable =
                    latestCapabilities.stabilizationByLens[status.lens] == true,
                stabilizationActive = status.videoStabilizationEnabled,
                stabilizationControlSupported =
                    latestCapabilities.stabilizationControlSupported,
                lowLightBoostEnabled = status.lowLightBoostEnabled,
                photoDuringRecordingSupported = latestCapabilities.photoWhileRecording,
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
                selectedLens = latestLocalCapabilities.label(status.lens),
                selectedQuality = status.quality.displayName,
                audioEnabled = status.audioEnabled,
                lastMediaName = status.lastMediaName,
                error = status.lastError?.message,
            ),
        )
    }

    private fun unpair() {
        resetPairingTransient()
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
        peerName = pairingPeer?.let { it.name ?: it.address },
        locallyConfirmed = localPairingConfirmed,
        error = mutableState.value.pairing?.error,
    )

    private fun pairingError(message: String) {
        val role = mutableState.value.role ?: return
        mutableState.value = mutableState.value.copy(
            pairing = currentPairingState(role).copy(error = message),
        )
    }

    private fun clearPairingError() {
        mutableState.value.pairing?.let { pairing ->
            mutableState.value = mutableState.value.copy(pairing = pairing.copy(error = null))
        }
    }

    private fun resetPairingTransient() {
        pairingMode = false
        pairingPeer = null
        pairingCode = null
        localPairingConfirmed = false
        remotePairingConfirmed = false
        pendingBondAddress = null
    }

    private fun showMasterMessage(message: String) {
        mutableState.value = mutableState.value.copy(
            master = mutableState.value.master.copy(message = message),
        )
    }

    private fun clearMasterMessage() {
        mutableState.value = mutableState.value.copy(
            master = mutableState.value.master.copy(message = null),
        )
    }

    private fun commandErrorMessage(type: CommandType, acknowledgement: Acknowledgement): String {
        val error = acknowledgement.error
        if (error?.code == ErrorCode.INVALID_STATE || error?.code == ErrorCode.NOT_ARMED) {
            return when (type) {
                CommandType.START_CAMERA -> "Arm the client before starting its camera."
                CommandType.START_RECORDING -> "Start the client camera before recording."
                CommandType.SET_LENS,
                CommandType.SET_QUALITY,
                CommandType.SET_HDR,
                CommandType.SET_STABILIZATION,
                -> "Stop recording before changing the camera configuration."
                else -> error.message
            }
        }
        return error?.message ?: "The client rejected the command"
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

private fun ClientCapabilities.label(lens: LensOption): String =
    lensLabels[lens] ?: lens.displayName
