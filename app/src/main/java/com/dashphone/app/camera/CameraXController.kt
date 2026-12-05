package com.dashphone.app.camera

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.MediaStore
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

class CameraXController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val mainExecutor: Executor = ContextCompat.getMainExecutor(context),
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : CameraController {
    private val mutableState = MutableStateFlow(CameraRuntimeState())
    override val state: StateFlow<CameraRuntimeState> = mutableState.asStateFlow()

    private var provider: ProcessCameraProvider? = null
    private var boundCamera: Camera? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var imageCapture: ImageCapture? = null
    private var activeRecording: Recording? = null
    private var recordingResult: CompletableDeferred<CaptureResult>? = null

    override suspend fun capabilities(): CameraCapabilities = withContext(mainDispatcher) {
        val cameraProvider = getProvider()
        val info = CameraSelector.DEFAULT_BACK_CAMERA
            .filter(cameraProvider.availableCameraInfos)
            .firstOrNull()
            ?: return@withContext CameraCapabilities(emptyList(), false, false)

        val supported = QualitySelector.getSupportedQualities(info)
        val qualities = QUALITY_ORDER.filter { (_, cameraXQuality) ->
            cameraXQuality in supported
        }.map { it.first }
        val minZoom = info.zoomState.value?.minZoomRatio ?: 1f

        CameraCapabilities(
            qualities = qualities,
            supportsUltraWide = minZoom <= ULTRAWIDE_ZOOM,
            supportsPhotoWhileRecording = mutableState.value.photoWhileRecordingAvailable,
        )
    }

    override suspend fun startCamera(configuration: CaptureConfiguration): CaptureResult =
        withContext(mainDispatcher) {
            if (activeRecording != null) {
                return@withContext CaptureResult.Failure("Cannot reconfigure the camera while recording")
            }
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                return@withContext CaptureResult.Failure("Camera permission is not granted")
            }

            val available = capabilities()
            if (configuration.quality !in available.qualities) {
                return@withContext CaptureResult.Failure("Selected recording quality is not supported")
            }
            if (configuration.lens == LensMode.ULTRAWIDE && !available.supportsUltraWide) {
                return@withContext CaptureResult.Failure("This phone does not expose a 0.5x rear camera")
            }

            runCatching {
                val cameraProvider = getProvider()
                cameraProvider.unbindAll()

                val quality = QUALITY_ORDER.first { it.first == configuration.quality }.second
                val recorder = Recorder.Builder()
                    .setQualitySelector(QualitySelector.from(quality))
                    .build()
                val newVideoCapture = VideoCapture.withOutput(recorder)
                val newImageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()

                val (camera, supportsConcurrentPhoto) = try {
                    cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        newVideoCapture,
                        newImageCapture,
                    ) to true
                } catch (_: IllegalArgumentException) {
                    cameraProvider.unbindAll()
                    cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        newVideoCapture,
                    ) to false
                }

                val zoomRatio = if (configuration.lens == LensMode.ULTRAWIDE) ULTRAWIDE_ZOOM else 1f
                camera.cameraControl.setZoomRatio(zoomRatio)
                provider = cameraProvider
                boundCamera = camera
                videoCapture = newVideoCapture
                imageCapture = if (supportsConcurrentPhoto) newImageCapture else null
                mutableState.value = CameraRuntimeState(
                    cameraActive = true,
                    configuration = configuration,
                    photoWhileRecordingAvailable = supportsConcurrentPhoto,
                )
            }.fold(
                onSuccess = { CaptureResult.Success },
                onFailure = { failure(it, "Unable to start the camera") },
            )
        }

    override suspend fun stopCamera(): CaptureResult = withContext(mainDispatcher) {
        if (activeRecording != null) {
            stopRecording()
        }
        provider?.unbindAll()
        boundCamera = null
        videoCapture = null
        imageCapture = null
        mutableState.value = CameraRuntimeState()
        CaptureResult.Success
    }

    override suspend fun startRecording(): CaptureResult = withContext(mainDispatcher) {
        if (activeRecording != null) {
            return@withContext CaptureResult.Success
        }
        val capture = videoCapture
            ?: return@withContext CaptureResult.Failure("Start the camera before recording")
        val configuration = mutableState.value.configuration
            ?: return@withContext CaptureResult.Failure("Camera configuration is unavailable")
        if (!hasEnoughStorage()) {
            return@withContext CaptureResult.Failure("Not enough free storage to start recording")
        }

        val displayName = "dashphone_${timestamp()}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Dashphone")
        }
        val output = MediaStoreOutputOptions.Builder(
            context.contentResolver,
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        ).setContentValues(values).build()

        var pending = capture.output.prepareRecording(context, output)
        if (configuration.audioEnabled &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            pending = pending.withAudioEnabled()
        }
        mutableState.value = mutableState.value.copy(
            recording = true,
            recordingStartedAtMillis = System.currentTimeMillis(),
            error = null,
        )
        val finalization = CompletableDeferred<CaptureResult>()
        recordingResult = finalization
        activeRecording = pending.start(mainExecutor) { event ->
            if (event is VideoRecordEvent.Finalize) {
                activeRecording = null
                val error = if (event.hasError()) {
                    "Recording stopped with error ${event.error}"
                } else {
                    null
                }
                mutableState.value = mutableState.value.copy(
                    recording = false,
                    recordingStartedAtMillis = null,
                    lastSavedUri = event.outputResults.outputUri.takeUnless { it == android.net.Uri.EMPTY },
                    lastSavedName = if (event.hasError()) null else displayName,
                    error = error,
                )
                if (!finalization.isCompleted) {
                    val uri = event.outputResults.outputUri.takeUnless { it == android.net.Uri.EMPTY }
                    finalization.complete(
                        when {
                            event.hasError() -> CaptureResult.Failure(error ?: "Recording failed")
                            uri != null -> CaptureResult.Saved(uri)
                            else -> CaptureResult.Success
                        },
                    )
                }
            }
        }
        CaptureResult.Success
    }

    override suspend fun stopRecording(): CaptureResult = withContext(mainDispatcher) {
        val recording = activeRecording ?: return@withContext CaptureResult.Success
        val finalization = recordingResult
        recording.stop()
        withTimeoutOrNull(RECORDING_FINALIZE_TIMEOUT_MILLIS) {
            finalization?.await()
        } ?: CaptureResult.Failure("Timed out while finalizing the recording")
    }

    override suspend fun takePhoto(): CaptureResult = withContext(mainDispatcher) {
        val capture = imageCapture
            ?: return@withContext CaptureResult.Failure("Photo capture is unavailable with this camera configuration")
        suspendCancellableCoroutine<CaptureResult> { continuation ->
            val displayName = "dashphone_${timestamp()}.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Dashphone")
            }
            val output = ImageCapture.OutputFileOptions.Builder(
                context.contentResolver,
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                values,
            ).build()
            capture.takePicture(output, mainExecutor, object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    val uri = outputFileResults.savedUri
                    mutableState.value = mutableState.value.copy(
                        lastSavedUri = uri,
                        lastSavedName = displayName,
                        error = null,
                    )
                    if (continuation.isActive) {
                        continuation.resume(uri?.let(CaptureResult::Saved) ?: CaptureResult.Success)
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    if (continuation.isActive) {
                        continuation.resume(failure(exception, "Unable to take photo"))
                    }
                }
            })
        }
    }

    override fun release() {
        activeRecording?.stop()
        activeRecording = null
        recordingResult?.cancel()
        recordingResult = null
        provider?.unbindAll()
        provider = null
        boundCamera = null
        videoCapture = null
        imageCapture = null
        mutableState.value = CameraRuntimeState()
    }

    private suspend fun getProvider(): ProcessCameraProvider {
        provider?.let { return it }
        return suspendCancellableCoroutine { continuation ->
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener(
                {
                    runCatching { future.get() }
                        .onSuccess {
                            provider = it
                            if (continuation.isActive) continuation.resume(it)
                        }
                        .onFailure {
                            if (continuation.isActive) continuation.cancel(it)
                        }
                },
                mainExecutor,
            )
            continuation.invokeOnCancellation { future.cancel(true) }
        }
    }

    private fun hasEnoughStorage(): Boolean = context.filesDir.usableSpace >= MIN_FREE_BYTES

    private fun failure(throwable: Throwable, fallback: String): CaptureResult.Failure {
        val message = throwable.message?.takeIf { it.isNotBlank() } ?: fallback
        mutableState.value = mutableState.value.copy(error = message)
        return CaptureResult.Failure(message)
    }

    private fun timestamp(): String = FILE_TIMESTAMP.format(Date())

    private companion object {
        const val ULTRAWIDE_ZOOM = 0.5f
        const val MIN_FREE_BYTES = 250L * 1024L * 1024L
        const val RECORDING_FINALIZE_TIMEOUT_MILLIS = 15_000L
        val FILE_TIMESTAMP = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
        val QUALITY_ORDER = listOf(
            CaptureQuality.UHD to Quality.UHD,
            CaptureQuality.FHD to Quality.FHD,
            CaptureQuality.HD to Quality.HD,
            CaptureQuality.SD to Quality.SD,
        )
    }
}
