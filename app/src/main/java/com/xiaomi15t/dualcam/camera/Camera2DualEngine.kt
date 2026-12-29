package com.xiaomi15t.dualcam.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import com.xiaomi15t.dualcam.model.FlashSetting
import java.util.concurrent.Executor

/**
 * Graceful **Camera2 API `SessionConfiguration`** fallback engine for simultaneous
 * Rear + Front camera streaming when CameraX `ConcurrentCamera` rejects a vendor
 * stream configuration (useful on certain Xiaomi / MediaTek HyperOS HAL builds).
 *
 * Streams both sensors directly into [GlDualCompositor]'s two OES `SurfaceTexture`s.
 */
class Camera2DualEngine(private val context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var bgExecutor: Executor? = null

    private var rearDevice: CameraDevice? = null
    private var frontDevice: CameraDevice? = null
    private var rearSession: CameraCaptureSession? = null
    private var frontSession: CameraCaptureSession? = null
    private var rearSurface: Surface? = null
    private var frontSurface: Surface? = null
    private var rearRequestBuilder: CaptureRequest.Builder? = null
    private var frontRequestBuilder: CaptureRequest.Builder? = null

    private var currentZoom = 1.0f
    private var currentFlash = FlashSetting.OFF
    private var currentExposureIndex = 0
    private var isOpen = false

    @SuppressLint("MissingPermission")
    fun openDual(
        rearId: String,
        frontId: String,
        rearOutputSurface: Surface,
        frontOutputSurface: Surface,
        streamSize: Size,
        targetFps: Int,
        onReady: () -> Unit,
        onError: (String) -> Unit
    ) {
        close()
        ensureThread()
        rearSurface = rearOutputSurface
        frontSurface = frontOutputSurface
        isOpen = true

        var openedCount = 0
        var failed = false

        fun tryStartBothSessions() {
            if (failed) return
            openedCount += 1
            if (openedCount == 2) {
                val rDev = rearDevice ?: return
                val fDev = frontDevice ?: return
                val rSurf = rearSurface ?: return
                val fSurf = frontSurface ?: return
                createSession(rDev, rSurf, isRear = true, targetFps = targetFps, onError = onError) {
                    createSession(fDev, fSurf, isRear = false, targetFps = targetFps, onError = onError) {
                        onReady()
                    }
                }
            }
        }

        val rearCallback = object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                rearDevice = camera
                tryStartBothSessions()
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                if (rearDevice == camera) rearDevice = null
            }

            override fun onError(camera: CameraDevice, error: Int) {
                failed = true
                camera.close()
                if (rearDevice == camera) rearDevice = null
                onError("Camera2 rear error code $error")
            }
        }

        val frontCallback = object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                frontDevice = camera
                tryStartBothSessions()
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                if (frontDevice == camera) frontDevice = null
            }

            override fun onError(camera: CameraDevice, error: Int) {
                failed = true
                camera.close()
                if (frontDevice == camera) frontDevice = null
                onError("Camera2 front error code $error")
            }
        }

        try {
            Log.i(TAG, "Opening Camera2 concurrent fallback: rear=$rearId front=$frontId @ ${streamSize.width}x${streamSize.height}")
            cameraManager.openCamera(rearId, rearCallback, bgHandler)
            cameraManager.openCamera(frontId, frontCallback, bgHandler)
        } catch (t: Throwable) {
            failed = true
            close()
            onError("Camera2 concurrent open failed: ${t.message}")
        }
    }

    private fun createSession(
        device: CameraDevice,
        surface: Surface,
        isRear: Boolean,
        targetFps: Int,
        onError: (String) -> Unit,
        onConfigured: () -> Unit
    ) {
        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (!isOpen) {
                    session.close()
                    return
                }
                if (isRear) rearSession = session else frontSession = session
                try {
                    val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(targetFps.coerceAtMost(30), targetFps.coerceAtMost(30)))
                        if (isRear) {
                            applyRearControls(this)
                        }
                    }
                    if (isRear) rearRequestBuilder = builder else frontRequestBuilder = builder
                    session.setRepeatingRequest(builder.build(), null, bgHandler)
                    onConfigured()
                } catch (t: Throwable) {
                    onError("Camera2 repeating request failed: ${t.message}")
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                onError("Camera2 SessionConfiguration failed for ${if (isRear) "rear" else "front"} camera")
            }
        }

        try {
            val outputConfig = OutputConfiguration(surface)
            val executor = bgExecutor ?: Executor { bgHandler?.post(it) }
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(outputConfig),
                executor,
                stateCallback
            )
            device.createCaptureSession(sessionConfig)
        } catch (t: Throwable) {
            onError("Camera2 createCaptureSession threw: ${t.message}")
        }
    }

    fun setZoomRatio(zoomRatio: Float) {
        currentZoom = zoomRatio
        val session = rearSession ?: return
        val builder = rearRequestBuilder ?: return
        applyRearControls(builder)
        runCatching { session.setRepeatingRequest(builder.build(), null, bgHandler) }
    }

    fun setFlash(flash: FlashSetting) {
        currentFlash = flash
        val session = rearSession ?: return
        val builder = rearRequestBuilder ?: return
        applyRearControls(builder)
        runCatching { session.setRepeatingRequest(builder.build(), null, bgHandler) }
    }

    fun setExposureIndex(index: Int) {
        currentExposureIndex = index
        val session = rearSession ?: return
        val builder = rearRequestBuilder ?: return
        applyRearControls(builder)
        runCatching { session.setRepeatingRequest(builder.build(), null, bgHandler) }
    }

    fun getRearSensorOrientation(): Int {
        val id = rearDevice?.id ?: return 90
        return runCatching {
            cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        }.getOrDefault(90)
    }

    fun getFrontSensorOrientation(): Int {
        val id = frontDevice?.id ?: return 270
        return runCatching {
            cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
        }.getOrDefault(270)
    }

    private fun applyRearControls(builder: CaptureRequest.Builder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom.coerceAtLeast(0.5f))
        }
        builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, currentExposureIndex)
        val flashMode = when (currentFlash) {
            FlashSetting.ON -> CaptureRequest.FLASH_MODE_TORCH
            FlashSetting.OFF, FlashSetting.AUTO -> CaptureRequest.FLASH_MODE_OFF
        }
        builder.set(CaptureRequest.FLASH_MODE, flashMode)
    }

    fun close() {
        isOpen = false
        runCatching { rearSession?.stopRepeating() }
        runCatching { frontSession?.stopRepeating() }
        runCatching { rearSession?.close() }
        runCatching { frontSession?.close() }
        runCatching { rearDevice?.close() }
        runCatching { frontDevice?.close() }
        rearSession = null
        frontSession = null
        rearDevice = null
        frontDevice = null
        rearRequestBuilder = null
        frontRequestBuilder = null
        bgThread?.quitSafely()
        bgThread = null
        bgHandler = null
        bgExecutor = null
    }

    private fun ensureThread() {
        if (bgThread == null || bgThread?.isAlive == false) {
            bgThread = HandlerThread("DualCam-Camera2Fallback").apply { start() }
            bgHandler = Handler(bgThread!!.looper)
            bgExecutor = Executor { runnable -> bgHandler?.post(runnable) }
        }
    }

    companion object {
        private const val TAG = "Camera2DualEngine"

        fun supportsSurfaceTexture(context: Context, cameraId: String): Boolean {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            return runCatching {
                val map = cm.getCameraCharacteristics(cameraId)
                    .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                map?.getOutputSizes(SurfaceTexture::class.java)?.isNotEmpty() == true
            }.getOrDefault(false)
        }
    }
}
