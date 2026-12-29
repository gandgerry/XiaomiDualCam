package com.xiaomi15t.dualcam.camera

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import kotlin.math.roundToInt

/**
 * Computes exact, distortion-free **Forced Landscape 16:9** framing for the front camera
 * even while the phone is held vertically in Portrait orientation.
 *
 * All calculations are pure and deterministic so preview (OpenGL), still capture (PhotoStitcher),
 * and video recording (MediaCodec/MediaMuxer) share identical geometry.
 */
object LandscapeCropProcessor {

    const val LANDSCAPE_16_9_ASPECT = 16f / 9f
    const val PORTRAIT_9_16_ASPECT = 9f / 16f

    /**
     * Vertical anchor bias when center-cropping a tall portrait selfie frame into wide 16:9.
     * `0.5f` is exact geometric center; `0.42f` keeps head/eyes & shoulders naturally framed
     * when holding the Xiaomi 15T at chest/eye level in Portrait.
     */
    const val DEFAULT_FACE_VERTICAL_BIAS = 0.42f

    /**
     * Normalized crop rectangle within an upright image ([0f..1f] space, top-left origin).
     */
    data class NormalizedCropRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    /**
     * Video output dimensions + MP4 rotation metadata for the active mode.
     */
    data class VideoOutputSpec(
        val width: Int,
        val height: Int,
        val orientationHintDegrees: Int
    )

    /**
     * Calculates the crop rect in upright coordinates ([0..1]) that extracts an exact
     * [targetAspect] (width / height) region from a source frame of aspect [sourceAspect],
     * with zero stretching or distortion.
     *
     * @param sourceAspect upright frame width / height (e.g., 9/16 = 0.5625 or 3/4 = 0.75)
     * @param targetAspect desired output width / height (e.g., 16/9 = 1.7778 for Landscape Lock)
     * @param verticalBias 0f = top-aligned, 0.5f = centered, 1f = bottom-aligned
     */
    fun computeAspectCrop(
        sourceAspect: Float,
        targetAspect: Float,
        verticalBias: Float = DEFAULT_FACE_VERTICAL_BIAS
    ): NormalizedCropRect {
        require(sourceAspect > 0f) { "sourceAspect must be > 0" }
        require(targetAspect > 0f) { "targetAspect must be > 0" }
        val bias = verticalBias.coerceIn(0f, 1f)

        return if (sourceAspect > targetAspect) {
            // Source is wider than target -> crop horizontally (centered)
            val newWidth = targetAspect / sourceAspect
            val left = (1f - newWidth) * 0.5f
            NormalizedCropRect(
                left = left,
                top = 0f,
                right = left + newWidth,
                bottom = 1f
            )
        } else {
            // Source is taller than target (e.g., portrait selfie -> 16:9 landscape) -> crop vertically
            val newHeight = sourceAspect / targetAspect
            val top = (1f - newHeight) * bias
            NormalizedCropRect(
                left = 0f,
                top = top,
                right = 1f,
                bottom = top + newHeight
            )
        }
    }

    /**
     * Crops an upright [source] [Bitmap] into a true 16:9 landscape bitmap without distortion.
     * If [source] is already wider than 16:9, it crops left/right edges evenly.
     * If [source] is portrait/tall, it crops top/bottom around [verticalBias].
     */
    fun cropToLandscape16x9(
        source: Bitmap,
        verticalBias: Float = DEFAULT_FACE_VERTICAL_BIAS,
        recycleSourceIfNew: Boolean = false
    ): Bitmap {
        val w = source.width
        val h = source.height
        if (w <= 0 || h <= 0) return source

        val crop = computeAspectCrop(
            sourceAspect = w.toFloat() / h.toFloat(),
            targetAspect = LANDSCAPE_16_9_ASPECT,
            verticalBias = verticalBias
        )
        val pixelRect = toEvenPixelRect(crop, w, h)
        if (pixelRect.width() == w && pixelRect.height() == h) {
            return source
        }

        val cropped = Bitmap.createBitmap(
            source,
            pixelRect.left,
            pixelRect.top,
            pixelRect.width(),
            pixelRect.height()
        )
        if (recycleSourceIfNew && cropped != source && !source.isRecycled) {
            source.recycle()
        }
        return cropped
    }

    /**
     * Converts a normalized crop rect into an even-aligned pixel [Rect] safe for encoders & JPEG.
     */
    fun toEvenPixelRect(crop: NormalizedCropRect, width: Int, height: Int): Rect {
        val left = (crop.left * width).roundToInt().coerceIn(0, width - 2)
        val top = (crop.top * height).roundToInt().coerceIn(0, height - 2)
        var cropW = (crop.width * width).roundToInt().coerceIn(2, width - left)
        var cropH = (crop.height * height).roundToInt().coerceIn(2, height - top)
        // Make dimensions even for H.264/HEVC chroma subsampling compatibility
        if (cropW % 2 != 0) cropW -= 1
        if (cropH % 2 != 0) cropH -= 1
        return Rect(left, top, left + cropW.coerceAtLeast(2), top + cropH.coerceAtLeast(2))
    }

    /**
     * Transforms a raw camera frame bitmap to upright portrait/landscape orientation
     * and optionally applies horizontal mirror for front selfies.
     */
    fun orientAndMirrorBitmap(
        source: Bitmap,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        recycleSourceIfNew: Boolean = false
    ): Bitmap {
        val normalizedRot = ((rotationDegrees % 360) + 360) % 360
        if (normalizedRot == 0 && !mirrorHorizontal) return source

        val matrix = Matrix().apply {
            if (normalizedRot != 0) {
                postRotate(normalizedRot.toFloat())
            }
            if (mirrorHorizontal) {
                postScale(-1f, 1f)
            }
        }
        val transformed = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        if (recycleSourceIfNew && transformed != source && !source.isRecycled) {
            source.recycle()
        }
        return transformed
    }

    /**
     * Determines the exact MP4 encoding resolution and rotation metadata (`orientationHint`).
     *
     * Key behavior for **Forced Landscape Front Lock (16:9)**:
     * When enabled in single front-camera mode while holding the phone vertically in Portrait,
     * the encoder writes a true **1920x1080** (or 1280x720) landscape buffer with `orientationHint = 0`,
     * so every player/gallery displays an upright horizontal 16:9 video!
     */
    fun resolveVideoOutputSpec(
        isDualMode: Boolean,
        isSingleFrontCamera: Boolean,
        frontLandscapeLock: Boolean,
        isPhoneHeldLandscape: Boolean,
        baseStreamSize: Size,
        portraitAspect: Float = PORTRAIT_9_16_ASPECT
    ): VideoOutputSpec = resolveVideoOutputSpec(
        isDualMode = isDualMode,
        isSingleFrontCamera = isSingleFrontCamera,
        frontLandscapeLock = frontLandscapeLock,
        isPhoneHeldLandscape = isPhoneHeldLandscape,
        streamWidth = baseStreamSize.width,
        streamHeight = baseStreamSize.height,
        portraitAspect = portraitAspect
    )

    fun resolveVideoOutputSpec(
        isDualMode: Boolean,
        isSingleFrontCamera: Boolean,
        frontLandscapeLock: Boolean,
        isPhoneHeldLandscape: Boolean,
        streamWidth: Int,
        streamHeight: Int,
        portraitAspect: Float = PORTRAIT_9_16_ASPECT
    ): VideoOutputSpec {
        // Ensure dimensions are even and aligned with longEdge = max(w, h), shortEdge = min(w, h)
        val longEdge = maxOf(streamWidth, streamHeight).toEven()
        val shortEdge = minOf(streamWidth, streamHeight).toEven()

        if (!isDualMode && isSingleFrontCamera && frontLandscapeLock) {
            // Forced true 16:9 Landscape output even when held vertically in Portrait!
            val landscapeH = ((longEdge * 9f) / 16f).roundToInt().toEven()
            return VideoOutputSpec(
                width = longEdge,
                height = landscapeH,
                orientationHintDegrees = 0
            )
        }

        return if (isPhoneHeldLandscape) {
            // Landscape capture
            VideoOutputSpec(
                width = longEdge,
                height = shortEdge,
                orientationHintDegrees = 0
            )
        } else {
            // Portrait capture matching active viewfinder aspect (e.g., 1080x1920 for 9:16, 1080x1440 for 3:4)
            val width = shortEdge
            val targetHeight = (width / portraitAspect).roundToInt().coerceAtMost(longEdge.coerceAtLeast(1920)).toEven()
            VideoOutputSpec(
                width = width,
                height = targetHeight,
                orientationHintDegrees = 0
            )
        }
    }

    /**
     * Converts pixel rotation degrees to the matching [ExifInterface] orientation constant.
     * Note: Because [PhotoStitcher] already bakes pixel rotation into the saved bitmap so
     * every gallery/editor shows it accurately, saved stitched photos use [ExifInterface.ORIENTATION_NORMAL].
     */
    fun degreesToExifOrientation(rotationDegrees: Int): Int {
        return when (((rotationDegrees % 360) + 360) % 360) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
    }

    /**
     * Builds OpenGL UV sub-rect (`[uMin, vMin, uMax, vMax]`) for rendering a camera frame
     * of aspect [sourceAspect] into a destination viewport of aspect [destAspect] without
     * stretching. If [biasFrontLandscape] is true, uses [DEFAULT_FACE_VERTICAL_BIAS].
     */
    fun computeGlCropUvBounds(
        sourceAspect: Float,
        destAspect: Float,
        useFaceBias: Boolean
    ): FloatArray {
        val crop = computeAspectCrop(
            sourceAspect = sourceAspect,
            targetAspect = destAspect,
            verticalBias = if (useFaceBias) DEFAULT_FACE_VERTICAL_BIAS else 0.5f
        )
        return floatArrayOf(crop.left, crop.top, crop.right, crop.bottom)
    }

    /**
     * Returns the upright content aspect ratio (width / height) of the front camera feed.
     */
    fun frontContentAspect(
        frontLandscapeLock: Boolean,
        isPhoneHeldLandscape: Boolean,
        defaultPortraitAspect: Float = PORTRAIT_9_16_ASPECT
    ): Float {
        return when {
            frontLandscapeLock -> LANDSCAPE_16_9_ASPECT
            isPhoneHeldLandscape -> LANDSCAPE_16_9_ASPECT
            else -> defaultPortraitAspect
        }
    }

    private fun Int.toEven(): Int = if (this % 2 == 0) this else (this - 1).coerceAtLeast(2)
}
