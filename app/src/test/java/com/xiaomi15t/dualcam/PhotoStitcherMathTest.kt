package com.xiaomi15t.dualcam

import com.xiaomi15t.dualcam.media.PhotoStitcher
import com.xiaomi15t.dualcam.model.PipTransform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoStitcherMathTest {

    @Test
    fun pipRect_preservesLandscape16x9AspectAndClampsInsideCanvas() {
        val pip = PipTransform(x = 0.95f, y = 0.95f, widthFraction = 0.40f)
        val rect = PhotoStitcher.computePipRect(
            canvasWidth = 1080,
            canvasHeight = 1920,
            pipTransform = pip,
            pipContentAspect = 16f / 9f
        )
        assertTrue(rect.right <= 1080f)
        assertTrue(rect.bottom <= 1920f)
        assertEquals(16f / 9f, rect.width / rect.height, 0.02f)
    }

    @Test
    fun splitRects_portraitProducesTopAndBottomHalves() {
        val (top, bottom) = PhotoStitcher.computeSplitRects(
            canvasWidth = 1080,
            canvasHeight = 1920,
            isLandscape = false,
            dividerThicknessPx = 4f
        )
        assertEquals(0f, top.top, 0.01f)
        assertEquals(958f, top.bottom, 0.01f)
        assertEquals(962f, bottom.top, 0.01f)
        assertEquals(1920f, bottom.bottom, 0.01f)
        assertEquals(1080f, top.width, 0.01f)
        assertEquals(1080f, bottom.width, 0.01f)
    }

    @Test
    fun splitRects_landscapeProducesLeftAndRightHalves() {
        val (left, right) = PhotoStitcher.computeSplitRects(
            canvasWidth = 1920,
            canvasHeight = 1080,
            isLandscape = true,
            dividerThicknessPx = 4f
        )
        assertEquals(0f, left.left, 0.01f)
        assertEquals(958f, left.right, 0.01f)
        assertEquals(962f, right.left, 0.01f)
        assertEquals(1920f, right.right, 0.01f)
        assertEquals(1080f, left.height, 0.01f)
        assertEquals(1080f, right.height, 0.01f)
    }
}
