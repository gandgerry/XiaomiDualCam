package com.xiaomi15t.dualcam.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaomi15t.dualcam.ui.theme.XiaomiCamColors
import kotlin.math.roundToInt

/**
 * Tap-to-focus Leica reticle + exposure compensation slider (EV).
 */
@Composable
fun FocusExposureOverlay(
    focusPointNormalized: Pair<Float, Float>?,
    viewportWidthPx: Float,
    viewportHeightPx: Float,
    exposureIndex: Int,
    exposureRange: IntRange,
    exposureStepEv: Float,
    onExposureChange: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = focusPointNormalized != null && viewportWidthPx > 0f && viewportHeightPx > 0f,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier
    ) {
        val pt = focusPointNormalized ?: return@AnimatedVisibility
        val xPx = (pt.first * viewportWidthPx - 90f).coerceIn(16f, (viewportWidthPx - 240f).coerceAtLeast(16f))
        val yPx = (pt.second * viewportHeightPx - 90f).coerceIn(16f, (viewportHeightPx - 220f).coerceAtLeast(16f))

        Column(
            modifier = Modifier.offset { IntOffset(xPx.roundToInt(), yPx.roundToInt()) },
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(66.dp)
                    .border(1.5.dp, XiaomiCamColors.XiaomiAmber, RoundedCornerShape(6.dp))
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(XiaomiCamColors.GlassPillStrong)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.WbSunny,
                    contentDescription = "Exposure",
                    tint = XiaomiCamColors.XiaomiAmber,
                    modifier = Modifier.size(13.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Slider(
                    value = exposureIndex.toFloat(),
                    onValueChange = { onExposureChange(it.roundToInt()) },
                    valueRange = exposureRange.first.toFloat()..exposureRange.last.toFloat(),
                    colors = SliderDefaults.colors(
                        thumbColor = XiaomiCamColors.XiaomiAmber,
                        activeTrackColor = XiaomiCamColors.XiaomiAmber,
                        inactiveTrackColor = XiaomiCamColors.HairlineBorder
                    ),
                    modifier = Modifier.width(96.dp)
                )
                Text(
                    text = "%+.1f".format(exposureIndex * exposureStepEv),
                    color = XiaomiCamColors.PureWhite,
                    fontSize = 10.sp
                )
            }
        }
    }
}
