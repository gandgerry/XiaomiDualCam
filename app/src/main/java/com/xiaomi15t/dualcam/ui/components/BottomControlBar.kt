package com.xiaomi15t.dualcam.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaomi15t.dualcam.model.CameraMode
import com.xiaomi15t.dualcam.model.CameraUiState
import com.xiaomi15t.dualcam.model.DualCaptureType
import com.xiaomi15t.dualcam.model.LensPreset
import com.xiaomi15t.dualcam.ui.theme.XiaomiCamColors
import kotlin.math.abs

@Composable
fun BottomControlBar(
    uiState: CameraUiState,
    onSelectLens: (LensPreset) -> Unit,
    onSelectMode: (CameraMode) -> Unit,
    onSelectDualCaptureType: (DualCaptureType) -> Unit,
    onShutterClick: () -> Unit,
    onFlipOrSwapClick: () -> Unit,
    onOpenGalleryClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isVideoShutter = uiState.mode == CameraMode.VIDEO ||
        (uiState.mode == CameraMode.DUAL && uiState.dualCaptureType == DualCaptureType.VIDEO)

    val showZoomPills = uiState.mode == CameraMode.DUAL || !uiState.singleLensFront

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 18.dp, top = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Quick lens switch pills (0.6x / 1x / 2x - Xiaomi 15T Leica optics)
        if (showZoomPills) {
            ZoomLensBar(
                presets = uiState.capabilities.supportedLensPresets,
                currentZoom = uiState.zoomRatio,
                onSelectLens = onSelectLens
            )
            Spacer(modifier = Modifier.height(10.dp))
        }

        // In Dual Mode, compact Photo / Video toggle chip
        if (uiState.mode == CameraMode.DUAL && !uiState.isRecording) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(XiaomiCamColors.GlassPill)
                    .border(0.75.dp, XiaomiCamColors.HairlineBorder, RoundedCornerShape(16.dp))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                DualCaptureType.entries.forEach { type ->
                    val selected = uiState.dualCaptureType == type
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(13.dp))
                            .background(if (selected) XiaomiCamColors.PureWhite else Color.Transparent)
                            .clickable { onSelectDualCaptureType(type) }
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (type == DualCaptureType.PHOTO) Icons.Rounded.PhotoCamera else Icons.Rounded.Videocam,
                            contentDescription = type.label,
                            tint = if (selected) Color.Black else XiaomiCamColors.MutedWhite,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = type.label,
                            color = if (selected) Color.Black else XiaomiCamColors.MutedWhite,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
        }

        // Mode Switcher Pill (PHOTO / VIDEO / DUAL)
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(if (uiState.isRecording) Color.Transparent else XiaomiCamColors.GlassPill)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!uiState.isRecording) {
                CameraMode.entries.forEach { mode ->
                    val selected = uiState.mode == mode
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .clickable { onSelectMode(mode) }
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = mode.label,
                            color = if (selected) XiaomiCamColors.XiaomiAmber else XiaomiCamColors.MutedWhite,
                            fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            letterSpacing = 1.1.sp
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Box(
                            modifier = Modifier
                                .size(if (selected) 4.dp else 0.dp)
                                .clip(CircleShape)
                                .background(XiaomiCamColors.XiaomiAmber)
                        )
                    }
                }
            } else {
                // Live Recording Elapsed Badge
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(XiaomiCamColors.GlassPillStrong)
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(XiaomiCamColors.LeicaRed)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = formatDuration(uiState.recordingElapsedMs),
                        color = XiaomiCamColors.PureWhite,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.8.sp
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        // Main Shutter Row: Gallery | Shutter | Flip/Swap
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 36.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            // Gallery shortcut button
            Box(
                modifier = Modifier
                    .size(50.dp)
                    .clip(CircleShape)
                    .background(XiaomiCamColors.GlassPillStrong)
                    .border(
                        width = 1.5.dp,
                        color = if (uiState.lastCapturedUri != null) XiaomiCamColors.PureWhite.copy(alpha = 0.85f) else XiaomiCamColors.HairlineBorder,
                        shape = CircleShape
                    )
                    .clickable(onClick = onOpenGalleryClick),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.PhotoLibrary,
                    contentDescription = "Open DCIM/DualCam",
                    tint = if (uiState.lastCapturedUri != null) XiaomiCamColors.XiaomiAmber else XiaomiCamColors.PureWhite,
                    modifier = Modifier.size(22.dp)
                )
            }

            // Leica-style animated shutter button
            ShutterButton(
                isVideoMode = isVideoShutter,
                isRecording = uiState.isRecording,
                isBusy = uiState.isCapturingPhoto,
                onClick = onShutterClick
            )

            // Flip camera (single mode) / Swap Rear↔Front (dual mode)
            Box(
                modifier = Modifier
                    .size(50.dp)
                    .clip(CircleShape)
                    .background(XiaomiCamColors.GlassPillStrong)
                    .border(1.dp, XiaomiCamColors.HairlineBorder, CircleShape)
                    .clickable(onClick = onFlipOrSwapClick),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (uiState.mode == CameraMode.DUAL) Icons.Rounded.SwapVert else Icons.Rounded.Cameraswitch,
                    contentDescription = if (uiState.mode == CameraMode.DUAL) "Swap Front and Rear" else "Flip Camera",
                    tint = XiaomiCamColors.PureWhite,
                    modifier = Modifier.size(23.dp)
                )
            }
        }
    }
}

@Composable
private fun ZoomLensBar(
    presets: List<LensPreset>,
    currentZoom: Float,
    onSelectLens: (LensPreset) -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(22.dp))
            .background(XiaomiCamColors.GlassPill)
            .border(0.75.dp, XiaomiCamColors.HairlineBorder, RoundedCornerShape(22.dp))
            .padding(horizontal = 4.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        presets.forEach { preset ->
            val selected = abs(currentZoom - preset.zoomRatio) < 0.22f
            Box(
                modifier = Modifier
                    .height(30.dp)
                    .clip(CircleShape)
                    .background(if (selected) XiaomiCamColors.GlassPillStrong else Color.Transparent)
                    .clickable { onSelectLens(preset) }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (selected) "${preset.label} ${preset.focalMmLabel}" else preset.label,
                    color = if (selected) XiaomiCamColors.XiaomiAmber else XiaomiCamColors.PureWhite,
                    fontSize = 11.5.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                )
            }
        }
    }
}

@Composable
private fun ShutterButton(
    isVideoMode: Boolean,
    isRecording: Boolean,
    isBusy: Boolean,
    onClick: () -> Unit
) {
    val innerSize by animateDpAsState(
        targetValue = when {
            isRecording -> 28.dp
            isBusy -> 50.dp
            else -> 60.dp
        },
        animationSpec = tween(180),
        label = "shutterSize"
    )
    val innerCorner by animateDpAsState(
        targetValue = if (isRecording) 7.dp else 30.dp,
        animationSpec = tween(180),
        label = "shutterCorner"
    )
    val innerColor by animateColorAsState(
        targetValue = when {
            isVideoMode || isRecording -> XiaomiCamColors.LeicaRed
            isBusy -> XiaomiCamColors.XiaomiAmber
            else -> XiaomiCamColors.PureWhite
        },
        animationSpec = tween(180),
        label = "shutterColor"
    )

    Box(
        modifier = Modifier
            .size(76.dp)
            .clip(CircleShape)
            .border(width = 3.5.dp, color = XiaomiCamColors.PureWhite, shape = CircleShape)
            .clickable(enabled = !isBusy, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(innerSize)
                .clip(RoundedCornerShape(innerCorner))
                .background(innerColor)
        )
    }
}

private fun formatDuration(ms: Long): String {
    val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return "%02d:%02d".format(minutes, seconds)
}
