package com.dashphone.app.camera

import androidx.camera.core.Preview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Shares the service-owned CameraX Preview use case with the short-lived client preview UI. */
object ClientCameraPreviewBridge {
    private val mutablePreview = MutableStateFlow<Preview?>(null)
    val preview = mutablePreview.asStateFlow()

    internal fun updatePreview(value: Preview?) {
        mutablePreview.value = value
    }
}
