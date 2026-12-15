package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.layout
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateMeasurement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrain
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes

private val MessageBubbleOppositeGutter = 48.dp
internal val MessageBubbleSenderAvatarSlotWidth = WhiteNoiseSizes.AvatarCompact

/**
 * Widest a message bubble grows, matching agent replies. Phones never reach it; on tablets, foldables
 * and desktop windows it keeps lines short enough to read instead of stretching across the pane.
 */
internal val MessageBubbleMaxWidth = 560.dp

/**
 * Width a bubble column may take in a [containerWidth] row: what is left after the sender photo slot and
 * the larger of the selection and opposite-side gutters, capped at [MessageBubbleMaxWidth].
 */
internal fun messageBubbleColumnMaxWidth(
    containerWidth: Dp,
    selectionGutterWidth: Dp,
    senderAvatarSlotWidth: Dp,
): Dp =
    (containerWidth - maxOf(MessageBubbleOppositeGutter, selectionGutterWidth) - senderAvatarSlotWidth)
        .coerceIn(0.dp, MessageBubbleMaxWidth)

internal fun messageBubbleColumnTestTag(messageIdHex: String): String = "message-bubble-column:$messageIdHex"

internal fun messageBubbleRowTestTag(messageIdHex: String): String = "message-bubble-row:$messageIdHex"

internal fun messageBubbleColumnMinWidth(
    hasGeneralFileCard: Boolean,
    maxWidth: Dp,
): Dp = if (hasGeneralFileCard) maxWidth.coerceAtLeast(0.dp) else Dp.Unspecified

/**
 * Carries the bubble row's incoming maximum width from the row's measure pass to the bubble column below it. The
 * column's width bounds depend only on that width, so the row measures them without subcomposing every bubble in a
 * BoxWithConstraints; on device that subcomposition was a separate composition per row while scrolling.
 */
internal class MessageBubbleRowWidth {
    internal var maxWidthPx = Constraints.Infinity
        private set
    internal var column: MessageBubbleColumnWidthNode? = null

    /** Records [width] from the row's measure and remeasures an attached column whose bounds it changes. */
    internal fun publish(width: Int) {
        if (maxWidthPx == width) return
        maxWidthPx = width
        column?.invalidateMeasurement()
    }
}

/** Publishes the constraints this row's content receives, as BoxWithConstraints would hand them to it. */
internal fun Modifier.publishMessageBubbleRowWidth(target: MessageBubbleRowWidth): Modifier =
    layout { measurable, constraints ->
        target.publish(constraints.maxWidth)
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }

/**
 * Bounds the bubble column like `widthIn(messageBubbleColumnMinWidth, messageBubbleColumnMaxWidth)` with the row width
 * that [row] published, read at measure time.
 */
internal fun Modifier.messageBubbleColumnWidth(
    row: MessageBubbleRowWidth,
    selectionGutterWidth: Dp,
    senderAvatarSlotWidth: Dp,
    hasGeneralFileCard: Boolean,
): Modifier {
    val element = MessageBubbleColumnWidthElement(row, selectionGutterWidth, senderAvatarSlotWidth, hasGeneralFileCard)
    return this then element
}

private data class MessageBubbleColumnWidthElement(
    val row: MessageBubbleRowWidth,
    val selectionGutterWidth: Dp,
    val senderAvatarSlotWidth: Dp,
    val hasGeneralFileCard: Boolean,
) : ModifierNodeElement<MessageBubbleColumnWidthNode>() {
    override fun create(): MessageBubbleColumnWidthNode {
        val gutter = selectionGutterWidth
        return MessageBubbleColumnWidthNode(row, gutter, senderAvatarSlotWidth, hasGeneralFileCard)
    }

    override fun update(node: MessageBubbleColumnWidthNode) {
        node.update(row, selectionGutterWidth, senderAvatarSlotWidth, hasGeneralFileCard)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "messageBubbleColumnWidth"
    }
}

/** Measures the bubble column within the bounds BoxWithConstraints and widthIn used to give it. */
internal class MessageBubbleColumnWidthNode(
    private var row: MessageBubbleRowWidth,
    private var selectionGutterWidth: Dp,
    private var senderAvatarSlotWidth: Dp,
    private var hasGeneralFileCard: Boolean,
) : Modifier.Node(),
    LayoutModifierNode {
    override fun onAttach() {
        row.column = this
    }

    override fun onDetach() {
        if (row.column === this) row.column = null
    }

    /** Takes new inputs and remeasures when any of them moves the column's bounds. */
    fun update(
        row: MessageBubbleRowWidth,
        selectionGutterWidth: Dp,
        senderAvatarSlotWidth: Dp,
        hasGeneralFileCard: Boolean,
    ) {
        if (this.row !== row) {
            if (this.row.column === this) this.row.column = null
            this.row = row
            if (isAttached) row.column = this
        }
        this.selectionGutterWidth = selectionGutterWidth
        this.senderAvatarSlotWidth = senderAvatarSlotWidth
        this.hasGeneralFileCard = hasGeneralFileCard
        invalidateMeasurement()
    }

    /** The same target constraints `widthIn(min, max)` builds from the BoxWithConstraints width. */
    private fun Density.target(): Constraints {
        val rowWidth = row.maxWidthPx
        val containerWidth = if (rowWidth == Constraints.Infinity) Dp.Infinity else rowWidth.toDp()
        val max = messageBubbleColumnMaxWidth(containerWidth, selectionGutterWidth, senderAvatarSlotWidth)
        val min = messageBubbleColumnMinWidth(hasGeneralFileCard, max)
        val maxPx = if (max.isSpecified) max.roundToPx().coerceAtLeast(0) else Constraints.Infinity
        val minPx =
            if (min.isSpecified) {
                min
                    .roundToPx()
                    .coerceAtMost(maxPx)
                    .coerceAtLeast(0)
                    .takeIf { it != Constraints.Infinity } ?: 0
            } else {
                0
            }
        return Constraints(minWidth = minPx, maxWidth = maxPx)
    }

    /** Measures the column within the target bounds, narrowed by any incoming constraints. */
    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints.constrain(target()))
        return layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
    }

    /** A fixed target width wins; otherwise the content's intrinsic width clamped to the target bounds. */
    override fun IntrinsicMeasureScope.minIntrinsicWidth(
        measurable: IntrinsicMeasurable,
        height: Int,
    ): Int {
        val target = target()
        return if (target.hasFixedWidth) {
            target.maxWidth
        } else {
            target.constrainWidth(measurable.minIntrinsicWidth(height))
        }
    }

    /** A fixed target width wins; otherwise the content's intrinsic width clamped to the target bounds. */
    override fun IntrinsicMeasureScope.maxIntrinsicWidth(
        measurable: IntrinsicMeasurable,
        height: Int,
    ): Int {
        val target = target()
        return if (target.hasFixedWidth) {
            target.maxWidth
        } else {
            target.constrainWidth(measurable.maxIntrinsicWidth(height))
        }
    }

    /** A fixed target height wins; otherwise the content's intrinsic height clamped to the target bounds. */
    override fun IntrinsicMeasureScope.minIntrinsicHeight(
        measurable: IntrinsicMeasurable,
        width: Int,
    ): Int {
        val target = target()
        val intrinsic = measurable.minIntrinsicHeight(width)
        return if (target.hasFixedHeight) target.maxHeight else target.constrainHeight(intrinsic)
    }

    /** A fixed target height wins; otherwise the content's intrinsic height clamped to the target bounds. */
    override fun IntrinsicMeasureScope.maxIntrinsicHeight(
        measurable: IntrinsicMeasurable,
        width: Int,
    ): Int {
        val target = target()
        val intrinsic = measurable.maxIntrinsicHeight(width)
        return if (target.hasFixedHeight) target.maxHeight else target.constrainHeight(intrinsic)
    }
}
