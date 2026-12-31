package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LastBaseline
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.AttachmentCancellationState
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import dev.ipf.whitenoise.android.state.cancelAttachmentTransfer
import dev.ipf.whitenoise.android.ui.common.FileNameText
import dev.ipf.whitenoise.android.ui.conversation.messages.CaptionGapTop
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMediaTileShape
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMessageMetrics
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageInlineFooter
import dev.ipf.whitenoise.android.ui.theme.amoledDirectionalAccentColor
import kotlin.math.roundToInt

/** From this text size on, the time does not fit beside a file's name. */
private const val TIME_BELOW_FONT_SCALE = 1.5f

private const val FOOTER_ALPHA = 0.72f

/** A still flatter than this has no room for the words under a photo's download control. */
private const val WIDEST_WITH_CAPTION = 2f

/** The surface of a file's card: today's row, or the page's still in the place a photo has. */
internal class FileCardLook(
    val color: Color,
    val shape: Shape,
    val size: Modifier,
    val textInset: Dp = ConversationMessageMetrics.RichTextHorizontalAdjustment,
)

/**
 * Today's card without a [frame], and as wide with one. When the file [fillsBubble], the still goes to the bubble's
 * edges, whose own shape and border then frame it. Among other attachments it has the shape of a photo.
 * [ownsFooter] is true when nothing follows the card in the bubble.
 */
@Composable
internal fun fileCardLook(
    frame: HtmlStillFrame?,
    fillsBubble: Boolean,
    ownsFooter: Boolean,
): FileCardLook =
    when {
        frame == null ->
            FileCardLook(
                MaterialTheme.colorScheme.surfaceVariant,
                ConversationMediaTileShape,
                Modifier.fileBubbleWidth(),
            )
        fillsBubble ->
            FileCardLook(
                Color.Transparent,
                RectangleShape,
                Modifier.fillBubble(ownsFooter),
                ConversationMessageMetrics.RichOuterInset + ConversationMessageMetrics.RichTextHorizontalAdjustment,
            )
        else ->
            FileCardLook(
                Color.Transparent,
                ConversationMediaTileShape,
                Modifier.fileBubbleWidth(),
            )
    }

/**
 * Takes the place of a file's card, and the inset around it. The card that [ownsFooter] ends with the bubble's last
 * line, so the card reaches into the gap above a caption. Its last line then has the same inset as below a photo.
 */
private fun Modifier.fillBubble(ownsFooter: Boolean) =
    layout { measurable, constraints ->
        val inset = ConversationMessageMetrics.RichOuterInset.roundToPx()
        val below = if (ownsFooter) ConversationMessageMetrics.RichContentSpacing.roundToPx() else 0
        val width =
            if (constraints.hasBoundedWidth) {
                constraints.maxWidth
            } else {
                ConversationMessageMetrics.RichContentCanvasWidth.roundToPx()
            }
        val card = measurable.measure(Constraints.fixedWidth(width + 2 * inset))
        val height = (card.height - inset).coerceAtLeast(0)
        layout(width, height, mapOf(CaptionGapTop to height - below)) { card.place(-inset, -inset) }
    }

/** Gives a still its whole width and the height that [aspect] asks for, but never more than a photo has. */
private fun Modifier.stillSize(aspect: Float) =
    layout { measurable, constraints ->
        val width = constraints.maxWidth
        val height = (width / aspect).roundToInt().coerceAtMost(SINGLE_MEDIA_MAX_EXTENT_DP.dp.roundToPx())
        val still = measurable.measure(Constraints.fixed(width, height))
        layout(width, height) { still.place(0, 0) }
    }

/** What follows the file's name below a still, for the card that carries its message's time and state. */
internal class HtmlStillFooter(
    val timeText: String?,
    val status: MessageStatus?,
    val warning: String?,
)

/** The state of this file's download as the control on a photo shows it. */
internal fun FileCardTarget.tileTransfer(
    state: AttachmentTransferState,
    progress: NativeAttachmentProgress?,
    cancellation: AttachmentCancellationState,
    suppressed: Boolean,
    policy: FileCardPolicyState,
) = TileTransfer(
    state = state,
    progress = progress,
    cancellation = cancellation,
    suppressed = suppressed,
    untrustedSenderBlocked = policy.untrustedSenderBlocked,
    localPolicyBlockReason = policy.retainedPolicyBlockReason,
    onCancel = { controller.cancelAttachmentTransfer(messageIdHex, attachmentIndex) },
)

/**
 * The page's still with the file's name and time on one line below, as a photo with a short caption. The still
 * announces the file's type, which is not written out. A file that has to be downloaded again gets a photo's
 * [transfer] control.
 */
@Composable
@Suppress("FunctionNaming")
internal fun HtmlStillContent(
    frame: HtmlStillFrame,
    target: FileCardTarget,
    footer: HtmlStillFooter,
    transfer: TileTransfer?,
    textInset: Dp,
    onDownload: () -> Unit,
) {
    val file = target.reference
    val type =
        attachmentTypeLabel(
            remember(file.mediaType, file.fileName) { resolveAttachmentPresentation(file.mediaType, file.fileName) },
        )
    Column {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier
                    .stillSize(frame.aspect)
                    .testTag(HTML_FILE_STILL_TEST_TAG)
                    .semantics { contentDescription = type },
        ) {
            frame.bitmap?.let { bitmap ->
                Image(
                    bitmap = remember(bitmap) { bitmap.asImageBitmap() },
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    alignment = Alignment.TopCenter,
                    contentScale = ContentScale.Crop,
                )
            }
            transfer?.takeIf { it.visible }?.let {
                TileTransferControl(it, onRetry = onDownload, showCaption = frame.aspect <= WIDEST_WITH_CAPTION)
            }
        }
        Column(
            horizontalAlignment = Alignment.End,
            modifier =
                Modifier.padding(
                    start = textInset,
                    end = textInset,
                    top = ConversationMessageMetrics.RichContentSpacing,
                ),
        ) {
            HtmlStillCaption(file.displayName.ifBlank { safeDocumentDisplayName(file.fileName) }, footer, target.mine)
        }
    }
}

/**
 * Sits below the still as a caption sits below a photo, in the style of a plain card, with the time on the same line.
 * At large text sizes the time goes below the name, which would otherwise lose most of its letters.
 */
@Composable
@Suppress("FunctionNaming")
private fun HtmlStillCaption(
    name: String,
    footer: HtmlStillFooter,
    mine: Boolean,
) {
    val accent = amoledDirectionalAccentColor(mine)
    val footerColor = accent ?: LocalContentColor.current.copy(alpha = FOOTER_ALPHA)
    // On black the name is as bright as on a plain card. Other bubbles have a colour of their own to stand out from.
    val nameColor = if (accent == null) LocalContentColor.current else MaterialTheme.colorScheme.onSurface
    val title: @Composable (Modifier) -> Unit = { modifier ->
        FileNameText(
            name = name,
            style =
                MaterialTheme.typography.titleSmall.copy(
                    textDirection = TextDirection.ContentOrLtr,
                    fontWeight = FontWeight.SemiBold,
                ),
            color = nameColor,
            modifier = modifier,
        )
    }
    val time: @Composable (Modifier) -> Unit = { modifier ->
        if (footer.timeText != null || footer.status != null) {
            MessageInlineFooter(
                timeText = footer.timeText.orEmpty(),
                color = footerColor,
                showStatus = footer.status != null,
                status = footer.status ?: MessageStatus.Received,
                editedLabel = null,
                onEditedClick = null,
                showTime = footer.timeText != null,
                timeDirection = TextDirection.ContentOrLtr,
                modifier = modifier,
            )
        }
    }
    if (LocalDensity.current.fontScale >= TIME_BELOW_FONT_SCALE) {
        title(Modifier.fillMaxWidth())
        time(Modifier)
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            title(Modifier.weight(1f).alignBy(LastBaseline))
            time(Modifier.alignBy(LastBaseline))
        }
    }
    footer.warning?.let { Text(text = it, style = MaterialTheme.typography.labelSmall, color = footerColor) }
}
