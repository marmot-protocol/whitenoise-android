package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged

/** Applied to the existing sender avatar and its badge together, across message and agent rows. */
internal val LocalTailAvatarMotion = compositionLocalOf<Modifier> { Modifier }

/** Only the newest row records the measured reaction host, including its zero-height resting state. */
internal val LocalTailReactionMeasurement = compositionLocalOf<Modifier> { Modifier }

/** Measure every newest bubble, including a sender's first. Only a continuing run inherits its predecessor's avatar. */
@Composable
@Suppress("FunctionNaming")
internal fun TimelineBubbleColumn(
    modifier: Modifier,
    itemId: String,
    avatarEntrance: ConversationTailEntrance?,
    continuesRun: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val avatarMotion =
        remember(avatarEntrance, itemId, continuesRun) {
            if (avatarEntrance == null || !continuesRun) {
                Modifier
            } else {
                Modifier.graphicsLayer {
                    translationY = avatarEntrance.senderAvatarTranslationY(itemId)
                }
            }
        }
    val measurement =
        remember(avatarEntrance, itemId, continuesRun) {
            avatarEntrance?.let { TailAvatarMeasurement(it, itemId, continuesRun) }
        }
    CompositionLocalProvider(
        LocalTailAvatarMotion provides avatarMotion,
        LocalTailReactionMeasurement provides (measurement?.reactionHost ?: Modifier),
    ) {
        Column(modifier.then(measurement?.column ?: Modifier), content = content)
    }
}

/**
 * The reaction host reports exactly the height below the bubble edge, including partial expansion.
 * Collect it during child measurement without asking the entire column to place its descendants for
 * an alignment line. That placement can precede a change to the row's leading avatar gutter.
 */
private class TailAvatarMeasurement(
    entrance: ConversationTailEntrance,
    itemId: String,
    continuesRun: Boolean,
) {
    private var insetPx = 0

    val reactionHost = Modifier.onSizeChanged { insetPx = it.height }
    val column =
        Modifier
            .layout { measurable, constraints ->
                val bubble = measurable.measure(constraints)
                entrance.onTailAvatarMeasured(itemId, continuesRun, insetPx)
                layout(bubble.width, bubble.height) { bubble.placeRelative(0, 0) }
            }.drawWithContent {
                if (entrance.waitingForTravelId == itemId) {
                    // The inherited avatar and badge are already translated above this column.
                    clipRect(clipOp = ClipOp.Difference) { this@drawWithContent.drawContent() }
                } else {
                    drawContent()
                }
            }
}
