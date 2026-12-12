package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ReactionTally
import dev.ipf.whitenoise.android.core.ReplyMediaKind
import dev.ipf.whitenoise.android.ui.RecentEmojiPreferences
import dev.ipf.whitenoise.android.ui.common.SCROLL_EDGE_FADE_HEIGHT
import dev.ipf.whitenoise.android.ui.common.copyToClipboard
import dev.ipf.whitenoise.android.ui.common.directionalSwipe
import dev.ipf.whitenoise.android.ui.conversation.composer.EmojiPickerSheet
import dev.ipf.whitenoise.android.ui.conversation.messages.FocusedMessageSource
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageActionMenu
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleFrame
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubblePressState
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageReplySwipeGlyph
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubblePresentation
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleTimestampColor
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberFocusedMessageCapture
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberMessageReplySwipeState
import dev.ipf.whitenoise.android.ui.conversation.messages.swipeBubble
import dev.ipf.whitenoise.android.ui.conversation.messages.swipeRow
import dev.ipf.whitenoise.android.ui.conversation.reactions.ReactionPillRow
import dev.ipf.whitenoise.android.ui.conversation.replies.ReplyPreviewCard

private data class PracticeMessage(
    val text: String,
    val time: String,
    val mine: Boolean,
)

/** All message state belongs to this page. No conversation or account is opened. */
@Suppress("FunctionNaming")
@Composable
internal fun LearnMessageDemo() {
    val messages =
        listOf(
            PracticeMessage(stringResource(R.string.learn_example_question), "10:24", true),
            PracticeMessage(stringResource(R.string.learn_example_message), "10:25", false),
            PracticeMessage(stringResource(R.string.learn_example_coffee), "10:26", true),
        )
    var reply by rememberSaveable { mutableStateOf<Int?>(null) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider()
        Text(stringResource(R.string.learn_demo_label), style = MaterialTheme.typography.labelLarge)
        messages.forEachIndexed { index, message ->
            LearnDemoBubble(message, onReply = { reply = index })
        }
        reply?.let { index ->
            val message = messages[index]
            val preview = remember { BringIntoViewRequester() }
            LaunchedEffect(index) { preview.bringIntoView() }
            Box(Modifier.bringIntoViewRequester(preview).padding(bottom = SCROLL_EDGE_FADE_HEIGHT)) {
                ReplyPreviewCard(
                    senderTitle = stringResource(R.string.learn_demo_sender),
                    isOwn = message.mine,
                    body = message.text,
                    mediaKind = ReplyMediaKind.None,
                    onClick = null,
                    onDismiss = { reply = null },
                )
            }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun ColumnScope.LearnDemoBubble(
    message: PracticeMessage,
    onReply: () -> Unit,
) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val swipe = rememberMessageReplySwipeState(message.time, rtl)
    val showActions = stringResource(R.string.learn_show_actions)
    var anchor by remember { mutableStateOf<IntRect?>(null) }
    var picker by remember { mutableStateOf(false) }
    var reaction by rememberSaveable { mutableStateOf<String?>(null) }
    val press = remember { MessageBubblePressState() }
    val capture = rememberFocusedMessageCapture(press, active = anchor != null, hasMedia = false, mine = message.mine)
    val open = { anchor = press.messageBoundsInWindow() }
    val react: (String) -> Unit = {
        anchor = null
        picker = false
        reaction = if (reaction == it) null else it
    }
    Box(
        Modifier
            .fillMaxWidth()
            .swipeRow(swipe)
            .directionalSwipe(
                owner = message.time,
                settings = rtl,
                left = rtl,
                right = !rtl,
                onDistance = { distance, _ -> swipe.dragTo(distance) },
                onRelease = { swipe.release(onReply) },
                onCancel = swipe::cancel,
            ),
    ) {
        MessageReplySwipeGlyph(state = swipe, messageIdHex = message.time)
        LearnDemoMessage(
            message,
            Modifier
                .align(if (message.mine) Alignment.CenterEnd else Alignment.CenterStart)
                .swipeBubble(swipe)
                .graphicsLayer {
                    translationX = if (rtl) -swipe.displayedDistance else swipe.displayedDistance
                    // The popup draws the selected message even with system animations disabled.
                    alpha = if (anchor == null) 1f else 0f
                }.then(capture.anchorModifier)
                .combinedClickable(onClickLabel = showActions, onClick = open, onLongClick = open, onLongClickLabel = showActions),
        )
    }
    reaction?.let { emoji ->
        ReactionPillRow(
            modifier = Modifier.align(if (message.mine) Alignment.End else Alignment.Start),
            tallies = listOf(ReactionTally(emoji, count = 1, mine = true)),
            enabled = false,
            onOpenDetails = {},
        )
    }
    anchor?.let { bounds ->
        LearnDemoMenu(
            message,
            bounds,
            capture.source,
            reaction,
            onDismiss = { anchor = null },
            onReply = onReply,
            onReact = react,
            onMore = { picker = true },
        )
    }
    if (picker) EmojiPickerSheet(onDismissRequest = { picker = false }, onEmojiPicked = react)
}

/** The conversation menu owns labels, ordering, preview and reaction controls. Only local actions are available. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun LearnDemoMenu(
    message: PracticeMessage,
    bounds: IntRect,
    source: FocusedMessageSource?,
    reaction: String?,
    onDismiss: () -> Unit,
    onReply: () -> Unit,
    onReact: (String) -> Unit,
    onMore: () -> Unit,
) {
    val context = LocalContext.current
    val label = stringResource(R.string.learn_demo_label)
    MessageActionMenu(
        expanded = true,
        anchorBoundsInWindow = bounds,
        anchorWindowYPx = bounds.center.y.toFloat(),
        canReply = true,
        canReact = true,
        canCopyText = true,
        canDelete = false,
        canEdit = false,
        canForward = false,
        canSelect = false,
        canSpeak = false,
        canSelectText = false,
        canSave = false,
        canInfo = false,
        quickReactionEmojis = remember(context) { RecentEmojiPreferences.loadQuickReactions(context) },
        onDismissRequest = onDismiss,
        onReact = onReact,
        onOpenEmojiPicker = {
            onDismiss()
            onMore()
        },
        onReply = {
            onDismiss()
            onReply()
        },
        onCopyText = {
            onDismiss()
            copyToClipboard(context, label, message.text)
        },
        onEdit = {},
        onForward = {},
        onSelect = {},
        onSelectText = {},
        onSpeak = {},
        onSave = {},
        onInfo = {},
        onDelete = {},
        mine = message.mine,
        selectedReactionEmojis = setOfNotNull(reaction),
        liftSource = source,
        previewDescription = message.text,
        preview = { LearnDemoMessage(message) },
    )
}

@Suppress("FunctionNaming")
@Composable
private fun LearnDemoMessage(
    message: PracticeMessage,
    modifier: Modifier = Modifier,
) {
    val mine = message.mine
    MessageBubbleFrame(
        presentation = messageBubblePresentation(deleted = false, mine = mine),
        highlighted = false,
        mine = mine,
        mentionedSelf = false,
        mentionedYouLabel = "",
        modifier = modifier,
    ) {
        Text(message.text, style = MaterialTheme.typography.bodyLarge)
        Text(
            text = message.time,
            modifier = Modifier.align(Alignment.End),
            style = MaterialTheme.typography.labelSmall,
            color = messageBubbleTimestampColor(mine = mine, deleted = false),
        )
    }
}
