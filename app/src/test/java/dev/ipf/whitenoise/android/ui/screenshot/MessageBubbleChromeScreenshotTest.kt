package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.ReactionTally
import dev.ipf.whitenoise.android.core.ReplyMediaKind
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMessageMetrics
import dev.ipf.whitenoise.android.ui.conversation.messages.MediaCaptionFrame
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageInlineFooter
import dev.ipf.whitenoise.android.ui.conversation.messages.colorFromArgb
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleBorder
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleFillColor
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubblePresentation
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleTimestampColor
import dev.ipf.whitenoise.android.ui.conversation.messages.replyPreviewAccentArgb
import dev.ipf.whitenoise.android.ui.conversation.reactions.ReactionPillRow
import dev.ipf.whitenoise.android.ui.conversation.reactions.reactionSummaryAttachment
import dev.ipf.whitenoise.android.ui.conversation.replies.ReplyPreviewCard
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Pixel baseline for the message-bubble chrome that renders without a live
 * conversation controller: the bubble facsimile used by the font-size
 * preview, the inline time/status footer, and the reply quote card.
 */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class MessageBubbleChromeScreenshotTest : ShotsComposeTest() {
    @Test fun bubbleChromeLight() {
        render(darkTheme = false)
        capture("message_bubble_chrome_light.png")
    }

    @Test fun bubbleChromeDark() {
        render(darkTheme = true)
        capture("message_bubble_chrome_dark.png")
    }

    /** Long captions and narrow portrait media share the prototype's inset frame. */
    @Test fun narrowMediaWithLongCaptionsUsesReadableSharedWidth() =
        captureNarrowMedia(
            darkTheme = false,
            snapshot = "message_bubble_narrow_media_long_caption_light.png",
        )

    /** A dark image keeps the bubble-fill frame visible around the media. */
    @Test fun darkNarrowMediaWithLongCaptionsKeepsVisibleBubbleFrame() =
        captureNarrowMedia(
            darkTheme = true,
            mediaColor = Color.Black,
            snapshot = "message_bubble_narrow_media_long_caption_dark.png",
        )

    private fun captureNarrowMedia(
        darkTheme: Boolean,
        snapshot: String,
        mediaColor: Color? = null,
    ) {
        renderColumn(
            look = ShotsLook(darkTheme = darkTheme),
            useBackgroundSurface = true,
            width = null,
            spacing = 16.dp,
            tag = NARROW_MEDIA_CAPTION_TAG,
        ) {
            NarrowCaptionBubble(mine = false, mediaColor = mediaColor ?: Color(0xFF2A9D8F))
            NarrowCaptionBubble(
                mine = true,
                mediaColor = mediaColor ?: Color(0xFF6A4C93),
                modifier = Modifier.align(Alignment.End),
            )
        }
        capture(snapshot, NARROW_MEDIA_CAPTION_TAG)
    }

    @Test fun pendingRevisionLight() {
        renderColumn(useBackgroundSurface = true) {
            ShotsBubbleFrame(mine = true, modifier = Modifier.align(Alignment.End)) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp)) {
                    Text("Revised before delivery")
                    MessageInlineFooter(
                        timeText = "12:36",
                        color = messageBubbleTimestampColor(mine = true, deleted = false),
                        showStatus = true,
                        status = MessageStatus.Pending,
                        editedLabel = "Edited",
                        onEditedClick = null,
                        modifier = Modifier.align(Alignment.End),
                    )
                }
            }
        }
        capture("message_pending_revision_light.png")
    }

    @Test fun bubbleChromeAmoledDirectionAccents() {
        renderColumn(look = ShotsLook(darkTheme = true, amoled = true), surfaceColor = Color.Black, spacing = 16.dp) {
            DirectionalBubble(text = "Incoming message", time = "12:34", mine = false)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                DirectionalBubble(text = "Outgoing message", time = "12:35", mine = true)
            }
            CustomAmoledReplyBubble(highlighted = false)
            CustomAmoledReplyBubble(highlighted = true)
            CustomAmoledMediaCaptionBubble(highlighted = true)
        }
        capture("message_bubble_chrome_amoled.png")
    }

    @Test fun reactionSummariesAmoledRepresentativeStates() {
        renderColumn(look = ShotsLook(darkTheme = true, amoled = true), surfaceColor = Color.Black, spacing = 10.dp) {
            AmoledReactionBubble(
                "Incoming · one reaction",
                "12:40",
                outgoing = false,
                customArgb = CUSTOM_AMOLED_ARGB,
                tallies = listOf(ReactionTally("👍", 1, mine = false)),
            )
            AmoledReactionBubble(
                "Outgoing · one reaction",
                "12:41",
                outgoing = true,
                customArgb = OUTGOING_CUSTOM_AMOLED_ARGB,
                tallies = listOf(ReactionTally("❤️", 1, mine = false)),
            )
            AmoledReactionBubble(
                "Incoming · you reacted",
                "12:42",
                outgoing = false,
                customArgb = CUSTOM_AMOLED_ARGB,
                tallies = listOf(ReactionTally("😂", 1, mine = true)),
            )
            AmoledReactionBubble(
                "Outgoing · you reacted",
                "12:43",
                outgoing = true,
                customArgb = OUTGOING_CUSTOM_AMOLED_ARGB,
                tallies = listOf(ReactionTally("🎉", 1, mine = true)),
            )
            AmoledReactionBubble(
                "Several people reacted",
                "12:44",
                outgoing = false,
                tallies =
                    listOf(
                        ReactionTally("👍", 8, mine = false),
                        ReactionTally("❤️", 5, mine = false),
                        ReactionTally("😂", 3, mine = false),
                    ),
            )
        }
        capture("message_bubble_reactions_amoled.png")
    }

    @Test fun ordinaryFootersLargeFontRtl() {
        renderColumn(
            look = ShotsLook(darkTheme = true, amoled = true, fontScale = 1.6f, rtl = true),
            surfaceColor = Color.Black,
            width = 320.dp,
            spacing = 12.dp,
        ) {
            DirectionalBubble(text = "رسالة واردة", time = "١٢:٣٤", mine = false)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                DirectionalBubble(text = "رسالة صادرة", time = "١٢:٣٥", mine = true)
            }
        }
        capture("message_bubble_footer_amoled_large_rtl.png")
    }

    /** Captures sent and received unavailable quotes in the same deterministic frame. */
    @Test fun unavailableReplyQuotesSentAndReceived() {
        renderColumn(spacing = 12.dp) {
            ReplyQuoteBubble(mine = false, originalUnavailable = true)
            ReplyQuoteBubble(mine = true, originalUnavailable = true)
        }
        capture("message_reply_unavailable_sent_received.png")
    }

    /** Captures typed reply attachments in a constrained dark layout. */
    @Test fun typedReplyAttachmentsNormalAndNarrow() =
        captureReplyAttachments(
            look = ShotsLook(darkTheme = true),
            width = 280.dp,
            outgoingFile = "board.pcb" to "application/vnd.acme.machine-part",
            snapshot = "message_reply_attachments_narrow_dark.png",
        )

    @Test fun typedReplyAttachmentsLargeFontRtl() =
        captureReplyAttachments(
            look = ShotsLook(fontScale = 1.6f, rtl = true),
            width = 320.dp,
            outgoingFile = "README.md" to "text/markdown",
            snapshot = "message_reply_attachments_large_rtl.png",
        )

    private fun captureReplyAttachments(
        look: ShotsLook,
        width: Dp,
        outgoingFile: Pair<String, String>,
        snapshot: String,
    ) {
        renderColumn(look = look, width = width, padding = 12.dp, spacing = 10.dp) {
            ReplyQuoteBubble(
                mine = false,
                fileName = "release.apk",
                mediaType = "application/vnd.android.package-archive",
            )
            ReplyQuoteBubble(mine = true, fileName = outgoingFile.first, mediaType = outgoingFile.second)
        }
        capture(snapshot)
    }

    private fun render(darkTheme: Boolean) {
        renderColumn(look = ShotsLook(darkTheme = darkTheme), padding = 8.dp) {
            FontSizePreviewBubble(text = "Incoming message bubble", mine = false)
            FontSizePreviewBubble(text = "Outgoing message bubble", mine = true)
            DirectionalBubble(text = "Incoming conversation bubble", time = "12:34", mine = false)
            DirectionalBubble(text = "Outgoing conversation bubble", time = "12:35", mine = true)
            MessageInlineFooter(
                timeText = "12:34",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                showStatus = true,
                status = MessageStatus.Sent,
                editedLabel = "edited",
                onEditedClick = null,
            )
            MessageInlineFooter(
                timeText = "12:35",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                showStatus = true,
                status = MessageStatus.Failed,
                editedLabel = null,
                onEditedClick = null,
            )
            ReplyPreviewCard(
                senderTitle = "Alex",
                isOwn = false,
                body = "Original quoted message",
                mediaKind = ReplyMediaKind.None,
                onClick = null,
                onDismiss = null,
            )
            ReplyPreviewCard(
                senderTitle = "You",
                isOwn = true,
                body = "Photo reply quote",
                mediaKind = ReplyMediaKind.Photo,
                onClick = null,
                onDismiss = {},
            )
        }
    }

    private fun renderColumn(
        look: ShotsLook = ShotsLook(),
        surfaceColor: Color? = null,
        useBackgroundSurface: Boolean = false,
        width: Dp? = 360.dp,
        padding: Dp = 16.dp,
        spacing: Dp? = null,
        tag: String = TAG,
        content: @Composable ColumnScope.() -> Unit,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = look.darkTheme, amoled = look.amoled, fontScale = look.fontScale, rtl = look.rtl) {
                val resolvedColor =
                    when {
                        surfaceColor != null -> surfaceColor
                        useBackgroundSurface -> MaterialTheme.colorScheme.background
                        else -> null
                    }
                val body: @Composable () -> Unit = {
                    val widthModifier = if (width != null) Modifier.width(width) else Modifier.fillMaxWidth()
                    Column(
                        modifier = widthModifier.padding(padding).testTag(tag),
                        verticalArrangement = if (spacing != null) Arrangement.spacedBy(spacing) else Arrangement.Top,
                        content = content,
                    )
                }
                if (resolvedColor != null) Surface(color = resolvedColor, content = body) else Surface(content = body)
            }
        }
    }

    private fun capture(
        fileName: String,
        tag: String = TAG,
    ) = composeRule.onNodeWithTag(tag).captureRoboImage("src/test/snapshots/$fileName")

    private companion object {
        const val TAG = "bubble-chrome"
        const val NARROW_MEDIA_CAPTION_TAG = "narrow-media-caption-gallery"
    }
}

@Composable
private fun NarrowCaptionBubble(
    mine: Boolean,
    modifier: Modifier = Modifier,
    mediaColor: Color = if (mine) Color(0xFF6A4C93) else Color(0xFF2A9D8F),
) {
    MediaCaptionFrame(
        presentation = messageBubblePresentation(deleted = false, mine = mine),
        highlighted = false,
        mine = mine,
        mentionedSelf = false,
        mentionedYouLabel = "Mentioned you",
        alignEnd = mine,
        modifier = modifier.widthIn(max = 290.dp),
        media = {
            Box(
                Modifier
                    .width(ConversationMessageMetrics.RichContentCanvasWidth)
                    .height(138.dp)
                    .background(mediaColor),
            )
        },
    ) {
        Text("A substantial caption now uses the readable conversation width instead of a narrow image column.")
        Text(
            text = if (mine) "19:08" else "19:07",
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.align(Alignment.End),
        )
    }
}

@Composable
private fun ReplyQuoteBubble(
    mine: Boolean,
    originalUnavailable: Boolean = false,
    fileName: String? = null,
    mediaType: String? = null,
) {
    val presentation = messageBubblePresentation(deleted = false, mine = mine, customArgb = null)
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
    ) {
        ShotsBubbleFrame(mine = mine, modifier = Modifier.widthIn(max = 290.dp), presentation = presentation) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ReplyPreviewCard(
                    senderTitle = if (mine) "You" else "Alice",
                    isOwn = mine,
                    body = "Original message",
                    mediaKind = if (fileName == null) ReplyMediaKind.None else ReplyMediaKind.Document,
                    mediaFileName = fileName,
                    mediaType = mediaType,
                    originalUnavailable = originalUnavailable,
                    onClick = {},
                    onDismiss = null,
                )
                Text(if (mine) "Outgoing reply" else "Incoming reply")
                Text(
                    text = if (mine) "12:35" else "12:34",
                    style = MaterialTheme.typography.labelSmall,
                    color = messageBubbleTimestampColor(mine = mine, deleted = false),
                    modifier = Modifier.align(Alignment.End),
                )
            }
        }
    }
}

@Composable
private fun CustomAmoledMediaCaptionBubble(highlighted: Boolean) {
    val presentation =
        messageBubblePresentation(
            deleted = false,
            mine = true,
            customArgb = OUTGOING_CUSTOM_AMOLED_ARGB,
        )
    MediaCaptionFrame(
        presentation = presentation,
        highlighted = highlighted,
        mine = true,
        mentionedSelf = false,
        mentionedYouLabel = "Mentioned you",
        alignEnd = true,
        media = { Box(Modifier.fillMaxWidth().height(80.dp).background(Color(0xFF303030))) },
    ) {
        Text("Highlighted media caption")
        Text(
            text = "12:36",
            style = MaterialTheme.typography.labelSmall,
            color = messageBubbleTimestampColor(mine = true, deleted = false),
        )
    }
}

@Composable
private fun CustomAmoledReplyBubble(highlighted: Boolean) {
    val presentation =
        messageBubblePresentation(
            deleted = false,
            mine = false,
            customArgb = CUSTOM_AMOLED_ARGB,
        )
    ShotsBubbleFrame(mine = false, highlighted = highlighted, presentation = presentation) {
        ReplyPreviewCard(
            senderTitle = "Alex",
            isOwn = false,
            body = if (highlighted) "Highlighted target" else "Current custom accent",
            mediaKind = ReplyMediaKind.None,
            onClick = null,
            onDismiss = null,
            containerColor = Color.Transparent,
            contentColor = colorFromArgb(presentation.contentArgb),
            accentColor =
                replyPreviewAccentArgb(
                    insideBubble = true,
                    customBubbleColorActive = true,
                    presentation = presentation,
                )?.let(::colorFromArgb),
        )
    }
}

@Composable
private fun DirectionalBubble(
    text: String,
    time: String,
    mine: Boolean,
) {
    ShotsBubbleFrame(mine = mine) {
        Column {
            Text(text)
            MessageInlineFooter(
                timeText = time,
                color = messageBubbleTimestampColor(mine = mine, deleted = false),
                showStatus = mine,
                status = if (mine) MessageStatus.Sent else MessageStatus.Received,
                editedLabel = null,
                onEditedClick = null,
                modifier = Modifier.align(Alignment.End),
            )
        }
    }
}

@Composable
private fun AmoledReactionBubble(
    text: String,
    time: String,
    outgoing: Boolean,
    customArgb: Long? = null,
    tallies: List<ReactionTally>,
) {
    val presentation =
        messageBubblePresentation(
            deleted = false,
            mine = outgoing,
            customArgb = customArgb,
        )
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start,
    ) {
        ShotsBubbleFrame(mine = outgoing, modifier = Modifier.widthIn(max = 260.dp), presentation = presentation) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp)) {
                Text(text)
                Text(
                    text = time,
                    style = MaterialTheme.typography.labelSmall,
                    color = messageBubbleTimestampColor(mine = outgoing, deleted = false),
                )
            }
        }
        Box(modifier = Modifier.reactionSummaryAttachment(outgoing = outgoing)) {
            ReactionPillRow(
                tallies = tallies,
                enabled = true,
                onOpenDetails = {},
            )
        }
    }
}

private const val CUSTOM_AMOLED_ARGB = 0xFFFFC107L
private const val OUTGOING_CUSTOM_AMOLED_ARGB = 0xFF9C27B0L

@Composable
private fun FontSizePreviewBubble(
    text: String,
    mine: Boolean,
) {
    val bubbleColor = messageBubbleFillColor(deleted = false, mine = mine)
    Box(Modifier.fillMaxWidth()) {
        Surface(
            modifier = Modifier.align(if (mine) Alignment.CenterEnd else Alignment.CenterStart),
            color = bubbleColor,
            shape = RoundedCornerShape(18.dp),
            border = messageBubbleBorder(highlighted = false, mine = mine),
            tonalElevation = if (mine) 1.dp else 0.dp,
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            )
        }
    }
}
