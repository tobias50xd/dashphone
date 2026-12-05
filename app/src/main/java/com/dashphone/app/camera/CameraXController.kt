package com.dashphone.app.camera

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.provider.MediaStore
import android.util.Range
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.camera2.interop.cameraCharacteristics
import androidx.camera.camera2.interop.cameraId
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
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
    private var boundPreview: Preview? = null
    private var activeRecording: Recording? = null
    private var recordingResult: CompletableDeferred<CaptureResult>? = null
    private val captureScope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var segmentJob: Job? = null
    private var recordingSessionActive = false
    private var segmentStopReason = SegmentStopReason.NONE
    private var recordingBaseTimestamp: String? = null
    private var segmentNumber = 0
    private var targetRotation = Surface.ROTATION_0

    private val orientationListener = object : OrientationEventListener(context) {
        override fun onOrientationChanged(orientation: Int) {
            if (orientation == ORIENTATION_UNKNOWN) return
            val rotation = orientation.toSurfaceRotation()
            if (rotation == targetRotation) return
            targetRotation = rotation
            videoCapture?.targetRotation = rotation
            imageCapture?.targetRotation = rotation
            boundPreview?.targetRotation = rotation
        }
    }

    override suspend fun capabilities(): CameraCapabilities = withContext(mainDispatcher) {
        val targets = cameraTargets()

        CameraCapabilities(
            qualitiesByLens = targets.mapValues { it.value.qualities },
            hdrQualitiesByLens = targets.mapValues { it.value.hdrQualities },
            lensLabels = targets.mapValues { it.value.displayName },
            supportsPhotoWhileRecording = mutableState.value.photoWhileRecordingAvailable,
            stabilizationByLens = targets.mapValues { it.value.stabilizationSupported },
        )
    }

    override suspend fun startCamera(configuration: CaptureConfiguration): CaptureResult =
        withContext(mainDispatcher) {
            if (recordingSessionActive || mutableState.value.recording || activeRecording != null) {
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
            if (configuration.hdrEnabled && configuration.quality !in target.hdrQualities) {
                return@withContext CaptureResult.Failure(
                    "10-bit HDR is unavailable for the selected lens and quality",
                )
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
        if (mutableState.value.recording || activeRecording != null) {
            stopRecording()
        }
        provider?.unbindAll()
        boundCamera = null
        videoCapture = null
        imageCapture = null
        boundPreview = null
        orientationListener.disable()
        ClientCameraPreviewBridge.updatePreview(null)
        mutableState.value = CameraRuntimeState()
        CaptureResult.Success
    }

    override suspend fun startRecording(): CaptureResult = withContext(mainDispatcher) {
        if (recordingSessionActive || activeRecording != null) {
            return@withContext CaptureResult.Success
        }
        videoCapture ?: return@withContext CaptureResult.Failure("Start the camera before recording")
        mutableState.value.configuration
            ?: return@withContext CaptureResult.Failure("Camera configuration is unavailable")
        if (!hasEnoughStorage()) {
            return@withContext CaptureResult.Failure("Not enough free storage to start recording")
        }
        recordingSessionActive = true
        segmentStopReason = SegmentStopReason.NONE
        recordingBaseTimestamp = timestamp()
        segmentNumber = 0
        mutableState.value = mutableState.value.copy(
            recording = true,
            recordingStartedAtMillis = System.currentTimeMillis(),
            error = null,
        )
        val started = startRecordingSegment()
        if (started is CaptureResult.Failure) {
            recordingSessionActive = false
            mutableState.value = mutableState.value.copy(
                recording = false,
                recordingStartedAtMillis = null,
                error = started.reason,
            )
            return@withContext started
        }
        startSegmentRotation()
        CaptureResult.Success
    }

    override suspend fun stopRecording(): CaptureResult = withContext(mainDispatcher) {
        recordingSessionActive = false
        segmentJob?.cancel()
        segmentJob = null
        segmentStopReason = SegmentStopReason.USER
        val recording = activeRecording
        if (recording == null) {
            mutableState.value = mutableState.value.copy(
                recording = false,
                recordingStartedAtMillis = null,
            )
            return@withContext CaptureResult.Success
        }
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
        recordingSessionActive = false
        segmentStopReason = SegmentStopReason.USER
        segmentJob?.cancel()
        captureScope.cancel()
        activeRecording?.stop()
        activeRecording = null
        recordingResult?.cancel()
        recordingResult = null
        provider?.unbindAll()
        provider = null
        boundCamera = null
        videoCapture = null
        imageCapture = null
        boundPreview = null
        orientationListener.disable()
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

    private fun startRecordingSegment(): CaptureResult {
        val capture = videoCapture
            ?: return CaptureResult.Failure("Camera video capture is unavailable")
        val configuration = mutableState.value.configuration
            ?: return CaptureResult.Failure("Camera configuration is unavailable")
        if (!hasEnoughStorage()) {
            return CaptureResult.Failure("Not enough free storage for the next recording segment")
        }

        segmentNumber += 1
        val displayName = "dashphone_${recordingBaseTimestamp ?: timestamp()}_part${
            segmentNumber.toString().padStart(3, '0')
        }.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Dashphone")
        }
        val output = MediaStoreOutputOptions.Builder(
            context.contentResolver,
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        ).setContentValues(values).build()

        return try {
            var pending = capture.output.prepareRecording(context, output)
            if (configuration.audioEnabled &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO,
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                pending = pending.withAudioEnabled()
            }
            val finalization = CompletableDeferred<CaptureResult>()
            recordingResult = finalization
            segmentStopReason = SegmentStopReason.NONE
            activeRecording = pending.start(mainExecutor) { event ->
                if (event is VideoRecordEvent.Finalize) {
                    val stopReason = segmentStopReason
                    activeRecording = null
                    recordingResult = null
                    val uri = event.outputResults.outputUri.takeUnless { it == android.net.Uri.EMPTY }
                    val error = if (event.hasError()) {
                        "Recording stopped with error ${event.error}"
                    } else {
                        null
                    }
                    val continueSession = !event.hasError() &&
                        stopReason == SegmentStopReason.ROLLOVER && recordingSessionActive
                    if (!continueSession) recordingSessionActive = false
                    mutableState.value = mutableState.value.copy(
                        recording = continueSession,
                        recordingStartedAtMillis = mutableState.value.recordingStartedAtMillis
                            .takeIf { continueSession },
                        lastSavedUri = uri,
                        lastSavedName = displayName.takeUnless { event.hasError() },
                        error = error,
                    )
                    if (!finalization.isCompleted) {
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
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            CaptureResult.Failure(
                error.message?.takeIf(String::isNotBlank) ?: "Unable to start recording",
            )
        }
    }

    private fun startSegmentRotation() {
        segmentJob?.cancel()
        segmentJob = captureScope.launch {
            while (recordingSessionActive) {
                delay(RECORDING_SEGMENT_MILLIS)
                if (!recordingSessionActive) break
                val recording = activeRecording
                    ?: return@launch stopSessionWithError("The active recording segment was lost")
                val finalization = recordingResult
                    ?: return@launch stopSessionWithError("The recording finalizer was lost")
                segmentStopReason = SegmentStopReason.ROLLOVER
                recording.stop()
                val result = withTimeoutOrNull(RECORDING_FINALIZE_TIMEOUT_MILLIS) {
                    finalization.await()
                } ?: return@launch stopSessionWithError(
                    "Timed out while finalizing a recording segment",
                )
                if (!recordingSessionActive) break
                if (result is CaptureResult.Failure) {
                    return@launch stopSessionWithError(result.reason)
                }
                when (val next = startRecordingSegment()) {
                    is CaptureResult.Failure -> return@launch stopSessionWithError(next.reason)
                    else -> Unit
                }
            }
        }
    }

    private fun stopSessionWithError(message: String) {
        recordingSessionActive = false
        segmentStopReason = SegmentStopReason.USER
        activeRecording?.stop()
        mutableState.value = mutableState.value.copy(
            recording = false,
            recordingStartedAtMillis = null,
            error = message,
        )
    }

    private suspend fun bindTarget(
        cameraProvider: ProcessCameraProvider,
        target: CameraTarget,
        configuration: CaptureConfiguration,
    ) {
        cameraProvider.unbindAll()
        val bound = bindUseCasesWithStabilizationFallback(cameraProvider, target, configuration)

        withTimeout(ZOOM_APPLY_TIMEOUT_MILLIS) {
            applyZoom(bound.camera, target.zoomRatio)
        }
        val lowLightBoostEnabled = enableLowLightBoostIfSupported(bound.camera)
        provider = cameraProvider
        boundCamera = bound.camera
        videoCapture = bound.videoCapture
        imageCapture = bound.imageCapture
        boundPreview = bound.preview
        if (orientationListener.canDetectOrientation()) orientationListener.enable()
        ClientCameraPreviewBridge.updatePreview(bound.preview)
        mutableState.value = CameraRuntimeState(
            cameraActive = true,
            configuration = configuration,
            photoWhileRecordingAvailable = bound.imageCapture != null,
            videoStabilizationEnabled = bound.stabilizationMode != StabilizationMode.OFF,
            previewStabilizationEnabled =
                bound.stabilizationMode == StabilizationMode.PREVIEW_AND_VIDEO,
            lowLightBoostEnabled = lowLightBoostEnabled,
        )
    }

    private fun bindUseCasesWithStabilizationFallback(
        cameraProvider: ProcessCameraProvider,
        target: CameraTarget,
        configuration: CaptureConfiguration,
    ): BoundUseCases {
        val modes = buildList {
            if (
                configuration.stabilizationEnabled &&
                target.stabilizationSupported &&
                target.previewStabilizationSupported
            ) {
                add(StabilizationMode.PREVIEW_AND_VIDEO)
            }
            if (configuration.stabilizationEnabled && target.stabilizationSupported) {
                add(StabilizationMode.VIDEO_ONLY)
            }
            add(StabilizationMode.OFF)
        }
        var lastFailure: IllegalArgumentException? = null
        for (mode in modes) {
            try {
                return bindUseCases(cameraProvider, target, configuration, mode)
            } catch (error: IllegalArgumentException) {
                lastFailure = error
                cameraProvider.unbindAll()
            }
        }
        throw checkNotNull(lastFailure)
    }

    private fun bindUseCases(
        cameraProvider: ProcessCameraProvider,
        target: CameraTarget,
        configuration: CaptureConfiguration,
        stabilizationMode: StabilizationMode,
    ): BoundUseCases {
        val quality = QUALITY_ORDER.first { it.first == configuration.quality }.second
        val dynamicRange = if (configuration.hdrEnabled) {
            DynamicRange.HLG_10_BIT
        } else {
            DynamicRange.SDR
        }
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(quality))
            .setAspectRatio(AspectRatio.RATIO_16_9)
            .setTargetVideoEncodingBitRate(configuration.quality.targetBitrate(configuration.hdrEnabled))
            .build()
        val newVideoCapture = VideoCapture.Builder(recorder)
            .setDynamicRange(dynamicRange)
            .setTargetFrameRate(TARGET_FRAME_RATE)
            .setTargetRotation(targetRotation)
            .setVideoStabilizationEnabled(stabilizationMode != StabilizationMode.OFF)
            .build()
        val newImageCapture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setTargetRotation(targetRotation)
            .build()
        val previewBuilder = Preview.Builder()
            .setDynamicRange(dynamicRange)
            .setResolutionSelector(VIDEO_RESOLUTION_SELECTOR)
            .setTargetRotation(targetRotation)
        if (stabilizationMode == StabilizationMode.PREVIEW_AND_VIDEO) {
            previewBuilder.setPreviewStabilizationEnabled(true)
        }
        val newPreview = previewBuilder.build()

        val camera = try {
            cameraProvider.bindToLifecycle(
                lifecycleOwner,
                target.selector,
                newPreview,
                newVideoCapture,
                newImageCapture,
            )
        } catch (_: IllegalArgumentException) {
            cameraProvider.unbindAll()
            // The visible client preview is a disclosure and framing requirement. If the camera
            // cannot add ImageCapture, keep Preview + VideoCapture and report photos unavailable.
            return BoundUseCases(
                camera = cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    target.selector,
                    newPreview,
                    newVideoCapture,
                ),
                videoCapture = newVideoCapture,
                imageCapture = null,
                preview = newPreview,
                stabilizationMode = stabilizationMode,
            )
        }
        return BoundUseCases(
            camera = camera,
            videoCapture = newVideoCapture,
            imageCapture = newImageCapture,
            preview = newPreview,
            stabilizationMode = stabilizationMode,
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

    private suspend fun enableLowLightBoostIfSupported(camera: Camera): Boolean {
        if (!camera.cameraInfo.isLowLightBoostSupported) return false
        return withTimeoutOrNull(LOW_LIGHT_BOOST_TIMEOUT_MILLIS) {
            val future = camera.cameraControl.enableLowLightBoostAsync(true)
            suspendCancellableCoroutine { continuation ->
                future.addListener(
                    {
                        if (!continuation.isActive) return@addListener
                        runCatching { future.get() }
                            .onSuccess { continuation.resume(true) }
                            .onFailure { continuation.resume(false) }
                    },
                    mainExecutor,
                )
                continuation.invokeOnCancellation { future.cancel(true) }
            }
        } ?: false
    }

    private fun clearBoundCamera(error: String) {
        provider?.unbindAll()
        boundCamera = null
        videoCapture = null
        imageCapture = null
        boundPreview = null
        orientationListener.disable()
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
            qualities = supportedQualities(mainInfo, DynamicRange.SDR),
            hdrQualities = supportedQualities(mainInfo, DynamicRange.HLG_10_BIT),
            stabilizationSupported = stabilizationSupported(mainInfo),
            previewStabilizationSupported = previewStabilizationSupported(mainInfo),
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
                    hdrQualities = mainTarget.hdrQualities,
                    stabilizationSupported = mainTarget.stabilizationSupported,
                    previewStabilizationSupported = mainTarget.previewStabilizationSupported,
                )
            }

        // Fairphone Gen 6 and several /e/OS devices expose ultrawide as a separate rear camera ID.
        val mainOptics = optics(mainInfo)
        val mainFocalLength = focalLength(mainInfo)
        val separateWide = backCameras
            .asSequence()
            .filter { cameraId(it) != mainId }
            .mapNotNull { info ->
                val qualities = supportedQualities(info, DynamicRange.SDR)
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
                    hdrQualities = supportedQualities(info, DynamicRange.HLG_10_BIT),
                    stabilizationSupported = stabilizationSupported(info),
                    previewStabilizationSupported = previewStabilizationSupported(info),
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

    private fun cameraId(info: CameraInfo): String = info.cameraId

    private fun supportedQualities(
        info: CameraInfo,
        dynamicRange: DynamicRange,
    ): List<CaptureQuality> {
        val supported = runCatching {
            Recorder.getVideoCapabilities(info).getSupportedQualities(dynamicRange)
        }.getOrDefault(emptyList())
        return QUALITY_ORDER.filter { (_, cameraXQuality) ->
            cameraXQuality in supported
        }.map { it.first }
    }

    private fun stabilizationSupported(info: CameraInfo): Boolean = runCatching {
        Recorder.getVideoCapabilities(info).isStabilizationSupported
    }.getOrDefault(false)

    private fun previewStabilizationSupported(info: CameraInfo): Boolean = runCatching {
        Preview.getPreviewCapabilities(info).isStabilizationSupported
    }.getOrDefault(false)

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
        info.cameraCharacteristics.get(key)
    }.getOrNull()

    private fun hasEnoughStorage(): Boolean {
        val configuration = mutableState.value.configuration
        val segmentBytes = configuration?.let {
            it.quality.targetBitrate(it.hdrEnabled).toLong() * RECORDING_SEGMENT_MILLIS / 8_000L
        } ?: 0L
        return context.filesDir.usableSpace >= segmentBytes + MIN_FREE_BYTES
    }

    private fun failure(throwable: Throwable, fallback: String): CaptureResult.Failure {
        val message = throwable.message?.takeIf { it.isNotBlank() } ?: fallback
        mutableState.value = mutableState.value.copy(error = message)
        return CaptureResult.Failure(message)
    }

    private fun timestamp(): String = FILE_TIMESTAMP.format(Date())

    private fun Int.toSurfaceRotation(): Int = when (this) {
        in 45 until 135 -> Surface.ROTATION_270
        in 135 until 225 -> Surface.ROTATION_180
        in 225 until 315 -> Surface.ROTATION_90
        else -> Surface.ROTATION_0
    }

    private fun CaptureQuality.targetBitrate(hdr: Boolean): Int {
        val sdrBitrate = when (this) {
            CaptureQuality.UHD -> 48_000_000
            CaptureQuality.FHD -> 20_000_000
            CaptureQuality.HD -> 10_000_000
            CaptureQuality.SD -> 4_000_000
        }
        return if (hdr) (sdrBitrate * 1.2).toInt() else sdrBitrate
    }

    private companion object {
        const val ULTRAWIDE_THRESHOLD = 0.9f
        const val ZOOM_APPLY_TIMEOUT_MILLIS = 5_000L
        const val LOW_LIGHT_BOOST_TIMEOUT_MILLIS = 5_000L
        const val MIN_FREE_BYTES = 250L * 1024L * 1024L
        const val RECORDING_FINALIZE_TIMEOUT_MILLIS = 120_000L
        const val RECORDING_SEGMENT_MILLIS = 60L * 60L * 1_000L
        val FILE_TIMESTAMP = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
        val TARGET_FRAME_RATE = Range(30, 30)
        val VIDEO_RESOLUTION_SELECTOR = ResolutionSelector.Builder()
            .setAspectRatioStrategy(
                AspectRatioStrategy(
                    AspectRatio.RATIO_16_9,
                    AspectRatioStrategy.FALLBACK_RULE_NONE,
                ),
            )
            .build()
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
        val hdrQualities: List<CaptureQuality>,
        val stabilizationSupported: Boolean,
        val previewStabilizationSupported: Boolean,
    )

    private data class BoundUseCases(
        val camera: Camera,
        val videoCapture: VideoCapture<Recorder>,
        val imageCapture: ImageCapture?,
        val preview: Preview?,
        val stabilizationMode: StabilizationMode,
    )

    private enum class StabilizationMode { PREVIEW_AND_VIDEO, VIDEO_ONLY, OFF }

    private enum class SegmentStopReason { NONE, USER, ROLLOVER }

    private data class CameraOptics(
        val sensorWidth: Float,
        val sensorHeight: Float,
        val focalLength: Float,
    )
}
