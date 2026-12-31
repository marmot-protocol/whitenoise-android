package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset

/**
 * The bubble around media, filled with [fill]. Media that ends with a line of its own takes the place of the gap above
 * a caption, which is then [gapTaken].
 */
private class MediaBubble(
    val fill: Color,
) {
    val gapTaken = mutableStateOf(false)
}

private val LocalMediaBubble = compositionLocalOf<MediaBubble?> { null }

/** What fills the bubble around this media. The message menu shows the media without its bubble. */
internal val mediaBubbleFill: Color
    @Composable get() = LocalMediaBubble.current?.fill ?: Color.Transparent

/** Leaves out the bubble's gap above a caption for as long as the caller is shown as the bubble's media. */
@Composable
internal fun TakeCaptionGap() {
    val bubble = LocalMediaBubble.current
    DisposableEffect(bubble) {
        bubble?.gapTaken?.value = true
        onDispose { bubble?.gapTaken?.value = false }
    }
}

/** The gap above a caption unless it is [taken], which is read here so that the first layout is right already. */
private fun Modifier.captionGap(taken: State<Boolean>) =
    layout { measurable, constraints ->
        val gap = if (taken.value) 0 else ConversationMessageMetrics.RichContentSpacing.roundToPx()
        val caption = measurable.measure(constraints.offset(vertical = -gap))
        layout(caption.width, constraints.constrainHeight(caption.height + gap)) { caption.place(0, gap) }
    }

/** Places visual media inside the prototype bubble inset above a padded caption, in a bubble filled with [fill]. */
@Composable
@Suppress("FunctionNaming")
internal fun MediaCaptionContent(
    alignEnd: Boolean,
    contentModifier: Modifier,
    fill: Color,
    media: @Composable ColumnScope.() -> Unit,
    caption: @Composable ColumnScope.() -> Unit,
) {
    val bubble = remember(fill) { MediaBubble(fill) }
    MediaSupplementEnvelope(
        alignEnd = alignEnd,
        modifier = Modifier.padding(ConversationMessageMetrics.RichOuterInset),
        media = { CompositionLocalProvider(LocalMediaBubble provides bubble) { media() } },
    ) {
        Column(modifier = contentModifier.fillMaxWidth()) {
            Column(
                modifier =
                    Modifier.captionGap(bubble.gapTaken).padding(
                        start = ConversationMessageMetrics.RichTextHorizontalAdjustment,
                        end = ConversationMessageMetrics.RichTextHorizontalAdjustment,
                        bottom = ConversationMessageMetrics.RichTextBottomAdjustment,
                    ),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                content = caption,
            )
        }
    }
}
