package com.xiaomi15t.dualcam.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.xiaomi15t.dualcam.camera.LandscapeCropProcessor
import com.xiaomi15t.dualcam.model.DualLayoutMode
import com.xiaomi15t.dualcam.model.PhotoOutputFormat
import com.xiaomi15t.dualcam.model.PipTransform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Stitches Dual Camera (Rear + Front) frames into one high-resolution JPEG/PNG and writes
 * correct EXIF metadata so saved photos always appear upright in Xiaomi Gallery, Google Photos,
 * and third-party editors.
 *
 * Also handles single-camera **Forced Landscape Front Lock (16:9)** upright JPEG/PNG export.
 */
object PhotoStitcher {
    private const val TAG = "PhotoStitcher"
    private const val JPEG_QUALITY = 95

    /**
     * Pure rectangle math helper (unit-tested in `PhotoStitcherMathTest`).
     */
    data class RectBounds(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    /**
     * Computes exact PiP destination pixel bounds matching [GlDualCompositor] 1:1.
     */
    fun computePipRect(
        canvasWidth: Int,
        canvasHeight: Int,
        pipTransform: PipTransform,
        pipContentAspect: Float
    ): RectBounds {
        val viewportAspect = canvasWidth.toFloat() / canvasHeight.toFloat()
        val safePip = pipTransform.clampedForAspect(viewportAspect, pipContentAspect)
        val heightFrac = safePip.heightFractionFor(viewportAspect, pipContentAspect)
        val left = safePip.x * canvasWidth
        val top = safePip.y * canvasHeight
        return RectBounds(
            left = left,
            top = top,
            right = left + safePip.widthFraction * canvasWidth,
            bottom = top + heightFrac * canvasHeight
        )
    }

    /**
     * Computes 50/50 split-screen destination rects (Top/Bottom for Portrait, Left/Right for Landscape).
     */
    fun computeSplitRects(
        canvasWidth: Int,
        canvasHeight: Int,
        isLandscape: Boolean,
        dividerThicknessPx: Float = 4f
    ): Pair<RectBounds, RectBounds> {
        val halfDiv = dividerThicknessPx * 0.5f
        return if (isLandscape || canvasWidth > canvasHeight) {
            val midX = canvasWidth * 0.5f
            RectBounds(0f, 0f, midX - halfDiv, canvasHeight.toFloat()) to
                RectBounds(midX + halfDiv, 0f, canvasWidth.toFloat(), canvasHeight.toFloat())
        } else {
            val midY = canvasHeight * 0.5f
            RectBounds(0f, 0f, canvasWidth.toFloat(), midY - halfDiv) to
                RectBounds(0f, midY + halfDiv, canvasWidth.toFloat(), canvasHeight.toFloat())
        }
    }

    /**
     * Composites a Rear + Front bitmap pair according to [layoutMode], [pipTransform],
     * and [frontLandscapeLock], then saves it into `DCIM/DualCam/` with EXIF tags.
     */
    suspend fun stitchAndSaveDualPhoto(
        context: Context,
        rearBitmap: Bitmap,
        frontBitmap: Bitmap,
        layoutMode: DualLayoutMode,
        pipTransform: PipTransform,
        frontLandscapeLock: Boolean,
        isPhoneHeldLandscape: Boolean,
        format: PhotoOutputFormat
    ): Uri? = withContext(Dispatchers.IO) {
        val processedFront = if (frontLandscapeLock) {
            LandscapeCropProcessor.cropToLandscape16x9(
                source = frontBitmap,
                verticalBias = LandscapeCropProcessor.DEFAULT_FACE_VERTICAL_BIAS,
                recycleSourceIfNew = false
            )
        } else {
            frontBitmap
        }

        val targetW = rearBitmap.width.coerceAtLeast(1080)
        val targetH = rearBitmap.height.coerceAtLeast(1080)
        val output = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        canvas.drawColor(Color.BLACK)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        when (layoutMode) {
            DualLayoutMode.PIP -> {
                val bg = if (pipTransform.frontInPip) rearBitmap else processedFront
                val fg = if (pipTransform.frontInPip) processedFront else rearBitmap
                drawCenterCrop(canvas, bg, RectF(0f, 0f, targetW.toFloat(), targetH.toFloat()), paint, useFaceBias = !pipTransform.frontInPip && frontLandscapeLock)

                val fgContentAspect = if (pipTransform.frontInPip) {
                    LandscapeCropProcessor.frontContentAspect(frontLandscapeLock, isPhoneHeldLandscape, 3f / 4f)
                } else {
                    if (isPhoneHeldLandscape) 16f / 9f else 3f / 4f
                }

                val pipBounds = computePipRect(targetW, targetH, pipTransform, fgContentAspect)
                val pipRect = RectF(pipBounds.left, pipBounds.top, pipBounds.right, pipBounds.bottom)
                val cornerRadius = min(pipRect.width(), pipRect.height()) * pipTransform.cornerRadiusFraction

                val clipPath = Path().apply {
                    addRoundRect(pipRect, cornerRadius, cornerRadius, Path.Direction.CW)
                }
                canvas.save()
                canvas.clipPath(clipPath)
                drawCenterCrop(canvas, fg, pipRect, paint, useFaceBias = pipTransform.frontInPip && frontLandscapeLock)
                canvas.restore()

                val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    color = Color.argb(220, 255, 255, 255)
                    strokeWidth = (min(targetW, targetH) * 0.003f).coerceIn(2f, 6f)
                }
                canvas.drawRoundRect(pipRect, cornerRadius, cornerRadius, borderPaint)
            }

            DualLayoutMode.SPLIT -> {
                val dividerPx = (min(targetW, targetH) * 0.004f).coerceIn(3f, 8f)
                val (firstBounds, secondBounds) = computeSplitRects(targetW, targetH, isPhoneHeldLandscape, dividerPx)
                val firstIsFront = !pipTransform.frontInPip
                val firstBmp = if (firstIsFront) processedFront else rearBitmap
                val secondBmp = if (firstIsFront) rearBitmap else processedFront

                drawCenterCrop(canvas, firstBmp, RectF(firstBounds.left, firstBounds.top, firstBounds.right, firstBounds.bottom), paint, useFaceBias = firstIsFront && frontLandscapeLock)
                drawCenterCrop(canvas, secondBmp, RectF(secondBounds.left, secondBounds.top, secondBounds.right, secondBounds.bottom), paint, useFaceBias = !firstIsFront && frontLandscapeLock)
            }
        }

        if (processedFront != frontBitmap && !processedFront.isRecycled) {
            processedFront.recycle()
        }

        val uri = saveBitmapWithExif(
            context = context,
            bitmap = output,
            format = format,
            prefix = "DUALCAM_DUAL",
            description = "Xiaomi 15T DualCam ${layoutMode.label}" + if (frontLandscapeLock) " (Front 16:9 Lock)" else ""
        )
        if (!output.isRecycled) output.recycle()
        uri
    }

    /**
     * Saves a single camera photo (applying **Forced Landscape 16:9** crop when front lock is active)
     * with accurate EXIF orientation tags.
     */
    suspend fun saveSinglePhoto(
        context: Context,
        bitmap: Bitmap,
        isFront: Boolean,
        frontLandscapeLock: Boolean,
        format: PhotoOutputFormat
    ): Uri? = withContext(Dispatchers.IO) {
        val finalBitmap = if (isFront && frontLandscapeLock) {
            LandscapeCropProcessor.cropToLandscape16x9(
                source = bitmap,
                verticalBias = LandscapeCropProcessor.DEFAULT_FACE_VERTICAL_BIAS,
                recycleSourceIfNew = false
            )
        } else {
            bitmap
        }

        val desc = if (isFront && frontLandscapeLock) {
            "Xiaomi 15T DualCam Front Landscape 16:9"
        } else {
            "Xiaomi 15T DualCam"
        }

        val uri = saveBitmapWithExif(
            context = context,
            bitmap = finalBitmap,
            format = format,
            prefix = if (isFront) "DUALCAM_SELFIE" else "DUALCAM_IMG",
            description = desc
        )

        if (finalBitmap != bitmap && !finalBitmap.isRecycled) {
            finalBitmap.recycle()
        }
        uri
    }

    /**
     * Saves a bitmap via `MediaStoreSaver` into `DCIM/DualCam/` and writes full EXIF tags.
     * For JPEG, EXIF tags are written directly via a temp file copied into MediaStore so
     * every gallery reads upright `ORIENTATION_NORMAL` (`1`) reliably.
     */
    private fun saveBitmapWithExif(
        context: Context,
        bitmap: Bitmap,
        format: PhotoOutputFormat,
        prefix: String,
        description: String
    ): Uri? {
        val fileName = MediaStoreSaver.createPhotoFileName(prefix = prefix, format = format)
        val pending = MediaStoreSaver.createPendingImage(context, fileName, format.mimeType) ?: return null
        val tempFile = File.createTempFile("dualcam_exif_", ".${format.extension}", context.cacheDir)

        return try {
            FileOutputStream(tempFile).use { fos ->
                val compressFormat = when (format) {
                    PhotoOutputFormat.JPEG -> Bitmap.CompressFormat.JPEG
                    PhotoOutputFormat.PNG -> Bitmap.CompressFormat.PNG
                }
                bitmap.compress(compressFormat, JPEG_QUALITY, fos)
                fos.flush()
            }

            if (format == PhotoOutputFormat.JPEG) {
                runCatching {
                    val exif = ExifInterface(tempFile.absolutePath)
                    // Pixels are already rotated & cropped upright so gallery apps never double-rotate.
                    exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                    exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
                    exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
                    exif.setAttribute(ExifInterface.TAG_SOFTWARE, "DualCam 15T")
                    exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, description)
                    exif.setAttribute(
                        ExifInterface.TAG_DATETIME,
                        SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
                    )
                    exif.saveAttributes()
                }.onFailure { Log.w(TAG, "EXIF write failed (non-fatal)", it) }
            }

            context.contentResolver.openOutputStream(pending.uri)?.use { out ->
                tempFile.inputStream().use { input -> input.copyTo(out) }
            } ?: throw IllegalStateException("Could not open MediaStore output stream")

            MediaStoreSaver.commitPending(context, pending)
            pending.uri
        } catch (t: Throwable) {
            Log.e(TAG, "Failed saving stitched photo", t)
            MediaStoreSaver.deletePending(context, pending)
            null
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    private fun drawCenterCrop(
        canvas: Canvas,
        src: Bitmap,
        dest: RectF,
        paint: Paint,
        useFaceBias: Boolean
    ) {
        val srcAspect = src.width.toFloat() / src.height.toFloat()
        val destAspect = dest.width() / dest.height()
        val crop = LandscapeCropProcessor.computeAspectCrop(
            sourceAspect = srcAspect,
            targetAspect = destAspect,
            verticalBias = if (useFaceBias) LandscapeCropProcessor.DEFAULT_FACE_VERTICAL_BIAS else 0.5f
        )
        val srcRect = android.graphics.Rect(
            (crop.left * src.width).roundToInt().coerceIn(0, src.width - 1),
            (crop.top * src.height).roundToInt().coerceIn(0, src.height - 1),
            (crop.right * src.width).roundToInt().coerceIn(1, src.width),
            (crop.bottom * src.height).roundToInt().coerceIn(1, src.height)
        )
        canvas.drawBitmap(src, srcRect, dest, paint)
    }
}
