package com.xiaomi15t.dualcam.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CropLandscape
import androidx.compose.material.icons.rounded.FlashAuto
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.Splitscreen
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.xiaomi15t.dualcam.model.DualLayoutMode
import com.xiaomi15t.dualcam.model.FlashSetting
import com.xiaomi15t.dualcam.ui.theme.XiaomiCamColors

@Composable
fun TopControlBar(
    uiState: CameraUiState,
    onCycleFlash: () -> Unit,
    onCycleAspectRatio: () -> Unit,
    onToggleLayout: () -> Unit,
    onToggleFrontLandscapeLock: () -> Unit,
    onCyclePhotoFormat: () -> Unit,
    onToggleAudio: () -> Unit,
    modifier: Modifier = Modifier
) {
    val showFrontLock = uiState.mode == CameraMode.DUAL || uiState.singleLensFront
    val showPhotoFormat = uiState.mode == CameraMode.PHOTO ||
        (uiState.mode == CameraMode.DUAL && uiState.dualCaptureType == DualCaptureType.PHOTO)
    val showMic = uiState.mode == CameraMode.VIDEO ||
        (uiState.mode == CameraMode.DUAL && uiState.dualCaptureType == DualCaptureType.VIDEO)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Flash Toggle
        val flashIcon = when (uiState.flashSetting) {
            FlashSetting.OFF -> Icons.Rounded.FlashOff
            FlashSetting.ON -> Icons.Rounded.FlashOn
            FlashSetting.AUTO -> Icons.Rounded.FlashAuto
        }
        val flashActive = uiState.flashSetting != FlashSetting.OFF
        CircleIconChip(
            onClick = onCycleFlash,
            active = flashActive
        ) {
            Icon(
                imageVector = flashIcon,
                contentDescription = "Flash ${uiState.flashSetting.label}",
                tint = if (flashActive) XiaomiCamColors.XiaomiAmber else XiaomiCamColors.PureWhite,
                modifier = Modifier.size(19.dp)
            )
        }

        // Aspect Ratio Preset
        TextPillChip(
            label = uiState.aspectRatio.label,
            active = false,
            onClick = onCycleAspectRatio
        )

        // Dual Layout Switcher (PiP / Split)
        if (uiState.mode == CameraMode.DUAL) {
            IconTextPillChip(
                icon = if (uiState.layoutMode == DualLayoutMode.PIP) {
                    Icons.Rounded.PictureInPictureAlt
                } else {
                    Icons.Rounded.Splitscreen
                },
                label = uiState.layoutMode.label,
                active = true,
                activeTint = XiaomiCamColors.PureWhite,
                activeBg = XiaomiCamColors.GlassPillStrong,
                onClick = onToggleLayout
            )
        }

        // Forced Landscape Front Camera (16:9) Lock Toggle
        if (showFrontLock) {
            IconTextPillChip(
                icon = Icons.Rounded.CropLandscape,
                label = "16:9 Lock",
                active = uiState.frontLandscapeLock,
                activeTint = Color.Black,
                activeBg = XiaomiCamColors.XiaomiAmber,
                onClick = onToggleFrontLandscapeLock
            )
        }

        // Photo Format (JPG / PNG)
        if (showPhotoFormat) {
            TextPillChip(
                label = uiState.photoFormat.label,
                active = false,
                onClick = onCyclePhotoFormat
            )
        }

        // Mic Toggle
        if (showMic) {
            CircleIconChip(
                onClick = onToggleAudio,
                active = !uiState.isAudioEnabled
            ) {
                Icon(
                    imageVector = if (uiState.isAudioEnabled) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                    contentDescription = "Audio",
                    tint = if (uiState.isAudioEnabled) XiaomiCamColors.PureWhite else XiaomiCamColors.LeicaRed,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun CircleIconChip(
    onClick: () -> Unit,
    active: Boolean,
    content: @Composable () -> Unit
) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(XiaomiCamColors.GlassPill)
            .border(
                width = 0.75.dp,
                color = if (active) XiaomiCamColors.XiaomiAmber.copy(alpha = 0.65f) else XiaomiCamColors.HairlineBorder,
                shape = CircleShape
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

@Composable
private fun TextPillChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .height(34.dp)
            .clip(RoundedCornerShape(17.dp))
            .background(if (active) XiaomiCamColors.XiaomiAmber else XiaomiCamColors.GlassPill)
            .border(0.75.dp, XiaomiCamColors.HairlineBorder, RoundedCornerShape(17.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (active) Color.Black else XiaomiCamColors.PureWhite,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.3.sp
        )
    }
}

@Composable
private fun IconTextPillChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    activeTint: Color,
    activeBg: Color,
    onClick: () -> Unit
) {
    val bg = if (active) activeBg else XiaomiCamColors.GlassPill
    val fg = if (active) activeTint else XiaomiCamColors.PureWhite
    Row(
        modifier = Modifier
            .height(34.dp)
            .clip(RoundedCornerShape(17.dp))
            .background(bg)
            .border(
                width = 0.75.dp,
                color = if (active && activeBg == XiaomiCamColors.XiaomiAmber) Color.Transparent else XiaomiCamColors.HairlineBorder,
                shape = RoundedCornerShape(17.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = fg,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = label,
            color = fg,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.2.sp
        )
    }
}
