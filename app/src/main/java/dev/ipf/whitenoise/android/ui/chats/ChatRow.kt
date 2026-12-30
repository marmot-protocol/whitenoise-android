package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Badge
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.SelectedChatPreviewFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationActivity
import dev.ipf.whitenoise.android.core.GroupSystemPreviewNames
import dev.ipf.whitenoise.android.core.chatRowTitle
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WarmResumeInputTrace
import dev.ipf.whitenoise.android.state.WarmResumeRenderedSurface
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.mentionDisplayNameFor
import dev.ipf.whitenoise.android.state.messagePreviewForRetention
import dev.ipf.whitenoise.android.state.openChatRowProfile
import dev.ipf.whitenoise.android.state.previewExpired
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import dev.ipf.whitenoise.android.ui.MarkdownTimestampText
import dev.ipf.whitenoise.android.ui.common.accountActionColors
import dev.ipf.whitenoise.android.ui.common.longPressOrVerticalDrag
import dev.ipf.whitenoise.android.ui.common.motionBoundsOnScreen
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.common.rememberMessageTextCopy
import dev.ipf.whitenoise.android.ui.hasEmojiInlineContent
import dev.ipf.whitenoise.android.ui.rememberMarkdownPreviewText
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay

@OptIn(ExperimentalFoundationApi::class)
internal fun Modifier.chatListSelectionRowClickable(
    enabled: Boolean = true,
    onClick: () -> Unit,
): Modifier = combinedClickable(enabled = enabled, onClick = onClick, onLongClick = {})

internal fun Modifier.chatListSelectionRow(
    selected: Boolean,
    interactionsEnabled: Boolean = true,
    onClick: () -> Unit,
): Modifier =
    fillMaxWidth()
        .semantics { this.selected = selected }
        .chatListSelectionRowClickable(interactionsEnabled, onClick)

internal fun chatListItemAvatarAccount(item: ChatListItem): String? = item.avatarAccount

/**
 * A stationary long press opens the single-chat actions surface. Continuing
 * the hold into a vertical drag enters anchored range selection; while
 * selection is active, tap toggles a row and long press is a no-op.
 */
@Composable
internal fun ChatListRow(
    item: ChatListItem,
    appState: WhiteNoiseAppState,
    accountRef: String? = appState.activeAccountRef,
    isMuted: Boolean,
    interactionsEnabled: Boolean = true,
    acceptsInput: () -> Boolean = { true },
    selectionMode: Boolean,
    selected: Boolean,
    onOpen: () -> Unit,
    onOpenProfile: (String) -> Unit,
    onOpenActions: (Float?) -> Unit,
    onDragSelectionStart: (Float) -> Unit,
    onDragSelection: (Float) -> Boolean,
    onDragSelectionEnd: () -> Unit,
    onDragSelectionCancel: () -> Unit,
    rangeDragActive: Boolean,
    onToggleSelection: () -> Unit,
    menuHighlighted: Boolean = false,
    onActionsHeldChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    ChatRow(
        item = item,
        appState = appState,
        accountRef = accountRef,
        selectionMode = selectionMode,
        selected = selected,
        menuHighlighted = menuHighlighted,
        onActionsHeldChange = onActionsHeldChange,
        onClick = {
            WarmResumeInputTrace.firstAcceptedInput(WarmResumeRenderedSurface.ChatList)
            if (selectionMode) onToggleSelection() else onOpen()
        },
        onLongClick =
            if (selectionMode && !rangeDragActive) {
                null
            } else {
                onOpenActions
            },
        onDragSelectionStart = onDragSelectionStart,
        onDragSelection = onDragSelection,
        onDragSelectionEnd = onDragSelectionEnd,
        onDragSelectionCancel = onDragSelectionCancel,
        rangeDragActive = rangeDragActive,
        onOpenProfile = onOpenProfile,
        isMuted = isMuted,
        interactionsEnabled = interactionsEnabled,
        acceptsInput = acceptsInput,
        modifier = modifier,
    )
}

/**
 * Renders only immutable row projection and current account-owned draft/identity data; native work stays in owners.
 *
 * A row without [interactionsEnabled] never acts. [acceptsInput] is asked when a tap or hold lands, so the chat list
 * can refuse input while its rows move without running them again.
 */
@Composable
internal fun ChatRow(
    item: ChatListItem,
    appState: WhiteNoiseAppState,
    accountRef: String? = appState.activeAccountRef,
    ownerAccountIdHex: String? = appState.accounts.firstOrNull { it.label == accountRef }?.accountIdHex,
    titleOverride: String? = null,
    dictationActivity: ConversationDictationActivity? = appState.chatListDictationActivity(accountRef, item),
    onClick: () -> Unit,
    onOpenProfile: (String) -> Unit,
    onLongClick: ((Float?) -> Unit)? = null,
    onDragSelectionStart: ((Float) -> Unit)? = null,
    onDragSelection: ((Float) -> Boolean)? = null,
    onDragSelectionEnd: (() -> Unit)? = null,
    onDragSelectionCancel: (() -> Unit)? = null,
    rangeDragActive: Boolean = false,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    isMuted: Boolean = false,
    interactionsEnabled: Boolean = true,
    acceptsInput: () -> Boolean = { true },
    menuHighlighted: Boolean = false,
    onActionsHeldChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
    rowTestTag: String = "chat.row.${item.id}",
) {
    val selectedPreview =
        appState.chatRowSelectedPreviewFor(
            accountRef = accountRef,
            groupIdHex = item.group.groupIdHex,
            nativePreview = item.selectedPreview,
            hasOptimisticSendPreview = item.hasOptimisticSendPreview,
        )
    val haptics = LocalHapticFeedback.current
    val rowCoordinates = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val routeOrigin = dev.ipf.whitenoise.android.ui.navigation.LocalConversationRouteOrigin.current
    val view = androidx.compose.ui.platform.LocalView.current
    val activatingCoordinates = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val actionsLabel = stringResource(R.string.actions)

    fun pointerWindowY(position: Offset): Float? = rowCoordinates[0]?.localToWindow(position)?.y

    val groupTitleCopy = rememberGroupTitleCopy()
    val messageTextCopy = rememberMessageTextCopy()
    // derivedStateOf so the title is only recomputed when its snapshot reads
    // (item, the profile-presentation revision read inside chatMemberTitle)
    // actually change, instead of every chat-list recomposition pass.
    // Search and folders match the confirmed title behind it, so a name that
    // is still being saved is only drawn here.
    val title by remember(item, groupTitleCopy, titleOverride) {
        derivedStateOf { titleOverride ?: chatRowTitle(item, appState, groupTitleCopy) }
    }
    // Membership-aware unread state (#625): a group the local user has been
    // removed from keeps a frozen unread badge in the projection. Suppress it
    // once the cached roster confirms self is no longer a member.
    val activeAccountIdHex = ownerAccountIdHex
    val rowHasUnread = item.effectiveHasUnread(activeAccountIdHex)
    val rowUnreadCount = item.effectiveUnreadCount(activeAccountIdHex)
    val timestampAt = item.previewTimestamp ?: 0uL
    val avatarAccount = chatListItemAvatarAccount(item)
    val openableDmAvatarAccount =
        avatarAccount
            ?.takeIf { item.isDm() }
    val rowModifier =
        when {
            selectionMode && !rangeDragActive ->
                Modifier.fillMaxWidth().semantics { this.selected = selected }
            onLongClick != null ->
                Modifier
                    .then(
                        if (interactionsEnabled) {
                            Modifier
                                .longPressOrVerticalDrag(
                                    acceptsInput = acceptsInput,
                                    onLongPressStart = { position ->
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onActionsHeldChange(true)
                                        onLongClick(rowCoordinates[0]?.localToWindow(position)?.x)
                                    },
                                    // The nonfocusable menu is visible at the threshold; this gesture
                                    // still owns movement until release transfers popup focus.
                                    onLongPressRelease = { onActionsHeldChange(false) },
                                    onDragStart = { position ->
                                        onActionsHeldChange(false)
                                        pointerWindowY(position)?.let { onDragSelectionStart?.invoke(it) }
                                    },
                                    onDrag = { position ->
                                        pointerWindowY(position)?.let { onDragSelection?.invoke(it) } == true
                                    },
                                    onDragEnd = { onDragSelectionEnd?.invoke() },
                                    onGestureCancel = {
                                        onActionsHeldChange(false)
                                        onDragSelectionCancel?.invoke()
                                    },
                                ).semantics {
                                    // Read here, the flag updates the semantics without a run of this row.
                                    if (!acceptsInput()) return@semantics
                                    onLongClick(label = actionsLabel) {
                                        onActionsHeldChange(false)
                                        onLongClick(null)
                                        true
                                    }
                                }.onPlaced { rowCoordinates[0] = it }
                        } else {
                            Modifier
                        },
                    )
            else -> Modifier
        }
    val openProfileLabel = stringResource(R.string.chat_list_search_open_profile)
    val profileActionModifier =
        if (!selectionMode && interactionsEnabled && openableDmAvatarAccount != null) {
            Modifier.chatRowProfileAction(openProfileLabel, acceptsInput) {
                appState.openChatRowProfile(item, accountRef, openableDmAvatarAccount, onOpenProfile)
            }
        } else {
            Modifier
        }
    val pinned = item.pinned()
    val deliveryIndicator = item.projectedDeliveryIndicator(activeAccountIdHex)
    val actionColors = accountActionColors(appState, accountRef)
    ChatRowLayout(
        modifier =
            modifier
                .then(rowModifier)
                .then(profileActionModifier)
                .fillMaxWidth()
                .padding(horizontal = 8.dp)
                .testTag(rowTestTag)
                .onPlaced { activatingCoordinates[0] = it },
        onClick = {
            if (!acceptsInput()) return@ChatRowLayout
            if (!selectionMode && routeOrigin != null) {
                val bounds = activatingCoordinates[0]?.takeIf { it.isAttached }?.motionBoundsOnScreen(view)
                routeOrigin.activate(item.group.groupIdHex, bounds, onClick)
            } else {
                onClick()
            }
        },
        interactionsEnabled = interactionsEnabled,
        consumeSelectionLongPress = selectionMode && !rangeDragActive,
        titleMetadata = {
            ChatRowTitleMetadata(
                item = item,
                appState = appState,
                accountRef = accountRef,
                activeAccountIdHex = activeAccountIdHex,
                avatarAccount = avatarAccount,
                dictationActivity = dictationActivity,
                isMuted = isMuted,
            )
        },
        title = title,
        timestampAt = timestampAt,
        rowHasUnread = rowHasUnread,
        selectionMode = selectionMode,
        selected = selected,
        menuHighlighted = menuHighlighted,
        leadingContent = {
            ChatRowAvatar(
                appState = appState,
                item = item,
                title = title,
                accountRef = accountRef,
                openableDmAvatarAccount = openableDmAvatarAccount,
                profileTapEnabled = !selectionMode,
                interactionsEnabled = interactionsEnabled,
                acceptsInput = acceptsInput,
                pinned = pinned,
                onOpenProfile = onOpenProfile,
            )
        },
        supportingContent = supportingContent@{
            val draft =
                chatRowDraftPreview(
                    item = item,
                    legacyDraft = appState.chatRowDraftFor(accountRef, item.group.groupIdHex),
                    selectedPreview = selectedPreview,
                ).takeUnless { item.checkingInvitation }
            val invitation =
                item.checkingInvitation ||
                    selectedPreview == SelectedChatPreviewFfi.Invitation ||
                    (selectedPreview == null && item.group.pendingConfirmation)
            val expired by rememberChatPreviewExpired(item.messagePreviewForRetention())
            val empty =
                selectedPreview == SelectedChatPreviewFfi.Empty ||
                    (expired && !invitation && draft == null)
            // Tokens only ever describe the last message's body, so they're
            // ignored whenever the line shows something else (invite copy,
            // draft). When the controller hasn't parsed yet (or the parse
            // produced nothing), fall back to today's plaintext line. No
            // parsing happens here — composition stays parse-free.
            val markdownPreview =
                item.previewTokens
                    ?.takeIf {
                        !invitation &&
                            !item.awaitingSendPreview &&
                            !empty &&
                            draft == null &&
                            it.blocks.isNotEmpty() &&
                            (selectedPreview == null || selectedPreview == SelectedChatPreviewFfi.Message)
                    }
            val preview =
                if (markdownPreview != null) {
                    rememberMarkdownPreviewText(
                        markdownPreview,
                        applyProfileDirection = false,
                        mentionDisplayName =
                            remember(appState, accountRef) {
                                { bech32: String -> appState.mentionDisplayNameFor(accountRef, bech32) }
                            },
                    )
                } else {
                    AnnotatedString(
                        when {
                            item.checkingInvitation -> stringResource(R.string.checking_invitation)
                            invitation ->
                                stringResource(
                                    R.string.invited_to_chat_by,
                                    avatarAccount?.let { appState.chatMemberTitle(it) }
                                        ?: stringResource(R.string.someone),
                                )
                            draft != null -> {
                                val draftText =
                                    rememberChatDraftMentionText(draft.text, appState, accountRef, draft.textTruncated)
                                        ?: draft.attachmentKind
                                            ?.let { kind ->
                                                messageTextCopy.attachmentLabel(kind, draft.attachmentCount)
                                            }.orEmpty()
                                chatRowDraftText(stringResource(R.string.chat_row_draft_prefix), draftText)
                            }
                            item.awaitingSendPreview -> stringResource(R.string.sending)
                            empty -> stringResource(R.string.no_messages_yet)
                            else ->
                                item.projectedPreviewText(
                                    copy = messageTextCopy,
                                    empty = stringResource(R.string.no_messages_yet),
                                    // Names the affected member and refreshes when their profile loads (#1581).
                                    groupSystemNames =
                                        GroupSystemPreviewNames(activeAccountIdHex) {
                                            if (!selectionMode && accountRef == appState.activeAccountRef) {
                                                // Preserve Home's existing profile hydration (#1581).
                                                appState.chatMemberTitle(it)
                                            } else {
                                                appState.contactDisplayNameCached(accountRef, it)
                                            }
                                        },
                                )
                        },
                    )
                }
            ChatRowPreviewLine(
                preview = preview,
                fontStyle = if (draft != null) FontStyle.Italic else FontStyle.Normal,
                attachmentKind =
                    draft?.attachmentKind
                        ?: item.projection
                            ?.lastMessage
                            ?.takeIf {
                                draft == null &&
                                    !item.awaitingSendPreview &&
                                    !invitation &&
                                    !empty &&
                                    (
                                        selectedPreview == null ||
                                            selectedPreview == SelectedChatPreviewFfi.Message
                                    ) &&
                                    !it.deleted &&
                                    (
                                        it.kind == LEGACY_NOTE_KIND ||
                                            it.kind == CHAT_MESSAGE_KIND ||
                                            it.kind == AGENT_STREAM_FINAL_KIND
                                    )
                            }?.attachmentKind,
            )
        },
        supportingMetadata = {
            ChatRowSupportingMetadata(
                pendingConfirmation = item.group.pendingConfirmation,
                rowHasUnread = rowHasUnread,
                rowUnreadCount = rowUnreadCount,
                unreadMention = item.unreadMention,
                actionColors = actionColors,
                pinned = false,
                evicted = false,
                deliveryIndicator = deliveryIndicator,
            )
        },
    )
}

/**
 * One-line preview with native attachment decoration; direction belongs to the whole assembled text.
 * First-strong direction applies equally to captions with and without profile references.
 */
@Composable
internal fun ChatRowPreviewLine(
    preview: AnnotatedString,
    fontStyle: FontStyle,
    modifier: Modifier = Modifier,
    attachmentKind: ChatListAttachmentKindFfi? = null,
) {
    val text =
        remember(preview, attachmentKind) {
            if (attachmentKind == null) {
                preview
            } else {
                buildAnnotatedString {
                    appendInlineContent("attachment")
                    append(" ")
                    append(preview)
                }
            }
        }
    val inlineContent =
        remember(attachmentKind) {
            attachmentKind
                ?.let { kind ->
                    mapOf(
                        "attachment" to
                            InlineTextContent(Placeholder(1.em, 1.em, PlaceholderVerticalAlign.TextCenter)) {
                                Icon(
                                    painter = painterResource(chatRowAttachmentIcon(kind)),
                                    contentDescription = null,
                                    modifier = Modifier.fillMaxSize(),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                    )
                }.orEmpty()
        }
    val annotated = remember(text) { EmojiShortcodes.annotate(text) }
    val needsInlineContent = hasEmojiInlineContent(annotated)
    val emojiContent = if (needsInlineContent) EmojiShortcodes.content() else emptyMap()
    val effectiveInlineContent =
        if (!needsInlineContent) {
            emptyMap()
        } else if (inlineContent.isEmpty()) {
            emojiContent
        } else {
            remember(emojiContent, inlineContent) { emojiContent + inlineContent }
        }
    val baseStyle = LocalTextStyle.current
    val previewStyle = remember(baseStyle) { baseStyle.copy(textDirection = TextDirection.Content) }
    MarkdownTimestampText(
        text = annotated,
        inlineContent = effectiveInlineContent,
        style = previewStyle,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        fontStyle = fontStyle,
        modifier = modifier.fillMaxWidth(),
    )
}

/**
 * Quiet status marker for a conversation the local account was evicted from.
 * Deliberately a tonal label rather than a [Badge]: the accent colours next to
 * it carry unread alerts, and this is a settled state, not something to act on.
 */
@Composable
internal fun EvictedLabel(modifier: Modifier = Modifier) {
    val description = stringResource(R.string.chat_row_removed_description)
    Surface(
        // Merge the chip's text in so the status is one focus stop reading the
        // full description, not "Removed" announced again right after it.
        modifier = modifier.semantics(mergeDescendants = true) { contentDescription = description },
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Text(
            text = stringResource(R.string.chat_row_removed_badge),
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
internal fun MentionBadge(modifier: Modifier = Modifier) {
    val description = stringResource(R.string.chat_list_mention_badge)
    // Tertiary accent so a mention reads as distinct from the primary-colored
    // unread count sitting beside it.
    Badge(
        modifier = modifier.semantics(mergeDescendants = true) { contentDescription = description },
        containerColor = MaterialTheme.colorScheme.tertiary,
        contentColor = MaterialTheme.colorScheme.onTertiary,
    ) {
        Text("@")
    }
}

private const val LEGACY_NOTE_KIND = 1uL
private const val CHAT_MESSAGE_KIND = 9uL
private const val AGENT_STREAM_FINAL_KIND = 1209uL

private const val CLOCK_RECHECK_SECONDS = 60uL
private const val MILLIS_PER_SECOND = 1_000uL

private val NeverExpiredPreviewState: State<Boolean> = androidx.compose.runtime.mutableStateOf(false)

/** Owns a visible row's deadline timer and recomputes from wall time every foreground transition. */
@Composable
internal fun rememberChatPreviewExpired(preview: ChatListMessagePreviewFfi?): State<Boolean> {
    // Almost all rows have no disappearing-message deadline; avoid spawning a lifecycle coroutine per row.
    val retentionSeconds = preview?.retentionSeconds
    if (retentionSeconds == null || retentionSeconds == 0uL || preview.retentionExpiresAt == null) {
        return NeverExpiredPreviewState
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return produceState(preview.previewExpired(unixSeconds()), preview, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val now = unixSeconds()
                value = preview.previewExpired(now)
                val expiry = preview.retentionExpiresAt
                if (expiry == null) {
                    awaitCancellation()
                }
                // Bounded periodic checks also handle wall-clock adjustments without overflowing milliseconds.
                val remaining = if (expiry > now) expiry - now else CLOCK_RECHECK_SECONDS
                delay((minOf(remaining, CLOCK_RECHECK_SECONDS) * MILLIS_PER_SECOND).toLong())
            }
        }
    }
}

/** Clamps pre-epoch clocks rather than interpreting a negative timestamp as a far-future unsigned value. */
private fun unixSeconds(): ULong = (System.currentTimeMillis().coerceAtLeast(0) / MILLIS_PER_SECOND.toLong()).toULong()
