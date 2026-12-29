package com.xiaomi15t.dualcam.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import com.xiaomi15t.dualcam.model.ConcurrentCapabilities
import com.xiaomi15t.dualcam.model.LensPreset

/**
 * Inspects device concurrent camera hardware capabilities on startup across both
 * **CameraX** (`availableConcurrentCameraInfos`) and **Camera2** (`CameraManager.concurrentCameraIds`).
 *
 * Specifically tuned to detect **Xiaomi 15T** optics:
 * - Rear Main: 50MP, 23mm eq. (1x)
 * - Rear Ultrawide: 12MP, 15mm eq. (0.6x)
 * - Rear Telephoto: 50MP, 46mm eq. (2x)
 * - Front: 32MP, 21mm eq.
 */
object CameraCapabilityChecker {
    private const val TAG = "CameraCapChecker"

    @OptIn(ExperimentalCamera2Interop::class)
    fun inspect(
        context: Context,
        cameraProvider: ProcessCameraProvider?
    ): ConcurrentCapabilities {
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val deviceSummary = "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})"

        // 1. Check Camera2 concurrent camera ID sets (API 30+ natively)
        var camera2ConcurrentAvailable = false
        var c2RearId: String? = null
        var c2FrontId: String? = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val sets = cameraManager.concurrentCameraIds
                for (pair in sets) {
                    var rearCandidate: String? = null
                    var frontCandidate: String? = null
                    for (id in pair) {
                        val chars = cameraManager.getCameraCharacteristics(id)
                        when (chars.get(CameraCharacteristics.LENS_FACING)) {
                            CameraCharacteristics.LENS_FACING_BACK -> rearCandidate = id
                            CameraCharacteristics.LENS_FACING_FRONT -> frontCandidate = id
                        }
                    }
                    if (rearCandidate != null && frontCandidate != null) {
                        camera2ConcurrentAvailable = true
                        c2RearId = rearCandidate
                        c2FrontId = frontCandidate
                        break
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed querying Camera2 concurrentCameraIds", t)
            }
        }

        // 2. Check CameraX concurrent camera info combinations
        var cameraXConcurrentAvailable = false
        var cxRearInfo: CameraInfo? = null
        var cxFrontInfo: CameraInfo? = null

        if (cameraProvider != null) {
            try {
                val concurrentInfos = cameraProvider.availableConcurrentCameraInfos
                for (combo in concurrentInfos) {
                    val back = combo.firstOrNull { it.lensFacing == CameraSelector.LENS_FACING_BACK }
                    val front = combo.firstOrNull { it.lensFacing == CameraSelector.LENS_FACING_FRONT }
                    if (back != null && front != null) {
                        cameraXConcurrentAvailable = true
                        cxRearInfo = back
                        cxFrontInfo = front
                        break
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed querying CameraX availableConcurrentCameraInfos", t)
            }
        }

        val resolvedRearId = cxRearInfo?.let { runCatching { Camera2CameraInfo.from(it).cameraId }.getOrNull() }
            ?: c2RearId
            ?: findFirstCameraByFacing(cameraManager, CameraCharacteristics.LENS_FACING_BACK)
        val resolvedFrontId = cxFrontInfo?.let { runCatching { Camera2CameraInfo.from(it).cameraId }.getOrNull() }
            ?: c2FrontId
            ?: findFirstCameraByFacing(cameraManager, CameraCharacteristics.LENS_FACING_FRONT)

        // 3. Determine zoom range & Xiaomi 15T focal preset support (0.6x / 1x / 2x)
        var minZoom = 1.0f
        var maxZoom = 8.0f
        if (resolvedRearId != null) {
            runCatching {
                val chars = cameraManager.getCameraCharacteristics(resolvedRearId)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val zoomRange: Range<Float>? = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                    if (zoomRange != null) {
                        minZoom = zoomRange.lower
                        maxZoom = zoomRange.upper
                    }
                } else {
                    maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 8.0f
                }
            }
        }

        val hasUltrawide = minZoom <= 0.72f
        val hasTelephoto = maxZoom >= 2.0f
        val lensPresets = buildList {
            if (hasUltrawide) add(LensPreset.ULTRAWIDE)
            add(LensPreset.WIDE)
            if (hasTelephoto) add(LensPreset.TELE_2X)
        }

        // 4. Pick highest stable concurrent stream size (prefer 1080p 30fps, fallback to 720p 30fps)
        val rearSizes = resolvedRearId?.let { getSurfaceTextureSizes(cameraManager, it) }.orEmpty()
        val frontSizes = resolvedFrontId?.let { getSurfaceTextureSizes(cameraManager, it) }.orEmpty()
        val (recommendedSize, resWarning) = pickBestConcurrentStreamSize(rearSizes, frontSizes)

        val concurrentSupported = cameraXConcurrentAvailable || camera2ConcurrentAvailable
        val warning = buildString {
            if (!concurrentSupported) {
                append("Device did not advertise Front+Back concurrent cameras. Trying Camera2 fallback; single-camera modes remain fully available.")
            } else if (!cameraXConcurrentAvailable && camera2ConcurrentAvailable) {
                append("Using Camera2 SessionConfiguration fallback for concurrent streaming.")
            }
            if (!hasUltrawide && concurrentSupported) {
                if (isNotEmpty()) append(" ")
                append("0.6x ultrawide unavailable in this concurrent camera ID (1x/2x active).")
            }
            if (resWarning != null) {
                if (isNotEmpty()) append(" ")
                append(resWarning)
            }
        }.ifEmpty { null }

        return ConcurrentCapabilities(
            isConcurrentSupported = concurrentSupported,
            cameraXConcurrentAvailable = cameraXConcurrentAvailable,
            camera2ConcurrentAvailable = camera2ConcurrentAvailable,
            rearCameraId = resolvedRearId,
            frontCameraId = resolvedFrontId,
            recommendedStreamSize = recommendedSize,
            recommendedFps = 30,
            maxConcurrentResolutionLabel = "${minOf(recommendedSize.width, recommendedSize.height)}p 30fps",
            supportedLensPresets = lensPresets,
            minZoomRatio = minZoom,
            maxZoomRatio = maxZoom,
            isUltrawideAvailable = hasUltrawide,
            isTelephotoAvailable = hasTelephoto,
            // Concurrent ImageCapture alongside dual Preview can fail on some OEM MediaTek HALs;
            // DualCameraManager probes it at runtime and falls back to GL snapshot if rejected.
            concurrentImageCaptureSupported = cameraXConcurrentAvailable,
            deviceSummary = deviceSummary,
            warningMessage = warning
        )
    }

    private fun pickBestConcurrentStreamSize(
        rearSizes: List<Size>,
        frontSizes: List<Size>
    ): Pair<Size, String?> {
        val candidates = listOf(
            Size(1920, 1080) to "1080p",
            Size(1280, 720) to "720p",
            Size(960, 540) to "540p"
        )
        for ((size, label) in candidates) {
            val rearOk = rearSizes.isEmpty() || rearSizes.any { it.width == size.width && it.height == size.height }
            val frontOk = frontSizes.isEmpty() || frontSizes.any { it.width == size.width && it.height == size.height }
            if (rearOk && frontOk) {
                val warn = if (label != "1080p") {
                    "Dual stream capped to $label 30fps for thermal & HAL stability."
                } else null
                return size to warn
            }
        }
        return Size(1280, 720) to "Falling back to 720p 30fps concurrent stream."
    }

    private fun getSurfaceTextureSizes(cameraManager: CameraManager, cameraId: String): List<Size> {
        return runCatching {
            val map = cameraManager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun findFirstCameraByFacing(cameraManager: CameraManager, facing: Int): String? {
        return runCatching {
            cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == facing
            }
        }.getOrNull()
    }
}
