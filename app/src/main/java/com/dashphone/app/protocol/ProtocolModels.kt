package com.dashphone.app.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

const val CURRENT_PROTOCOL_VERSION = 1
const val MAX_FRAME_BYTES = 64 * 1024

/** Shared strict-enough JSON codec. Unknown keys allow forward-compatible additive changes. */
val ProtocolJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

object MessageTypes {
    const val COMMAND = "command"
    const val ACK = "ack"
    const val STATUS = "status"
    const val CAPABILITIES = "capabilities"
    const val HEARTBEAT = "heartbeat"
    const val PAIRING = "pairing"
}

@Serializable
data class ProtocolEnvelope(
    val version: Int = CURRENT_PROTOCOL_VERSION,
    val id: String,
    val type: String,
    val correlationId: String? = null,
    val payload: JsonObject = buildJsonObject { },
)

@Serializable
enum class CommandType {
    GET_CAPABILITIES,
    START_CAMERA,
    STOP_CAMERA,
    START_RECORDING,
    STOP_RECORDING,
    TAKE_PHOTO,
    SET_LENS,
    SET_QUALITY,
    SET_AUDIO,
    SET_HDR,
    SET_STABILIZATION,
    GET_STATUS,
}

@Serializable
enum class ClientState {
    UNPAIRED,
    STANDBY,
    ARMED_IDLE,
    CAMERA_ACTIVE,
    RECORDING,
    ERROR,
}

@Serializable
enum class LensOption(val displayName: String) {
    X1("1×"),
    X05("0.5×"),
}

@Serializable
enum class RecordingQuality(val displayName: String, val order: Int) {
    UHD("4K", 4),
    FHD("1080p", 3),
    HD("720p", 2),
    SD("480p", 1),
}

@Serializable
data class CommandEnvelope(
    val id: String,
    val type: CommandType,
    val lens: LensOption? = null,
    val quality: RecordingQuality? = null,
    val audioEnabled: Boolean? = null,
    val hdrEnabled: Boolean? = null,
    val stabilizationEnabled: Boolean? = null,
)

@Serializable
data class Acknowledgement(
    val accepted: Boolean,
    val state: ClientState? = null,
    val error: ProtocolError? = null,
)

@Serializable
data class ProtocolError(
    val code: ErrorCode,
    val message: String,
    val recoverable: Boolean = true,
)

@Serializable
enum class ErrorCode {
    INVALID_COMMAND,
    INVALID_STATE,
    NOT_ARMED,
    NOT_PAIRED,
    PERMISSION_DENIED,
    UNSUPPORTED,
    INSUFFICIENT_STORAGE,
    CAMERA_FAILURE,
    RECORDING_FAILURE,
    PROTOCOL_MISMATCH,
    INTERNAL_ERROR,
}

@Serializable
data class ClientCapabilities(
    val lenses: List<LensOption> = listOf(LensOption.X1),
    val qualitiesByLens: Map<LensOption, List<RecordingQuality>> = emptyMap(),
    val hdrQualitiesByLens: Map<LensOption, List<RecordingQuality>> = emptyMap(),
    val lensLabels: Map<LensOption, String> = emptyMap(),
    val stabilizationByLens: Map<LensOption, Boolean> = emptyMap(),
    val stabilizationControlSupported: Boolean = false,
    val audioSupported: Boolean = false,
    val photoWhileRecording: Boolean = false,
)

@Serializable
data class ClientStatus(
    val state: ClientState = ClientState.UNPAIRED,
    val connected: Boolean = false,
    val armed: Boolean = false,
    val lens: LensOption = LensOption.X1,
    val quality: RecordingQuality = RecordingQuality.FHD,
    val audioEnabled: Boolean = false,
    val hdrEnabled: Boolean = false,
    val stabilizationRequested: Boolean = false,
    val videoStabilizationEnabled: Boolean = false,
    val previewStabilizationEnabled: Boolean = false,
    val lowLightBoostEnabled: Boolean = false,
    val recordingElapsedMs: Long = 0,
    val batteryPercent: Int? = null,
    val freeStorageBytes: Long? = null,
    val lastMediaName: String? = null,
    val lastError: ProtocolError? = null,
)

@Serializable
data class PairingPayload(
    val deviceName: String,
    val verificationCode: String? = null,
    val confirmed: Boolean = false,
)
