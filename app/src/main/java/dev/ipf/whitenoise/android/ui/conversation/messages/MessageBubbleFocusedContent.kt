package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.layer.GraphicsLayer
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.PollProjectionFfi
import dev.ipf.marmotkit.StickerRefFfi
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.core.TimelineReplyDisplay
import dev.ipf.whitenoise.android.ui.ReceivedEmoji

/**
 * What one composition of the bubble rendered, which the action menu's focused copy redraws and its spoken
 * description reads: the body, media, sticker or poll, the reply quote, the footer and the bubble colors.
 */
internal class MessageBubbleFocusedContent(
    val bubblePresentation: BubblePresentation,
    val bubbleContentColor: Color,
    val replyQuoteColors: ReplyQuoteColors,
    val customBubbleColorActive: Boolean,
    val showSenderName: Boolean,
    val mentionedSelf: Boolean,
    val mentionedYouLabel: String,
    val replyPreview: TimelineReplyDisplay?,
    val replyReceivedEmoji: ReceivedEmoji,
    val bodyTextToRender: String?,
    val displayedMarkdownDocument: MarkdownDocumentFfi?,
    val completedTranscript: String?,
    val bodyOrWarningInsideBubble: Boolean,
    val invalidationWarning: String?,
    val outerInvalidationWarning: String?,
    val hasMedia: Boolean,
    val mediaPendingName: String?,
    val stickerRef: StickerRefFfi?,
    val visiblePoll: PollProjectionFfi?,
    val remoteGiphyMedia: RemoteGiphyMedia?,
    val fileFooterInCard: Boolean,
    val showOutgoingStatus: Boolean,
    val footerLabel: String?,
    val timestampColor: Color,
    val pollTimestampColor: Color,
    /** The layer the bubble's media draws into while the menu is open; null while it is closed. */
    val focusedMessageLayer: GraphicsLayer?,
    /** With media, waits for source capture and a layer drawn at the preview's measurement. */
    val previewReady: Boolean,
    val liftSource: FocusedMessageSource? = null,
)
