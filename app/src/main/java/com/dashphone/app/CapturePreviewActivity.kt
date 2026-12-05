package com.dashphone.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.dashphone.app.camera.ClientCameraPreviewBridge
import com.dashphone.app.protocol.ClientState
import com.dashphone.app.service.ClientForegroundService
import com.dashphone.app.service.ClientServiceBridge
import com.dashphone.app.ui.theme.DashphoneTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Visible disclosure and live feed while the client camera is capturing. */
class CapturePreviewActivity : ComponentActivity() {
    private var recordingPreview = false
    private var closeJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        handleIntent(intent)

        lifecycleScope.launch {
            ClientServiceBridge.status.collect { status ->
                val captureActive = status.state == ClientState.CAMERA_ACTIVE ||
                    status.state == ClientState.RECORDING
                if ((recordingPreview && status.state != ClientState.RECORDING) ||
                    (!recordingPreview && !captureActive)
                ) {
                    finish()
                }
            }
        }

        setContent {
            val cameraPreview by ClientCameraPreviewBridge.preview.collectAsStateWithLifecycle()
            val status by ClientServiceBridge.status.collectAsStateWithLifecycle()
            val capabilities by ClientServiceBridge.capabilities.collectAsStateWithLifecycle()
            val lensLabel = capabilities?.lensLabels?.get(status.lens) ?: status.lens.displayName
            DashphoneTheme(darkTheme = true, dynamicColor = false) {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    AndroidView(
                        factory = { context ->
                            PreviewView(context).apply {
                                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                                // Show the complete 16:9 preview without center-cropping it to
                                // fill a portrait display.
                                scaleType = PreviewView.ScaleType.FIT_CENTER
                            }
                        },
                        update = { view ->
                            cameraPreview?.setSurfaceProvider(view.surfaceProvider)
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    DisposableEffect(cameraPreview) {
                        onDispose { cameraPreview?.setSurfaceProvider(null) }
                    }
                    Column(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .background(Color.Black.copy(alpha = 0.62f))
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            if (status.state == ClientState.RECORDING) {
                                "● Recording — $lensLabel"
                            } else {
                                "Photo captured — $lensLabel"
                            },
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            buildString {
                                if (status.previewStabilizationEnabled) {
                                    append("Live view matches the stabilized 16:9 recording")
                                } else {
                                    append("Live 16:9 framing preview")
                                    if (status.videoStabilizationEnabled) {
                                        append(" • Video-only stabilization")
                                    }
                                }
                                if (status.lowLightBoostEnabled) append(" • Auto night boost ready")
                            },
                            color = Color.White.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (status.state == ClientState.RECORDING) {
                            Button(
                                onClick = {
                                    ClientForegroundService.start(
                                        this@CapturePreviewActivity,
                                        ClientForegroundService.ACTION_STOP_RECORDING,
                                    )
                                },
                            ) { Text("Stop recording") }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        val isRecording = intent.getBooleanExtra(EXTRA_RECORDING, false)
        recordingPreview = isRecording
        if (isRecording) {
            closeJob?.cancel()
        } else {
            closeJob?.cancel()
            closeJob = lifecycleScope.launch {
                delay(PHOTO_PREVIEW_MILLIS)
                finish()
            }
        }
    }

    companion object {
        private const val EXTRA_RECORDING = "recording"
        private const val PHOTO_PREVIEW_MILLIS = 10_000L

        fun intent(context: Context, recording: Boolean) =
            Intent(context, CapturePreviewActivity::class.java)
                .putExtra(EXTRA_RECORDING, recording)
    }
}
