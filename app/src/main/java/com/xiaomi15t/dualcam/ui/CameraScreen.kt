package com.xiaomi15t.dualcam.ui

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.xiaomi15t.dualcam.camera.GlDualCompositor
import com.xiaomi15t.dualcam.model.AspectRatioPreset
import com.xiaomi15t.dualcam.model.CameraMode
import com.xiaomi15t.dualcam.model.CameraUiState
import com.xiaomi15t.dualcam.model.DualLayoutMode
import com.xiaomi15t.dualcam.ui.components.BottomControlBar
import com.xiaomi15t.dualcam.ui.components.CapabilityBanner
import com.xiaomi15t.dualcam.ui.components.FocusExposureOverlay
import com.xiaomi15t.dualcam.ui.components.PipOverlayChrome
import com.xiaomi15t.dualcam.ui.components.TopControlBar
import com.xiaomi15t.dualcam.ui.theme.XiaomiCamColors

/**
 * Primary stock-like Xiaomi 15T Dual-Camera viewfinder screen.
 */
@Composable
fun CameraScreen(
    uiState: CameraUiState,
    compositor: GlDualCompositor,
    onCycleFlash: () -> Unit,
    onCycleAspectRatio: () -> Unit,
    onToggleLayout: () -> Unit,
    onToggleFrontLandscapeLock: () -> Unit,
    onCyclePhotoFormat: () -> Unit,
    onToggleAudio: () -> Unit,
    onSelectLens: (com.xiaomi15t.dualcam.model.LensPreset) -> Unit,
    onSelectMode: (CameraMode) -> Unit,
    onSelectDualCaptureType: (com.xiaomi15t.dualcam.model.DualCaptureType) -> Unit,
    onShutterClick: () -> Unit,
    onFlipOrSwapClick: () -> Unit,
    onOpenGalleryClick: () -> Unit,
    onPipTransformChange: (com.xiaomi15t.dualcam.model.PipTransform) -> Unit,
    onScaleZoom: (Float) -> Unit,
    onTapToFocus: (Float, Float) -> Unit,
    onExposureChange: (Int) -> Unit,
    onDismissBanner: () -> Unit
) {
    var viewportWidthPx by remember { mutableFloatStateOf(0f) }
    var viewportHeightPx by remember { mutableFloatStateOf(0f) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(XiaomiCamColors.OledBlack)
    ) {
        // Viewfinder region constrained by active aspect ratio (or full screen for FULL / SPLIT)
        val useFullBleed = uiState.aspectRatio == AspectRatioPreset.FULL ||
            (uiState.mode == CameraMode.DUAL && uiState.layoutMode == DualLayoutMode.SPLIT)

        val viewfinderModifier = if (useFullBleed) {
            Modifier.fillMaxSize()
        } else {
            Modifier
                .fillMaxWidth()
                .aspectRatio(uiState.aspectRatio.portraitRatio)
                .align(Alignment.Center)
        }

        Box(
            modifier = viewfinderModifier
                .clip(RoundedCornerShape(if (useFullBleed) 0.dp else 12.dp))
                .onSizeChanged { size ->
                    viewportWidthPx = size.width.toFloat()
                    viewportHeightPx = size.height.toFloat()
                }
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        if (viewportWidthPx > 0f && viewportHeightPx > 0f) {
                            onTapToFocus(
                                offset.x / viewportWidthPx,
                                offset.y / viewportHeightPx
                            )
                        }
                    }
                }
                .pointerInput(Unit) {
                    detectTransformGestures { _, _, zoom, _ ->
                        if (zoom != 1f) {
                            onScaleZoom(zoom)
                        }
                    }
                }
        ) {
            // Single OpenGL-backed SurfaceView rendering BOTH cameras smoothly with zero CPU blit
            AndroidView(
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(holder: SurfaceHolder) {
                                compositor.attachDisplaySurface(holder.surface, width, height)
                            }

                            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                                compositor.updateDisplaySize(w, h)
                            }

                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                compositor.detachDisplaySurface()
                            }
                        })
                    }
                },
                modifier = Modifier.fillMaxSize()
            )

            // Interactive draggable / resizable PiP chrome aligned 1:1 with GL compositor
            if (uiState.mode == CameraMode.DUAL && uiState.layoutMode == DualLayoutMode.PIP) {
                PipOverlayChrome(
                    viewportWidthPx = viewportWidthPx,
                    viewportHeightPx = viewportHeightPx,
                    pipTransform = uiState.pipTransform,
                    frontLandscapeLock = uiState.frontLandscapeLock,
                    isPhoneHeldLandscape = uiState.isPhoneHeldLandscape,
                    onTransformChange = onPipTransformChange,
                    onSwapStreams = onFlipOrSwapClick,
                    modifier = Modifier.fillMaxSize()
                )
            }

            // Subtle Split-Screen swap badge & pane indicators
            if (uiState.mode == CameraMode.DUAL && uiState.layoutMode == DualLayoutMode.SPLIT) {
                SplitScreenOverlayLabels(
                    frontInSecondPane = uiState.pipTransform.frontInPip,
                    frontLandscapeLock = uiState.frontLandscapeLock,
                    isPhoneHeldLandscape = uiState.isPhoneHeldLandscape,
                    onSwapStreams = onFlipOrSwapClick,
                    modifier = Modifier.fillMaxSize()
                )
            }

            // Single Front Camera Forced Landscape 16:9 indicator pill
            if (uiState.mode != CameraMode.DUAL && uiState.singleLensFront && uiState.frontLandscapeLock) {
                Text(
                    text = "FRONT 16:9 LANDSCAPE LOCK",
                    color = Color.Black,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(top = 240.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(XiaomiCamColors.XiaomiAmber.copy(alpha = 0.90f))
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }

            // Tap-to-focus reticle + EV exposure slider
            FocusExposureOverlay(
                focusPointNormalized = uiState.focusPointNormalized,
                viewportWidthPx = viewportWidthPx,
                viewportHeightPx = viewportHeightPx,
                exposureIndex = uiState.exposureIndex,
                exposureRange = uiState.exposureRange,
                exposureStepEv = uiState.exposureStepEv,
                onExposureChange = onExposureChange,
                modifier = Modifier.fillMaxSize()
            )

            // Crisp shutter feedback flash
            AnimatedVisibility(
                visible = uiState.isCapturingPhoto,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.fillMaxSize()
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.White.copy(alpha = 0.35f))
                )
            }
        }

        // Top Bar Controls + Capability / Fallback Banner
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.statusBars)
        ) {
            TopControlBar(
                uiState = uiState,
                onCycleFlash = onCycleFlash,
                onCycleAspectRatio = onCycleAspectRatio,
                onToggleLayout = onToggleLayout,
                onToggleFrontLandscapeLock = onToggleFrontLandscapeLock,
                onCyclePhotoFormat = onCyclePhotoFormat,
                onToggleAudio = onToggleAudio
            )

            Spacer(modifier = Modifier.height(4.dp))

            CapabilityBanner(
                message = uiState.statusBannerMessage,
                isWarning = uiState.statusBannerIsWarning,
                onDismiss = onDismissBanner
            )
        }

        // Transient capture/toggle toast pill
        AnimatedVisibility(
            visible = uiState.lastCaptureToast != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.Center)
                .padding(bottom = 120.dp)
        ) {
            Text(
                text = uiState.lastCaptureToast.orEmpty(),
                color = XiaomiCamColors.PureWhite,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(XiaomiCamColors.GlassPillStrong)
                    .padding(horizontal = 14.dp, vertical = 7.dp)
            )
        }

        // Bottom Controls (Lens pills, Mode switcher, Leica Shutter, Gallery, Swap)
        BottomControlBar(
            uiState = uiState,
            onSelectLens = onSelectLens,
            onSelectMode = onSelectMode,
            onSelectDualCaptureType = onSelectDualCaptureType,
            onShutterClick = onShutterClick,
            onFlipOrSwapClick = onFlipOrSwapClick,
            onOpenGalleryClick = onOpenGalleryClick,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.navigationBars)
        )
    }
}

@Composable
private fun SplitScreenOverlayLabels(
    frontInSecondPane: Boolean,
    frontLandscapeLock: Boolean,
    isPhoneHeldLandscape: Boolean,
    onSwapStreams: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier) {
        val frontLabel = if (frontLandscapeLock) "FRONT 16:9" else "FRONT"
        val firstLabel = if (frontInSecondPane) "REAR" else frontLabel
        val secondLabel = if (frontInSecondPane) frontLabel else "REAR"

        Text(
            text = firstLabel,
            color = XiaomiCamColors.PureWhite,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(top = 74.dp, start = 14.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 7.dp, vertical = 3.dp)
        )

        Text(
            text = secondLabel,
            color = XiaomiCamColors.PureWhite,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .align(if (isPhoneHeldLandscape) Alignment.TopEnd else Alignment.BottomStart)
                .padding(
                    top = if (isPhoneHeldLandscape) 74.dp else 0.dp,
                    end = if (isPhoneHeldLandscape) 14.dp else 0.dp,
                    bottom = if (isPhoneHeldLandscape) 0.dp else 196.dp,
                    start = if (isPhoneHeldLandscape) 0.dp else 14.dp
                )
                .clip(RoundedCornerShape(8.dp))
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 7.dp, vertical = 3.dp)
        )

        // Centered swap pill right on the 50/50 split divider
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .size(34.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.60f))
                .clickable(onClick = onSwapStreams),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (isPhoneHeldLandscape) Icons.Rounded.SwapHoriz else Icons.Rounded.SwapVert,
                contentDescription = "Swap Split Panes",
                tint = XiaomiCamColors.XiaomiAmber,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
