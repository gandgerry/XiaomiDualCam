package com.xiaomi15t.dualcam.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.xiaomi15t.dualcam.model.CameraEngineType
import com.xiaomi15t.dualcam.model.CameraMode
import com.xiaomi15t.dualcam.model.ConcurrentCapabilities
import com.xiaomi15t.dualcam.model.FlashSetting
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Coordinates Rear + Front camera streaming across three tiers:
 * 1. **CameraX `ConcurrentCamera`** (non-composition dual-stream mode feeding [GlDualCompositor]).
 * 2. **Camera2 `SessionConfiguration` fallback** ([Camera2DualEngine]) if CameraX rejects the HAL pairing.
 * 3. **CameraX Single-Camera mode** (Rear or Front, with Forced Landscape 16:9 Lock on Front).
 *
 * Properly manages `LifecycleOwner` bindings to prevent thermal throttling and leaks.
 */
class DualCameraManager(
    private val context: Context,
    private val compositor: GlDualCompositor
) {
    interface Callback {
        fun onCapabilitiesDetected(capabilities: ConcurrentCapabilities)
        fun onEngineChanged(engine: CameraEngineType, message: String?, isWarning: Boolean)
        fun onExposureInfoChanged(range: IntRange, stepEv: Float, currentIndex: Int)
        fun onZoomChanged(ratio: Float)
        fun onCameraReady()
        fun onError(message: String)
    }

    private val mainExecutor: Executor = ContextCompat.getMainExecutor(context)
    private var cameraProvider: ProcessCameraProvider? = null
    private val camera2Fallback = Camera2DualEngine(context)

    private var activeRearCamera: Camera? = null
    private var activeFrontCamera: Camera? = null
    private var rearImageCapture: ImageCapture? = null
    private var frontImageCapture: ImageCapture? = null
    private var concurrentImageCaptureActive = false

    private var rearSurface: Surface? = null
    private var frontSurface: Surface? = null
    private var rearTexture: SurfaceTexture? = null
    private var frontTexture: SurfaceTexture? = null

    private var currentEngine = CameraEngineType.CAMERAX_CONCURRENT
    private var capabilities = ConcurrentCapabilities()
    private var currentLifecycleOwner: LifecycleOwner? = null
    private var currentMode = CameraMode.DUAL
    private var currentSingleFront = false
    private var currentZoom = 1.0f
    private var currentFlash = FlashSetting.OFF
    private var currentExposureIndex = 0
    private var callback: Callback? = null

    fun setCallback(callback: Callback?) {
        this.callback = callback
    }

    fun attachCompositorSurfaces(
        rearSurface: Surface,
        frontSurface: Surface,
        rearTexture: SurfaceTexture,
        frontTexture: SurfaceTexture
    ) {
        this.rearSurface = rearSurface
        this.frontSurface = frontSurface
        this.rearTexture = rearTexture
        this.frontTexture = frontTexture

        val owner = currentLifecycleOwner
        if (owner != null) {
            bindSession(owner, currentMode, currentSingleFront)
        }
    }

    fun initialize(lifecycleOwner: LifecycleOwner, mode: CameraMode, singleFront: Boolean) {
        currentLifecycleOwner = lifecycleOwner
        currentMode = mode
        currentSingleFront = singleFront

        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                cameraProvider = future.get()
                capabilities = CameraCapabilityChecker.inspect(context, cameraProvider)
                callback?.onCapabilitiesDetected(capabilities)
                compositor.updateStreamBufferSizes(
                    rearSize = capabilities.recommendedStreamSize,
                    frontSize = capabilities.recommendedStreamSize
                )
                if (rearSurface != null && frontSurface != null) {
                    bindSession(lifecycleOwner, mode, singleFront)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to initialize ProcessCameraProvider", t)
                callback?.onError("Camera initialization failed: ${t.message}")
            }
        }, mainExecutor)
    }

    fun bindSession(
        lifecycleOwner: LifecycleOwner,
        mode: CameraMode,
        singleFront: Boolean
    ) {
        currentLifecycleOwner = lifecycleOwner
        currentMode = mode
        currentSingleFront = singleFront

        val rSurf = rearSurface ?: return
        val fSurf = frontSurface ?: return
        val rTex = rearTexture ?: return
        val fTex = frontTexture ?: return

        stopAllBindings()

        if (mode == CameraMode.DUAL) {
            bindDualMode(lifecycleOwner, rSurf, fSurf, rTex, fTex)
        } else {
            bindSingleMode(lifecycleOwner, singleFront, rSurf, fSurf, rTex, fTex)
        }
    }

    private fun bindDualMode(
        lifecycleOwner: LifecycleOwner,
        rSurf: Surface,
        fSurf: Surface,
        rTex: SurfaceTexture,
        fTex: SurfaceTexture
    ) {
        val provider = cameraProvider
        val preferredSize = capabilities.recommendedStreamSize

        if (provider != null && capabilities.cameraXConcurrentAvailable) {
            // Attempt 1: CameraX ConcurrentCamera with Preview + ImageCapture @ recommended size
            val boundWithCapture = tryBindCameraXConcurrent(
                provider = provider,
                lifecycleOwner = lifecycleOwner,
                rSurf = rSurf,
                fSurf = fSurf,
                rTex = rTex,
                fTex = fTex,
                targetSize = preferredSize,
                includeImageCapture = true
            )
            if (boundWithCapture) {
                currentEngine = CameraEngineType.CAMERAX_CONCURRENT
                concurrentImageCaptureActive = true
                callback?.onEngineChanged(
                    currentEngine,
                    capabilities.warningMessage,
                    isWarning = capabilities.warningMessage != null
                )
                callback?.onCameraReady()
                return
            }

            // Attempt 2: CameraX ConcurrentCamera with Preview-only (GL snapshot handles Dual Photo!)
            val boundPreviewOnly = tryBindCameraXConcurrent(
                provider = provider,
                lifecycleOwner = lifecycleOwner,
                rSurf = rSurf,
                fSurf = fSurf,
                rTex = rTex,
                fTex = fTex,
                targetSize = preferredSize,
                includeImageCapture = false
            )
            if (boundPreviewOnly) {
                currentEngine = CameraEngineType.CAMERAX_CONCURRENT
                concurrentImageCaptureActive = false
                callback?.onEngineChanged(
                    currentEngine,
                    "Dual Preview active (${capabilities.maxConcurrentResolutionLabel}). Using GPU instant stitch for dual photos.",
                    isWarning = false
                )
                callback?.onCameraReady()
                return
            }

            // Attempt 3: Automatic resolution downgrade to 720p 30fps for thermal/HAL compatibility
            val fallback720p = Size(1280, 720)
            if (preferredSize != fallback720p) {
                val bound720p = tryBindCameraXConcurrent(
                    provider = provider,
                    lifecycleOwner = lifecycleOwner,
                    rSurf = rSurf,
                    fSurf = fSurf,
                    rTex = rTex,
                    fTex = fTex,
                    targetSize = fallback720p,
                    includeImageCapture = false
                )
                if (bound720p) {
                    currentEngine = CameraEngineType.CAMERAX_CONCURRENT
                    concurrentImageCaptureActive = false
                    callback?.onEngineChanged(
                        currentEngine,
                        "1080p concurrent unavailable on this HAL — fell back to stable 720p 30fps.",
                        isWarning = true
                    )
                    callback?.onCameraReady()
                    return
                }
            }
        }

        // Attempt 4: Graceful Camera2 SessionConfiguration Fallback
        val rearId = capabilities.rearCameraId
        val frontId = capabilities.frontCameraId
        if (rearId != null && frontId != null) {
            currentEngine = CameraEngineType.CAMERA2_FALLBACK
            concurrentImageCaptureActive = false
            compositor.updateStreamBufferSizes(preferredSize, preferredSize)
            camera2Fallback.openDual(
                rearId = rearId,
                frontId = frontId,
                rearOutputSurface = rSurf,
                frontOutputSurface = fSurf,
                streamSize = preferredSize,
                targetFps = 30,
                onReady = {
                    mainExecutor.execute {
                        callback?.onEngineChanged(
                            CameraEngineType.CAMERA2_FALLBACK,
                            "Running Camera2 SessionConfiguration concurrent fallback (${capabilities.maxConcurrentResolutionLabel}).",
                            isWarning = true
                        )
                        callback?.onCameraReady()
                    }
                },
                onError = { msg ->
                    mainExecutor.execute {
                        callback?.onError("Dual camera unavailable: $msg")
                        // Graceful degradation to single rear camera so user is never stuck on black screen
                        bindSingleMode(lifecycleOwner, singleFront = false, rSurf, fSurf, rTex, fTex)
                    }
                }
            )
            return
        }

        callback?.onError("Device does not expose rear & front cameras for dual streaming.")
        bindSingleMode(lifecycleOwner, singleFront = false, rSurf, fSurf, rTex, fTex)
    }

    private fun tryBindCameraXConcurrent(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        rSurf: Surface,
        fSurf: Surface,
        rTex: SurfaceTexture,
        fTex: SurfaceTexture,
        targetSize: Size,
        includeImageCapture: Boolean
    ): Boolean {
        return try {
            provider.unbindAll()

            val resSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        targetSize,
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                    )
                )
                .build()

            val rearPreview = Preview.Builder()
                .setResolutionSelector(resSelector)
                .build()
                .also { preview ->
                    preview.setSurfaceProvider(buildSurfaceProvider(rSurf, rTex, targetSize))
                }

            val frontPreview = Preview.Builder()
                .setResolutionSelector(resSelector)
                .build()
                .also { preview ->
                    preview.setSurfaceProvider(buildSurfaceProvider(fSurf, fTex, targetSize))
                }

            val rearGroupBuilder = UseCaseGroup.Builder().addUseCase(rearPreview)
            val frontGroupBuilder = UseCaseGroup.Builder().addUseCase(frontPreview)

            if (includeImageCapture) {
                val captureResSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                    .build()
                val rCap = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setResolutionSelector(captureResSelector)
                    .build()
                val fCap = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setResolutionSelector(captureResSelector)
                    .build()
                rearImageCapture = rCap
                frontImageCapture = fCap
                rearGroupBuilder.addUseCase(rCap)
                frontGroupBuilder.addUseCase(fCap)
            } else {
                rearImageCapture = null
                frontImageCapture = null
            }

            val rearConfig = ConcurrentCamera.SingleCameraConfig(
                CameraSelector.DEFAULT_BACK_CAMERA,
                rearGroupBuilder.build(),
                lifecycleOwner
            )
            val frontConfig = ConcurrentCamera.SingleCameraConfig(
                CameraSelector.DEFAULT_FRONT_CAMERA,
                frontGroupBuilder.build(),
                lifecycleOwner
            )

            val concurrentCamera = provider.bindToLifecycle(listOf(rearConfig, frontConfig))
            activeRearCamera = concurrentCamera.cameras.firstOrNull {
                it.cameraInfo.lensFacing == CameraSelector.LENS_FACING_BACK
            }
            activeFrontCamera = concurrentCamera.cameras.firstOrNull {
                it.cameraInfo.lensFacing == CameraSelector.LENS_FACING_FRONT
            }

            syncRearControls()
            Log.i(TAG, "Bound CameraX ConcurrentCamera (target=${targetSize.width}x${targetSize.height}, capture=$includeImageCapture)")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "CameraX ConcurrentCamera bind failed (capture=$includeImageCapture, size=$targetSize): ${t.message}")
            runCatching { provider.unbindAll() }
            activeRearCamera = null
            activeFrontCamera = null
            rearImageCapture = null
            frontImageCapture = null
            false
        }
    }

    private fun bindSingleMode(
        lifecycleOwner: LifecycleOwner,
        singleFront: Boolean,
        rSurf: Surface,
        fSurf: Surface,
        rTex: SurfaceTexture,
        fTex: SurfaceTexture
    ) {
        val provider = cameraProvider ?: return
        try {
            provider.unbindAll()

            val selector = if (singleFront) {
                CameraSelector.DEFAULT_FRONT_CAMERA
            } else {
                CameraSelector.DEFAULT_BACK_CAMERA
            }

            val targetSize = Size(1920, 1080)
            val resSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        targetSize,
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                    )
                )
                .build()

            val preview = Preview.Builder()
                .setResolutionSelector(resSelector)
                .build()
                .also {
                    val surf = if (singleFront) fSurf else rSurf
                    val tex = if (singleFront) fTex else rTex
                    it.setSurfaceProvider(buildSurfaceProvider(surf, tex, targetSize))
                }

            val imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                        .build()
                )
                .build()

            val camera = provider.bindToLifecycle(lifecycleOwner, selector, preview, imageCapture)
            if (singleFront) {
                activeFrontCamera = camera
                activeRearCamera = null
                frontImageCapture = imageCapture
                rearImageCapture = null
            } else {
                activeRearCamera = camera
                activeFrontCamera = null
                rearImageCapture = imageCapture
                frontImageCapture = null
            }
            concurrentImageCaptureActive = true
            currentEngine = CameraEngineType.CAMERAX_SINGLE
            syncRearControls()
            callback?.onEngineChanged(currentEngine, null, isWarning = false)
            callback?.onCameraReady()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to bind single camera mode", t)
            callback?.onError("Unable to open ${if (singleFront) "front" else "rear"} camera: ${t.message}")
        }
    }

    private fun buildSurfaceProvider(
        outputSurface: Surface,
        surfaceTexture: SurfaceTexture,
        fallbackSize: Size
    ): Preview.SurfaceProvider {
        return Preview.SurfaceProvider { request ->
            val res = request.resolution
            val w = if (res.width > 0) res.width else fallbackSize.width
            val h = if (res.height > 0) res.height else fallbackSize.height
            surfaceTexture.setDefaultBufferSize(w, h)
            request.provideSurface(outputSurface, mainExecutor) { result ->
                Log.d(TAG, "Preview SurfaceRequest completed: code=${result.resultCode}")
            }
        }
    }

    private fun syncRearControls() {
        val rear = activeRearCamera ?: return
        val expState = rear.cameraInfo.exposureState
        val range = if (expState.isExposureCompensationSupported) {
            expState.exposureCompensationRange.lower..expState.exposureCompensationRange.upper
        } else {
            -4..4
        }
        val step = if (expState.isExposureCompensationSupported) {
            expState.exposureCompensationStep.toFloat()
        } else {
            0.5f
        }
        callback?.onExposureInfoChanged(range, step, currentExposureIndex.coerceIn(range))

        val zoomState = rear.cameraInfo.zoomState.value
        val clampedZoom = if (zoomState != null) {
            currentZoom.coerceIn(zoomState.minZoomRatio, zoomState.maxZoomRatio)
        } else {
            currentZoom
        }
        currentZoom = clampedZoom
        rear.cameraControl.setZoomRatio(clampedZoom)
        rear.cameraControl.enableTorch(currentFlash == FlashSetting.ON)
    }

    fun setZoomRatio(zoomRatio: Float) {
        val targetCam = if (currentMode != CameraMode.DUAL && currentSingleFront) {
            activeFrontCamera
        } else {
            activeRearCamera
        }

        if (currentEngine == CameraEngineType.CAMERA2_FALLBACK) {
            val clamped = zoomRatio.coerceIn(capabilities.minZoomRatio, capabilities.maxZoomRatio)
            currentZoom = clamped
            camera2Fallback.setZoomRatio(clamped)
            callback?.onZoomChanged(clamped)
            return
        }

        val state = targetCam?.cameraInfo?.zoomState?.value
        val clamped = if (state != null) {
            zoomRatio.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        } else {
            zoomRatio.coerceIn(capabilities.minZoomRatio, capabilities.maxZoomRatio)
        }
        currentZoom = clamped
        targetCam?.cameraControl?.setZoomRatio(clamped)
        callback?.onZoomChanged(clamped)
    }

    fun setFlash(flash: FlashSetting) {
        currentFlash = flash
        if (currentEngine == CameraEngineType.CAMERA2_FALLBACK) {
            camera2Fallback.setFlash(flash)
            return
        }
        activeRearCamera?.cameraControl?.enableTorch(flash == FlashSetting.ON)
        rearImageCapture?.flashMode = when (flash) {
            FlashSetting.ON -> ImageCapture.FLASH_MODE_ON
            FlashSetting.AUTO -> ImageCapture.FLASH_MODE_AUTO
            FlashSetting.OFF -> ImageCapture.FLASH_MODE_OFF
        }
    }

    fun setExposureIndex(index: Int) {
        currentExposureIndex = index
        if (currentEngine == CameraEngineType.CAMERA2_FALLBACK) {
            camera2Fallback.setExposureIndex(index)
            return
        }
        val cam = if (currentMode != CameraMode.DUAL && currentSingleFront) activeFrontCamera else activeRearCamera
        val expState = cam?.cameraInfo?.exposureState ?: return
        if (expState.isExposureCompensationSupported) {
            val clamped = index.coerceIn(expState.exposureCompensationRange.lower, expState.exposureCompensationRange.upper)
            cam.cameraControl.setExposureCompensationIndex(clamped)
        }
    }

    fun focusAt(normalizedX: Float, normalizedY: Float) {
        val cam = if (currentMode != CameraMode.DUAL && currentSingleFront) activeFrontCamera else activeRearCamera
        if (cam == null) return
        val factory = SurfaceOrientedMeteringPointFactory(1f, 1f)
        val point = factory.createPoint(normalizedX.coerceIn(0f, 1f), normalizedY.coerceIn(0f, 1f))
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(4, TimeUnit.SECONDS)
            .build()
        cam.cameraControl.startFocusAndMetering(action)
    }

    /**
     * Captures a high-resolution upright bitmap from Rear or Front camera.
     * Uses CameraX `ImageCapture` when available, gracefully falling back to
     * GPU texture snapshot via [GlDualCompositor.captureSingleCameraBitmap].
     */
    suspend fun captureSingleBitmap(
        isFront: Boolean,
        fallbackWidth: Int,
        fallbackHeight: Int,
        mirrorFront: Boolean
    ): Bitmap? = withContext(Dispatchers.IO) {
        val captureUseCase = if (isFront) frontImageCapture else rearImageCapture
        if (concurrentImageCaptureActive && captureUseCase != null) {
            val captured = takeImageCaptureBitmap(captureUseCase, isFront, mirrorFront)
            if (captured != null) return@withContext captured
            Log.w(TAG, "ImageCapture returned null for front=$isFront, using GL snapshot fallback")
        }
        compositor.captureSingleCameraBitmap(isFront, fallbackWidth, fallbackHeight)
    }

    private suspend fun takeImageCaptureBitmap(
        imageCapture: ImageCapture,
        isFront: Boolean,
        mirrorFront: Boolean
    ): Bitmap? {
        val deferred = CompletableDeferred<Bitmap?>()
        imageCapture.takePicture(
            mainExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    try {
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        val rotation = image.imageInfo.rotationDegrees
                        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        val upright = raw?.let {
                            LandscapeCropProcessor.orientAndMirrorBitmap(
                                source = it,
                                rotationDegrees = rotation,
                                mirrorHorizontal = isFront && mirrorFront,
                                recycleSourceIfNew = true
                            )
                        }
                        deferred.complete(upright)
                    } catch (t: Throwable) {
                        Log.w(TAG, "Failed decoding ImageProxy", t)
                        deferred.complete(null)
                    } finally {
                        image.close()
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    Log.w(TAG, "ImageCapture error: ${exception.message}")
                    deferred.complete(null)
                }
            }
        )
        return withTimeoutOrNull(3000L) { deferred.await() }
    }

    fun getCurrentCapabilities(): ConcurrentCapabilities = capabilities

    fun stopAllBindings() {
        camera2Fallback.close()
        runCatching { cameraProvider?.unbindAll() }
        activeRearCamera = null
        activeFrontCamera = null
        rearImageCapture = null
        frontImageCapture = null
        concurrentImageCaptureActive = false
    }

    fun release() {
        stopAllBindings()
        rearSurface = null
        frontSurface = null
        rearTexture = null
        frontTexture = null
        currentLifecycleOwner = null
    }

    companion object {
        private const val TAG = "DualCameraManager"
    }
}
