package dev.ipf.whitenoise.android.ui.common

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.LayerOutsets
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val LEGACY_SHADOW_OUTSET = 30.dp

/**
 * The edge fade as it shipped before the strip mask: the whole viewport renders into one offscreen layer and a
 * DstIn gradient covers all of it. Kept only as the device benchmark's reference.
 */
internal fun Modifier.legacyVerticalEdgeFade(
    topFade: () -> Dp,
    bottomFade: () -> Dp,
    bottomInset: () -> Dp = { 0.dp },
    maxBandFraction: Float = 1f,
): Modifier =
    this
        .graphicsLayer {
            outsets = LayerOutsets(left = LEGACY_SHADOW_OUTSET, right = LEGACY_SHADOW_OUTSET)
            compositingStrategy = CompositingStrategy.Offscreen
        }.drawWithCache {
            val stops =
                verticalEdgeFadeStops(
                    heightPx = size.height,
                    topFadePx = topFade().toPx(),
                    bottomFadePx = bottomFade().toPx(),
                    bottomInsetPx = bottomInset().toPx(),
                    maxBandFraction = maxBandFraction,
                )
            val brush = stops?.let { Brush.verticalGradient(colorStops = it.toTypedArray()) }
            onDrawWithContent {
                drawContent()
                brush?.let {
                    val shadowOutset = LEGACY_SHADOW_OUTSET.toPx()
                    drawRect(
                        brush = it,
                        topLeft = Offset(-shadowOutset, 0f),
                        size = Size(size.width + 2 * shadowOutset, size.height),
                        blendMode = BlendMode.DstIn,
                    )
                }
            }
        }
