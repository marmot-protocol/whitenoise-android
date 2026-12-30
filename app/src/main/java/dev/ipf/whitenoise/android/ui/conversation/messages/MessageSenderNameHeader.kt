package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.offset
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.AgentAccountBadge
import dev.ipf.whitenoise.android.ui.common.isKnownAgentAccount
import dev.ipf.whitenoise.android.ui.theme.Dimens

/** Tags the whole sender header, name and any inline photo, so tests can measure it in every layout. */
internal const val MESSAGE_SENDER_HEADER_TEST_TAG = "message-sender-header"

/** Tags the inline sender photo slot, which is placed only when it leaves the name's height unchanged. */
internal const val SENDER_INLINE_PHOTO_TEST_TAG = "message-sender-inline-photo"

/** Supplies the same profile action and group sender identity whether the header sits inside or above the bubble. */
@Suppress("LongParameterList")
internal fun messageBubbleSenderLabel(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    sender: String,
    bubbleContentColor: Color,
    mine: Boolean,
    rowMerged: Boolean,
    showSenderName: Boolean,
    clickableEnabled: Boolean,
    onLongClick: () -> Unit,
): @Composable (insideBubble: Boolean) -> Unit =
    { insideBubble ->
        if (showSenderName) {
            MessageSenderNameHeader(
                displayName = appState.displayName(sender),
                senderAccountIdHex = sender,
                insideBubble = insideBubble,
                bubbleContentColor = bubbleContentColor,
                rowMerged = rowMerged,
                clickableEnabled = clickableEnabled,
                onClick = { appState.openSenderProfile(controller, sender) },
                onLongClick = onLongClick,
                leadingPhoto = wideBubbleSenderPhoto(controller, appState, sender, mine),
            )
        }
    }

/** Keeps the text bubble's usual content gap when the sender header sits outside the frame. */
@Composable
internal fun SenderHeaderAboveTextBubble(senderNameLabel: @Composable (insideBubble: Boolean) -> Unit) {
    senderNameLabel(false)
    Spacer(Modifier.height(BubbleContentGap))
}

/**
 * Group message sender-name header: shows the sender's display name and, when the sender is a known AI agent,
 * pairs it with the compact [AgentAccountBadge] and includes the localized agent label in the merged row text.
 * A [leadingPhoto] is decorative and never changes the header's height.
 */
@OptIn(ExperimentalFoundationApi::class)
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun MessageSenderNameHeader(
    displayName: String,
    senderAccountIdHex: String,
    insideBubble: Boolean,
    bubbleContentColor: Color,
    rowMerged: Boolean,
    clickableEnabled: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    // Decorative sender photo before the name (wide group messages), drawn at the name's line height.
    leadingPhoto: (@Composable (size: Dp) -> Unit)? = null,
) {
    val isAgent = isKnownAgentAccount(senderAccountIdHex)
    val agentDescription = stringResource(R.string.agent_account_badge_description)
    val mergedLabel = if (isAgent) "$displayName, $agentDescription" else displayName
    val labelModifier =
        modifier
            .testTag(MESSAGE_SENDER_HEADER_TEST_TAG)
            .messageRowChrome(rowMerged, mergedLabel)
            .combinedClickable(
                enabled = clickableEnabled,
                onClick = onClick,
                onLongClick = onLongClick,
            )
    val color = if (insideBubble) bubbleContentColor else groupAuthorColor(senderAccountIdHex)
    when {
        isAgent ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
                modifier = labelModifier,
            ) {
                if (leadingPhoto != null) InlinePhotoSlot(leadingPhoto, senderNameLineHeight())
                EmojiLabel(
                    displayName,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = color,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                AgentAccountBadge(compact = true)
            }
        leadingPhoto == null ->
            EmojiLabel(
                displayName,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = color,
                modifier = labelModifier,
            )
        else -> SenderNameWithInlinePhoto(displayName, color, leadingPhoto, labelModifier)
    }
}

/**
 * The name with a decorative photo on its first line. The photo shows only when its width leaves the name's wrapped
 * height unchanged, so the header is always exactly as tall as the name alone; otherwise the name lays out as if the
 * photo were absent and the photo content stays uncomposed so no avatar fetch or URL load starts for a dropped slot.
 */
@Composable
@Suppress("FunctionNaming")
private fun SenderNameWithInlinePhoto(
    displayName: String,
    color: Color,
    leadingPhoto: @Composable (size: Dp) -> Unit,
    modifier: Modifier,
) {
    val photoSize = senderNameLineHeight()
    val photoPlaced = remember { mutableStateOf(false) }
    val singleLineCandidate = displayName.none { it == '\n' || it == '\r' }
    val measurePolicy =
        remember(photoSize, singleLineCandidate) {
            senderNameWithInlinePhotoMeasurePolicy(
                photoSize = photoSize,
                singleLineCandidate = singleLineCandidate,
                onPhotoPlacement = { placed -> if (photoPlaced.value != placed) photoPlaced.value = placed },
            )
        }
    Layout(
        content = {
            InlinePhotoSlot(leadingPhoto, photoSize, composeContent = { photoPlaced.value })
            EmojiLabel(
                displayName,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = color,
            )
        },
        modifier = modifier,
        measurePolicy = measurePolicy,
    )
}

/**
 * Measures [SenderNameWithInlinePhoto] with a single-line fast path: when [singleLineCandidate] fits beside the
 * photo on one line via `maxIntrinsicWidth`, no wrapped-height intrinsic probe runs. Only wrapping names compare
 * intrinsic heights first, then measure the name once at the chosen width. [onPhotoPlacement] runs only during
 * real placement (never during intrinsic queries such as `IntrinsicSize.Max` on reply bubbles).
 */
internal fun senderNameWithInlinePhotoMeasurePolicy(
    photoSize: Dp,
    singleLineCandidate: Boolean,
    onPhotoPlacement: (Boolean) -> Unit,
): MeasurePolicy =
    MeasurePolicy { measurables, constraints ->
        val (photo, name) = measurables
        val maxSide = photoSize.roundToPx()
        val gap = Dimens.spaceXs.roundToPx()
        val maxInset = maxSide + gap
        val width = constraints.maxWidth
        val singleLineFits =
            singleLineCandidate &&
                (
                    !constraints.hasBoundedWidth ||
                        (width > maxInset && name.maxIntrinsicWidth(Constraints.Infinity) <= width - maxInset)
                )
        if (singleLineFits) {
            val text = name.measure(constraints.offset(horizontal = -maxInset))
            val side = minOf(maxSide, text.height)
            val inset = side + gap
            val image = photo.measure(Constraints.fixed(side, side))
            layout(constraints.constrainWidth(inset + text.width), text.height) {
                onPhotoPlacement(true)
                image.placeRelative(0, (text.height - side) / 2)
                text.placeRelative(inset, 0)
            }
        } else {
            val firstLine = name.minIntrinsicHeight(Constraints.Infinity)
            val side = minOf(maxSide, firstLine)
            val inset = side + gap
            val fits =
                !constraints.hasBoundedWidth ||
                    (width > inset && name.minIntrinsicHeight(width - inset) == name.minIntrinsicHeight(width))
            if (fits) {
                val text = name.measure(constraints.offset(horizontal = -inset))
                val image = photo.measure(Constraints.fixed(side, side))
                layout(constraints.constrainWidth(inset + text.width), text.height) {
                    onPhotoPlacement(true)
                    image.placeRelative(0, (firstLine - side) / 2)
                    text.placeRelative(inset, 0)
                }
            } else {
                val fullText = name.measure(constraints)
                layout(fullText.width, fullText.height) {
                    onPhotoPlacement(false)
                    fullText.placeRelative(0, 0)
                }
            }
        }
    }

/** The photo without semantics of its own: the name already labels the header, so its initial is not read again. */
@Composable
@Suppress("FunctionNaming")
private fun InlinePhotoSlot(
    leadingPhoto: @Composable (size: Dp) -> Unit,
    size: Dp,
    composeContent: () -> Boolean = { true },
) {
    Box(Modifier.testTag(SENDER_INLINE_PHOTO_TEST_TAG).clearAndSetSemantics {}) {
        if (composeContent()) leadingPhoto(size)
    }
}

/** Line height of the sender-name label, so the inline photo is no taller than the name it precedes. */
@Composable
private fun senderNameLineHeight(): Dp {
    val style = MaterialTheme.typography.labelMedium
    val lineHeight = if (style.lineHeight.isSpecified) style.lineHeight else style.fontSize
    return with(LocalDensity.current) { lineHeight.toDp() }
}
