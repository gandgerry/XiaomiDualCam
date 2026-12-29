package com.xiaomi15t.dualcam.model

import android.net.Uri
import android.util.Size

/**
 * Top-level mode selector shown in the bottom Xiaomi-style mode pill.
 */
enum class CameraMode(val label: String) {
    PHOTO("PHOTO"),
    VIDEO("VIDEO"),
    DUAL("DUAL")
}

/**
 * Capture sub-mode when operating in [CameraMode.DUAL].
 */
enum class DualCaptureType(val label: String) {
    PHOTO("Photo"),
    VIDEO("Video")
}

/**
 * Selectable layout presets for Dual Camera mode (optimized for reaction videos).
 */
enum class DualLayoutMode(val label: String) {
    PIP("PiP"),
    SPLIT("Split")
}

/**
 * Output aspect ratio presets for the viewfinder and captured media.
 */
enum class AspectRatioPreset(val label: String, val portraitRatio: Float, val landscapeRatio: Float) {
    RATIO_4_3("4:3", 3f / 4f, 4f / 3f),
    RATIO_16_9("16:9", 9f / 16f, 16f / 9f),
    FULL("FULL", 9f / 19.5f, 19.5f / 9f)
}

/**
 * Photo output file format for stitched dual photos and single captures.
 */
enum class PhotoOutputFormat(val label: String, val extension: String, val mimeType: String) {
    JPEG("JPG", "jpg", "image/jpeg"),
    PNG("PNG", "png", "image/png")
}

/**
 * Flash / torch modes for the rear camera.
 */
enum class FlashSetting(val label: String) {
    OFF("Off"),
    ON("On"),
    AUTO("Auto")
}

/**
 * Which camera backend is currently driving the concurrent session.
 */
enum class CameraEngineType(val displayName: String) {
    CAMERAX_CONCURRENT("CameraX Concurrent"),
    CAMERA2_FALLBACK("Camera2 SessionConfig"),
    CAMERAX_SINGLE("CameraX Single")
}

/**
 * Focal length quick-switch presets tailored for Xiaomi 15T Leica optics:
 * 0.6x = 15mm ultrawide (12MP), 1x = 23mm main (50MP), 2x = 46mm telephoto (50MP).
 */
enum class LensPreset(val label: String, val zoomRatio: Float, val focalMmLabel: String) {
    ULTRAWIDE("0.6x", 0.6f, "15mm"),
    WIDE("1x", 1.0f, "23mm"),
    TELE_2X("2x", 2.0f, "46mm")
}

/**
 * Normalized PiP window transform in viewport coordinates [0f..1f] (origin top-left).
 * Shared 1:1 between:
 *  1. Compose draggable/resizable overlay chrome ([com.xiaomi15t.dualcam.ui.components.PipOverlayChrome])
 *  2. OpenGL compositor shader ([com.xiaomi15t.dualcam.camera.GlDualCompositor])
 *  3. High-res bitmap stitcher ([com.xiaomi15t.dualcam.media.PhotoStitcher])
 */
data class PipTransform(
    /** Left edge as fraction of viewport width [0..1]. */
    val x: Float = 0.61f,
    /** Top edge as fraction of viewport height [0..1]. */
    val y: Float = 0.14f,
    /** Width as fraction of viewport width [0.20..0.60]. */
    val widthFraction: Float = 0.34f,
    /** Corner radius as fraction of PiP short edge. */
    val cornerRadiusFraction: Float = 0.10f,
    /** When true, rear fills fullscreen and front sits in PiP; when false, they swap. */
    val frontInPip: Boolean = true
) {
    fun clampedForAspect(
        viewportAspect: Float,
        pipContentAspect: Float,
        marginX: Float = 0.03f,
        marginY: Float = 0.03f
    ): PipTransform {
        val safeW = widthFraction.coerceIn(0.22f, 0.58f)
        // Height fraction derived so content preserves true aspect ratio without stretching
        val heightFraction = ((safeW * viewportAspect) / pipContentAspect).coerceAtMost(0.55f)
        val clampedX = x.coerceIn(marginX, (1f - safeW - marginX).coerceAtLeast(marginX))
        val clampedY = y.coerceIn(marginY, (1f - heightFraction - marginY).coerceAtLeast(marginY))
        return copy(x = clampedX, y = clampedY, widthFraction = safeW)
    }

    /**
     * Computes height fraction in viewport coordinates so the PiP box keeps [pipContentAspect].
     */
    fun heightFractionFor(viewportAspect: Float, pipContentAspect: Float): Float {
        if (pipContentAspect <= 0f || viewportAspect <= 0f) return widthFraction
        return ((widthFraction * viewportAspect) / pipContentAspect).coerceIn(0.08f, 0.60f)
    }
}

/**
 * Result of startup concurrent camera capability inspection.
 */
data class ConcurrentCapabilities(
    val isConcurrentSupported: Boolean = false,
    val cameraXConcurrentAvailable: Boolean = false,
    val camera2ConcurrentAvailable: Boolean = false,
    val rearCameraId: String? = null,
    val frontCameraId: String? = null,
    val recommendedStreamSize: Size = Size(1920, 1080),
    val recommendedFps: Int = 30,
    val maxConcurrentResolutionLabel: String = "1080p 30fps",
    val supportedLensPresets: List<LensPreset> = listOf(LensPreset.WIDE, LensPreset.TELE_2X),
    val minZoomRatio: Float = 1.0f,
    val maxZoomRatio: Float = 10.0f,
    val isUltrawideAvailable: Boolean = false,
    val isTelephotoAvailable: Boolean = false,
    val concurrentImageCaptureSupported: Boolean = false,
    val deviceSummary: String = "Unknown device",
    val warningMessage: String? = null
)

/**
 * Complete UI state rendered by [com.xiaomi15t.dualcam.ui.CameraScreen].
 */
data class CameraUiState(
    val hasPermissions: Boolean = false,
    val mode: CameraMode = CameraMode.DUAL,
    val dualCaptureType: DualCaptureType = DualCaptureType.VIDEO,
    val singleLensFront: Boolean = false,
    val layoutMode: DualLayoutMode = DualLayoutMode.PIP,
    val aspectRatio: AspectRatioPreset = AspectRatioPreset.RATIO_16_9,
    val photoFormat: PhotoOutputFormat = PhotoOutputFormat.JPEG,
    val flashSetting: FlashSetting = FlashSetting.OFF,
    val frontLandscapeLock: Boolean = true,
    val mirrorFrontCamera: Boolean = true,
    val pipTransform: PipTransform = PipTransform(),
    val activeLensPreset: LensPreset = LensPreset.WIDE,
    val zoomRatio: Float = 1.0f,
    val exposureIndex: Int = 0,
    val exposureRange: IntRange = -4..4,
    val exposureStepEv: Float = 0.5f,
    val isRecording: Boolean = false,
    val recordingElapsedMs: Long = 0L,
    val isCapturingPhoto: Boolean = false,
    val isCameraReady: Boolean = false,
    val activeEngine: CameraEngineType = CameraEngineType.CAMERAX_CONCURRENT,
    val capabilities: ConcurrentCapabilities = ConcurrentCapabilities(),
    val deviceRotationDegrees: Int = 0,
    val isPhoneHeldLandscape: Boolean = false,
    val statusBannerMessage: String? = null,
    val statusBannerIsWarning: Boolean = false,
    val lastCapturedUri: Uri? = null,
    val lastCapturedIsVideo: Boolean = false,
    val lastCaptureToast: String? = null,
    val isAudioEnabled: Boolean = true,
    val focusPointNormalized: Pair<Float, Float>? = null,
    val focusTimestampMs: Long = 0L,
    val thermalHintActive: Boolean = false
)
