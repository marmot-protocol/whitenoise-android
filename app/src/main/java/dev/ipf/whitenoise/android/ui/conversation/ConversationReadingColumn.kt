package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * Widest the conversation's reading column grows. A tablet's conversation pane beside the chat list
 * (about 860dp) fits within it unchanged; a desktop window's much wider pane centres the transcript,
 * the composer and the notices in one column, so incoming and outgoing bubbles stay close enough to
 * read as one exchange instead of sitting at opposite window edges.
 */
internal val ConversationReadingWidth = 880.dp

/**
 * Centres this element in a column at most [ConversationReadingWidth] wide. Use it inside a full-width
 * parent that keeps any background, so the background still reaches the pane's edges.
 */
internal fun Modifier.conversationReadingColumn(): Modifier =
    fillMaxWidth()
        .wrapContentWidth()
        .widthIn(max = ConversationReadingWidth)
        .fillMaxWidth()

/**
 * The transcript's content padding plus a side margin that [transcriptReadingColumn] sets from the
 * list's width just before the list measures. The list itself stays full width, so a drag over the
 * margins still scrolls the transcript.
 */
internal class TranscriptReadingPadding(
    private val base: PaddingValues,
) : PaddingValues {
    var margin: Dp = 0.dp
        internal set

    @Suppress("MaxLineLength")
    override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp = base.calculateLeftPadding(layoutDirection) + margin

    override fun calculateTopPadding(): Dp = base.calculateTopPadding()

    @Suppress("MaxLineLength")
    override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp = base.calculateRightPadding(layoutDirection) + margin

    override fun calculateBottomPadding(): Dp = base.calculateBottomPadding()
}

/** The transcript's content padding above the composer, with its reading-column margin. */
@Composable
internal fun rememberTranscriptReadingPadding(composerOverlap: Dp): TranscriptReadingPadding =
    remember(composerOverlap) { TranscriptReadingPadding(conversationTimelineContentPadding(composerOverlap)) }

/**
 * Insets the transcript list by [gutter] on each side and gives [padding] the margin that centres its
 * rows in the reading column. Place it before the list's own measure, in the list's modifier chain.
 */
internal fun Modifier.transcriptReadingColumn(
    gutter: Dp,
    padding: TranscriptReadingPadding,
): Modifier =
    layout { measurable, constraints ->
        val spare = constraints.maxWidth - ConversationReadingWidth.roundToPx()
        // A plain field, not state: it is written in this measure pass before the list reads it.
        padding.margin = if (constraints.hasBoundedWidth) (spare / 2).coerceAtLeast(0).toDp() else 0.dp
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }.padding(horizontal = gutter)
