package com.dashphone.app.camera

import kotlinx.coroutines.flow.StateFlow

interface CameraController {
    val state: StateFlow<CameraRuntimeState>

    suspend fun capabilities(): CameraCapabilities
    suspend fun startCamera(configuration: CaptureConfiguration): CaptureResult
    suspend fun stopCamera(): CaptureResult
    suspend fun startRecording(): CaptureResult
    suspend fun stopRecording(): CaptureResult
    suspend fun takePhoto(): CaptureResult
    fun release()
}
