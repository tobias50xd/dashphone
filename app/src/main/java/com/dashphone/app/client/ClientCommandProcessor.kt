package com.dashphone.app.client

import com.dashphone.app.camera.CameraCapabilities
import com.dashphone.app.camera.CameraController
import com.dashphone.app.camera.CaptureConfiguration
import com.dashphone.app.camera.CaptureQuality
import com.dashphone.app.camera.CaptureResult
import com.dashphone.app.camera.LensMode
import com.dashphone.app.protocol.Acknowledgement
import com.dashphone.app.protocol.ClientCapabilities
import com.dashphone.app.protocol.ClientState
import com.dashphone.app.protocol.ClientStateMachine
import com.dashphone.app.protocol.ClientStatus
import com.dashphone.app.protocol.CommandEnvelope
import com.dashphone.app.protocol.CommandType
import com.dashphone.app.protocol.ErrorCode
import com.dashphone.app.protocol.LensOption
import com.dashphone.app.protocol.ProtocolError
import com.dashphone.app.protocol.RecordingQuality
import com.dashphone.app.protocol.TransitionResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class CommandExecution(
    val acknowledgement: Acknowledgement,
    val status: ClientStatus,
    val capabilities: ClientCapabilities? = null,
)

class ClientCommandProcessor(
    private val camera: CameraController,
    private val deviceStatus: DeviceStatusProvider,
) {
    private val mutex = Mutex()
    private val stateMachine = ClientStateMachine()
    private var connected = false
    private var configuration = CaptureConfiguration(
        quality = CaptureQuality.FHD,
        lens = LensMode.NORMAL,
        audioEnabled = false,
        hdrEnabled = false,
        stabilizationEnabled = false,
    )
    private var lastError: ProtocolError? = null

    fun setPaired(paired: Boolean) {
        if (paired) stateMachine.paired() else stateMachine.unpaired()
    }

    fun setConnected(value: Boolean) {
        connected = value
    }

    suspend fun arm(): ClientStatus = mutex.withLock {
        stateMachine.arm()
        val capabilities = runCatching { camera.capabilities() }.getOrNull()
        capabilities?.qualities(LensMode.NORMAL)?.firstOrNull()?.let {
            configuration = configuration.copy(quality = it)
        }
        status()
    }

    suspend fun disarm(): ClientStatus = mutex.withLock {
        camera.stopCamera()
        stateMachine.disarm()
        status()
    }

    suspend fun execute(command: CommandEnvelope): CommandExecution = mutex.withLock {
        val validation = ClientStateMachine(stateMachine.state).transition(command.type)
        if (validation is TransitionResult.Rejected) {
            lastError = validation.error
            return@withLock execution(
                acknowledgement = Acknowledgement(false, stateMachine.state, validation.error),
            )
        }

        if (command.type == CommandType.GET_CAPABILITIES) {
            lastError = null
            return@withLock execution(
                acknowledgement = Acknowledgement(true, stateMachine.state),
                capabilities = protocolCapabilities(camera.capabilities()),
            )
        }
        if (command.type == CommandType.GET_STATUS) {
            lastError = null
            return@withLock execution(Acknowledgement(true, stateMachine.state))
        }

        val operation = when (command.type) {
            CommandType.START_CAMERA -> camera.startCamera(configuration)
            CommandType.STOP_CAMERA -> camera.stopCamera()
            CommandType.START_RECORDING -> camera.startRecording()
            CommandType.STOP_RECORDING -> camera.stopRecording()
            CommandType.TAKE_PHOTO -> camera.takePhoto()
            CommandType.SET_LENS -> updateLens(command.lens)
            CommandType.SET_QUALITY -> updateQuality(command.quality)
            CommandType.SET_AUDIO -> updateAudio(command.audioEnabled)
            CommandType.SET_HDR -> updateHdr(command.hdrEnabled)
            CommandType.SET_STABILIZATION -> updateStabilization(command.stabilizationEnabled)
            CommandType.GET_CAPABILITIES, CommandType.GET_STATUS -> CaptureResult.Success
        }

        if (operation is CaptureResult.Failure) {
            val error = ProtocolError(
                code = operation.toErrorCode(command.type),
                message = operation.reason,
            )
            lastError = error
            return@withLock execution(Acknowledgement(false, stateMachine.state, error))
        }

        stateMachine.transition(command.type)
        lastError = null
        execution(Acknowledgement(true, stateMachine.state))
    }

    fun currentStatus(): ClientStatus = status()

    private suspend fun updateLens(lens: LensOption?): CaptureResult {
        val requested = when (lens) {
            LensOption.X1 -> LensMode.NORMAL
            LensOption.X05 -> LensMode.ULTRAWIDE
            null -> return CaptureResult.Failure("Lens is required")
        }
        val capabilities = camera.capabilities()
        val supportedQualities = capabilities.qualities(requested)
        if (supportedQualities.isEmpty()) {
            return CaptureResult.Failure("The selected rear camera is not available")
        }
        val next = configuration.copy(
            lens = requested,
            quality = configuration.quality.takeIf { it in supportedQualities }
                ?: supportedQualities.first(),
        ).let { candidate ->
            candidate.copy(
                hdrEnabled = candidate.hdrEnabled &&
                    candidate.quality in capabilities.hdrQualities(requested),
            )
        }
        if (stateMachine.state == ClientState.CAMERA_ACTIVE) {
            val result = camera.startCamera(next)
            if (result !is CaptureResult.Failure) configuration = next
            if (result is CaptureResult.Failure && !camera.state.value.cameraActive) {
                stateMachine.transition(CommandType.STOP_CAMERA)
            }
            return result
        }
        configuration = next
        return CaptureResult.Success
    }

    private suspend fun updateQuality(quality: RecordingQuality?): CaptureResult {
        val requested = quality?.toCameraQuality()
            ?: return CaptureResult.Failure("Recording quality is required")
        if (requested !in camera.capabilities().qualities(configuration.lens)) {
            return CaptureResult.Failure("Recording quality is unavailable for the selected lens")
        }
        val capabilities = camera.capabilities()
        val next = configuration.copy(
            quality = requested,
            hdrEnabled = configuration.hdrEnabled &&
                requested in capabilities.hdrQualities(configuration.lens),
        )
        if (stateMachine.state == ClientState.CAMERA_ACTIVE) {
            val result = camera.startCamera(next)
            if (result !is CaptureResult.Failure) configuration = next
            if (result is CaptureResult.Failure && !camera.state.value.cameraActive) {
                stateMachine.transition(CommandType.STOP_CAMERA)
            }
            return result
        }
        configuration = next
        return CaptureResult.Success
    }

    private fun updateAudio(enabled: Boolean?): CaptureResult {
        configuration = configuration.copy(
            audioEnabled = enabled ?: return CaptureResult.Failure("Audio setting is required"),
        )
        return CaptureResult.Success
    }

    private suspend fun updateHdr(enabled: Boolean?): CaptureResult {
        val requested = enabled ?: return CaptureResult.Failure("HDR setting is required")
        if (requested && configuration.quality !in camera.capabilities().hdrQualities(configuration.lens)) {
            return CaptureResult.Failure("10-bit HDR is unavailable for the selected lens and quality")
        }
        val next = configuration.copy(hdrEnabled = requested)
        if (stateMachine.state == ClientState.CAMERA_ACTIVE) {
            val result = camera.startCamera(next)
            if (result !is CaptureResult.Failure) configuration = next
            if (result is CaptureResult.Failure && !camera.state.value.cameraActive) {
                stateMachine.transition(CommandType.STOP_CAMERA)
            }
            return result
        }
        configuration = next
        return CaptureResult.Success
    }

    private suspend fun updateStabilization(enabled: Boolean?): CaptureResult {
        val requested = enabled ?: return CaptureResult.Failure("Stabilization setting is required")
        val next = configuration.copy(stabilizationEnabled = requested)
        if (stateMachine.state == ClientState.CAMERA_ACTIVE) {
            val result = camera.startCamera(next)
            if (result !is CaptureResult.Failure) configuration = next
            if (result is CaptureResult.Failure && !camera.state.value.cameraActive) {
                stateMachine.transition(CommandType.STOP_CAMERA)
            }
            return result
        }
        configuration = next
        return CaptureResult.Success
    }

    private fun execution(
        acknowledgement: Acknowledgement,
        capabilities: ClientCapabilities? = null,
    ) = CommandExecution(acknowledgement, status(), capabilities)

    private fun status(): ClientStatus {
        val cameraState = camera.state.value
        val elapsed = cameraState.recordingStartedAtMillis?.let {
            (System.currentTimeMillis() - it).coerceAtLeast(0)
        } ?: 0L
        return ClientStatus(
            state = stateMachine.state,
            connected = connected,
            armed = stateMachine.state !in setOf(ClientState.UNPAIRED, ClientState.STANDBY),
            lens = configuration.lens.toProtocolLens(),
            quality = configuration.quality.toProtocolQuality(),
            audioEnabled = configuration.audioEnabled,
            hdrEnabled = configuration.hdrEnabled,
            stabilizationRequested = configuration.stabilizationEnabled,
            videoStabilizationEnabled = cameraState.videoStabilizationEnabled,
            previewStabilizationEnabled = cameraState.previewStabilizationEnabled,
            lowLightBoostEnabled = cameraState.lowLightBoostEnabled,
            recordingElapsedMs = elapsed,
            batteryPercent = deviceStatus.batteryPercent(),
            freeStorageBytes = deviceStatus.freeStorageBytes(),
            lastMediaName = cameraState.lastSavedName,
            lastError = lastError ?: cameraState.error?.let { message ->
                ProtocolError(
                    code = if (message.contains("recording", ignoreCase = true)) {
                        ErrorCode.RECORDING_FAILURE
                    } else {
                        ErrorCode.CAMERA_FAILURE
                    },
                    message = message,
                )
            },
        )
    }

    private fun protocolCapabilities(value: CameraCapabilities) = ClientCapabilities(
        lenses = buildList {
            add(LensOption.X1)
            if (value.supportsUltraWide) add(LensOption.X05)
        },
        qualitiesByLens = buildMap {
            put(
                LensOption.X1,
                value.qualities(LensMode.NORMAL).map(CaptureQuality::toProtocolQuality),
            )
            if (value.supportsUltraWide) {
                put(
                    LensOption.X05,
                    value.qualities(LensMode.ULTRAWIDE).map(CaptureQuality::toProtocolQuality),
                )
            }
        },
        hdrQualitiesByLens = buildMap {
            put(
                LensOption.X1,
                value.hdrQualities(LensMode.NORMAL).map(CaptureQuality::toProtocolQuality),
            )
            if (value.supportsUltraWide) {
                put(
                    LensOption.X05,
                    value.hdrQualities(LensMode.ULTRAWIDE).map(CaptureQuality::toProtocolQuality),
                )
            }
        },
        lensLabels = buildMap {
            put(LensOption.X1, value.lensLabels[LensMode.NORMAL] ?: "1×")
            if (value.supportsUltraWide) {
                put(
                    LensOption.X05,
                    value.lensLabels[LensMode.ULTRAWIDE] ?: LensOption.X05.displayName,
                )
            }
        },
        audioSupported = true,
        photoWhileRecording = value.supportsPhotoWhileRecording,
        stabilizationByLens = buildMap {
            put(LensOption.X1, value.stabilizationByLens[LensMode.NORMAL] == true)
            if (value.supportsUltraWide) {
                put(LensOption.X05, value.stabilizationByLens[LensMode.ULTRAWIDE] == true)
            }
        },
        stabilizationControlSupported = true,
    )
}

private fun CaptureResult.Failure.toErrorCode(command: CommandType): ErrorCode = when {
    reason.contains("storage", ignoreCase = true) -> ErrorCode.INSUFFICIENT_STORAGE
    reason.contains("permission", ignoreCase = true) -> ErrorCode.PERMISSION_DENIED
    reason.contains("support", ignoreCase = true) || reason.contains("unavailable", ignoreCase = true) -> ErrorCode.UNSUPPORTED
    command == CommandType.START_RECORDING || command == CommandType.STOP_RECORDING -> ErrorCode.RECORDING_FAILURE
    else -> ErrorCode.CAMERA_FAILURE
}

private fun RecordingQuality.toCameraQuality() = when (this) {
    RecordingQuality.UHD -> CaptureQuality.UHD
    RecordingQuality.FHD -> CaptureQuality.FHD
    RecordingQuality.HD -> CaptureQuality.HD
    RecordingQuality.SD -> CaptureQuality.SD
}

private fun CaptureQuality.toProtocolQuality() = when (this) {
    CaptureQuality.UHD -> RecordingQuality.UHD
    CaptureQuality.FHD -> RecordingQuality.FHD
    CaptureQuality.HD -> RecordingQuality.HD
    CaptureQuality.SD -> RecordingQuality.SD
}

private fun LensMode.toProtocolLens() = when (this) {
    LensMode.NORMAL -> LensOption.X1
    LensMode.ULTRAWIDE -> LensOption.X05
}
