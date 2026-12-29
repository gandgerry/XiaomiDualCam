package com.xiaomi15t.dualcam.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaomi15t.dualcam.camera.LandscapeCropProcessor
import com.xiaomi15t.dualcam.model.PipTransform
import com.xiaomi15t.dualcam.ui.theme.XiaomiCamColors
import kotlin.math.roundToInt

/**
 * Interactive touch overlay aligned **1:1** with the GPU-rendered rounded-corner PiP window
 * in [com.xiaomi15t.dualcam.camera.GlDualCompositor].
 *
 * Users can drag to reposition, drag the corner handle to resize live (even while recording!),
 * and double-tap or tap the swap pill to exchange Front ↔ Rear streams.
 */
@Composable
fun PipOverlayChrome(
    viewportWidthPx: Float,
    viewportHeightPx: Float,
    pipTransform: PipTransform,
    frontLandscapeLock: Boolean,
    isPhoneHeldLandscape: Boolean,
    onTransformChange: (PipTransform) -> Unit,
    onSwapStreams: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (viewportWidthPx <= 0f || viewportHeightPx <= 0f) return

    val currentTransform by rememberUpdatedState(pipTransform)
    val viewportAspect = viewportWidthPx / viewportHeightPx
    val pipContentAspect = if (pipTransform.frontInPip) {
        LandscapeCropProcessor.frontContentAspect(
            frontLandscapeLock = frontLandscapeLock,
            isPhoneHeldLandscape = isPhoneHeldLandscape,
            defaultPortraitAspect = 3f / 4f
        )
    } else {
        if (isPhoneHeldLandscape) 16f / 9f else 3f / 4f
    }

    val safePip = pipTransform.clampedForAspect(viewportAspect, pipContentAspect)
    val heightFrac = safePip.heightFractionFor(viewportAspect, pipContentAspect)

    val boxXPx = safePip.x * viewportWidthPx
    val boxYPx = safePip.y * viewportHeightPx
    val boxWPx = safePip.widthFraction * viewportWidthPx
    val boxHPx = heightFrac * viewportHeightPx

    val density = LocalDensity.current
    val widthDp = with(density) { boxWPx.toDp() }
    val heightDp = with(density) { boxHPx.toDp() }

    Box(modifier = modifier) {
        Box(
            modifier = Modifier
                .offset { IntOffset(boxXPx.roundToInt(), boxYPx.roundToInt()) }
                .size(width = widthDp, height = heightDp)
                .pointerInput(viewportWidthPx, viewportHeightPx, pipContentAspect) {
                    detectTapGestures(onDoubleTap = { onSwapStreams() })
                }
                .pointerInput(viewportWidthPx, viewportHeightPx, pipContentAspect) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        val t = currentTransform
                        val next = t.copy(
                            x = t.x + (dragAmount.x / viewportWidthPx),
                            y = t.y + (dragAmount.y / viewportHeightPx)
                        ).clampedForAspect(viewportAspect, pipContentAspect)
                        onTransformChange(next)
                    }
                }
        ) {
            // Subtle label badge indicating 16:9 Landscape Lock when active on front PiP
            if (pipTransform.frontInPip && frontLandscapeLock) {
                Text(
                    text = "16:9",
                    color = Color.Black,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(XiaomiCamColors.XiaomiAmber.copy(alpha = 0.90f))
                        .padding(horizontal = 5.dp, vertical = 1.dp)
                )
            }

            // Quick Front ↔ Rear swap button (top-right inside PiP)
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.55f))
                    .clickable(onClick = onSwapStreams),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.SwapHoriz,
                    contentDescription = "Swap PiP",
                    tint = Color.White,
                    modifier = Modifier.size(14.dp)
                )
            }

            // Drag handle for live resizing (bottom-right corner)
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.60f))
                    .pointerInput(viewportWidthPx, viewportHeightPx, pipContentAspect) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            val t = currentTransform
                            val deltaWidth = dragAmount.x / viewportWidthPx
                            val next = t.copy(
                                widthFraction = (t.widthFraction + deltaWidth).coerceIn(0.22f, 0.58f)
                            ).clampedForAspect(viewportAspect, pipContentAspect)
                            onTransformChange(next)
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.OpenInFull,
                    contentDescription = "Resize PiP",
                    tint = XiaomiCamColors.PureWhite,
                    modifier = Modifier.size(12.dp)
                )
            }
        }
    }
}
