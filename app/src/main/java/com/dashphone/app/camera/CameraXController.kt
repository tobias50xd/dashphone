package com.dashphone.app.camera

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.provider.MediaStore
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

@androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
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
        val targets = cameraTargets()

        CameraCapabilities(
            qualitiesByLens = targets.mapValues { it.value.qualities },
            lensLabels = targets.mapValues { it.value.displayName },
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

            val targets = cameraTargets()
            val target = targets[configuration.lens]
                ?: return@withContext CaptureResult.Failure(
                    "This phone does not expose an ultrawide rear camera to Android apps",
                )
            if (configuration.quality !in target.qualities) {
                return@withContext CaptureResult.Failure("Selected recording quality is not supported")
            }

            val previousConfiguration = mutableState.value.configuration
                ?.takeIf { mutableState.value.cameraActive }
            val cameraProvider = getProvider()
            try {
                bindTarget(cameraProvider, target, configuration)
                CaptureResult.Success
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = error.message?.takeIf(String::isNotBlank)
                    ?: "Unable to start the camera"
                val rolledBack = previousConfiguration
                    ?.takeIf { it != configuration }
                    ?.let { previous ->
                        targets[previous.lens]?.let { previousTarget ->
                            try {
                                bindTarget(cameraProvider, previousTarget, previous)
                                true
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                false
                            }
                        }
                    } == true
                if (!rolledBack) clearBoundCamera(message)
                CaptureResult.Failure(message)
            }
        }

    override suspend fun stopCamera(): CaptureResult = withContext(mainDispatcher) {
        if (activeRecording != null) {
            stopRecording()
        }
        provider?.unbindAll()
        boundCamera = null
        videoCapture = null
        imageCapture = null
        ClientCameraPreviewBridge.updatePreview(null)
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
        ClientCameraPreviewBridge.updatePreview(null)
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

    private suspend fun bindTarget(
        cameraProvider: ProcessCameraProvider,
        target: CameraTarget,
        configuration: CaptureConfiguration,
    ) {
        cameraProvider.unbindAll()
        val quality = QUALITY_ORDER.first { it.first == configuration.quality }.second
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(quality))
            .build()
        val newVideoCapture = VideoCapture.withOutput(recorder)
        val newImageCapture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()
        val newPreview = Preview.Builder().build()

        var boundPreview: Preview? = newPreview
        val (camera, supportsConcurrentPhoto) = try {
            cameraProvider.bindToLifecycle(
                lifecycleOwner,
                target.selector,
                newPreview,
                newVideoCapture,
                newImageCapture,
            ) to true
        } catch (_: IllegalArgumentException) {
            cameraProvider.unbindAll()
            try {
                // Preserve photo+video on limited auxiliary cameras when a third stream fails.
                boundPreview = null
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    target.selector,
                    newVideoCapture,
                    newImageCapture,
                ) to true
            } catch (_: IllegalArgumentException) {
                cameraProvider.unbindAll()
                try {
                    boundPreview = newPreview
                    cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        target.selector,
                        newPreview,
                        newVideoCapture,
                    ) to false
                } catch (_: IllegalArgumentException) {
                    cameraProvider.unbindAll()
                    boundPreview = null
                    cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        target.selector,
                        newVideoCapture,
                    ) to false
                }
            }
        }

        withTimeout(ZOOM_APPLY_TIMEOUT_MILLIS) {
            applyZoom(camera, target.zoomRatio)
        }
        provider = cameraProvider
        boundCamera = camera
        videoCapture = newVideoCapture
        imageCapture = if (supportsConcurrentPhoto) newImageCapture else null
        ClientCameraPreviewBridge.updatePreview(boundPreview)
        mutableState.value = CameraRuntimeState(
            cameraActive = true,
            configuration = configuration,
            photoWhileRecordingAvailable = supportsConcurrentPhoto,
        )
    }

    private suspend fun applyZoom(camera: Camera, zoomRatio: Float) {
        val zoomState = camera.cameraInfo.zoomState.value
            ?: error("Camera zoom information is unavailable")
        require(zoomRatio in zoomState.minZoomRatio..zoomState.maxZoomRatio) {
            "The selected ultrawide zoom is unavailable at this quality"
        }
        val future = camera.cameraControl.setZoomRatio(zoomRatio)
        suspendCancellableCoroutine { continuation ->
            future.addListener(
                {
                    runCatching { future.get() }
                        .onSuccess {
                            if (continuation.isActive) continuation.resume(Unit)
                        }
                        .onFailure {
                            if (continuation.isActive) continuation.resumeWith(Result.failure(it))
                        }
                },
                mainExecutor,
            )
            continuation.invokeOnCancellation { future.cancel(true) }
        }
    }

    private fun clearBoundCamera(error: String) {
        provider?.unbindAll()
        boundCamera = null
        videoCapture = null
        imageCapture = null
        ClientCameraPreviewBridge.updatePreview(null)
        mutableState.value = CameraRuntimeState(error = error)
    }

    private suspend fun cameraTargets(): Map<LensMode, CameraTarget> {
        val cameraProvider = getProvider()
        val backCameras = cameraProvider.availableCameraInfos.filter { info ->
            cameraCharacteristic(info, CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        }
        val mainInfo = runCatching {
            CameraSelector.DEFAULT_BACK_CAMERA.filter(backCameras).firstOrNull()
        }.getOrNull() ?: backCameras.firstOrNull() ?: return emptyMap()
        val mainId = cameraId(mainInfo)
        val mainTarget = CameraTarget(
            selector = selectorFor(mainInfo),
            zoomRatio = 1f,
            relativeFactor = 1f,
            displayName = "1×",
            qualities = supportedQualities(mainInfo),
        )

        // Some phones expose their ultrawide inside the main logical camera's zoom range.
        val logicalWide = mainInfo.zoomState.value?.minZoomRatio
            ?.takeIf { it < ULTRAWIDE_THRESHOLD }
            ?.let { minZoom ->
                CameraTarget(
                    selector = selectorFor(mainInfo),
                    zoomRatio = minZoom,
                    relativeFactor = minZoom,
                    displayName = zoomLabel(minZoom),
                    qualities = mainTarget.qualities,
                )
            }

        // Fairphone Gen 6 and several /e/OS devices expose ultrawide as a separate rear camera ID.
        val mainOptics = optics(mainInfo)
        val mainFocalLength = focalLength(mainInfo)
        val separateWide = backCameras
            .asSequence()
            .filter { cameraId(it) != mainId }
            .mapNotNull { info ->
                val qualities = supportedQualities(info)
                if (qualities.isEmpty()) return@mapNotNull null
                val candidateOptics = optics(info)
                val zoom = if (mainOptics != null && candidateOptics != null) {
                    relativeZoomFactor(
                        mainSensorWidth = mainOptics.sensorWidth,
                        mainSensorHeight = mainOptics.sensorHeight,
                        mainFocalLength = mainOptics.focalLength,
                        candidateSensorWidth = candidateOptics.sensorWidth,
                        candidateSensorHeight = candidateOptics.sensorHeight,
                        candidateFocalLength = candidateOptics.focalLength,
                    )
                } else {
                    null
                }
                // Some vendor HALs omit physical sensor size. A distinctly shorter reported focal
                // length still lets us expose the bindable rear ID without inventing a zoom label.
                val fallbackFactor = if (zoom == null && mainFocalLength != null) {
                    focalLength(info)?.div(mainFocalLength)
                } else {
                    null
                }
                val relativeFactor = zoom ?: fallbackFactor ?: return@mapNotNull null
                if (relativeFactor >= ULTRAWIDE_THRESHOLD) return@mapNotNull null
                relativeFactor to CameraTarget(
                    selector = selectorFor(info),
                    zoomRatio = 1f,
                    relativeFactor = relativeFactor,
                    displayName = zoom?.let(::zoomLabel) ?: "Ultrawide",
                    qualities = qualities,
                )
            }
            .minByOrNull { it.first }
            ?.second

        return buildMap {
            put(LensMode.NORMAL, mainTarget)
            listOfNotNull(logicalWide, separateWide)
                .minByOrNull(CameraTarget::relativeFactor)
                ?.let { put(LensMode.ULTRAWIDE, it) }
        }
    }

    private fun selectorFor(info: CameraInfo): CameraSelector {
        val targetId = cameraId(info)
        return CameraSelector.Builder()
            .addCameraFilter { candidates ->
                candidates.filter { candidate -> cameraId(candidate) == targetId }
            }
            .build()
    }

    private fun cameraId(info: CameraInfo): String = Camera2CameraInfo.from(info).cameraId

    private fun supportedQualities(info: CameraInfo): List<CaptureQuality> {
        val supported = QualitySelector.getSupportedQualities(info)
        return QUALITY_ORDER.filter { (_, cameraXQuality) ->
            cameraXQuality in supported
        }.map { it.first }
    }

    private fun optics(info: CameraInfo): CameraOptics? {
        val sensor = cameraCharacteristic(
            info,
            CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE,
        ) ?: return null
        val focalLength = cameraCharacteristic(
            info,
            CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS,
        )?.minOrNull() ?: return null
        return CameraOptics(sensor.width, sensor.height, focalLength)
    }

    private fun focalLength(info: CameraInfo): Float? = cameraCharacteristic(
        info,
        CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS,
    )?.minOrNull()

    private fun <T> cameraCharacteristic(
        info: CameraInfo,
        key: CameraCharacteristics.Key<T>,
    ): T? = runCatching {
        Camera2CameraInfo.from(info).getCameraCharacteristic(key)
    }.getOrNull()

    private fun hasEnoughStorage(): Boolean = context.filesDir.usableSpace >= MIN_FREE_BYTES

    private fun failure(throwable: Throwable, fallback: String): CaptureResult.Failure {
        val message = throwable.message?.takeIf { it.isNotBlank() } ?: fallback
        mutableState.value = mutableState.value.copy(error = message)
        return CaptureResult.Failure(message)
    }

    private fun timestamp(): String = FILE_TIMESTAMP.format(Date())

    private companion object {
        const val ULTRAWIDE_THRESHOLD = 0.9f
        const val ZOOM_APPLY_TIMEOUT_MILLIS = 5_000L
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

    private data class CameraTarget(
        val selector: CameraSelector,
        val zoomRatio: Float,
        val relativeFactor: Float,
        val displayName: String,
        val qualities: List<CaptureQuality>,
    )

    private data class CameraOptics(
        val sensorWidth: Float,
        val sensorHeight: Float,
        val focalLength: Float,
    )
}
