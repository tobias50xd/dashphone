package com.dashphone.app.camera

import android.net.Uri

enum class CaptureQuality(val wireName: String) {
    UHD("UHD"),
    FHD("FHD"),
    HD("HD"),
    SD("SD"),
}

enum class LensMode(val wireName: String) {
    NORMAL("1.0x"),
    ULTRAWIDE("ultrawide"),
}

data class CaptureConfiguration(
    val quality: CaptureQuality,
    val lens: LensMode,
    val audioEnabled: Boolean,
    val hdrEnabled: Boolean = false,
    val stabilizationEnabled: Boolean = false,
)

data class CameraCapabilities(
    val qualitiesByLens: Map<LensMode, List<CaptureQuality>>,
    val hdrQualitiesByLens: Map<LensMode, List<CaptureQuality>> = emptyMap(),
    val lensLabels: Map<LensMode, String>,
    val supportsPhotoWhileRecording: Boolean,
    val stabilizationByLens: Map<LensMode, Boolean> = emptyMap(),
) {
    val supportsUltraWide: Boolean get() = LensMode.ULTRAWIDE in qualitiesByLens

    fun qualities(lens: LensMode): List<CaptureQuality> = qualitiesByLens[lens].orEmpty()

    fun hdrQualities(lens: LensMode): List<CaptureQuality> = hdrQualitiesByLens[lens].orEmpty()
}

data class CameraRuntimeState(
    val cameraActive: Boolean = false,
    val recording: Boolean = false,
    val configuration: CaptureConfiguration? = null,
    val recordingStartedAtMillis: Long? = null,
    val photoWhileRecordingAvailable: Boolean = false,
    val videoStabilizationEnabled: Boolean = false,
    val previewStabilizationEnabled: Boolean = false,
    val lowLightBoostEnabled: Boolean = false,
    val lastSavedUri: Uri? = null,
    val lastSavedName: String? = null,
    val error: String? = null,
)

sealed interface CaptureResult {
    data object Success : CaptureResult
    data class Saved(val uri: Uri) : CaptureResult
    data class Failure(val reason: String) : CaptureResult
}
