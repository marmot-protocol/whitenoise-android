package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.ui.conversation.ComposerSendMotion

/**
 * Tags the actual measured surface without adding a row, layout wrapper or click target. Only the surface that is the
 * active flight's destination carries position tracking and the native-alpha layer, so every other bubble keeps an
 * equal, skippable modifier.
 */
@Composable
internal fun Modifier.composerSendDestination(
    presentationId: String,
    motion: ComposerSendMotion?,
    presentation: BubblePresentation,
    mine: Boolean,
): Modifier {
    val measuredSurface = testTag(composerSendDestinationTag(presentationId))
    val isDestination by remember(motion, presentationId) {
        derivedStateOf { motion?.activePresentationId == presentationId }
    }
    if (motion == null || !isDestination) return measuredSurface
    val shape = MaterialTheme.shapes.large
    val border = messageBubbleBorder(false, mine, presentation.suppressBorder, presentation.borderOverrideArgb)
    val density = LocalDensity.current
    return measuredSurface.then(
        ComposerSendDestinationElement(
            presentationId = presentationId,
            motion = motion,
            shape = shape,
            layoutDirection = LocalLayoutDirection.current,
            density = density,
            fill = colorFromArgb(presentation.backgroundArgb),
            borderColor = (border?.brush as? SolidColor)?.value ?: Color.Transparent,
            borderWidthPx = with(density) { border?.width?.toPx() ?: 0f },
        ),
    )
}

/** Identifies the actual landing surface before, during and after its accepted copy flight. */
internal fun composerSendDestinationTag(presentationId: String): String = "composer.send.destination.$presentationId"

/** Value-equal inputs of the destination node; equal inputs never invalidate or recompose the bubble frame. */
internal data class ComposerSendDestinationElement(
    val presentationId: String,
    val motion: ComposerSendMotion,
    val shape: Shape,
    val layoutDirection: LayoutDirection,
    val density: Density,
    val fill: Color,
    val borderColor: Color,
    val borderWidthPx: Float,
) : ModifierNodeElement<ComposerSendDestinationNode>() {
    override fun create() = ComposerSendDestinationNode(this)

    override fun update(node: ComposerSendDestinationNode) {
        node.element = this
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "composerSendDestination"
        properties["presentationId"] = presentationId
    }
}

internal class ComposerSendDestinationNode(
    var element: ComposerSendDestinationElement,
) : Modifier.Node(),
    LayoutModifierNode,
    GlobalPositionAwareModifierNode {
    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            placeable.placeWithLayer(0, 0) {
                alpha = if (element.motion.presentation(element.presentationId).coversNative) 0f else 1f
            }
        }
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        val current = element
        val motion = current.motion
        val presentationId = current.presentationId
        if (motion.activePresentationId != presentationId) return
        val outline =
            current.shape.createOutline(
                Size(coordinates.size.width.toFloat(), coordinates.size.height.toFloat()),
                current.layoutDirection,
                current.density,
            )
        val corners = (outline as? Outline.Rounded)?.roundRect
        if (corners == null) {
            motion.clear()
            return
        }
        motion.destinationFrame(
            presentationId,
            coordinates,
            current.fill,
            current.borderColor,
            corners,
            current.borderWidthPx,
        )
    }
}
