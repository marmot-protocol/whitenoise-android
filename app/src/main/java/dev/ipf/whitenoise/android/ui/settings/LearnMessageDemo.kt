package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ReactionTally
import dev.ipf.whitenoise.android.core.RecentEmojiList
import dev.ipf.whitenoise.android.core.ReplyMediaKind
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.ui.RecentEmojiPreferences
import dev.ipf.whitenoise.android.ui.common.AppDivider
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.SCROLL_EDGE_FADE_HEIGHT
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDialogCheckRow
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseEmptyState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.common.copyToClipboard
import dev.ipf.whitenoise.android.ui.common.directionalSwipe
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.conversation.composer.EmojiPickerSheet
import dev.ipf.whitenoise.android.ui.conversation.messages.FocusedMessageSource
import dev.ipf.whitenoise.android.ui.conversation.messages.FocusedTextMessagePreview
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageActionMenu
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubblePressState
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleRowWidth
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageReplySwipeGlyph
import dev.ipf.whitenoise.android.ui.conversation.messages.focusedMessagePreviewDescription
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleColumnWidth
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleLongPressPositionInWindow
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubblePresentation
import dev.ipf.whitenoise.android.ui.conversation.messages.publishMessageBubbleRowWidth
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberFocusedMessageCapture
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberMessageReplySwipeState
import dev.ipf.whitenoise.android.ui.conversation.messages.swipeBubble
import dev.ipf.whitenoise.android.ui.conversation.messages.swipeRow
import dev.ipf.whitenoise.android.ui.conversation.reactions.ReactionPillRow
import dev.ipf.whitenoise.android.ui.conversation.replies.ReplyPreviewCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class PracticeDialog { Edit, Forward, Select, SelectText, Info, Delete }

@Stable
private class PracticeMessage(
    val original: String,
    val time: String,
    val mine: Boolean,
    editedText: MutableState<String?>,
    removed: MutableState<Boolean>,
) {
    private var edit by editedText
    var text: String
        get() = edit ?: original
        set(value) {
            edit = value.takeUnless { it == original }
        }
    var deleted by removed
    var dialog by mutableStateOf<PracticeDialog?>(null)
}

/** Restore committed changes alongside the reply. Unedited rows follow the current language. */
@Composable
private fun rememberPracticeMessage(
    original: String,
    time: String,
    mine: Boolean,
): PracticeMessage =
    key(time) {
        val edit = rememberSaveable { mutableStateOf<String?>(null) }
        val removed = rememberSaveable { mutableStateOf(false) }
        remember(original) { PracticeMessage(original, time, mine, edit, removed) }
    }

/** All message state belongs to this page. No conversation or account is opened. */
@Suppress("FunctionNaming")
@Composable
internal fun LearnMessageDemo() {
    val question = stringResource(R.string.learn_example_question)
    val answer = stringResource(R.string.learn_example_message)
    val followUp = stringResource(R.string.learn_example_coffee)
    val messages =
        listOf(
            rememberPracticeMessage(question, "10:24", mine = true),
            rememberPracticeMessage(answer, "10:25", mine = false),
            rememberPracticeMessage(followUp, "10:26", mine = true),
        )
    val context = LocalContext.current
    val quickReactions by produceState(RecentEmojiList.DefaultQuickChoices, context) {
        value = withContext(Dispatchers.IO) { RecentEmojiPreferences.loadQuickReactions(context) }
    }
    var reply by rememberSaveable { mutableStateOf<Int?>(null) }
    var replyRequest by remember { mutableIntStateOf(0) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AppDivider()
        Text(stringResource(R.string.learn_demo_label), style = MaterialTheme.typography.labelLarge)
        messages.forEachIndexed { index, message ->
            if (!message.deleted) {
                key(message.time) {
                    // Keep the popup's zero-sized layout node out of the spaced message column.
                    Column(Modifier.fillMaxWidth()) {
                        LearnDemoBubble(message, quickReactions) {
                            reply = index
                            replyRequest++
                        }
                        message.dialog?.let { dialog ->
                            PracticeActionDialog(dialog, message, messages) {
                                if (reply == index) reply = null
                                message.deleted = true
                            }
                        }
                    }
                }
            }
        }
        if (messages.any { it.deleted }) {
            TextButton(onClick = { messages.forEach { it.deleted = false } }) { Text(stringResource(R.string.reset)) }
        }
        reply?.let { index ->
            val message = messages[index]
            val preview = remember { BringIntoViewRequester() }
            // Repeating Reply on the same row must bring a scrolled-away preview back, too.
            LaunchedEffect(replyRequest) { preview.bringIntoView() }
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
    quickReactions: List<String>,
    onReply: () -> Unit,
) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val swipe = rememberMessageReplySwipeState(message.time, rtl)
    val rowWidth = remember { MessageBubbleRowWidth() }
    val press = remember { MessageBubblePressState() }
    val active = press.actionMenuAnchorBounds != null
    val capture = rememberFocusedMessageCapture(press, active, hasMedia = false, mine = message.mine)
    Box(
        Modifier
            .fillMaxWidth()
            .publishMessageBubbleRowWidth(rowWidth)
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
        Box(
            Modifier
                .align(if (message.mine) Alignment.CenterEnd else Alignment.CenterStart)
                .messageBubbleColumnWidth(rowWidth, 0.dp, 0.dp, hasGeneralFileCard = false)
                .swipeBubble(swipe)
                .graphicsLayer {
                    translationX = if (rtl) -swipe.displayedDistance else swipe.displayedDistance
                    // The pager can reuse this swipe layer after the popup takes the picture.
                    alpha = if (capture.source?.lifted == true) 0f else 1f
                }.then(capture.anchorModifier)
                .practiceMenuTarget(press),
        ) { LearnDemoMessage(message) }
    }
    LearnDemoActions(message, quickReactions, press, capture.source, onReply)
}

/** Use the actual press for the menu's horizontal placement, with the sender edge as the TalkBack fallback. */
@Composable
private fun Modifier.practiceMenuTarget(press: MessageBubblePressState): Modifier {
    val showActions = stringResource(R.string.learn_show_actions)
    val interactions = remember { MutableInteractionSource() }
    LaunchedEffect(interactions) {
        interactions.interactions.collect { event ->
            if (event is PressInteraction.Press) {
                press.longPressWindowPosition =
                    press.messageCoordinates[0]?.takeIf { it.isAttached }?.let {
                        messageBubbleLongPressPositionInWindow(it, event.pressPosition)
                    }
            } else if (event is PressInteraction.Release || event is PressInteraction.Cancel) {
                press.initiatingMenuHoldActive = false
                if (press.actionMenuAnchorBounds == null) press.longPressWindowPosition = null
            }
        }
    }
    return combinedClickable(
        interactionSource = interactions,
        indication = LocalIndication.current,
        onClickLabel = showActions,
        onClick = { press.actionMenuAnchorBounds = press.messageBoundsInWindow() },
        onLongClickLabel = showActions,
        onLongClick = {
            press.initiatingMenuHoldActive = press.longPressWindowPosition != null
            press.actionMenuAnchorBounds = press.messageBoundsInWindow()
        },
    )
}

@Suppress("FunctionNaming")
@Composable
private fun ColumnScope.LearnDemoActions(
    message: PracticeMessage,
    quickReactions: List<String>,
    press: MessageBubblePressState,
    source: FocusedMessageSource?,
    onReply: () -> Unit,
) {
    var picker by remember { mutableStateOf(false) }
    var reaction by rememberSaveable { mutableStateOf<String?>(null) }
    val react: (String) -> Unit = {
        press.dismissPracticeMenu()
        picker = false
        reaction = if (reaction == it) null else it
    }
    reaction?.let { emoji ->
        ReactionPillRow(
            modifier = Modifier.align(if (message.mine) Alignment.End else Alignment.Start).padding(top = 8.dp),
            tallies = listOf(ReactionTally(emoji, count = 1, mine = true)),
            enabled = false,
            onOpenDetails = {},
        )
    }
    if (press.actionMenuAnchorBounds != null) {
        LearnDemoMenu(message, quickReactions, press, source, reaction, onReply, react, onMore = { picker = true })
    }
    if (picker) EmojiPickerSheet(onDismissRequest = { picker = false }, onEmojiPicked = react)
}

private fun MessageBubblePressState.dismissPracticeMenu() {
    actionMenuAnchorBounds = null
    longPressWindowPosition = null
    initiatingMenuHoldActive = false
}

/** The conversation menu owns labels, ordering, disclosure, preview and reaction controls. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun LearnDemoMenu(
    message: PracticeMessage,
    quickReactions: List<String>,
    press: MessageBubblePressState,
    source: FocusedMessageSource?,
    reaction: String?,
    onReply: () -> Unit,
    onReact: (String) -> Unit,
    onMore: () -> Unit,
) {
    val context = LocalContext.current
    val label = stringResource(R.string.learn_demo_label)
    val author = stringResource(if (message.mine) R.string.you else R.string.learn_demo_sender)
    val dismiss = { press.dismissPracticeMenu() }
    val show: (PracticeDialog) -> Unit = {
        dismiss()
        message.dialog = it
    }
    MessageActionMenu(
        expanded = true,
        initiatingHoldActive = press.initiatingMenuHoldActive,
        anchorBoundsInWindow = press.actionMenuAnchorBounds,
        anchorWindowYPx = press.longPressWindowPosition?.y,
        anchorWindowXPx = press.longPressWindowPosition?.x,
        canReply = true,
        canReact = true,
        canCopyText = true,
        canDelete = true,
        canEdit = message.mine,
        canForward = true,
        canSelect = true,
        canSpeak = false,
        canSelectText = true,
        canSave = false,
        quickReactionEmojis = quickReactions,
        onDismissRequest = dismiss,
        onReact = onReact,
        onOpenEmojiPicker = {
            dismiss()
            onMore()
        },
        onReply = {
            dismiss()
            onReply()
        },
        onCopyText = {
            dismiss()
            copyToClipboard(context, label, message.text)
        },
        onEdit = { show(PracticeDialog.Edit) },
        onForward = { show(PracticeDialog.Forward) },
        onSelect = { show(PracticeDialog.Select) },
        onSelectText = { show(PracticeDialog.SelectText) },
        onSpeak = {},
        onSave = {},
        onInfo = { show(PracticeDialog.Info) },
        onDelete = { show(PracticeDialog.Delete) },
        mine = message.mine,
        selectedReactionEmojis = setOfNotNull(reaction),
        liftSource = source,
        previewDescription =
            focusedMessagePreviewDescription(author, message.text, emptyList(), message.time, null, null),
        preview = { LearnDemoMessage(message) },
    )
}

@Suppress("FunctionNaming")
@Composable
private fun LearnDemoMessage(message: PracticeMessage) {
    FocusedTextMessagePreview(
        presentation = messageBubblePresentation(deleted = false, mine = message.mine),
        mine = message.mine,
        text = message.text,
        document = null,
        time = message.time,
        status = if (message.mine) MessageStatus.Sent else MessageStatus.Received,
        showStatus = message.mine,
        editedLabel = if (message.text != message.original) stringResource(R.string.edited) else null,
    )
}

@Suppress("FunctionNaming")
@Composable
private fun PracticeActionDialog(
    action: PracticeDialog,
    message: PracticeMessage,
    messages: List<PracticeMessage>,
    onDelete: () -> Unit,
) {
    val dismiss = { message.dialog = null }
    when (action) {
        PracticeDialog.Edit, PracticeDialog.SelectText ->
            PracticeTextDialog(message, action == PracticeDialog.Edit, dismiss)
        PracticeDialog.Select -> PracticeSelectionDialog(message, messages.filterNot { it.deleted }, dismiss)
        PracticeDialog.Delete ->
            ConfirmDialog(
                title = stringResource(R.string.delete_message_title),
                message = stringResource(R.string.learn_demo_label),
                confirmLabel = stringResource(R.string.delete_for_me),
                onConfirm = {
                    dismiss()
                    onDelete()
                },
                onDismiss = dismiss,
                destructive = true,
                identity = { Text(message.text) },
                emojiLabels = false,
            )
        PracticeDialog.Forward, PracticeDialog.Info -> {
            val forward = action == PracticeDialog.Forward
            WhiteNoiseAlertDialog(
                onDismissRequest = dismiss,
                title = { Text(stringResource(if (forward) R.string.forward_to else R.string.message_details)) },
                text = {
                    Column(
                        Modifier.fadingVerticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (forward) {
                            // The practice chat has no other destinations. Never consult the user's chat list.
                            WhiteNoiseEmptyState(
                                stringResource(R.string.forward_no_chats),
                                stringResource(R.string.learn_demo_label),
                            )
                        } else {
                            Text(stringResource(if (message.mine) R.string.you else R.string.learn_demo_sender))
                            LearnDemoMessage(message)
                        }
                    }
                },
                confirmButton = { TextButton(onClick = this.dismiss) { Text(stringResource(R.string.close)) } },
            )
        }
    }
}

/** User edits stay in this composition. Selecting text can only copy the chosen range. */
@Suppress("FunctionNaming")
@Composable
private fun PracticeTextDialog(
    message: PracticeMessage,
    editable: Boolean,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val label = stringResource(R.string.learn_demo_label)
    val field = remember { TextFieldState(message.text, TextRange(0, message.text.length)) }
    ConfirmDialog(
        title = stringResource(if (editable) R.string.edit_message else R.string.select_text),
        message = label,
        confirmLabel = stringResource(if (editable) R.string.save else R.string.copy),
        confirmEnabled = if (editable) field.text.isNotBlank() else !field.selection.collapsed,
        identity = { WhiteNoiseTextField(state = field, readOnly = !editable) },
        onConfirm = {
            if (editable) {
                message.text = field.text.toString()
            } else {
                copyToClipboard(context, label, field.text.substring(field.selection.min, field.selection.max))
            }
            onDismiss()
        },
        onDismiss = onDismiss,
        emojiLabels = false,
    )
}

@Suppress("FunctionNaming")
@Composable
private fun PracticeSelectionDialog(
    message: PracticeMessage,
    messages: List<PracticeMessage>,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val label = stringResource(R.string.learn_demo_label)
    var selected by remember { mutableStateOf(setOf(message)) }
    ConfirmDialog(
        title = stringResource(R.string.conversation_select_messages),
        message = label,
        confirmLabel = stringResource(R.string.copy),
        confirmEnabled = selected.isNotEmpty(),
        identity = {
            messages.forEach { row ->
                WhiteNoiseDialogCheckRow(
                    title = row.text,
                    checked = row in selected,
                    onCheckedChange = { selected = if (it) selected + row else selected - row },
                )
            }
        },
        onConfirm = {
            copyToClipboard(context, label, messages.filter { it in selected }.joinToString("\n") { it.text })
            onDismiss()
        },
        onDismiss = onDismiss,
        emojiLabels = false,
    )
}
