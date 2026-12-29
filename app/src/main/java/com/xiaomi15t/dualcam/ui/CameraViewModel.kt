package com.xiaomi15t.dualcam.ui

import android.app.Application
import android.content.Intent
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.util.Log
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import com.xiaomi15t.dualcam.camera.DualCameraManager
import com.xiaomi15t.dualcam.camera.GlDualCompositor
import com.xiaomi15t.dualcam.camera.LandscapeCropProcessor
import com.xiaomi15t.dualcam.media.MediaStoreSaver
import com.xiaomi15t.dualcam.media.PhotoStitcher
import com.xiaomi15t.dualcam.media.VideoCompositorRecorder
import com.xiaomi15t.dualcam.model.AspectRatioPreset
import com.xiaomi15t.dualcam.model.CameraEngineType
import com.xiaomi15t.dualcam.model.CameraMode
import com.xiaomi15t.dualcam.model.CameraUiState
import com.xiaomi15t.dualcam.model.ConcurrentCapabilities
import com.xiaomi15t.dualcam.model.DualCaptureType
import com.xiaomi15t.dualcam.model.DualLayoutMode
import com.xiaomi15t.dualcam.model.FlashSetting
import com.xiaomi15t.dualcam.model.LensPreset
import com.xiaomi15t.dualcam.model.PhotoOutputFormat
import com.xiaomi15t.dualcam.model.PipTransform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates UI state, camera streaming lifecycle, OpenGL composition config,
 * stitched Dual Photo capture, and Dual Video MP4 recording.
 */
class CameraViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(CameraUiState())
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    val compositor = GlDualCompositor()
    private val cameraManager = DualCameraManager(application, compositor)
    private val videoRecorder = VideoCompositorRecorder(application, compositor)

    private var lifecycleOwner: LifecycleOwner? = null
    private var timerJob: Job? = null
    private var focusClearJob: Job? = null
    private var toastClearJob: Job? = null
    private var recordingStartWallMs = 0L

    init {
        compositor.setListener(object : GlDualCompositor.Listener {
            override fun onSurfacesReady(
                rearSurface: Surface,
                frontSurface: Surface,
                rearTexture: SurfaceTexture,
                frontTexture: SurfaceTexture
            ) {
                cameraManager.attachCompositorSurfaces(rearSurface, frontSurface, rearTexture, frontTexture)
            }

            override fun onFrameEncoded(presentationTimeNs: Long) {
                // Frame pacing driven smoothly by GL thread
            }

            override fun onCompositorError(error: Throwable) {
                Log.e(TAG, "Compositor error", error)
                _uiState.update {
                    it.copy(
                        statusBannerMessage = "Renderer error: ${error.message}",
                        statusBannerIsWarning = true
                    )
                }
            }
        })

        cameraManager.setCallback(object : DualCameraManager.Callback {
            override fun onCapabilitiesDetected(capabilities: ConcurrentCapabilities) {
                _uiState.update { state ->
                    state.copy(
                        capabilities = capabilities,
                        statusBannerMessage = capabilities.warningMessage,
                        statusBannerIsWarning = !capabilities.isConcurrentSupported || capabilities.warningMessage != null
                    )
                }
            }

            override fun onEngineChanged(engine: CameraEngineType, message: String?, isWarning: Boolean) {
                _uiState.update { state ->
                    state.copy(
                        activeEngine = engine,
                        statusBannerMessage = message ?: state.statusBannerMessage,
                        statusBannerIsWarning = if (message != null) isWarning else state.statusBannerIsWarning
                    )
                }
            }

            override fun onExposureInfoChanged(range: IntRange, stepEv: Float, currentIndex: Int) {
                _uiState.update {
                    it.copy(
                        exposureRange = range,
                        exposureStepEv = stepEv,
                        exposureIndex = currentIndex
                    )
                }
            }

            override fun onZoomChanged(ratio: Float) {
                _uiState.update { state ->
                    val matchedPreset = state.capabilities.supportedLensPresets
                        .minByOrNull { kotlin.math.abs(it.zoomRatio - ratio) }
                        ?: state.activeLensPreset
                    state.copy(zoomRatio = ratio, activeLensPreset = matchedPreset)
                }
            }

            override fun onCameraReady() {
                _uiState.update { it.copy(isCameraReady = true) }
                pushCompositorConfig()
            }

            override fun onError(message: String) {
                _uiState.update {
                    it.copy(
                        statusBannerMessage = message,
                        statusBannerIsWarning = true
                    )
                }
            }
        })

        refreshLatestMedia()
        pushCompositorConfig()
    }

    fun onPermissionsUpdated(granted: Boolean) {
        _uiState.update { it.copy(hasPermissions = granted) }
        if (granted) {
            lifecycleOwner?.let { startCameraIfPermitted(it) }
        }
    }

    fun bindLifecycle(owner: LifecycleOwner) {
        lifecycleOwner = owner
        if (_uiState.value.hasPermissions) {
            startCameraIfPermitted(owner)
        }
    }

    private fun startCameraIfPermitted(owner: LifecycleOwner) {
        val state = _uiState.value
        cameraManager.initialize(owner, state.mode, state.singleLensFront)
    }

    fun onPause() {
        if (_uiState.value.isRecording) {
            stopVideoRecording()
        }
        cameraManager.stopAllBindings()
    }

    fun onResume() {
        val owner = lifecycleOwner ?: return
        if (_uiState.value.hasPermissions) {
            val s = _uiState.value
            cameraManager.bindSession(owner, s.mode, s.singleLensFront)
            pushCompositorConfig()
        }
    }

    fun onDeviceRotationChanged(degrees: Int) {
        val isLandscape = degrees == 90 || degrees == 270
        if (degrees != _uiState.value.deviceRotationDegrees || isLandscape != _uiState.value.isPhoneHeldLandscape) {
            _uiState.update {
                it.copy(
                    deviceRotationDegrees = degrees,
                    isPhoneHeldLandscape = isLandscape
                )
            }
            pushCompositorConfig()
        }
    }

    fun selectMode(mode: CameraMode) {
        if (_uiState.value.isRecording || _uiState.value.mode == mode) return
        _uiState.update { it.copy(mode = mode) }
        pushCompositorConfig()
        lifecycleOwner?.let { owner ->
            cameraManager.bindSession(owner, mode, _uiState.value.singleLensFront)
        }
    }

    fun selectDualCaptureType(type: DualCaptureType) {
        if (_uiState.value.isRecording) return
        _uiState.update { it.copy(dualCaptureType = type) }
    }

    fun toggleLayoutMode() {
        val next = if (_uiState.value.layoutMode == DualLayoutMode.PIP) {
            DualLayoutMode.SPLIT
        } else {
            DualLayoutMode.PIP
        }
        _uiState.update { it.copy(layoutMode = next) }
        pushCompositorConfig()
    }

    fun toggleFrontLandscapeLock() {
        val next = !_uiState.value.frontLandscapeLock
        _uiState.update { it.copy(frontLandscapeLock = next) }
        pushCompositorConfig()
        showToast(if (next) "Front 16:9 Landscape Lock ON" else "Front 16:9 Landscape Lock OFF")
    }

    fun cycleFlash() {
        val values = FlashSetting.entries
        val next = values[(_uiState.value.flashSetting.ordinal + 1) % values.size]
        _uiState.update { it.copy(flashSetting = next) }
        cameraManager.setFlash(next)
    }

    fun cycleAspectRatio() {
        val values = AspectRatioPreset.entries
        val next = values[(_uiState.value.aspectRatio.ordinal + 1) % values.size]
        _uiState.update { it.copy(aspectRatio = next) }
        pushCompositorConfig()
    }

    fun cyclePhotoFormat() {
        val next = if (_uiState.value.photoFormat == PhotoOutputFormat.JPEG) {
            PhotoOutputFormat.PNG
        } else {
            PhotoOutputFormat.JPEG
        }
        _uiState.update { it.copy(photoFormat = next) }
        showToast("Photo format: ${next.label}")
    }

    fun toggleAudio() {
        if (_uiState.value.isRecording) return
        val next = !_uiState.value.isAudioEnabled
        _uiState.update { it.copy(isAudioEnabled = next) }
    }

    fun updatePipTransform(transform: PipTransform) {
        _uiState.update { it.copy(pipTransform = transform) }
        pushCompositorConfig()
    }

    fun flipOrSwapCamera() {
        val state = _uiState.value
        if (state.mode == CameraMode.DUAL) {
            // Live swap Front ↔ Rear inside PiP or Split (works mid-recording!)
            _uiState.update {
                it.copy(pipTransform = it.pipTransform.copy(frontInPip = !it.pipTransform.frontInPip))
            }
            pushCompositorConfig()
        } else {
            val nextFront = !state.singleLensFront
            _uiState.update { it.copy(singleLensFront = nextFront) }
            pushCompositorConfig()
            lifecycleOwner?.let { owner ->
                cameraManager.bindSession(owner, state.mode, nextFront)
            }
        }
    }

    fun selectLensPreset(preset: LensPreset) {
        cameraManager.setZoomRatio(preset.zoomRatio)
        _uiState.update { it.copy(activeLensPreset = preset, zoomRatio = preset.zoomRatio) }
    }

    fun scaleZoom(zoomMultiplier: Float) {
        val next = (_uiState.value.zoomRatio * zoomMultiplier)
            .coerceIn(_uiState.value.capabilities.minZoomRatio, _uiState.value.capabilities.maxZoomRatio)
        cameraManager.setZoomRatio(next)
    }

    fun onTapToFocus(normalizedX: Float, normalizedY: Float) {
        cameraManager.focusAt(normalizedX, normalizedY)
        _uiState.update {
            it.copy(
                focusPointNormalized = normalizedX to normalizedY,
                focusTimestampMs = System.currentTimeMillis()
            )
        }
        focusClearJob?.cancel()
        focusClearJob = viewModelScope.launch {
            delay(4000L)
            _uiState.update { it.copy(focusPointNormalized = null) }
        }
    }

    fun setExposureIndex(index: Int) {
        _uiState.update { it.copy(exposureIndex = index) }
        cameraManager.setExposureIndex(index)
        focusClearJob?.cancel()
        focusClearJob = viewModelScope.launch {
            delay(3500L)
            _uiState.update { it.copy(focusPointNormalized = null) }
        }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(statusBannerMessage = null) }
    }

    fun onShutterPressed() {
        val s = _uiState.value
        val isVideoAction = s.mode == CameraMode.VIDEO ||
            (s.mode == CameraMode.DUAL && s.dualCaptureType == DualCaptureType.VIDEO)

        if (isVideoAction) {
            if (s.isRecording) stopVideoRecording() else startVideoRecording()
        } else {
            capturePhoto()
        }
    }

    private fun capturePhoto() {
        val s = _uiState.value
        if (s.isCapturingPhoto) return
        _uiState.update { it.copy(isCapturingPhoto = true) }

        viewModelScope.launch {
            val savedUri = try {
                val baseW = s.capabilities.recommendedStreamSize.height.coerceAtLeast(1080)
                val baseH = s.capabilities.recommendedStreamSize.width.coerceAtLeast(1920)
                val (fallbackW, fallbackH) = if (s.isPhoneHeldLandscape) baseH to baseW else baseW to baseH

                if (s.mode == CameraMode.DUAL) {
                    val rearBmp = cameraManager.captureSingleBitmap(
                        isFront = false,
                        fallbackWidth = fallbackW,
                        fallbackHeight = fallbackH,
                        mirrorFront = s.mirrorFrontCamera
                    )
                    val frontBmp = cameraManager.captureSingleBitmap(
                        isFront = true,
                        fallbackWidth = fallbackW,
                        fallbackHeight = fallbackH,
                        mirrorFront = s.mirrorFrontCamera
                    )
                    if (rearBmp != null && frontBmp != null) {
                        val uri = PhotoStitcher.stitchAndSaveDualPhoto(
                            context = getApplication(),
                            rearBitmap = rearBmp,
                            frontBitmap = frontBmp,
                            layoutMode = s.layoutMode,
                            pipTransform = s.pipTransform,
                            frontLandscapeLock = s.frontLandscapeLock,
                            isPhoneHeldLandscape = s.isPhoneHeldLandscape,
                            format = s.photoFormat
                        )
                        if (!rearBmp.isRecycled) rearBmp.recycle()
                        if (!frontBmp.isRecycled) frontBmp.recycle()
                        uri
                    } else {
                        // Instant fallback: capture directly from composited GPU output
                        val comp = compositor.captureCurrentCompositedBitmap(fallbackW, fallbackH)
                        val uri = comp?.let {
                            PhotoStitcher.saveSinglePhoto(
                                context = getApplication(),
                                bitmap = it,
                                isFront = false,
                                frontLandscapeLock = false,
                                format = s.photoFormat
                            ).also { if (!comp.isRecycled) comp.recycle() }
                        }
                        uri
                    }
                } else {
                    val bmp = cameraManager.captureSingleBitmap(
                        isFront = s.singleLensFront,
                        fallbackWidth = fallbackW,
                        fallbackHeight = fallbackH,
                        mirrorFront = s.mirrorFrontCamera
                    )
                    bmp?.let {
                        PhotoStitcher.saveSinglePhoto(
                            context = getApplication(),
                            bitmap = it,
                            isFront = s.singleLensFront,
                            frontLandscapeLock = s.frontLandscapeLock,
                            format = s.photoFormat
                        ).also { if (!bmp.isRecycled) bmp.recycle() }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Photo capture failed", t)
                null
            }

            _uiState.update { state ->
                state.copy(
                    isCapturingPhoto = false,
                    lastCapturedUri = savedUri ?: state.lastCapturedUri,
                    lastCapturedIsVideo = if (savedUri != null) false else state.lastCapturedIsVideo
                )
            }
            if (savedUri != null) {
                showToast("Saved ${s.photoFormat.label} to DCIM/DualCam/")
            } else {
                showToast("Failed to save photo")
            }
        }
    }

    private fun startVideoRecording() {
        val s = _uiState.value
        val portraitRatio = s.aspectRatio.portraitRatio.coerceIn(0.45f, 0.75f)
        val spec = LandscapeCropProcessor.resolveVideoOutputSpec(
            isDualMode = s.mode == CameraMode.DUAL,
            isSingleFrontCamera = s.singleLensFront,
            frontLandscapeLock = s.frontLandscapeLock,
            isPhoneHeldLandscape = s.isPhoneHeldLandscape,
            baseStreamSize = s.capabilities.recommendedStreamSize,
            portraitAspect = portraitRatio
        )

        videoRecorder.startRecording(
            spec = spec,
            enableAudio = s.isAudioEnabled,
            onStarted = {
                recordingStartWallMs = System.currentTimeMillis()
                _uiState.update { it.copy(isRecording = true, recordingElapsedMs = 0L) }
                timerJob?.cancel()
                timerJob = viewModelScope.launch {
                    while (true) {
                        delay(250L)
                        val elapsed = System.currentTimeMillis() - recordingStartWallMs
                        _uiState.update { it.copy(recordingElapsedMs = elapsed) }
                    }
                }
            },
            onError = { err ->
                _uiState.update {
                    it.copy(
                        isRecording = false,
                        statusBannerMessage = err,
                        statusBannerIsWarning = true
                    )
                }
            }
        )
    }

    private fun stopVideoRecording() {
        timerJob?.cancel()
        timerJob = null
        _uiState.update { it.copy(isRecording = false, recordingElapsedMs = 0L) }

        viewModelScope.launch {
            val savedUri = withContext(Dispatchers.IO) { videoRecorder.stopRecording() }
            if (savedUri != null) {
                _uiState.update {
                    it.copy(lastCapturedUri = savedUri, lastCapturedIsVideo = true)
                }
                showToast("Saved MP4 to DCIM/DualCam/")
            } else {
                showToast("Recording discarded (too short)")
            }
        }
    }

    fun openLatestMedia() {
        val uri = _uiState.value.lastCapturedUri ?: run {
            showToast("No DualCam media captured yet")
            return
        }
        val app = getApplication<Application>()
        val mime = if (_uiState.value.lastCapturedIsVideo) "video/mp4" else "image/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { app.startActivity(intent) }
            .onFailure { showToast("Open Xiaomi Gallery → Albums → DualCam") }
    }

    private fun refreshLatestMedia() {
        viewModelScope.launch(Dispatchers.IO) {
            val latest = MediaStoreSaver.queryLatestMediaUri(getApplication<Application>().contentResolver)
            if (latest != null) {
                _uiState.update {
                    it.copy(lastCapturedUri = latest.first, lastCapturedIsVideo = latest.second)
                }
            }
        }
    }

    private fun pushCompositorConfig() {
        val s = _uiState.value
        compositor.updateConfig(
            GlDualCompositor.RenderConfig(
                mode = s.mode,
                layoutMode = s.layoutMode,
                singleLensFront = s.singleLensFront,
                frontLandscapeLock = s.frontLandscapeLock,
                mirrorFront = s.mirrorFrontCamera,
                pipTransform = s.pipTransform,
                isPhoneHeldLandscape = s.isPhoneHeldLandscape,
                rearFrameAspectUpright = 9f / 16f,
                frontFrameAspectUpright = 9f / 16f
            )
        )
    }

    private fun showToast(text: String) {
        _uiState.update { it.copy(lastCaptureToast = text) }
        toastClearJob?.cancel()
        toastClearJob = viewModelScope.launch {
            delay(2200L)
            _uiState.update { it.copy(lastCaptureToast = null) }
        }
    }

    override fun onCleared() {
        super.onCleared()
        timerJob?.cancel()
        focusClearJob?.cancel()
        toastClearJob?.cancel()
        videoRecorder.release()
        cameraManager.release()
        compositor.release()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Log.d(TAG, "DualCam resources released cleanly")
        }
    }

    companion object {
        private const val TAG = "CameraViewModel"
    }
}
