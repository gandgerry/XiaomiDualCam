package com.xiaomi15t.dualcam

import androidx.exifinterface.media.ExifInterface
import com.xiaomi15t.dualcam.camera.LandscapeCropProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LandscapeCropProcessorTest {

    @Test
    fun portraitFrontFrame_cropsToTrueLandscape16x9_withFaceBias() {
        val portraitAspect = 9f / 16f
        val crop = LandscapeCropProcessor.computeAspectCrop(
            sourceAspect = portraitAspect,
            targetAspect = LandscapeCropProcessor.LANDSCAPE_16_9_ASPECT,
            verticalBias = LandscapeCropProcessor.DEFAULT_FACE_VERTICAL_BIAS
        )

        // Full width preserved, height trimmed cleanly
        assertEquals(0f, crop.left, 0.0001f)
        assertEquals(1f, crop.right, 0.0001f)

        val resultingAspect = (crop.width * 1080f) / (crop.height * 1920f)
        assertEquals(16f / 9f, resultingAspect, 0.01f)

        // Upper-body bias keeps top margin slightly smaller than bottom margin
        val bottomMargin = 1f - crop.bottom
        assertTrue("Expected top margin < bottom margin for face framing", crop.top < bottomMargin)
    }

    @Test
    fun wideSource_cropsHorizontallyCentered() {
        val crop = LandscapeCropProcessor.computeAspectCrop(
            sourceAspect = 16f / 9f,
            targetAspect = 4f / 3f
        )
        assertEquals(0f, crop.top, 0.0001f)
        assertEquals(1f, crop.bottom, 0.0001f)
        assertEquals(crop.left, 1f - crop.right, 0.0001f)
    }

    @Test
    fun singleFrontLandscapeLockInPortrait_outputsTrueLandscapeMp4Spec() {
        val spec = LandscapeCropProcessor.resolveVideoOutputSpec(
            isDualMode = false,
            isSingleFrontCamera = true,
            frontLandscapeLock = true,
            isPhoneHeldLandscape = false,
            streamWidth = 1920,
            streamHeight = 1080
        )
        assertEquals(1920, spec.width)
        assertEquals(1080, spec.height)
        assertEquals(0, spec.orientationHintDegrees)
    }

    @Test
    fun dualModePortrait_outputsPortraitMp4Spec() {
        val spec = LandscapeCropProcessor.resolveVideoOutputSpec(
            isDualMode = true,
            isSingleFrontCamera = false,
            frontLandscapeLock = true,
            isPhoneHeldLandscape = false,
            streamWidth = 1920,
            streamHeight = 1080,
            portraitAspect = 9f / 16f
        )
        assertEquals(1080, spec.width)
        assertEquals(1920, spec.height)
        assertEquals(0, spec.orientationHintDegrees)
    }

    @Test
    fun degreesToExifOrientation_mapsStandardAngles() {
        assertEquals(ExifInterface.ORIENTATION_NORMAL, LandscapeCropProcessor.degreesToExifOrientation(0))
        assertEquals(ExifInterface.ORIENTATION_ROTATE_90, LandscapeCropProcessor.degreesToExifOrientation(90))
        assertEquals(ExifInterface.ORIENTATION_ROTATE_180, LandscapeCropProcessor.degreesToExifOrientation(180))
        assertEquals(ExifInterface.ORIENTATION_ROTATE_270, LandscapeCropProcessor.degreesToExifOrientation(270))
        assertEquals(ExifInterface.ORIENTATION_ROTATE_270, LandscapeCropProcessor.degreesToExifOrientation(-90))
    }
}
